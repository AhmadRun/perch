package io.github.ahmadrun.perch

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/** Sends this phone's notifications to the paired laptop, and nowhere else. Nothing is saved. */
class Notes : NotificationListenerService() {
    override fun onListenerConnected() { live = this; all() }
    override fun onListenerDisconnected() { live = null }
    override fun onNotificationPosted(n: StatusBarNotification) { if (Link.connected) message(n)?.let { Link.tell(it.put("t", "note")) } }
    override fun onNotificationRemoved(n: StatusBarNotification) { if (Link.connected) Link.tell(JSONObject().put("t", "note-gone").put("id", id(n))) }

    private fun id(n: StatusBarNotification) = Identity.fingerprint(n.key.toByteArray()).take(16)
    private fun find(id: String) = runCatching { activeNotifications?.firstOrNull { id(it) == id } }.getOrNull()

    /** Null for things that are not messages for the user: music, downloads, running services, group headers. */
    private fun message(n: StatusBarNotification): JSONObject? {
        if (n.packageName == packageName || n.user != Process.myUserHandle() || n.isOngoing) return null
        val x = n.notification
        if (x.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_LOCAL_ONLY) != 0 || x.category == Notification.CATEGORY_TRANSPORT) return null
        val app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(n.packageName, 0)).toString() }.getOrDefault(n.packageName)
        seen(n.packageName, app)
        if (n.packageName in off) return null
        val title = (x.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.extras.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty().take(120)
        val text = x.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().take(500)
        if (title.isBlank() && text.isBlank()) return null
        val rank = Ranking()
        val silent = currentRanking?.getRanking(n.key, rank) == true && (rank.importance < NotificationManager.IMPORTANCE_DEFAULT || !rank.matchesInterruptionFilter())
        return JSONObject().put("id", id(n)).put("app", app).put("title", title).put("text", text).put("time", n.postTime).put("reply", replyTo(x) != null).put("silent", silent)
    }

    private fun replyTo(n: Notification) = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

    private fun all() {
        if (!Link.connected) return
        val list = JSONArray()
        runCatching { activeNotifications }.getOrNull()?.sortedByDescending { it.postTime }?.mapNotNull(::message)?.take(50)?.forEach { list.put(it) }
        Link.tell(JSONObject().put("t", "notes").put("list", list))
    }

    private fun reply(id: String, text: String) {
        val a = find(id)?.let { replyTo(it.notification) }
        val ok = a != null && runCatching {
            val words = Bundle().apply { a.remoteInputs.filter { it.allowFreeFormInput }.forEach { putCharSequence(it.resultKey, text) } }
            val i = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            RemoteInput.addResultsToIntent(a.remoteInputs, i, words)
            RemoteInput.setResultsSource(i, RemoteInput.SOURCE_FREE_FORM_INPUT)
            a.actionIntent.send(this, 0, i)
        }.onFailure { Log.w("Perch", "answer failed: ${it.message}") }.isSuccess
        if (!ok) Link.tell(JSONObject().put("t", "note-failed").put("id", id))
    }

    companion object {
        private var live: Notes? = null
        private lateinit var prefs: SharedPreferences
        /** Apps that showed a notification since the app was installed: package to name. Only names, never texts. */
        var apps by mutableStateOf<Map<String, String>>(emptyMap()); private set
        var off by mutableStateOf<Set<String>>(emptySet()); private set

        fun open(c: Context) {
            prefs = c.getSharedPreferences("notes", Context.MODE_PRIVATE)
            off = prefs.getStringSet("off", null)?.toSet().orEmpty()
            apps = prefs.getStringSet("apps", null).orEmpty().associate { it.substringBefore('|') to it.substringAfter('|') }
        }
        private fun seen(pack: String, name: String) {
            if (apps[pack] == name) return
            apps = apps + (pack to name)
            prefs.edit().putStringSet("apps", apps.map { "${it.key}|${it.value}" }.toSet()).apply()
        }
        fun turn(pack: String) { off = if (pack in off) off - pack else off + pack; prefs.edit().putStringSet("off", off).apply(); live?.all() }
        fun allowed(c: Context) = c.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(ComponentName(c, Notes::class.java))
        fun sendAll() { live?.all() }

        /** The notification of a ringing or running app call, such as Messenger or WhatsApp. */
        class AppCall(val app: String, val name: String, val answer: android.app.PendingIntent?, val end: android.app.PendingIntent?, val video: Boolean)
        fun appCall(): AppCall? {
            val me = live ?: return null
            val n = runCatching { me.activeNotifications }.getOrNull()?.filter { it.notification.category == Notification.CATEGORY_CALL && it.packageName != me.packageName }?.maxByOrNull { it.postTime } ?: return null
            val x = n.notification.extras
            // Only Android's own call style says which button is which. Guessing from the words could answer instead of refuse.
            @Suppress("DEPRECATION") fun intent(k: String) = x.get(k) as? android.app.PendingIntent
            val app = runCatching { me.packageManager.getApplicationLabel(me.packageManager.getApplicationInfo(n.packageName, 0)).toString() }.getOrDefault("")
            // Answering opens the app's call screen. From the background Android allows that only with "Display over other apps".
            val answer = intent("android.answerIntent")?.takeIf { !it.isActivity || android.provider.Settings.canDrawOverlays(me) }; val end = intent("android.declineIntent") ?: intent("android.hangUpIntent")
            Log.i("Perch", "app call: answer=${answer != null} end=${end != null} buttons=${n.notification.actions?.size ?: 0} video=${x.getBoolean("android.callIsVideo")}")
            return AppCall(app, x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(60), answer, end, x.getBoolean("android.callIsVideo") ||
                Regex("video|فيديو", RegexOption.IGNORE_CASE).containsMatchIn(x.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()))
        }
        /** Answering opens the other app's screen. Android allows that only to an app that is on the screen itself,
         *  so our own invisible screen goes first. Opening that one is what "Display over other apps" permits. */
        fun answer(c: Context, i: android.app.PendingIntent?) {
            if (i == null) return
            if (!i.isActivity) { press(c, i); return }
            AnswerActivity.next = i
            runCatching { c.startActivity(Intent(c, AnswerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)) }.onFailure { Log.w("Perch", "answer screen failed: ${it.message}") }
        }
        fun press(c: Context, i: android.app.PendingIntent?): Boolean = i != null && runCatching {
            val o = android.app.ActivityOptions.makeBasic()
            if (android.os.Build.VERSION.SDK_INT >= 34) o.setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            i.send(c, 0, null, null, null, null, o.toBundle())
        }.onFailure { Log.w("Perch", "call button failed: ${it.message}") }.isSuccess

        fun message(m: JSONObject) {
            val me = live ?: return
            val id = m.optString("id")
            when (m.optString("t")) {
                "note-dismiss" -> me.find(id)?.let { me.cancelNotification(it.key) }
                "note-clear" -> runCatching { me.activeNotifications.filter { it.isClearable && me.message(it) != null }.forEach { me.cancelNotification(it.key) } }
                "note-reply" -> me.reply(id, m.optString("text").take(8000))
            }
        }
    }
}

class AnswerActivity : android.app.Activity() {
    override fun onCreate(state: Bundle?) { super.onCreate(state); setShowWhenLocked(true); setTurnScreenOn(true) }
    override fun onWindowFocusChanged(focus: Boolean) {
        val i = next
        if (!focus || i == null) return
        next = null
        Log.i("Perch", "answer pressed=${Notes.press(this, i)}")
        // Stay until the call screen is in front. Leaving earlier could take the permission away again.
        window.decorView.postDelayed({ finish(); overridePendingTransition(0, 0) }, 1500)
    }
    companion object { var next: android.app.PendingIntent? = null }
}
