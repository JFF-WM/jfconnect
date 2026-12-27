package app.jfconnect

import kotlin.math.roundToInt

/** What a stream did in about a second. Times in milliseconds, null when there was nothing to tell them by. */
data class StreamReading(
    val received: Int,
    val shown: Int,
    /** Decoded, but a newer one was there already. */
    val skipped: Int,
    val kbps: Int,
    val decodeMs: Double?,
    /** How much longer than the quickest one the slowest picture took to get here. */
    val lateMs: Double?,
)

/** Counts the pictures of a stream on their way through the phone. Told by several threads. */
class StreamStats(private val now: () -> Long = System::nanoTime) {
    private var received = 0
    private var shown = 0
    private var skipped = 0
    private var bytes = 0L
    private var decodeNs = 0L
    private var decoded = 0
    private var quickest = Long.MAX_VALUE
    private var slowest = Long.MIN_VALUE
    private var since = now()

    /** When the pictures that are in the decoder went in, by their time stamp. */
    private val inside = LinkedHashMap<Long, Long>()

    /** Another stream: its time stamps start anew. */
    @Synchronized
    fun restart() {
        quickest = Long.MAX_VALUE
        slowest = Long.MIN_VALUE
        inside.clear()
    }

    @Synchronized
    fun received(size: Int, ptsUs: Long) {
        received++
        bytes += size
        val took = now() / 1000 - ptsUs
        quickest = minOf(quickest, took)
        slowest = maxOf(slowest, took)
    }

    @Synchronized
    fun decoding(ptsUs: Long) {
        inside[ptsUs] = now()
        if (inside.size > MAX_INSIDE) inside.remove(inside.keys.first())
    }

    @Synchronized
    fun decoded(ptsUs: Long) {
        val from = inside.remove(ptsUs) ?: return
        decodeNs += now() - from
        decoded++
    }

    @Synchronized
    fun shown(ptsUs: Long, really: Boolean) {
        if (really) shown++ else skipped++
        // it was in there before this one, and never came out
        inside.keys.removeAll { it < ptsUs }
    }

    /** What happened since the last time this was asked. */
    @Synchronized
    fun take(): StreamReading {
        val seconds = ((now() - since) / 1e9).coerceAtLeast(0.001)
        fun rate(count: Int) = (count / seconds).roundToInt()
        val reading = StreamReading(
            received = rate(received),
            shown = rate(shown),
            skipped = skipped,
            kbps = (bytes * 8 / 1000 / seconds).roundToInt(),
            decodeMs = if (decoded > 0) decodeNs / 1e6 / decoded else null,
            lateMs = if (received > 0) (slowest - quickest) / 1000.0 else null,
        )
        received = 0
        shown = 0
        skipped = 0
        bytes = 0
        decodeNs = 0
        decoded = 0
        slowest = Long.MIN_VALUE
        since = now()
        return reading
    }

    private companion object {
        const val MAX_INSIDE = 240
    }
}

/** How the video comes, for the overlay. */
data class StreamKind(val video: VideoFormat, val hdr: Boolean, val fps: Int, val encoder: String?)

/** The lines of the overlay. What is not known is left out. */
fun statsLines(
    kind: StreamKind?,
    size: Pair<Int, Int>?,
    reading: StreamReading,
    pingMs: Double?,
    screenHz: Float,
    sound: String?,
    soundKbps: Int,
    way: String? = null,
): List<String> {
    fun ms(value: Double) = if (value < 10) "%.1f".format(java.util.Locale.ROOT, value) else "${value.roundToInt()}"
    val name = when (kind?.video) {
        VideoFormat.Hevc -> "H.265"
        VideoFormat.Av1 -> "AV1"
        VideoFormat.H264 -> "H.264"
        null -> null
    }
    val pc = kind?.encoder?.let { if (it.endsWith("_vaapi")) "graphics card" else "PC's processor" }
    return listOf(
        listOfNotNull(
            name,
            kind?.let { if (it.hdr) "HDR 10-bit" else "SDR" },
            size?.let { "${it.first}×${it.second}" },
            pc?.let { "by the $it" },
        ),
        listOfNotNull(
            "${reading.shown} fps" + (kind?.takeIf { it.fps > 0 }?.let { " of ${it.fps}" } ?: ""),
            "screen ${screenHz.roundToInt()} Hz",
            "%.1f Mbit/s".format(java.util.Locale.ROOT, reading.kbps / 1000.0),
            reading.skipped.takeIf { it > 0 }?.let { "$it skipped" },
        ),
        listOfNotNull(
            pingMs?.let { "network ${ms(it)} ms" },
            reading.decodeMs?.let { "decoding ${ms(it)} ms" },
            reading.lateMs?.let { "worst frame ${ms(it)} ms late" },
        ),
        listOfNotNull(way),
        listOfNotNull(sound?.let { "Sound: $it" } ?: "Sound: none", soundKbps.takeIf { it > 0 }?.let { "$it kbit/s" }),
    ).filter { it.isNotEmpty() }.map { it.joinToString(" · ") }
}
