package io.github.ahmadrun.perch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

/** The two roads that need no shared Wi-Fi: Bluetooth for the link itself, and this phone's own Wi-Fi for files. */
object Roads {
    private val ID = UUID.fromString("8c1f6e0a-6f5b-4d0e-9a53-4f6d61447264")
    private const val TAG = "Perch"

    fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    fun allowed(c: Context) = permissions().all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Volatile private var server: BluetoothServerSocket? = null
    @Volatile private var open = false
    private var watching: BroadcastReceiver? = null

    /** Safe to call often. */
    @Synchronized fun start(c: Context) {
        val app = c.applicationContext
        if (watching == null) watching = object : BroadcastReceiver() {
            override fun onReceive(x: Context, i: Intent) { if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0) == BluetoothAdapter.STATE_ON) start(app) }
        }.also { app.registerReceiver(it, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)) }
        if (open || !allowed(app)) return
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        open = true
        thread(name = "bluetooth") { listen(adapter) }
    }
    @Synchronized fun stop(c: Context) {
        watching?.let { c.applicationContext.unregisterReceiver(it) }; watching = null
        runCatching { server?.close() }; server = null
        group(c, false)
    }

    @SuppressLint("MissingPermission")
    private fun listen(adapter: BluetoothAdapter) {
        try {
            if (!adapter.isEnabled) return
            // "Secure": Android lets only paired devices in, over an encrypted link. Our own TLS still checks who it is.
            val s = adapter.listenUsingRfcommWithServiceRecord("Perch", ID); server = s
            while (true) {
                val b = s.accept()
                if (b.remoteDevice.bondState != BluetoothDevice.BOND_BONDED) { b.close(); continue }
                thread(name = "bluetooth-link") { bridge(b) }
            }
        } catch (e: Exception) { Log.i(TAG, "bluetooth closed: ${e.message}") } finally { open = false; server = null }
    }

    /** Passes the bytes to the same server that Wi-Fi uses, so there is one door with one lock. */
    private fun bridge(b: BluetoothSocket) {
        val s = try { Socket(InetAddress.getLoopbackAddress(), PORT) } catch (e: Exception) { runCatching { b.close() }; return }
        s.tcpNoDelay = true
        fun close() { runCatching { b.close() }; runCatching { s.close() } }
        fun pump(from: java.io.InputStream, to: java.io.OutputStream) {
            val buf = ByteArray(8192)
            try { while (true) { val n = from.read(buf); if (n < 0) break; to.write(buf, 0, n); to.flush() } } catch (e: Exception) { } finally { close() }
        }
        thread(name = "bluetooth-out") { pump(s.getInputStream(), b.outputStream) }
        pump(b.inputStream, s.getOutputStream())
    }

    private val main = Handler(Looper.getMainLooper())
    private var channel: WifiP2pManager.Channel? = null
    private val tooLong = Runnable { off?.invoke() }
    private var off: (() -> Unit)? = null

    /** Opens or closes this phone's own Wi-Fi. The name and password are new each time and go only over the encrypted link. */
    @SuppressLint("MissingPermission")
    fun group(c: Context, on: Boolean): Boolean = main.post {
        val app = c.applicationContext; val m = app.getSystemService(WifiP2pManager::class.java) ?: return@post
        main.removeCallbacks(tooLong)
        if (!on) { off = null; channel?.let { ch -> m.removeGroup(ch, null); ch.close() }; channel = null; return@post }
        fun fail(why: String) { Link.tell(JSONObject().put("t", "direct").put("error", why)); group(app, false) }
        if (!allowed(app)) return@post fail("permission")
        if (!app.getSystemService(WifiManager::class.java).isWifiEnabled) return@post fail("wifi")
        val ch = channel ?: m.initialize(app, app.mainLooper, null).also { channel = it }
        val id = UUID.randomUUID().toString().replace("-", "")
        val name = "DIRECT-PE-" + id.take(6); val pass = UUID.randomUUID().toString().replace("-", "").take(20)
        fun answer(left: Int) {
            m.requestGroupInfo(ch) { g ->
                if (g != null && g.networkName == name) {
                    off = { group(app, false) }; main.postDelayed(tooLong, 30 * 60_000)
                    Link.tell(JSONObject().put("t", "direct").put("ssid", name).put("pass", pass))
                } else if (left > 0) main.postDelayed({ answer(left - 1) }, 400) else fail("group")
            }
        }
        fun make(band: Int, next: (() -> Unit)?) = m.createGroup(ch, WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(pass).setGroupOperatingBand(band).build(), object : WifiP2pManager.ActionListener {
            override fun onSuccess() = answer(20)
            override fun onFailure(r: Int) { Log.i(TAG, "own Wi-Fi failed $r"); if (next != null) next() else fail("group") }
        })
        // A leftover group from before would block a new one.
        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { main.postDelayed({ make(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ) { make(WifiP2pConfig.GROUP_OWNER_BAND_AUTO, null) } }, 500) }
            override fun onFailure(r: Int) { make(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ) { make(WifiP2pConfig.GROUP_OWNER_BAND_AUTO, null) } }
        })
    }
}
