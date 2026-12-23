package io.github.ahmadrun.perch

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** Calls and SMS for the laptop. Nothing is stored here: Android keeps the messages, we only show them. */
@SuppressLint("MissingPermission")
object Calls {
    val permissions = arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.READ_CONTACTS, Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS)
    fun allowed(c: Context) = permissions.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private val main = Handler(Looper.getMainLooper())
    private var receiver: BroadcastReceiver? = null
    private var observer: ContentObserver? = null
    private var state = TelephonyManager.EXTRA_STATE_IDLE
    private var now: JSONObject? = null
    private var watching: Long? = null          // the conversation open on the laptop, 0 for the list
    private val names = HashMap<String, String?>()

    fun start(c: Context) {
        val app = c.applicationContext
        if (receiver != null || !allowed(app)) return
        receiver = object : BroadcastReceiver() { override fun onReceive(x: Context, i: Intent) = changed(app, i) }
            .also { app.registerReceiver(it, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)) }
        observer = object : ContentObserver(main) {
            private val send = Runnable { watching?.let { if (it == 0L) list(app) else thread(app, it) } }
            override fun onChange(self: Boolean) { main.removeCallbacks(send); main.postDelayed(send, 400) }
        }.also { app.contentResolver.registerContentObserver(Uri.parse("content://sms"), true, it) }
    }
    fun stop(c: Context) {
        receiver?.let { c.applicationContext.unregisterReceiver(it) }; receiver = null
        observer?.let { c.applicationContext.contentResolver.unregisterContentObserver(it) }; observer = null
        now = null; watching = null
    }
    /** After a new connection: what the laptop must know now. */
    fun sendNow(c: Context) { watching = null; Link.tell(JSONObject().put("t", "can").put("calls", allowed(c))); now?.let(Link::tell) }

    private fun name(c: Context, number: String): String? = names.getOrPut(number) {
        runCatching {
            c.contentResolver.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)), arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }

    private var pending: Runnable? = null
    /** Android sends this twice for a call: first without the number, then with it. */
    private fun changed(c: Context, i: Intent) {
        val new = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION") val number = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        val old = state; state = new
        pending?.let(main::removeCallbacks); pending = null
        fun tell(s: String, incoming: Boolean) {
            val known = number?.takeIf { it.isNotBlank() }
            val m = JSONObject().put("t", "call").put("state", s).put("in", incoming)
                .put("number", known ?: now?.optString("number").orEmpty()).put("name", known?.let { name(c, it) } ?: now?.optString("name").orEmpty())
            // A call from an app like Messenger: Android gives no number, and only the app itself can answer it.
            val managed = runCatching { c.getSystemService(TelecomManager::class.java).isInManagedCall }.getOrDefault(true)
            if (s != "ended" && !managed && known == null) {
                val a = Notes.appCall()
                m.put("app", a?.app ?: now?.optString("app").orEmpty()).put("name", a?.name?.takeIf { it.isNotBlank() } ?: m.optString("name")).put("can_answer", a?.answer != null).put("video", a?.video ?: (now?.optBoolean("video") == true)).put("can_end", a?.end != null)
            } else m.put("can_answer", true).put("can_end", true)
            now = if (s == "ended") null else m
            Link.tell(m)
        }
        when (new) {
            TelephonyManager.EXTRA_STATE_RINGING -> if (number != null) { names.remove(number); tell("ringing", true) } else pending = Runnable {
                tell("ringing", true)
                // The app's own notification may come a moment later.
                if (now?.optBoolean("can_answer") == false) pending = Runnable { tell("ringing", true) }.also { main.postDelayed(it, 1500) }
            }.also { main.postDelayed(it, 700) }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> tell("active", if (old == TelephonyManager.EXTRA_STATE_OFFHOOK) now?.optBoolean("in") == true else old == TelephonyManager.EXTRA_STATE_RINGING)
            else -> if (old != TelephonyManager.EXTRA_STATE_IDLE) tell("ended", now?.optBoolean("in") == true)
        }
    }

    fun message(c: Context, m: JSONObject) {
        if (!allowed(c)) return
        val telecom = c.getSystemService(TelecomManager::class.java)
        when (m.optString("t")) {
            "call-answer" -> {
                if (now?.has("app") == true) Notes.answer(c, Notes.appCall()?.answer)
                else @Suppress("DEPRECATION") runCatching { telecom.acceptRingingCall() }.onFailure { Log.w("Perch", "answer failed: ${it.message}") }
                // Say so if it still rings: the laptop then gives the sound back.
                main.postDelayed({ if (state == TelephonyManager.EXTRA_STATE_RINGING) { Log.i("Perch", "still ringing"); Link.tell(JSONObject().put("t", "call-failed")) } }, 4000)
            }
            "call-end" -> if (now?.has("app") == true) Notes.press(c, Notes.appCall()?.end)
                else @Suppress("DEPRECATION") runCatching { telecom.endCall() }.onFailure { Log.w("Perch", "hang up failed: ${it.message}") }
            "sms-list" -> { watching = 0; list(c) }
            "sms-open" -> { val id = m.optLong("id"); watching = id; thread(c, id) }
            "sms-close" -> watching = null
            "sms-send" -> send(c, m.optLong("id"), m.optString("text"))
        }
    }

    private fun list(c: Context) = Link.io.execute {
        val seen = LinkedHashMap<Long, JSONObject>()
        try {
            c.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf("thread_id", "address", "body", "date", "type", "read"), null, null, "date DESC LIMIT 1500")?.use { q ->
                while (q.moveToNext() && seen.size < 30) {
                    val id = q.getLong(0); if (id in seen) continue
                    val number = q.getString(1).orEmpty()
                    seen[id] = JSONObject().put("id", id).put("name", name(c, number) ?: number).put("text", q.getString(2).orEmpty().take(120)).put("time", q.getLong(3))
                        .put("mine", q.getInt(4) != Telephony.Sms.MESSAGE_TYPE_INBOX).put("unread", q.getInt(5) == 0 && q.getInt(4) == Telephony.Sms.MESSAGE_TYPE_INBOX)
                }
            }
        } catch (e: Exception) { Log.w("Perch", "sms list failed: ${e.message}") }
        Link.tell(JSONObject().put("t", "sms-list").put("list", JSONArray(seen.values)))
    }

    private fun thread(c: Context, id: Long) = Link.io.execute {
        val all = ArrayList<JSONObject>(); var number = ""
        try {
            c.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf("address", "body", "date", "type"), "thread_id = ?", arrayOf(id.toString()), "date DESC LIMIT 40")?.use { q ->
                while (q.moveToNext()) {
                    if (number.isEmpty()) number = q.getString(0).orEmpty()
                    all.add(JSONObject().put("text", q.getString(1).orEmpty().take(2000)).put("time", q.getLong(2)).put("mine", q.getInt(3) != Telephony.Sms.MESSAGE_TYPE_INBOX)
                        .put("failed", q.getInt(3) == Telephony.Sms.MESSAGE_TYPE_FAILED))
                }
            }
        } catch (e: Exception) { Log.w("Perch", "sms failed: ${e.message}") }
        // Names like "BANK" are senders without a number. Nobody can answer them.
        Link.tell(JSONObject().put("t", "sms-thread").put("id", id).put("name", name(c, number) ?: number).put("reply", canReply(number)).put("list", JSONArray(all.reversed())))
    }
    private fun canReply(number: String) = number.count { it.isDigit() } >= 3 && number.none { it.isLetter() }

    /** Only answers to a conversation that exists: the laptop sends its id, never a free number. */
    private fun send(c: Context, id: Long, text: String) = Link.io.execute {
        fun done(ok: Boolean) = Link.tell(JSONObject().put("t", "sms-sent").put("ok", ok))
        try {
            var number = ""; var sub = -1
            c.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf("address", "sub_id"), "thread_id = ?", arrayOf(id.toString()), "date DESC LIMIT 1")?.use { if (it.moveToFirst()) { number = it.getString(0).orEmpty(); sub = it.getInt(1) } }
            if (!canReply(number) || text.isBlank() || text.length > 1000) return@execute done(false)
            val base = c.getSystemService(SmsManager::class.java); val sms = if (sub >= 0) base.createForSubscriptionId(sub) else base
            val parts = sms.divideMessage(text)
            val action = "io.github.ahmadrun.perch.SMS_SENT." + System.nanoTime()
            var left = parts.size; var good = true
            val r = object : BroadcastReceiver() {
                override fun onReceive(x: Context, i: Intent) { good = good && resultCode == android.app.Activity.RESULT_OK; if (--left == 0) { runCatching { c.applicationContext.unregisterReceiver(this) }; done(good) } }
            }
            androidx.core.content.ContextCompat.registerReceiver(c.applicationContext, r, IntentFilter(action), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            val sent = ArrayList(parts.indices.map { PendingIntent.getBroadcast(c, 60 + it, Intent(action).setPackage(c.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT) })
            sms.sendMultipartTextMessage(number, null, parts, sent, null)
        } catch (e: Exception) { Log.w("Perch", "sms send failed: ${e.message}"); done(false) }
    }
}
