package app.jfconnect

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the PC can send a game as. [id]: what jfremote calls it. */
enum class VideoFormat(val id: String, val mime: String) {
    H264("h264", "video/avc"),
    Hevc("hevc", "video/hevc"),
    Av1("av1", "video/av01"),
}

/** The choices in Settings. */
val GAME_VIDEO = listOf("auto" to "Automatic", "h264" to "H.264", "hevc" to "H.265", "av1" to "AV1")

/** Automatic: H.265 before AV1, more phones decode it without delay. */
private val BEST_FIRST = listOf(VideoFormat.Hevc, VideoFormat.Av1, VideoFormat.H264)

/** The formats to ask the PC for, the best first: [choice] (see [GAME_VIDEO]) and what to fall back to. */
fun videoOrder(choice: String, decodable: Set<VideoFormat>): List<VideoFormat> {
    if (choice == VideoFormat.H264.id) return listOf(VideoFormat.H264)
    val usable = BEST_FIRST.filter { it == VideoFormat.H264 || it in decodable }
    return usable.sortedByDescending { it.id == choice }
}

/** The names of this phone's hardware decoders for 1080p at 60 frames a second, H.264 aside. */
val hardwareDecoders: Map<VideoFormat, String> by lazy { decoders { true } }

/** Those of them that take the 10 bits a colour of HDR. */
val hdrDecoders: Map<VideoFormat, String> by lazy {
    decoders { format ->
        val wanted = TEN_BIT[format].orEmpty()
        getCapabilitiesForType(format.mime).profileLevels.any { it.profile in wanted }
    }
}

private val TEN_BIT = mapOf(
    VideoFormat.Hevc to setOf(CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCProfileMain10HDR10),
    VideoFormat.Av1 to setOf(CodecProfileLevel.AV1ProfileMain10, CodecProfileLevel.AV1ProfileMain10HDR10),
)

private fun decoders(fits: MediaCodecInfo.(VideoFormat) -> Boolean): Map<VideoFormat, String> {
    val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && it.inHardware() }
    return listOf(VideoFormat.Hevc, VideoFormat.Av1).mapNotNull { format ->
        all.firstOrNull { it.plays(format.mime) && it.fits(format) }?.let { format to it.name }
    }.toMap()
}

/** How bright this phone's screen gets in HDR, in cd/m², null when it (or its decoders) can't show HDR10. */
fun hdrPeak(context: Context): Int? {
    val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    val able = displays.getDisplay(Display.DEFAULT_DISPLAY)?.hdrCapabilities ?: return null
    @Suppress("DEPRECATION")
    if (Display.HdrCapabilities.HDR_TYPE_HDR10 !in able.supportedHdrTypes || hdrDecoders.isEmpty()) return null
    // phones that do not know say 0, or 500
    val peak = able.desiredMaxLuminance
    return if (peak >= 400f) peak.toInt().coerceAtMost(4000) else DEFAULT_PEAK
}

private const val DEFAULT_PEAK = 1000

/** What the pictures are, for a decoder: PQ in BT.2020 up to [peak] cd/m². AV1 comes without the last part. */
fun MediaFormat.describeHdr(peak: Int) {
    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
    setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStaticInfo(peak))
}

/** CTA-861.3: red, green, blue and white in 0.00002, the peak, the black in 0.0001, the brightest pixel and picture. */
fun hdrStaticInfo(peak: Int): ByteBuffer {
    val info = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).put(0)
    intArrayOf(35400, 14600, 8500, 39850, 6550, 2300, 15635, 16450, peak, 1, peak, 0).forEach { info.putShort(it.toShort()) }
    info.flip()
    return info
}

/** Those of these decoders that keep up with [picture], or else those that at least take its size. */
fun Map<VideoFormat, String>.fitting(picture: GamePicture): Map<VideoFormat, String> {
    val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.associateBy { it.name }
    fun at(fps: Int) = filter { (format, name) -> infos[name]?.plays(format.mime, picture.width, picture.height, fps) == true }
    return at(picture.fps).ifEmpty { at(60) }
}

private fun MediaCodecInfo.inHardware(): Boolean =
    if (Build.VERSION.SDK_INT >= 29) isHardwareAccelerated
    else !name.startsWith("OMX.google.") && !name.startsWith("c2.android.")

private fun MediaCodecInfo.plays(mime: String, width: Int = 1920, height: Int = 1080, fps: Int = 60): Boolean = try {
    supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
        getCapabilitiesForType(mime).videoCapabilities?.areSizeAndRateSupported(width, height, fps.toDouble()) == true
} catch (e: IllegalArgumentException) {
    false
}
