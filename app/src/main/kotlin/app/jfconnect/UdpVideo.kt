package app.jfconnect

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Gaming Mode's video over UDP, see jfremote's video_link.py: one lost packet does not hold up all that
 * comes after it. [id] and [key] came over the websocket, and [begin] says from there when it starts.
 * [onFrame] is called on a thread of its own.
 */
class UdpVideo(
    private val host: String,
    private val port: Int,
    private val id: Int,
    key: ByteArray,
    private val onFrame: (ByteArray) -> Unit,
) {
    private val key = SecretKeySpec(key, "AES")
    private val assembler = FrameAssembler()
    private val ready = ArrayBlockingQueue<ByteArray>(120)

    @Volatile
    private var open = true

    /** Whether the video comes this way now. */
    @Volatile
    var active = false
        private set

    // only touched by the thread that receives
    private var highest = -1L
    private var packets = 0L
    private var bytes = 0L
    private var reports = 0
    private var rtt = 10.0

    // since [takeLoss] was asked last
    private var lossFrom = 0L
    private var packetsFrom = 0L

    private val receiver = thread(name = "jfconnect-udp") { receive() }
    private val feeder = thread(name = "jfconnect-udp-feed") { feed() }

    fun begin(epoch: Int, from: Long) {
        active = epoch != 0
        ready.clear()
        assembler.begin(epoch, from)
    }

    /** False when the video does not come this way: the websocket has to be asked then. */
    fun askKey() = assembler.wantKey()

    /** The part of the packets that got lost since the last call, and the frames that were repaired and skipped so far. */
    @Synchronized
    fun loss(): Triple<Double, Int, Int> {
        val sent = highest - lossFrom
        val lost = if (sent > 0) (1 - (packets - packetsFrom).toDouble() / sent).coerceIn(0.0, 1.0) else 0.0
        lossFrom = highest
        packetsFrom = packets
        return Triple(lost, assembler.repaired, assembler.skipped)
    }

    fun close() {
        open = false
        feeder.interrupt()
    }

    private fun now() = System.nanoTime() / 1_000_000

    private fun feed() {
        try {
            while (open) ready.poll(1, TimeUnit.SECONDS)?.let(onFrame)
        } catch (_: InterruptedException) {
            // closed
        }
    }

    private fun receive() {
        while (open) {
            try {
                DatagramSocket().use { socket ->
                    socket.receiveBufferSize = 4 shl 20
                    socket.soTimeout = 4
                    val pc = InetSocketAddress(host, port)
                    if (pc.isUnresolved) return
                    listen(socket, pc)
                }
            } catch (_: IOException) {
                // no network for a moment
                Thread.sleep(200)
            }
        }
    }

    private fun listen(socket: DatagramSocket, pc: InetSocketAddress) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val packet = DatagramPacket(ByteArray(2048), 2048)
        val content = ByteArray(2048)
        val nonce = ByteArray(12)
        var reported = 0L
        while (open) {
            packet.length = packet.data.size
            val got = try {
                socket.receive(packet)
                true
            } catch (_: SocketTimeoutException) {
                false
            }
            val now = now()
            if (got && packet.length > CLEAR + TAG && int(packet.data, 0) == id) try {
                packet.data.copyInto(nonce, 8, 4, 8)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce))
                cipher.updateAAD(packet.data, 0, CLEAR)
                val size = cipher.doFinal(packet.data, CLEAR, packet.length - CLEAR, content)
                val number = int(packet.data, 4).toLong() and 0xffffffffL
                count(number, size)
                val inside = ByteBuffer.wrap(content, 0, size)
                when (val kind = inside.get().toInt()) {
                    0, 3 -> {
                        assembler.packet(inside, kind == 3, now)
                        while (true) {
                            val frame = assembler.take() ?: break
                            // the decoder is that far behind: a keyframe later
                            if (!ready.offer(frame)) assembler.wantKey()
                        }
                    }
                    1 -> if (size >= 5) {
                        val took = ((now.toInt() - inside.int).toLong() and 0xffffffffL).toDouble()
                        if (took < 2000) rtt += (took - rtt) / 8
                    }
                }
            } catch (_: GeneralSecurityException) {
                continue // not from the PC
            }
            val missing = assembler.missing(now, rtt.toLong())
            if (missing.isEmpty() && now - reported < REPORT_MS) continue
            reported = now
            report(socket, pc, cipher, now, missing)
        }
    }

    @Synchronized
    private fun count(number: Long, size: Int) {
        highest = maxOf(highest, number)
        packets++
        bytes += size
    }

    private fun report(socket: DatagramSocket, pc: InetSocketAddress, cipher: Cipher, now: Long, missing: List<FrameAssembler.Missing>) {
        val content = ByteBuffer.allocate(1200)
        content.put(2).put(if (assembler.needsKey) 1 else 0).putInt(now.toInt())
        content.putInt(maxOf(0, highest).toInt()).putInt(packets.toInt()).putLong(bytes)
        for (frame in missing) {
            val indexes = frame.indexes
            if (content.remaining() < 5 + 2 * (indexes?.size ?: 0)) break
            content.putInt(frame.frame.toInt()).put((indexes?.size ?: ALL).toByte())
            indexes?.forEach { content.putShort(it.toShort()) }
        }
        val out = ByteBuffer.allocate(CLEAR + content.position() + TAG)
        out.putInt(id).putInt(reports)
        val nonce = ByteBuffer.allocate(12).put(1).putInt(8, reports).array()
        reports++
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce))
        cipher.updateAAD(out.array(), 0, CLEAR)
        cipher.doFinal(content.array(), 0, content.position(), out.array(), CLEAR)
        socket.send(DatagramPacket(out.array(), out.capacity(), pc))
    }

    private companion object {
        const val CLEAR = 8
        const val TAG = 16
        const val REPORT_MS = 50L
        const val ALL = 255

        fun int(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).int
    }
}
