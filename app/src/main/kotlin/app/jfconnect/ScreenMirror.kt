package app.jfconnect

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/** What the cast is doing. */
sealed interface MirrorState {
    data object Idle : MirrorState
    data object Starting : MirrorState
    data class Live(val width: Int, val height: Int) : MirrorState
    data class Failed(val reason: String) : MirrorState
}

/**
 * The phone's whole screen as H.264 to the PC: MediaProjection -> virtual display -> MediaCodec
 * surface -> the `/ws/mirror` websocket of jfremote, which hands the bytes to jff's `phone-cast`
 * (shown there as a window).
 *
 * Every websocket message is one jff frame: `[u32 len][u32 flags][u16 w][u16 h][u64 pts_us]` (big
 * endian, flag 1 = keyframe) and one Annex-B access unit. Every keyframe starts with SPS + PPS: the
 * encoder's codec-config buffer is kept and put in front of each keyframe here, nothing relies on
 * the encoder doing it. jfremote answers `{"keyframe":true}` when jff wants a new keyframe.
 *
 * Sound: what the phone plays (apps that allow it, not the microphone) is captured with
 * [AudioPlaybackCaptureConfiguration] (API 29+, needs the RECORD_AUDIO permission) and sent in the
 * same websocket as frames with flag 4: raw PCM, 48 kHz, 16 bit little endian, stereo, 10 ms per
 * frame, width and height 0. jff plays it. No permission, an older Android or an app that blocks
 * capture means no sound, never a failed cast. The sound is dropped before the picture when the
 * link is slow. It still plays on the phone too.
 *
 * Android rules this follows: the service is in the foreground (with the media projection type)
 * before [start] gets the projection; a [MediaProjection.Callback] is registered before the virtual
 * display exists; the virtual display is made once per projection, and a rotation only gives it a
 * new size and a new encoder surface.
 */
