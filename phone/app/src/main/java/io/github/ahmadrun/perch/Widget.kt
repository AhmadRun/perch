package io.github.ahmadrun.perch

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The next moment of a times card, such as the next prayer, on the home screen. Android counts down by itself. */
class TimesWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = draw(c)
    override fun onReceive(c: Context, i: Intent) { super.onReceive(c, i); if (i.action == NEXT) draw(c) }

    companion object {
        private const val NEXT = "io.github.ahmadrun.perch.WIDGET_NEXT"
        fun draw(c: Context) {
            val m = AppWidgetManager.getInstance(c); val me = ComponentName(c, TimesWidget::class.java)
            val alarms = c.getSystemService(AlarmManager::class.java)
            val again = PendingIntent.getBroadcast(c, 50, Intent(c, TimesWidget::class.java).setAction(NEXT), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (m.getAppWidgetIds(me).isEmpty()) { alarms.cancel(again); return }
            val now = System.currentTimeMillis(); val lang = c.resources.configuration.locales[0].language; val k = Link.colors
            val card = Plugins.times.firstOrNull(); val next = card?.items?.firstOrNull { !it.minor && it.at > now }
            val v = RemoteViews(c.packageName, R.layout.widget_times)
            v.setColorStateList(android.R.id.background, "setBackgroundTintList", ColorStateList.valueOf(k.pin))
            for (id in intArrayOf(R.id.name, R.id.time, R.id.left)) v.setTextColor(id, k.pinInk)
            v.setTextViewText(R.id.name, next?.name?.get(lang) ?: card?.title?.get(lang) ?: c.getString(R.string.app))
            v.setTextViewText(R.id.time, if (next == null) c.getString(R.string.card_old) else SimpleDateFormat(if (card!!.h12) "h:mm a" else "HH:mm", Locale.ENGLISH).format(Date(next.at)))
            v.setTextViewTextSize(R.id.time, android.util.TypedValue.COMPLEX_UNIT_SP, if (next == null) 14f else 34f)
            v.setViewVisibility(R.id.left, if (next == null) View.GONE else View.VISIBLE)
            if (next != null) { v.setChronometer(R.id.left, SystemClock.elapsedRealtime() + (next.at - now), null, true); v.setChronometerCountDown(R.id.left, true) }
            v.setOnClickPendingIntent(android.R.id.background, PendingIntent.getActivity(c, 51, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            m.updateAppWidget(me, v)
            if (next != null) runCatching { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC, next.at + 1000, again) }
        }
    }
}
