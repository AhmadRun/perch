package io.github.ahmadrun.perch

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.net.NetworkInterface
import kotlin.concurrent.thread

/** Finds Android's wireless debugging port for the laptop. With the USB setup it can also turn debugging on, and off again after use. */
object Debugging {
    private val main = Handler(Looper.getMainLooper())
    private var turnedOn = false
    private var stop: (() -> Unit)? = null

    fun canSwitch(c: Context) = c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    private fun isOn(c: Context) = Settings.Global.getInt(c.contentResolver, "adb_wifi_enabled", 0) == 1

    fun ask(c: Context, on: Boolean) {
        val app = c.applicationContext
        stop?.invoke()
        if (!on) {
            // Only close what we opened. If the user turned it on, it stays on.
            if (turnedOn && canSwitch(app)) runCatching { Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 0) }
            turnedOn = false; return
        }
        fun answer(m: JSONObject) = Link.tell(m.put("t", "adb"))
        if (!isOn(app)) {
            if (!canSwitch(app)) { answer(JSONObject().put("error", "off")); return }
            runCatching { Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1) }.onFailure { answer(JSONObject().put("error", "off")); return }
            turnedOn = true
        }
        find(app) { port -> answer(if (port != null) JSONObject().put("port", port) else JSONObject().put("error", "port")) }
    }

    /** The wireless debugging port is a random one in Android's own range. Connecting to ourselves is quick and leaves the network alone. */
    private fun openPort(c: Context): Int? {
        val prefs = c.getSharedPreferences("link", Context.MODE_PRIVATE)
        prefs.getInt("adb", 0).takeIf { it > 0 && speaksTls(it) }?.let { return it }
        val next = java.util.concurrent.atomic.AtomicInteger(32768); val answer = java.util.concurrent.atomic.AtomicInteger(0)
        val home = java.net.InetAddress.getLoopbackAddress(); val began = System.currentTimeMillis()
        // Our own process is quick enough with a few threads: a closed port on this phone refuses at once.
        List(24) { thread(name = "ports") {
            while (answer.get() == 0 && System.currentTimeMillis() - began < 18_000) {
                // Most phones use 37000 to 50000, so start there and take the rest after.
                val n = next.getAndIncrement(); if (n > 60999) break
                val p = 32768 + (n - 32768 + 4232) % 28232
                if (p == PORT) continue
                val open = try { java.nio.channels.SocketChannel.open().use { it.connect(java.net.InetSocketAddress(home, p)) } } catch (e: Exception) { false }
                if (open && speaksTls(p)) answer.set(p)
            }
        } }.forEach { it.join() }
        val port = answer.get().takeIf { it > 0 }
        if (port != null) prefs.edit().putInt("adb", port).apply()
        Log.i("Perch", "port search ${System.currentTimeMillis() - began} ms, found=${port != null}")
        return port
    }
    private fun speaksTls(port: Int) = try {
        java.net.Socket().use { s ->
            s.connect(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), port), 300); s.soTimeout = 700
            // adb's own hello. A wireless debugging port answers it with "STLS": start TLS.
            fun le(v: Int) = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(v).array()
            val body = "host::perch\u0000".toByteArray(); val cnxn = 0x4e584e43
            s.getOutputStream().write(le(cnxn) + le(0x01000001) + le(4096) + le(body.size) + le(body.sumOf { it.toInt() and 0xff }) + le(cnxn.inv()) + body)
            val head = ByteArray(4); java.io.DataInputStream(s.getInputStream()).readFully(head); String(head) == "STLS"
        }
    } catch (e: Exception) { false }

    private fun mine() = runCatching { NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }.mapNotNull { it.hostAddress }.toSet() }.getOrDefault(emptySet())

    /** Android announces the port on the network. We listen for our own announcement and skip those of other phones. */
    @Suppress("DEPRECATION")
    private fun find(c: Context, done: (Int?) -> Unit) {
        val nsd = c.getSystemService(NsdManager::class.java); var over = false
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(s: NsdServiceInfo) { Log.i("Perch", "announcement seen"); nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onServiceResolved(r: NsdServiceInfo) { main.post { Log.i("Perch", "resolved, ours=${r.host?.hostAddress in mine()}"); if (r.host?.hostAddress in mine()) end(r.port) } }
                override fun onResolveFailed(r: NsdServiceInfo, e: Int) { Log.i("Perch", "resolve failed $e") }
            }) }
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { main.post { end(null) } }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            fun end(port: Int?) {
                if (over) return
                over = true; stop = null
                runCatching { nsd.stopServiceDiscovery(this) }
                Log.i("Perch", "debugging port found=${port != null}")
                done(port)
            }
        }
        runCatching { nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { done(null); return }
        // Many routers and phones drop these announcements. Then look at this phone's own open ports.
        val late = Runnable { if (!over) thread(name = "ports") { val p = openPort(c); main.post { listener.end(p) } } }
        main.postDelayed(late, 300)
        stop = { main.removeCallbacks(late); if (!over) { over = true; runCatching { nsd.stopServiceDiscovery(listener) } } }
    }
}
