package io.github.ahmadrun.perch

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Alerts for cards with times. Only the next one is set in Android's alarm clock; it sets the one after it. */
object Alerts {
    private const val LATE = 120_000L
    class Next(val card: TimesCard, val moment: Moment, val fire: Long, val remind: Boolean)

    fun next(cards: List<TimesCard>, after: Long): Next? = cards.filter { it.remind != null && Plugins.on(it.id, "alert") }.flatMap { c ->
        val before = if (Plugins.on(c.id, "remind")) (c.remind ?: 0) * 60_000L else 0L
        c.items.filter { !it.minor }.flatMap { m -> listOfNotNull(Next(c, m, m.at, false), if (before > 0) Next(c, m, m.at - before, true) else null) }
    }.filter { it.fire > after }.minByOrNull { it.fire }

    private fun pending(c: Context, i: Intent) = PendingIntent.getBroadcast(c, 40, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun plan(c: Context) {
        TimesWidget.draw(c)
        val alarms = c.getSystemService(AlarmManager::class.java)
        val i = Intent(c, AlertReceiver::class.java)
        val n = next(Plugins.times, System.currentTimeMillis())
        if (n == null) { alarms.cancel(pending(c, i)); return }
        set(c, n.fire, i.putExtra("card", n.card.id).putExtra("at", n.moment.at).putExtra("remind", n.remind))
    }
    private fun set(c: Context, at: Long, i: Intent) {
        val alarms = c.getSystemService(AlarmManager::class.java)
        try { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(c, i)) }
        catch (e: SecurityException) { Log.w("Perch", "exact alarms are off"); alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(c, i)) }
    }
    /** The same path as a real azan, five seconds from now. */
    fun tryOut(c: Context, card: TimesCard) {
        val m = card.items.firstOrNull { !it.minor && it.at > System.currentTimeMillis() } ?: return
        set(c, System.currentTimeMillis() + 5000, Intent(c, AlertReceiver::class.java).putExtra("card", card.id).putExtra("at", m.at).putExtra("test", true))
    }

    /** Do not disturb and calls always stay silent. Silent mode and vibrate too, unless the user turned that off. */
    fun mayPlay(c: Context, card: String): Boolean {
        val a = c.getSystemService(AudioManager::class.java); val n = c.getSystemService(NotificationManager::class.java)
        return (a.ringerMode == AudioManager.RINGER_MODE_NORMAL || !Plugins.on(card, "quiet")) && a.mode == AudioManager.MODE_NORMAL && n.currentInterruptionFilter <= NotificationManager.INTERRUPTION_FILTER_ALL
    }

    fun fired(c: Context, i: Intent) {
        val at = i.getLongExtra("at", 0); val test = i.getBooleanExtra("test", false); val remind = i.getBooleanExtra("remind", false)
        val card = Plugins.times.firstOrNull { it.id == i.getStringExtra("card") }
        val m = card?.items?.firstOrNull { !it.minor && it.at == at }
        val due = if (remind && card != null) at - (card.remind ?: 0) * 60_000L else at
        // After a long sleep or a changed clock, an old azan must not sound.
        if (card != null && m != null && !test && !remind && System.currentTimeMillis() - due in -5000..LATE) Link.tell(org.json.JSONObject().put("t", "prayer"))
        if (card != null && m != null && (test || System.currentTimeMillis() - due in -5000..LATE))
            LinkService.alert(c, card.id, at, remind, !remind && Plugins.on(card.id, "sound") && mayPlay(c, card.id))
        plan(c)
    }
}

class AlertReceiver : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = Alerts.fired(c, i) }
/** The clock or the time zone changed. */
class ClockReceiver : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = Alerts.plan(c) }

/** The full screen at prayer time, also over the lock screen. */
class AzanActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setShowWhenLocked(true); setTurnScreenOn(true)
        enableEdgeToEdge(SystemBarStyle.light(0, 0), SystemBarStyle.dark(0))
        setContent {
            val c = Link.colors; val now = Plugins.sounding
            val lang = LocalConfiguration.current.locales[0].language
            val card = Plugins.times.firstOrNull { it.id == intent.getStringExtra("card") }
            val m = card?.items?.firstOrNull { it.at == intent.getLongExtra("at", 0) && !it.minor }
            Box(Modifier.fillMaxSize().background(c.pin.c)) {
                Canvas(Modifier.fillMaxSize()) {
                    val w = size.width; val h = size.height; val k = w / 390f; val y = h * 0.71f
                    drawCircle(c.acc.c, 96 * k, Offset(w / 2, y - 170 * k))
                    drawPath(Path().apply { moveTo(0f, y - 80 * k); cubicTo(70 * k, y - 130 * k, 130 * k, y - 106 * k, 196 * k, y - 98 * k); cubicTo(262 * k, y - 90 * k, 316 * k, y - 128 * k, w, y - 148 * k); lineTo(w, h); lineTo(0f, h); close() }, c.mut.c)
                    val dark = c.pinInk.c
                    drawPath(Path().apply { moveTo(96 * k, y); lineTo(96 * k, y - 60 * k); cubicTo(96 * k, y - 112 * k, 142 * k, y - 126 * k, 168 * k, y - 152 * k); cubicTo(194 * k, y - 126 * k, 240 * k, y - 112 * k, 240 * k, y - 60 * k); lineTo(240 * k, y); close() }, dark)
                    drawRect(dark, Offset(166 * k, y - 180 * k), Size(4 * k, 32 * k)); drawRect(dark, Offset(282 * k, y - 204 * k), Size(30 * k, 204 * k)); drawRect(dark, Offset(276 * k, y - 160 * k), Size(42 * k, 12 * k))
                    drawPath(Path().apply { moveTo(282 * k, y - 204 * k); cubicTo(282 * k, y - 224 * k, 297 * k, y - 228 * k, 297 * k, y - 248 * k); cubicTo(297 * k, y - 228 * k, 312 * k, y - 224 * k, 312 * k, y - 204 * k); close() }, dark)
                    drawRect(c.bg.c, Offset(0f, y - 2), Size(w, h - y + 2))
                }
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp)) {
                    T(stringResource(R.string.time_for), 17, weight = 600, color = c.pinInk)
                    T(m?.name?.get(lang).orEmpty(), 60, weight = 800, color = c.pinInk)
                    if (m != null) T(clock(m.at, card.h12), 34, weight = 700, color = c.pinInk)
                    Spacer(Modifier.weight(1f))
                    Action(stringResource(if (now) R.string.sound_stop else R.string.done), Modifier.fillMaxWidth()) {
                        if (now) startService(Intent(this@AzanActivity, LinkService::class.java).setAction("hush")) else finish()
                    }
                }
            }
        }
    }
}
