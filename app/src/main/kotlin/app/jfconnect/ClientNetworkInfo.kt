package app.jfconnect

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** Outbound connection identity observed on the phone side. */
data class ConnectionEndpointInfo(
    val clientIp: String,
    val macAddress: String?,
    val transport: String,
)

/**
 * Tracks the local IP, hardware MAC (with manual fallback for Android 10+), and transport
 * ("bluetooth" vs "network") from the actual OkHttp socket connected to jfremote.
 */
class ConnectionTracker(
    private val settings: () -> Settings,
    private val onChanged: ((ConnectionEndpointInfo) -> Unit)? = null,
) : EventListener() {
    @Volatile
    private var lastObserved: ConnectionEndpointInfo? = null

    fun snapshot(): ConnectionEndpointInfo {
        val s = settings()
        val observed = lastObserved
        if (observed != null) {
            val mac = observed.macAddress ?: normalizeMac(s.manualMac)
            return observed.copy(macAddress = mac)
        }
        return resolveBestSnapshot(s.bluetooth, s.manualMac)
    }

    fun refreshFromSettings() {
        val s = settings()
        val next = resolveBestSnapshot(s.bluetooth, s.manualMac)
        val prev = lastObserved
        if (prev == null || prev.transport != next.transport || prev.macAddress != next.macAddress) {
            lastObserved = next
            onChanged?.invoke(next)
        }
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        val localSocket = connection.socket().localAddress as? InetSocketAddress ?: return
        val inetAddr = localSocket.address ?: return
        val ip = inetAddr.hostAddress?.substringBefore('%').orEmpty()
        val s = settings()
        val isBluetooth = s.bluetooth || inetAddr.isLoopbackAddress
        val detectedMac = if (!isBluetooth) resolveInterfaceMac(inetAddr) else null
        val next = ConnectionEndpointInfo(
            clientIp = ip,
            macAddress = detectedMac ?: normalizeMac(s.manualMac),
            transport = if (isBluetooth) "bluetooth" else "network",
        )
        val prev = lastObserved
        lastObserved = next
        if (prev != next) onChanged?.invoke(next)
    }

    companion object {
        private val INVALID_MACS = setOf("", "02:00:00:00:00:00", "00:00:00:00:00:00")

        fun normalizeMac(raw: String?): String? {
            val cleaned = raw?.trim()?.lowercase().orEmpty()
            return if (cleaned in INVALID_MACS) null else cleaned
        }

        fun resolveInterfaceMac(addr: InetAddress): String? = try {
            val bytes = NetworkInterface.getByInetAddress(addr)?.hardwareAddress ?: return null
            normalizeMac(bytes.joinToString(":") { "%02x".format(it) })
        } catch (_: Exception) {
            null
        }

        fun resolveBestSnapshot(bluetooth: Boolean, manualMac: String): ConnectionEndpointInfo {
            if (bluetooth) {
                return ConnectionEndpointInfo("127.0.0.1", normalizeMac(manualMac), "bluetooth")
            }
            val chosen = try {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { nif -> nif.inetAddresses.toList().map { nif to it } }
                    .firstOrNull { (_, addr) -> !addr.isLoopbackAddress && addr is Inet4Address }
            } catch (_: Exception) {
                null
            }
            val ip = chosen?.second?.hostAddress?.substringBefore('%').orEmpty()
            val detectedMac = chosen?.second?.let(::resolveInterfaceMac)
            return ConnectionEndpointInfo(ip, detectedMac ?: normalizeMac(manualMac), "network")
        }
    }
}
