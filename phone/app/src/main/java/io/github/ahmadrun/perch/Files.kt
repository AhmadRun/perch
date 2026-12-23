package io.github.ahmadrun.perch

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

data class Item(val name: String, val size: Long?)
data class Ask(val id: String, val items: List<Item>) { val size = total(items) }
enum class Move { Waiting, Moving, Done, Refused, Failed, Stopped }
data class Moving(val id: String, val out: Boolean, val name: String, val count: Int, val size: Long?, val done: Long = 0, val state: Move = Move.Waiting) {
    val active get() = state == Move.Waiting || state == Move.Moving
}
private fun total(l: List<Item>) = l.fold(0L as Long?) { a, i -> if (a == null || i.size == null) null else a + i.size }

/** Sending and receiving files. An offer and its answer use the main link, the bytes come on their own connection. */
object Files {
    var ask by mutableStateOf<Ask?>(null); private set
    var moving by mutableStateOf<Moving?>(null); private set
    /** While the app is on the screen it asks there, so no notification is needed. */
    var onScreen = false; set(v) { field = v; onChange() }
    /** Tells the service to refresh its notifications. */
    var onChange: () -> Unit = {}

    private const val PIECE = 256 * 1024
    private const val MOST = 500
    private lateinit var app: Context
    @Volatile private var outgoing: List<Uri> = emptyList()
    @Volatile private var socket: SSLSocket? = null
    fun open(c: Context) { app = c.applicationContext }

    private fun set(m: Moving?) = Link.ui { moving = m; onChange() }
    private fun step(id: String, f: (Moving) -> Moving) = Link.ui { moving?.takeIf { it.id == id }?.let { moving = f(it); onChange() } }
    private fun busy() = ask != null || moving?.active == true

    /** Runs on the screen thread. False when it cannot start now. */
    fun send(uris: List<Uri>): Boolean {
        // Only files other apps share with us. A file:// address could point at this app's own data.
        val list = uris.filter { it.scheme == "content" }.take(MOST)
        if (list.isEmpty() || busy() || !Link.connected) return false
        val id = UUID.randomUUID().toString().replace("-", "")
        moving = Moving(id, true, "", list.size, null); outgoing = list; onChange()
        Link.io.execute {
            try {
                val items = list.map(::describe)
                step(id) { it.copy(name = items[0].name, size = total(items)) }
                val files = JSONArray().apply { items.forEach { put(JSONObject().put("name", it.name).apply { if (it.size != null) put("size", it.size) }) } }
                Link.tell(JSONObject().put("t", "offer").put("id", id).put("files", files))
            } catch (e: Exception) { Log.w("Perch", "offer failed", e); step(id) { it.copy(state = Move.Failed) } }
        }
        return true
    }

