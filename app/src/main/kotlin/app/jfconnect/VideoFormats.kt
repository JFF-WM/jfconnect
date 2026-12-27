package app.jfconnect

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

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
val hardwareDecoders: Map<VideoFormat, String> by lazy {
    val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && it.inHardware() }
    listOf(VideoFormat.Hevc, VideoFormat.Av1).mapNotNull { format ->
        decoders.firstOrNull { it.plays(format.mime) }?.let { format to it.name }
    }.toMap()
}

private fun MediaCodecInfo.inHardware(): Boolean =
    if (Build.VERSION.SDK_INT >= 29) isHardwareAccelerated
    else !name.startsWith("OMX.google.") && !name.startsWith("c2.android.")

private fun MediaCodecInfo.plays(mime: String): Boolean = try {
    supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
        getCapabilitiesForType(mime).videoCapabilities?.areSizeAndRateSupported(1920, 1080, 60.0) == true
} catch (e: IllegalArgumentException) {
    false
}
