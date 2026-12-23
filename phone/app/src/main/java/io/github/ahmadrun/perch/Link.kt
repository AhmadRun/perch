package io.github.ahmadrun.perch

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

const val PORT = 47115
private const val TAG = "Perch"

data class Clip(val text: String, val mine: Boolean, val time: Long)
data class Laptop(val name: String, val fingerprint: String)
data class Code(val secret: String, val laptop: String) {
    companion object {
        private val shape = Regex("perch://pair\\?v=1&s=([0-9a-f]{32})&f=([0-9a-f]{64})")
        fun read(text: String) = shape.matchEntire(text)?.let { Code(it.groupValues[1], it.groupValues[2]) }
    }
}
sealed interface Pairing {
    data object None : Pairing
    data object Looking : Pairing
    data class Check(val number: String) : Pairing
    data object Failed : Pairing
    data class Done(val name: String) : Pairing
}

/** Everything the screens show, and the one connection to the laptop. */
object Link {
    var laptop by mutableStateOf<Laptop?>(null); private set
    var connected by mutableStateOf(false); private set
    var bluetooth by mutableStateOf(false); private set
    var battery by mutableStateOf<Int?>(null); private set
    var charging by mutableStateOf(false); private set
    var pairing by mutableStateOf<Pairing>(Pairing.None); private set
    var ringing by mutableStateOf(false)
    var colors by mutableStateOf(Colors()); private set

    var clips by mutableStateOf<List<Clip>>(emptyList()); private set
    var wantClips by mutableStateOf(true); private set
    var link by mutableStateOf<String?>(null)
    var hotspot = false

    var onRing: (Boolean) -> Unit = {}
    var onChange: () -> Unit = {}
    private lateinit var prefs: SharedPreferences
    private lateinit var phoneName: String
    @Volatile private var code: Code? = null
    @Volatile private var codeEnd = 0L
    @Volatile private var server: SSLServerSocket? = null
    @Volatile private var session: Session? = null
    @Volatile private var status = JSONObject()
    private lateinit var clipboard: ClipboardManager
    private val answer = LinkedBlockingQueue<Boolean>()
    private val slots = Semaphore(6)

    private lateinit var app: Context
    val road get() = if (!connected) R.string.road_none else if (bluetooth) R.string.road_bt else R.string.road_wifi
    val state get() = if (!connected) R.string.not_connected else if (bluetooth) R.string.connected_bt else R.string.connected
    fun open(c: Context) {
        app = c.applicationContext
        clipboard = c.getSystemService(ClipboardManager::class.java)
        Files.open(c)
        Faces.open(c)
        Sent.open(c)
        Fetch.open(c)
        Notes.open(c)
        Plugins.open(c)
        prefs = c.getSharedPreferences("link", Context.MODE_PRIVATE)
        phoneName = Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
        val fp = prefs.getString("laptop", null)
        wantClips = prefs.getBoolean("clips", true)
        if (fp != null) laptop = Laptop(prefs.getString("name", null) ?: "Laptop", fp)
        prefs.getString("colors", null)?.let { t -> runCatching { Colors.read(JSONObject(t)) }.getOrNull()?.let { colors = it } }
    }

    private fun waitingFor(fp: String) = code?.laptop == fp && System.currentTimeMillis() < codeEnd

