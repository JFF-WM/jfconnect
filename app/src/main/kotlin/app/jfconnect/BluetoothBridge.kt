package app.jfconnect

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Carries the app's connection to the PC over Bluetooth instead of the network.
 *
 * The app keeps talking https/wss, to `127.0.0.1` and a port of this bridge. Every connection that
 * is made to that port is piped, byte for byte, to its own Bluetooth serial link (RFCOMM) to the
 * PC, where jfremote pipes it to its HTTPS server. TLS runs end to end through the link and the
 * app still trusts only the pinned certificate, so nothing is weaker than on the network.
 *
 * The PC must be paired with this phone in Android's Bluetooth settings (the service asks for an
 * authenticated link) and jfremote must run with `bluetooth = true`.
 */
class BluetoothBridge(private val context: Context) {
    companion object {
        /** The service jfremote registers with BlueZ (jfremote_bluetooth.py): this project's own UUID. */
        val SERVICE_UUID: UUID = UUID.fromString("4a8f1c52-6b0e-4d3a-9c57-2e1d7a0b9f36")

        /** The port the app connects to while Bluetooth is the connection, 0 until the bridge listens. */
        @Volatile
        var localPort = 0
            private set

        /** Why the last link to the PC failed, null when the last one worked: it explains the failed https that follows. */
        @Volatile
        var lastError: String? = null
            private set

        fun hasPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        /** The Bluetooth devices this phone is paired with: (name, address), by name. Empty without the permission. */
        @SuppressLint("MissingPermission")
        fun pairedDevices(context: Context): List<Pair<String, String>> {
            if (!hasPermission(context)) return emptyList()
            return try {
                val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                adapter?.bondedDevices.orEmpty()
                    .map { (it.name ?: it.address) to it.address }
                    .sortedBy { it.first.lowercase() }
            } catch (e: SecurityException) {
                emptyList()
            }
        }
    }

    private val pool = Executors.newCachedThreadPool()
    private val connectLock = Any()
    private var server: ServerSocket? = null

    @Volatile
    private var address: String? = null

    /** Reach the PC with this Bluetooth [address] from now on; null: Bluetooth is not the connection. */
    @Synchronized
    fun use(address: String?) {
        this.address = address?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        lastError = null
        if (this.address != null && server == null) listen()
    }

    private fun listen() {
        // loopback only: no other device can reach this port, programs on the phone still need the token
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = socket
        localPort = socket.localPort
        thread(isDaemon = true, name = "jfconnect-bluetooth-bridge") {
            while (true) {
                val local = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                pool.execute { carry(local) }
            }
        }
    }

    /** One connection of the app: a Bluetooth link to the PC for it, piped both ways until either side closes. */
    private fun carry(local: Socket) {
        var link: BluetoothSocket? = null
        try {
            val target = address ?: return
            local.tcpNoDelay = true
            val bluetooth = connect(target)
            link = bluetooth
            lastError = null
            pool.execute {
                pump(local.getInputStream(), bluetooth.outputStream)
                close(local, bluetooth)
            }
            pump(bluetooth.inputStream, local.getOutputStream())
        } catch (e: IOException) {
            lastError = e.message ?: "Bluetooth failed"
        } catch (e: SecurityException) {
            lastError = "Allow \"Nearby devices\" for jfconnect (Android settings > Apps > jfconnect > Permissions)"
        } finally {
            close(local, link)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connect(address: String): BluetoothSocket {
        if (!hasPermission(context)) throw IOException("Allow \"Nearby devices\" for jfconnect (Android settings > Apps > jfconnect > Permissions)")
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: throw IOException("This phone has no Bluetooth")
        if (!adapter.isEnabled) throw IOException("Bluetooth is off")
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            throw IOException("Not a Bluetooth address: $address")
        }
        // no cancelDiscovery() here: it needs BLUETOOTH_SCAN, which this app does not declare (it never scans),
        // and the SecurityException it threw was reported as a missing "Nearby devices" permission
        // Android does not like several connects to one device at once: one after the other
        synchronized(connectLock) {
            val socket = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
            try {
                socket.connect()
            } catch (e: IOException) {
                close(socket)
                throw IOException("Could not reach the PC over Bluetooth: is it paired with this phone, and is jfremote running with bluetooth = true?")
            }
            return socket
        }
    }

    private fun pump(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                to.write(buffer, 0, n)
                to.flush()
            }
        } catch (e: IOException) {
            // the other direction closed it, or the link dropped
        }
    }

    private fun close(vararg closeables: Closeable?) {
        for (c in closeables) {
            try {
                c?.close()
            } catch (e: IOException) {
            }
        }
    }
}