class ScreenMirror(
    private val context: Context,
    private val http: OkHttpClient,
    private val settings: () -> Settings,
) {
    private val _state = MutableStateFlow<MirrorState>(MirrorState.Idle)
    val state: StateFlow<MirrorState> = _state.asStateFlow()

    /** Called once when the cast is over, for any reason (the service stops itself then). */
    @Volatile
    var onEnded: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean(true)

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var socket: WebSocket? = null
    private var encoder: Encoder? = null
    private var audio: AudioCapture? = null
    private var dpi = 320
    private var displayListener: DisplayManager.DisplayListener? = null

    @Volatile
    private var ready = false

    @Volatile
    private var dropping = false

    val running: Boolean get() = !stopped.get()

    /** Start casting. Call after the service is in the foreground. [resultCode] and [data] come from the capture consent. */
    @Synchronized
    fun start(resultCode: Int, data: Intent) {
        if (!stopped.compareAndSet(true, false)) return
        ready = false
        dropping = false
        _state.value = MirrorState.Starting
        val s = settings()
        if (!s.configured) return fail("Not paired with a PC")
        // 1-2 Mbit/s cannot carry the picture
        if (s.bluetooth) return fail("Casting needs Wi-Fi, not the Bluetooth link")
        try {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = manager.getMediaProjection(resultCode, data) ?: return fail("Screen capture was refused")
            this.projection = projection
            // Android 14+: before the virtual display, always
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // the user's "stop sharing"
                    stop()
                }
            }, main)

            val (w, h) = captureSize()
            val enc = Encoder(w, h)
            encoder = enc
            display = projection.createVirtualDisplay(
                "jfconnect-cast", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                enc.surface, null, main,
            )
            watchRotation()
            openSocket()
            enc.begin()
            startAudio(projection)
        } catch (e: Exception) {
            fail(e.message ?: "Could not start the cast")
        }
    }

    /** Idempotent: encoder, virtual display, projection and socket are all released here. */
    fun stop() {
        stopWith(null)
    }

    private fun fail(reason: String) = stopWith(reason)

    private fun stopWith(reason: String?) {
        if (!stopped.compareAndSet(false, true)) {
            // a failure before anything ran still has to be shown and reported
            if (reason != null && _state.value !is MirrorState.Failed) _state.value = MirrorState.Failed(reason)
            return
        }
        ready = false
        synchronized(this) {
            displayListener?.let { (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it) }
            displayListener = null
            runCatching { socket?.close(1000, null) }
            socket = null
            audio?.release()
            audio = null
            encoder?.release()
            encoder = null
            runCatching { display?.release() }
            display = null
            runCatching { projection?.stop() }
            projection = null
        }
        _state.value = if (reason != null) MirrorState.Failed(reason) else MirrorState.Idle
        onEnded?.invoke()
    }

    // ---- websocket --------------------------------------------------------------------------

    private fun openSocket() {
        val s = settings()
        val title = URLEncoder.encode(android.os.Build.MODEL ?: "Phone", "UTF-8")
        val request = Request.Builder()
            .url(s.wsUrl("/ws/mirror?title=$title"))
            .apply { if (s.token.isNotBlank()) header("Authorization", "Bearer ${s.token}") }
            .build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== socket) return
                try {
                    val json = JSONObject(text)
                    when {
                        json.has("error") -> fail(json.optString("error", "The PC ended the cast"))
                        json.has("mirror") -> {
                            ready = true
                            encoder?.requestKeyframe()
                        }
                        json.optBoolean("keyframe") -> encoder?.requestKeyframe()
                    }
                } catch (_: JSONException) {
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {}

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === socket) stop()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === socket) fail(response?.let { "The PC answered ${it.code}" } ?: "Lost the connection to the PC")
            }
        })
    }

    // ---- sound ------------------------------------------------------------------------------

    /** Best effort: any failure here leaves the cast without sound, it does not end it. */
    private fun startAudio(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < 29) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        try {
            val capture = AudioCapture(projection)
            audio = capture
            capture.begin()
        } catch (_: Exception) {
            audio = null
        }
    }

    /** One frame of jff's framing, as the websocket wants it. */
    private fun frameOf(flags: Int, width: Int, height: Int, ptsUs: Long, payload: ByteArray): ByteString {
        val frame = ByteBuffer.allocate(20 + payload.size)
        frame.putInt(payload.size)
        frame.putInt(flags)
        frame.putShort(width.toShort())
        frame.putShort(height.toShort())
        frame.putLong(ptsUs)
        frame.put(payload)
        return frame.array().toByteString()
    }

    @RequiresApi(29)
    private inner class AudioCapture(projection: MediaProjection) {
        private val record: AudioRecord
        private val done = AtomicBoolean(false)
        private var thread: Thread? = null

        init {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            record = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minimum, CHUNK_BYTES * 2))
                .build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw IllegalStateException("audio capture did not start")
            }
        }

        fun begin() {
            record.startRecording()
            thread = Thread({ pump() }, "jfconnect-cast-audio").also { it.start() }
        }

        fun release() {
            if (!done.compareAndSet(false, true)) return
            // stopping the record wakes a read that is waiting; the thread then frees it
            runCatching { record.stop() }
            if (thread == null) runCatching { record.release() }
        }

        private fun pump() {
            val buffer = ByteArray(CHUNK_BYTES)
            try {
                while (!done.get()) {
                    var got = 0
                    while (got < buffer.size && !done.get()) {
                        val n = record.read(buffer, got, buffer.size - got)
                        if (n < 0) return
                        if (n == 0) Thread.sleep(5)
                        got += n
                    }
                    if (got == buffer.size) send(buffer)
                }
            } catch (_: Exception) {
                // no sound from here on, the picture goes on
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }

        private fun send(pcm: ByteArray) {
            val ws = socket ?: return
            if (!ready) return
            // sound is dropped long before the picture would suffer from a slow link
            if (ws.queueSize() > AUDIO_MAX_QUEUED) return
            ws.send(frameOf(FLAG_AUDIO, 0, 0, SystemClock.elapsedRealtimeNanos() / 1000, pcm))
        }
    }

    // ---- size, rotation ---------------------------------------------------------------------

    /**
     * What the H.264 encoder can do, read once from a throwaway codec. `null` when it cannot be
     * asked: the size is then only limited by [MAX_LONG_EDGE].
     */
    private val videoCaps: MediaCodecInfo.VideoCapabilities? by lazy {
        try {
            val probe = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                probe.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            } finally {
                probe.release()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The screen as it is held right now, in pixels. Asked of the display itself, not of a
     * WindowManager: that one belongs to the application context and can still report the old
     * orientation when [DisplayManager.DisplayListener.onDisplayChanged] fires after a rotation.
     * `getRealMetrics` is deprecated but it follows the rotation, and the display's size is
     * already new when that event arrives.
     */
    private fun screenSize(): Pair<Int, Int> {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(m)
        dpi = m.densityDpi
        return m.widthPixels to m.heightPixels
    }

    /**
     * The picture size: the whole screen at its own resolution, scaled down only when the encoder
     * cannot do that size at 60 fps or it is longer than [MAX_LONG_EDGE]. The sides are multiples
     * of 8 (and of what the encoder asks), so the aspect is the screen's to within a few pixels.
     */
    private fun captureSize(): Pair<Int, Int> {
        val (sw, sh) = screenSize()
        val caps = videoCaps
        val step = max(8, max(caps?.widthAlignment ?: 2, caps?.heightAlignment ?: 2))
        var scale = min(1f, MAX_LONG_EDGE.toFloat() / max(sw, sh))
        var w = 0
        var h = 0
        for (attempt in 0 until 8) {
            w = max(16, ((sw * scale).toInt() / step) * step)
            h = max(16, ((sh * scale).toInt() / step) * step)
            if (caps == null || caps.areSizeAndRateSupported(w, h, 60.0)) break
            scale *= 0.85f
        }
        return w to h
    }

    /** About 0.064 bit per pixel and frame (8 Mbit/s at 1080p60), within what the encoder takes. */
    private fun bitrateFor(width: Int, height: Int): Int {
        val wanted = (width.toLong() * height * 60 * 64 / 1000).toInt().coerceIn(4_000_000, 16_000_000)
        return videoCaps?.bitrateRange?.clamp(wanted) ?: wanted
    }

    private fun watchRotation() {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                synchronized(this@ScreenMirror) {
                    val old = encoder ?: return
                    val (w, h) = captureSize()
                    if (w == old.width && h == old.height) return
                    try {
                        // the virtual display stays: only its size and its surface change
                        val fresh = Encoder(w, h)
                        display?.resize(w, h, dpi)
                        display?.surface = fresh.surface
                        encoder = fresh
                        fresh.begin()
                        old.release()
                    } catch (e: Exception) {
                        fail(e.message ?: "Could not follow the rotation")
                    }
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, main)
    }

    // ---- one encoder ------------------------------------------------------------------------

    private inner class Encoder(val width: Int, val height: Int) {
        private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val surface: Surface
        private val done = AtomicBoolean(false)
        private var thread: Thread? = null
        private var config: ByteArray? = null

        init {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateFor(width, height))
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                // a still screen keeps producing frames, so a keyframe request is always answered
                // and the PC never takes a quiet phone for a dead one
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L)
                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
        }

        fun begin() {
            codec.start()
            thread = Thread({ drain() }, "jfconnect-cast-encoder").also { it.start() }
        }

        fun requestKeyframe() {
            if (done.get()) return
            try {
                codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            } catch (_: Exception) {
            }
        }

        fun release() {
            if (!done.compareAndSet(false, true)) return
            // the drain thread notices `done` within its dequeue timeout, and releases the codec
            val t = thread
            if (t == null) {
                runCatching { codec.release() }
                runCatching { surface.release() }
            }
        }

        private fun drain() {
            val info = MediaCodec.BufferInfo()
            try {
                while (!done.get()) {
                    val index = codec.dequeueOutputBuffer(info, 100_000)
                    if (index < 0) continue
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) handle(buffer, info)
                    codec.releaseOutputBuffer(index, false)
                }
            } catch (e: Exception) {
                if (!done.get()) fail(e.message ?: "The encoder stopped")
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
                runCatching { surface.release() }
            }
        }

        private fun handle(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val bytes = ByteArray(info.size)
            buffer.get(bytes)
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                config = bytes
                return
            }
            val ws = socket ?: return
            if (!ready || this !== encoder) return
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            val cfg = config
            if (key && cfg == null) return

            // back-pressure: a slow link drops delta frames and sends only a keyframe until it has drained
            val queued = ws.queueSize()
            if (queued > 1_048_576) {
                if (!dropping) {
                    dropping = true
                    requestKeyframe()
                }
            }
            if (dropping) {
                if (!key || queued > 262_144) {
                    if (key) requestKeyframe()
                    return
                }
                dropping = false
            }

            val payload = if (key && cfg != null) cfg + bytes else bytes
            ws.send(frameOf(if (key) FLAG_KEYFRAME else 0, width, height, info.presentationTimeUs, payload))
            if (_state.value.let { it !is MirrorState.Live || it.width != width || it.height != height }) {
                _state.value = MirrorState.Live(width, height)
            }
        }
    }
}

private const val FLAG_KEYFRAME = 1
private const val FLAG_AUDIO = 4
private const val SAMPLE_RATE = 48_000

/** The longest side of the picture, in pixels: a screen up to this is sent at its own resolution. */
private const val MAX_LONG_EDGE = 2560

/** 10 ms of 48 kHz stereo 16 bit: 480 sample pairs of 4 bytes. Small chunks, small delay. */
private const val CHUNK_BYTES = 480 * 4

/** Sound waits for no more than this in the websocket's queue, in bytes. */
private const val AUDIO_MAX_QUEUED = 262_144L
