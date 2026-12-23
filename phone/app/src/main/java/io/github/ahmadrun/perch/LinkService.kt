package io.github.ahmadrun.perch

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.*
import android.util.Log

class App : Application() {
    override fun onCreate() { super.onCreate(); Link.open(this) }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { if (Link.laptop != null) LinkService.start(c) }
}

/** Keeps the phone reachable for the laptop while the app is closed. */
class LinkService : Service() {
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var oldVolume = -1
    private var announced = false

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            Link.phoneStatus(i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale, i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        }
    }
    private val nsd = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(i: NsdServiceInfo) {}
        override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { Log.w("Perch", "announce failed $e") }
        override fun onServiceUnregistered(i: NsdServiceInfo) {}
        override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
    }

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel("link", getString(R.string.channel_link), NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel("ring", getString(R.string.channel_ring), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        manager.createNotificationChannel(NotificationChannel("files", getString(R.string.channel_files), NotificationManager.IMPORTANCE_HIGH))
        manager.createNotificationChannel(NotificationChannel("azan", getString(R.string.channel_azan), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null); enableVibration(true) })
        startForeground(1, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        Link.onRing = { if (it) ring() else quiet() }
        Link.onChange = { if (Link.laptop == null && Link.pairing is Pairing.None) stopSelf() else { manager.notify(1, note()); linkNote(); hotspotNote() } }
        Files.onChange = { fileNotes() }
        Link.listen()
        Roads.start(this)
        Calls.start(this)
        val info = NsdServiceInfo().apply { serviceName = "Perch-" + Identity.fingerprint.take(8); serviceType = "_perch._tcp"; port = PORT }
        announced = runCatching { getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, nsd) }.isSuccess
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        Roads.start(this); if (!Calls.allowed(this)) Calls.stop(this) else Calls.start(this)
        when (i?.action) {
            "quiet" -> quiet()
            "save" -> Files.answer(i.getStringExtra("id") ?: "", true)
            "refuse" -> Files.answer(i.getStringExtra("id") ?: "", false)
            "stop" -> Files.stop(true)
            "hush" -> hush("button")
            "alert" -> alert(i)
            "send" -> {
                val c = i.clipData
                val ok = c != null && Files.send(List(c.itemCount) { c.getItemAt(it).uri }.filterNotNull())
                if (!ok) android.widget.Toast.makeText(this, if (Link.connected) R.string.busy else R.string.not_connected, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Roads.stop(this); Calls.stop(this); quiet(); hush("service ended"); unregisterReceiver(battery)
        if (announced) runCatching { getSystemService(NsdManager::class.java).unregisterService(nsd) }
        Link.onRing = {}; Link.onChange = {}; Files.onChange = {}
        super.onDestroy()
    }

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    private fun note(): Notification = Notification.Builder(this, "link").setSmallIcon(R.drawable.icon_small).setContentIntent(open()).setOngoing(true)
        .setContentTitle(Link.laptop?.name ?: getString(R.string.app))
        .setContentText(getString(Link.state))
        .apply {
            if (Link.connected) addAction(Notification.Action.Builder(null, getString(R.string.clip_send),
                PendingIntent.getActivity(this@LinkService, 2, Intent(this@LinkService, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)).build())
        }.build()

    /** A link from the laptop opens with one tap: Android does not let a background app open pages by itself. */
    private fun linkNote() {
        val u = Link.link ?: return
        Link.link = null
        val go = PendingIntent.getActivity(this, 3, Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(5, Notification.Builder(this, "files").setSmallIcon(R.drawable.icon_small).setContentTitle(getString(R.string.link_open)).setContentText(u)
            .setContentIntent(go).setAutoCancel(true).build())
    }

    private fun hotspotNote() {
        if (!Link.hotspot) return
        Link.hotspot = false
        val page = Remote.hotspot(this)
        // With "Display over other apps" the page opens by itself. The notification is there in any case.
        if (android.provider.Settings.canDrawOverlays(this) && !getSystemService(KeyguardManager::class.java).isKeyguardLocked) { runCatching { startActivity(page) }; return }
        manager.notify(7, Notification.Builder(this, "files").setSmallIcon(R.drawable.icon_small).setContentTitle(getString(R.string.hotspot_ask)).setContentText(getString(R.string.hotspot_more))
            .setContentIntent(PendingIntent.getActivity(this, 7, page, PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true).build())
    }

    private var shownAsk: String? = null
    private fun act(name: String, words: Int, id: String, n: Int) = Notification.Action.Builder(null, getString(words),
        PendingIntent.getService(this, n, Intent(this, LinkService::class.java).setAction(name).putExtra("id", id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()

    private fun fileNotes() {
        val a = Files.ask.takeIf { !Files.onScreen }
        if (a?.id != shownAsk) {
            shownAsk = a?.id
            if (a == null) manager.cancel(3) else manager.notify(3, Notification.Builder(this, "files").setSmallIcon(R.drawable.icon_small).setContentIntent(open())
                .setContentTitle(getString(R.string.save_ask, Link.laptop?.name ?: "")).setContentText(fileText(this, a.items[0].name, a.items.size, a.size))
                .addAction(act("refuse", R.string.refuse, a.id, 10)).addAction(act("save", R.string.save, a.id, 11)).build())
        }
        val m = Files.moving
        if (m == null) { manager.cancel(4); return }
        val b = Notification.Builder(this, "link").setSmallIcon(R.drawable.icon_small).setContentIntent(open()).setOnlyAlertOnce(true)
            .setContentTitle(getString(moveWords(m))).setContentText(fileText(this, m.name, m.count, m.size)).setOngoing(m.active).setAutoCancel(!m.active)
        if (m.active) {
            val size = m.size ?: 0
            b.setProgress(100, if (size > 0) (m.done * 100 / size).toInt().coerceIn(0, 100) else 0, m.state == Move.Waiting || size <= 0)
            b.addAction(act("stop", R.string.cancel, m.id, 12))
        }
        manager.notify(4, b.build())
    }

    private var azan: MediaPlayer? = null

    /** A reminder, or the azan itself. The sound comes from the laptop's own setting, saved on this phone. */
    private fun alert(i: Intent) {
        val card = Plugins.times.firstOrNull { it.id == i.getStringExtra("card") } ?: return
        val at = i.getLongExtra("at", 0); val m = card.items.firstOrNull { !it.minor && it.at == at } ?: return
        val remind = i.getBooleanExtra("remind", false); val sound = i.getBooleanExtra("sound", false)
        val name = m.name.get(resources.configuration.locales[0].language)
        val time = java.text.SimpleDateFormat(if (card.h12) "h:mm a" else "HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(at))
        val full = PendingIntent.getActivity(this, 41, Intent(this, AzanActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("card", card.id).putExtra("at", at), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(this, "azan").setSmallIcon(R.drawable.icon_small).setAutoCancel(true).setWhen(at).setContentIntent(full)
        if (remind) b.setContentTitle(getString(R.string.azan_soon, name, card.remind.toString())).setContentText(time).setTimeoutAfter((at - System.currentTimeMillis()).coerceAtLeast(60_000))
        else {
            b.setContentTitle(getString(R.string.azan_now, name)).setContentText(time).setCategory(Notification.CATEGORY_ALARM)
            hush("new alert")
            Log.i("Perch", "alert sound=$sound")
            if (sound) {
                val how = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                val p = MediaPlayer(); azan = p
                val ok = runCatching {
                    p.setAudioAttributes(how); p.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
                    val f = Plugins.soundFile(m.sound)
                    if (f != null) p.setDataSource(f.path) else p.setDataSource(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
                    p.setOnCompletionListener { hush("finished") }; p.setOnErrorListener { _, a, x -> hush("error $a $x"); true }; p.prepare(); p.start()
                }.onFailure { Log.w("Perch", "azan sound failed", it); azan = null; p.release() }.isSuccess
                Plugins.sounding = ok
                if (ok) b.setFullScreenIntent(full, true).setDeleteIntent(hushIntent()).addAction(Notification.Action.Builder(null, getString(R.string.sound_stop), hushIntent()).build())
            }
        }
        manager.notify(6, b.build())
    }
    private fun hushIntent() = PendingIntent.getService(this, 42, Intent(this, LinkService::class.java).setAction("hush"), PendingIntent.FLAG_IMMUTABLE)
    private fun hush(why: String) { if (azan != null) Log.i("Perch", "azan stopped: $why"); azan?.release(); azan = null; Plugins.sounding = false }

    private val stopRing = Runnable { quiet() }

    /** Rings like an alarm, so it is heard in silent mode too. Stops by itself after a minute. */
    private fun ring() {
        if (player != null) return
        val audio = getSystemService(AudioManager::class.java)
        oldVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
        val how = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        val sound = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val p = MediaPlayer(); player = p
        runCatching { p.setAudioAttributes(how); p.setDataSource(this, sound); p.isLooping = true; p.prepare(); p.start() }
            .onFailure { Log.w("Perch", "ring sound failed", it) }
        val beat = VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0)
        if (Build.VERSION.SDK_INT >= 33) vibrator().vibrate(beat, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        else @Suppress("DEPRECATION") vibrator().vibrate(beat, how)
        val stop = PendingIntent.getService(this, 1, Intent(this, LinkService::class.java).setAction("quiet"), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(2, Notification.Builder(this, "ring").setSmallIcon(R.drawable.icon_small).setCategory(Notification.CATEGORY_ALARM).setContentIntent(open())
            .setContentTitle(getString(R.string.ringing)).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build()).build())
        main.postDelayed(stopRing, 60_000)
        Link.ringState(true)
    }

    private fun quiet() {
        val p = player ?: return
        player = null; p.release(); vibrator().cancel(); main.removeCallbacks(stopRing); manager.cancel(2)
        if (oldVolume >= 0) runCatching { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, oldVolume, 0) }
        Link.ringState(false)
    }
    private fun vibrator() = getSystemService(VibratorManager::class.java).defaultVibrator

    companion object {
        fun alert(c: Context, card: String, at: Long, remind: Boolean, sound: Boolean) {
            runCatching { c.startForegroundService(Intent(c, LinkService::class.java).setAction("alert").putExtra("card", card).putExtra("at", at).putExtra("remind", remind).putExtra("sound", sound)) }
                .onFailure { Log.w("Perch", "alert failed", it) }
        }
        /** The files travel inside the intent, so Android keeps our right to read them until the service ends. */
        fun send(c: Context, files: List<android.net.Uri>) {
            if (files.isEmpty()) return
            val clip = ClipData.newRawUri(null, files[0]).apply { files.drop(1).take(499).forEach { addItem(ClipData.Item(it)) } }
            runCatching { c.startForegroundService(Intent(c, LinkService::class.java).setAction("send").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = clip }) }
                .onFailure { Log.w("Perch", "send failed", it); android.widget.Toast.makeText(c, R.string.move_failed, android.widget.Toast.LENGTH_SHORT).show() }
        }
        fun start(c: Context) { runCatching { c.startForegroundService(Intent(c, LinkService::class.java)) }.onFailure { Log.w("Perch", "service not started", it) } }
    }
}

fun moveWords(m: Moving) = when (m.state) {
    Move.Waiting -> R.string.move_wait
    Move.Moving -> if (m.out) R.string.move_out else R.string.move_in
    Move.Done -> if (m.out) R.string.move_sent else R.string.move_saved
    Move.Refused -> R.string.move_refused
    Move.Failed -> R.string.move_failed
    Move.Stopped -> R.string.move_stopped
}
fun fileText(c: Context, name: String, count: Int, size: Long?): String {
    val what = if (count == 1) name else c.resources.getQuantityString(R.plurals.files, count, count)
    return if (size == null) what else "$what, ${android.text.format.Formatter.formatShortFileSize(c, size)}"
}