    @Synchronized fun listen() {
        if (listening) return
        listening = true
        thread(name = "link") {
            while (true) try {
                val s = Identity.server { it == laptop?.fingerprint || waitingFor(it) }.createServerSocket(PORT) as SSLServerSocket
                s.needClientAuth = true; s.enabledProtocols = arrayOf("TLSv1.3"); server = s
                while (true) {
                    val c = s.accept() as SSLSocket
                    if (!slots.tryAcquire()) { c.close(); continue }
                    thread(name = "laptop") {
                        try { c.use { talk(it) } } catch (e: Exception) { Log.i(TAG, "connection ended: ${e.message}") } finally { slots.release() }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "server ended", e)
                runCatching { server?.close() }
                Thread.sleep(3000)
            }
        }
    }
    private var listening = false

    private fun talk(c: SSLSocket) {
        c.soTimeout = 10_000; c.tcpNoDelay = true
        c.startHandshake()
        val fp = Identity.fingerprint(c.session.peerCertificates[0].encoded)
        val lines = Lines(c.inputStream)
        val first = lines.next()
        when (first.optString("t")) {
            "pair" -> if (waitingFor(fp)) pair(c, lines, fp, first)
            "sound" -> if (laptop?.fingerprint == fp) { c.soTimeout = 30_000; Session(c).write(JSONObject().put("t", "saved").put("ok", Plugins.saveSound(first.optString("hash"), lines.rest()))) }
            "data" -> if (laptop?.fingerprint == fp) { val out = Session(c); Files.carry(c, lines.rest(), first.optString("id"), out::write, lines::next) }
            "hello" -> if (laptop?.fingerprint == fp) session(c, lines, first)
        }
    }

    private fun pair(c: SSLSocket, lines: Lines, fp: String, hello: JSONObject) {
        val now = code ?: return
        val out = Session(c)
        out.write(JSONObject().put("t", "pair").put("name", phoneName).put("proof", Identity.proof(now.secret, fp)))
        answer.clear()
        ui { pairing = Pairing.Check(Identity.number(now.secret, fp)) }
        val yes = answer.poll(codeEnd - System.currentTimeMillis(), TimeUnit.MILLISECONDS) == true
        code = null
        if (!yes) { out.write(JSONObject().put("t", "no")); return }
        out.write(JSONObject().put("t", "paired"))
        // The laptop saves first, then we do. So neither side is left alone with half a pairing.
        try { if (lines.next().optString("t") != "paired") throw IOException("no answer") } catch (e: Exception) { ui { pairing = Pairing.Failed }; throw e }
        val name = plain(hello.optString("name"))
        prefs.edit().putString("laptop", fp).putString("name", name).apply()
        session?.close()
        ui { laptop = Laptop(name, fp); pairing = Pairing.Done(name); onChange() }
    }

    private fun session(c: SSLSocket, lines: Lines, hello: JSONObject) {
        val me = Session(c)
        synchronized(this) { session?.close(); session = me }
        c.soTimeout = 45_000 // the laptop says something every 15 seconds
        try {
            me.send(status)
            me.send(JSONObject().put("t", "want").put("clip", wantClips))
            val name = plain(hello.optString("name")); val bt = hello.optString("via") == "bluetooth"
            ui { connected = true; bluetooth = bt; laptop = laptop?.copy(name = name); onChange(); Notes.sendAll(); Calls.sendNow(app); Plugins.askAgain(); Plugins.sounds() }
            while (true) {
                val m = lines.next()
                when (m.optString("t")) {
                    "ping" -> me.send(JSONObject().put("t", "pong"))
                    "theme" -> Colors.read(m)?.let { prefs.edit().putString("colors", m.toString()).apply(); ui { colors = it; TimesWidget.draw(app) } }
                    "laptop" -> { val b = m.optInt("battery", -1).takeIf { it in 0..100 }; val ch = m.optBoolean("charging"); ui { battery = b; charging = ch } }
                    "ring" -> { val on = m.optBoolean("on"); ui { onRing(on) } }
                    "offer", "answer", "cancel" -> Files.message(m)
                    "note-dismiss", "note-clear", "note-reply" -> ui { Notes.message(m) }
                    "direct" -> Roads.group(app, m.optBoolean("on"))
                    "call-answer", "call-end", "sms-list", "sms-open", "sms-close", "sms-send" -> ui { Calls.message(app, m) }
                    "adb" -> ui { Debugging.ask(app, m.optBoolean("on")) }
                    "exts", "ext-said" -> ui { Extensions.message(m) }
                    "store", "store-said" -> ui { Store.message(m) }
                    "rules" -> ui { Rules.message(m) }
                    "remote" -> { val ok = m.optBoolean("allowed"); ui { Remote.allowed = ok } }
                    "media" -> ui { Remote.message(m) }
                    "ring-laptop" -> { val on = m.optBoolean("on"); ui { Remote.ringing = on } }
                    "hotspot" -> ui { hotspot = true; onChange() }
                    "fetch" -> ui { Fetch.message(m) }
                    "cards" -> ui { Plugins.message(m) }
                    "card-page" -> ui { Plugins.open(m) }
                    "card-failed" -> ui { Plugins.fail(m.optString("id"), m.optString("text")) }
                    "clip" -> { val t = m.optString("text"); if (wantClips && t.isNotEmpty()) ui { received(t) } }
                    "link" -> { val u = webLink(m.optString("url")); if (u != null) ui { link = u; onChange() } }
                    "unpair" -> { forget(); return }
                }
            }
        } finally {
            synchronized(this) { if (session === me) { session = null; ui { connected = false; battery = null; Files.linkLost(); onChange() } } }
            me.close()
        }
    }

    fun startPairing(c: Code) { code = c; codeEnd = System.currentTimeMillis() + 180_000; pairing = Pairing.Looking }
    fun pairingAnswer(yes: Boolean) { answer.offer(yes); pairing = if (yes) Pairing.Looking else Pairing.None }
    fun stopPairing() { code = null; answer.offer(false); pairing = Pairing.None }
    fun pairingLate() { if (pairing is Pairing.Looking) { code = null; pairing = Pairing.Failed } }

    fun remove() { session?.send(JSONObject().put("t", "unpair")); forget() }
    private fun forget() {
        prefs.edit().clear().apply()
        ui { clips = emptyList(); Plugins.forget(); Sent.forget(); Fetch.forget(); Nav.at = ""; laptop = null; connected = false; battery = null; colors = Colors(); onChange() }
        val s = session; if (s != null) io.schedule({ s.close() }, 500, TimeUnit.MILLISECONDS)
    }

    fun phoneStatus(level: Int, charging: Boolean) {
        val s = JSONObject().put("t", "status").put("name", phoneName).put("battery", level).put("charging", charging)
        if (s.toString() != status.toString()) { status = s; session?.send(s) }
    }
    fun ringState(on: Boolean) { ringing = on; session?.send(JSONObject().put("t", "ring").put("on", on)) }

    /** Writing works in the background. Only reading needs the app in front. */
    private fun received(t: String) {
        runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("Perch", t)) }.onFailure { Log.w(TAG, "clipboard: ${it.message}") }
        remember(t, false)
    }
    private fun remember(t: String, mine: Boolean) { clips = (listOf(Clip(t, mine, System.currentTimeMillis())) + clips.filter { it.text != t }).take(20) }
    fun sendClip(t: String): Boolean {
        if (t.toByteArray().size > 100_000) return false
        session?.send(JSONObject().put("t", "clip").put("text", t)); remember(t, true)
        return true
    }
    /** Returns the words to show. Call it only from a screen that is in front. */
    fun sendClipboard(c: Context): Int {
        if (!connected) return R.string.not_connected
        val t = runCatching { clipboard.primaryClip?.getItemAt(0)?.coerceToText(c)?.toString() }.getOrNull()
        return if (t.isNullOrBlank()) R.string.clip_empty else if (sendClip(t)) R.string.clip_sent else R.string.clip_big
    }
    fun copyAgain(t: String) { runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("Perch", t)) } }
    fun wantClips(on: Boolean) { wantClips = on; prefs.edit().putBoolean("clips", on).apply(); session?.send(JSONObject().put("t", "want").put("clip", on)) }
    fun webLink(t: String) = t.trim().takeIf { it.length <= 4096 && it.matches(Regex("(?i)https?://[^\\s/?#\"'<>\\\\`][^\\s\"'<>\\\\`]*")) }
    fun sendLink(t: String) { session?.send(JSONObject().put("t", "link").put("url", t.trim())) }
    fun tell(m: JSONObject) { session?.send(m) }

    val io = Executors.newSingleThreadScheduledExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    fun ui(f: () -> Unit) { main.post(f) }
    private fun plain(s: String) = s.filter { !it.isISOControl() }.take(40).ifBlank { "Laptop" }

    /** Writes one JSON message per line, never on the screen thread. */
    private class Session(private val c: SSLSocket) {
        fun write(m: JSONObject) = synchronized(c) { c.outputStream.write("$m\n".toByteArray()); c.outputStream.flush() }
        fun send(m: JSONObject) { io.execute { try { write(m) } catch (e: Exception) { close() } } }
        fun close() { runCatching { c.close() } }
    }

    private class Lines(private val i: InputStream) {
        private val buf = ByteArray(1_048_576)
        private var from = 0
        private var to = 0
        /** What is already read, then the rest of the connection. */
        fun rest(): InputStream = java.io.SequenceInputStream(java.io.ByteArrayInputStream(buf.copyOfRange(from, to)), i)
        fun next(): JSONObject {
            var seen = from
            while (true) {
                for (k in seen until to) if (buf[k] == '\n'.code.toByte()) { val s = String(buf, from, k - from); from = k + 1; return JSONObject(s) }
                if (from > 0) { buf.copyInto(buf, 0, from, to); to -= from; from = 0 }
                seen = to
                if (to == buf.size) throw IOException("message too long")
                val n = i.read(buf, to, buf.size - to)
                if (n < 0) throw IOException("closed")
                to += n
            }
        }
    }
}

/** The laptop's Omarchy colors. The start values are used until the first connection. */
data class Colors(
    val dark: Boolean = true, val bg: Int = c("#1b1b1b"), val card: Int = c("#2a2a28"), val line: Int = c("#45443d"), val ink: Int = c("#efebdc"),
    val mut: Int = c("#bcb294"), val acc: Int = c("#e75a50"), val on: Int = c("#1b1b1b"), val pin: Int = c("#e1ce98"), val pinInk: Int = c("#1b1b1b"),
) {
    companion object {
        private fun c(s: String) = Color.parseColor(s)
        fun read(j: JSONObject): Colors? = try {
            fun g(k: String) = c(j.getString(k).also { require(it.length == 7) })
            Colors(j.getBoolean("dark"), g("bg"), g("card"), g("line"), g("ink"), g("mut"), g("acc"), g("on"), g("pin"), g("pinInk"))
        } catch (e: Exception) { null }
    }
}
