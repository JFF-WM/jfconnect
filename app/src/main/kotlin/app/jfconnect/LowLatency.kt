package app.jfconnect

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Lag experiments for the pointer socket. Pointer moves are tiny writes sent ~80 times a second:
 *  - Nagle's algorithm (Java sockets have it on) holds a small write until the previous one is ACKed
 *  - Wi-Fi power save can park outgoing packets for 100-200 ms
 * [NoDelayFactory] turns the first off, [WifiLatencyLock] the second (only held while the PC is connected).
 */
class NoDelayFactory(private val base: SocketFactory = getDefault()) : SocketFactory() {
    private fun Socket.fast() = apply { tcpNoDelay = true }
    override fun createSocket() = base.createSocket().fast()
    override fun createSocket(host: String?, port: Int) = base.createSocket(host, port).fast()
    override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) =
        base.createSocket(host, port, local, localPort).fast()
    override fun createSocket(host: InetAddress?, port: Int) = base.createSocket(host, port).fast()
    override fun createSocket(address: InetAddress?, port: Int, local: InetAddress?, localPort: Int) =
        base.createSocket(address, port, local, localPort).fast()
}

class WifiLatencyLock(context: Context) {
    private val lock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        .createWifiLock(
            if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "jfconnect:pointer",
        ).apply { setReferenceCounted(false) }

    fun set(held: Boolean) {
        try {
            if (held && !lock.isHeld) lock.acquire() else if (!held && lock.isHeld) lock.release()
        } catch (e: Exception) {
            Log.w("JfLag", "wifi lock: $e")
        }
    }
}