    fun describe(u: Uri): Item {
        app.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) return Item(c.getString(0) ?: "file", if (c.isNull(1)) null else c.getLong(1).takeIf { it > 0 })
        }
        return Item("file", null)
    }

    /** Messages about files on the main link. */
    fun message(m: JSONObject) {
        val id = m.optString("id")
        when (m.optString("t")) {
            "offer" -> {
                val list = m.optJSONArray("files")
                val items = list?.takeIf { it.length() in 1..MOST }?.let { a -> List(a.length()) { a.optJSONObject(it)?.let { f -> Item(safe(f.optString("name")), f.optLong("size", -1).takeIf { s -> s >= 0 }) } } }
                if (items == null || items.any { it == null } || !id.matches(Regex("[0-9a-f]{32}"))) return reply(id, false)
                Link.ui {
                    if (busy()) reply(id, false) else {
                        ask = Ask(id, items.filterNotNull()); moving = null; onChange()
                        Link.io.schedule({ Link.ui { answer(id, false) } }, 120, TimeUnit.SECONDS)
                    }
                }
            }
            "answer" -> step(id) { if (it.out && it.state == Move.Waiting) it.copy(state = if (m.optBoolean("ok")) Move.Moving else Move.Refused) else it }
            "cancel" -> Link.ui { if (ask?.id == id) { ask = null; onChange() }; if (moving?.id == id) stop(false) }
        }
    }
    private fun reply(id: String, ok: Boolean) = Link.tell(JSONObject().put("t", "answer").put("id", id).put("ok", ok))

    fun answer(id: String, ok: Boolean) {
        val a = ask?.takeIf { it.id == id } ?: return
        ask = null
        if (ok) { moving = Moving(id, false, a.items[0].name, a.items.size, a.size, state = Move.Moving); saving = a }
        reply(id, ok); onChange()
    }
    @Volatile private var saving: Ask? = null

    fun stop(tell: Boolean) {
        val m = moving ?: return
        if (!m.active) { moving = null; onChange(); return }
        moving = m.copy(state = Move.Stopped); saving = null; outgoing = emptyList()
        socket?.let { s -> Link.io.execute { runCatching { s.close() } } }
        if (tell) Link.tell(JSONObject().put("t", "cancel").put("id", m.id))
        onChange()
    }
    fun linkLost() { ask = null; if (moving?.active == true) stop(false) else onChange() }

    /** The laptop opened a connection for the bytes of transfer [id]. */
    fun carry(c: SSLSocket, early: InputStream, id: String, reply: (JSONObject) -> Unit, next: () -> JSONObject) {
        val m = moving?.takeIf { it.id == id && it.active } ?: return
        socket = c; c.soTimeout = 60_000
        val awake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "perch:files").apply { setReferenceCounted(false) }
        var done = 0L; var shown = 0L
        val moved = { n: Int ->
            done += n
            val now = SystemClock.elapsedRealtime()
            if (now - shown > 250) { shown = now; awake.acquire(120_000); val d = done; step(id) { it.copy(done = d) } }
        }
        try {
            awake.acquire(120_000)
            if (m.out) {
                val uris = outgoing.also { outgoing = emptyList() }
                if (uris.isEmpty()) return
                sendAll(DataOutputStream(c.outputStream.buffered(PIECE)), uris, moved)
                if (!next().optBoolean("ok")) throw IOException("not saved")
            } else {
                val a = saving?.takeIf { it.id == id } ?: return
                saving = null
                saveAll(DataInputStream(early.buffered(PIECE)), a.items, moved)
                reply(JSONObject().put("t", "saved").put("ok", true))
            }
            step(id) { it.copy(done = done, state = Move.Done) }
            Link.ui { moving?.takeIf { it.id == id }?.let { Sent.add(it) } }
        } catch (e: Exception) {
            Log.w("Perch", "transfer ended: ${e.message}")
            step(id) { if (it.active) it.copy(state = Move.Failed) else it }
        } finally { socket = null; awake.release() }
    }

    private fun sendAll(out: DataOutputStream, uris: List<Uri>, moved: (Int) -> Unit) {
        val buf = ByteArray(PIECE)
        for (u in uris) {
            (app.contentResolver.openInputStream(u) ?: throw IOException("cannot open")).use { i ->
                while (true) { val n = i.read(buf); if (n < 0) break; if (n == 0) continue; out.writeInt(n); out.write(buf, 0, n); moved(n) }
            }
            out.writeInt(0)
        }
        out.flush()
    }

    private fun saveAll(i: DataInputStream, items: List<Item>, moved: (Int) -> Unit) {
        val r = app.contentResolver; val buf = ByteArray(PIECE)
        for (f in items) {
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name); put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS); put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            // Android picks a free name by itself, so an old file is never replaced.
            val u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IOException("cannot save")
            try {
                var got = 0L
                (r.openOutputStream(u) ?: throw IOException("cannot save")).use { o ->
                    while (true) {
                        val n = i.readInt(); if (n == 0) break
                        if (n < 0 || n > PIECE) throw IOException("bad piece")
                        i.readFully(buf, 0, n); o.write(buf, 0, n); got += n; moved(n)
                    }
                }
                if (f.size != null && f.size != got) throw IOException("size changed")
                r.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) { runCatching { r.delete(u, null, null) }; throw e }
        }
    }

    private fun safe(raw: String): String {
        val s = raw.substringAfterLast('/').substringAfterLast('\\').filter { !it.isISOControl() && it.category != CharCategory.FORMAT }.trim().trimStart('.').trim()
        val ext = s.substringAfterLast('.', "").take(12)
        return (if (ext.isEmpty()) s.take(80) else s.substringBeforeLast('.').take(80) + "." + ext).ifBlank { "file" }
    }
}
