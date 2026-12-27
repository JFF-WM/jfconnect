package app.jfconnect

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Base64
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/** What the game picture is doing. */
sealed interface GameState {
    data object Idle : GameState
    data object Connecting : GameState

    /** The PC's jfremote has no game streaming (it is older): the caller can fall back to pictures. */
    data object Unsupported : GameState

    /** Frames are being decoded; the picture is [width] x [height]. */
    data class Playing(val width: Int, val height: Int, val encoder: String?) : GameState
    data class Failed(val reason: String, val retryable: Boolean) : GameState

    /** A game of the library that has no window yet, or none any more. */
    data class Waiting(val name: String) : GameState

    /** The game was closed. */
    data object Ended : GameState
}

/**
 * Gaming Mode's picture: one window of the PC as H.265, AV1 or H.264, from the `/ws/game/<id>`
 * websocket of the jfremote server (which relays jff's `window-stream`), decoded by MediaCodec
 * straight onto a [Surface].
 *
 * Every websocket message is one jff frame: `[u32 len][u32 flags][u16 w][u16 h][u64 pts_us]` (big
 * endian, flag 1 = keyframe, 2 = end of stream) and the access unit. The phone names the formats it
 * decodes in hardware ([videoOrder]) and how bright its HDR gets, the PC says in `stream` which one it
 * took and whether it is HDR, and what turns out not to work here is not asked for again. The decoder is made on the first keyframe (it carries
 * the headers) and again when the picture changes size. After a frame that cannot be given to the
 * decoder nothing can be shown until a keyframe, so one is asked for (the text `keyframe`); when none
 * comes the whole stream is asked for again.
 *
 * The frames come over UDP as soon as that works ([UdpVideo]), the websocket stays for all else.
 *
 * `/ws/play/<game>` is the same for a game of the library: jfremote starts it and sends whichever of
 * its windows is in front, so the launcher first and then the game.
 */
class GameStream(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val settings: () -> Settings,
    private val hdrPeak: () -> Int?,
) {
    private val _state = MutableStateFlow<GameState>(GameState.Idle)
    val state: StateFlow<GameState> = _state.asStateFlow()

    private var socket: WebSocket? = null

    /** The faster way for the pictures, null with an older jfremote or over Bluetooth. */
    @Volatile
    private var udp: UdpVideo? = null
    private var generation = 0
    private var wanted = false
    private var retry: Job? = null
    private var watchdog: Job? = null

    private val _window = MutableStateFlow<Int?>(null)

    /** The window of a library game that is shown now. */
    val window: StateFlow<Int?> = _window.asStateFlow()

    private val _pointerLocked = MutableStateFlow<Boolean?>(null)

    /** Whether the game holds the PC's pointer and only wants to know how the mouse moves, null when the PC does not say. */
    val pointerLocked: StateFlow<Boolean?> = _pointerLocked.asStateFlow()

    private val _cursor = MutableStateFlow<PhoneCursor?>(null)

    /** The PC's cursor, null when the PC does not tell. */
    val cursor: StateFlow<PhoneCursor?> = _cursor.asStateFlow()

    val stats = StreamStats()

    /** What the PC sends now, null before it said. */
    @Volatile
    var kind: StreamKind? = null
        private set

    private var surface: Surface? = null
    private var path = ""
    private var picture = GamePicture(1920, 1080, 60, 10_000)

    /** No window to show yet: the pictures take as long as the game does. */
    @Volatile
    private var waiting = false

    // only touched by the websocket's reader thread (and by [teardown] once that thread is gone)
    private var codec: MediaCodec? = null
    private var codecW = 0
    private var codecH = 0
    private var codecVideo = VideoFormat.H264
    private var codecHdr = false

    /** What the PC sends. */
    private var video = VideoFormat.H264
    private var hdr = false

    /** HDR did not play on this phone. */
    private var noHdr = false

    /** Formats this phone claims to decode, and did not. */
    private val broken = mutableSetOf<VideoFormat>()
    private var needKey = true
    private var needKeySince = 0L
    private var askedKeyAt = 0L

    /** Frames given to the decoder since it last gave a picture back. */
    private val unseen = AtomicInteger()

    /** What jff or jfremote said when it could not stream: retrying will not change it. */
    @Volatile
    private var fatal: String? = null
    private var renderThread: Thread? = null

    /**
     * Starts the stream for [windowId] onto [surface] as [picture]. With [phoneScale] the window leaves the PC's monitors for one
     * of its own, the size of the picture and drawn at that scale
     * (fullscreen there with [phoneFull]). Starting again (a new surface, say) replaces the old one.
     */
    @Synchronized
    fun start(windowId: Int, surface: Surface, picture: GamePicture, phoneScale: Float? = null, phoneFull: Boolean = false) {
        open(
            surface,
            picture,
            "/ws/game/$windowId?${size(picture)}" +
                (phoneScale?.let { "&phone_scale=$it" } ?: "") + (if (phoneFull) "&phone_full=1" else ""),
        )
    }

    /** Plays a game of the library on a monitor of its own on the PC, as big and as fast as [picture]. */
    @Synchronized
    fun play(gameId: String, surface: Surface, picture: GamePicture, freeze: Boolean) {
        open(surface, picture, "/ws/play/$gameId?${size(picture)}&freeze=${if (freeze) 1 else 0}&sound=${settings().gameSound}")
    }

    private fun size(p: GamePicture) = "w=${p.width}&h=${p.height}&fps=${p.fps}&bitrate=${p.kbps}"

    private fun open(surface: Surface, picture: GamePicture, path: String) {
        stopLocked()
        this.picture = picture
        this.surface = surface
        this.path = path
        wanted = true
        connect()
    }

    @Synchronized
    fun stop() = stopLocked()

    /** The person is done with the library game: the PC need not wait for this phone to come back. */
    @Synchronized
    fun leave() {
        socket?.send("leave")
        stopLocked()
    }

    private fun closeUdp() {
        udp?.close()
        udp = null
    }

    /** How the pictures get here, for the overlay. */
    fun way(): String? = udp?.takeIf { it.active }?.loss()?.let { (lost, repaired, skipped) ->
        "UDP, %.1f%% lost".format(java.util.Locale.ROOT, lost * 100) +
            (if (repaired > 0) ", $repaired repaired" else "") + (if (skipped > 0) ", $skipped skipped" else "")
    }

    private fun stopLocked() {
        wanted = false
        retry?.cancel()
        watchdog?.cancel()
        generation++
        socket?.close(1000, null)
        socket = null
        closeUdp()
        teardown()
        surface = null
        waiting = false
        kind = null
        _pointerLocked.value = null
        _cursor.value = null
        _window.value = null
        _state.value = GameState.Idle
    }

    private fun connect() {
        generation++
        socket?.cancel()
        socket = null
        closeUdp()
        teardown()
        val s = settings()
        if (!s.configured) {
            _state.value = GameState.Failed("Not paired with a PC", retryable = false)
            return
        }
        _state.value = GameState.Connecting
        fatal = null
        waiting = false
        needKey = true
        needKeySince = now()
        try {
            val request = Request.Builder()
                .url(s.wsUrl(path + videoQuery(s) + "&cursor=1" + (if (s.bluetooth) "" else "&udp=1")))
                .apply { if (s.token.isNotBlank()) header("Authorization", "Bearer ${s.token}") }
                .build()
            socket = http.newWebSocket(request, Listener(generation))
        } catch (e: IllegalArgumentException) {
            _state.value = GameState.Failed("Invalid address", retryable = false)
        }
        watchKeyframes(generation)
    }

    /** Nothing when H.264 is all there is: that is what the PC sends then. */
    private fun videoQuery(s: Settings): String {
        fun ask(order: List<VideoFormat>) = "&video=" + order.joinToString(",") { it.id }
        val peak = if (s.gameHdr && !noHdr) hdrPeak() else null
        if (peak != null) {
            val order = videoOrder(s.gameVideo, hdrDecoders.fitting(picture).keys - broken)
            if (order.size > 1) return ask(order) + "&hdr=$peak"
        }
        val order = videoOrder(s.gameVideo, hardwareDecoders.fitting(picture).keys - broken)
        return if (order.size > 1) ask(order) else ""
    }

    /** The decoder failed: HDR is given up, then anything but H.264, and the PC asked for another. */
    private fun giveUpFormat(): Boolean {
        if (video == VideoFormat.H264 || !wanted || surface?.isValid != true) return false
        if (hdr) noHdr = true else broken += video
        connect()
        return true
    }

    /** A stream that connected but never shows a picture is asked for again. */
    private fun watchKeyframes(gen: Int) {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (true) {
                delay(ASK_KEY_MS)
                synchronized(this@GameStream) {
                    if (gen != generation || !wanted) return@launch
                    if (socket == null || !needKey || waiting) return@synchronized
                    // the first picture may take longer: the PC starts an encoder and moves the window
                    val patience = if (codec != null) 3000 else 6000
                    if (now() - needKeySince > patience) {
                        connect()
                        return@synchronized
                    }
                    if (codec != null) askKey()
                }
            }
        }
    }

    @Synchronized
    private fun lost(gen: Int, reason: String, retryable: Boolean) {
        if (gen != generation) return
        socket = null
        closeUdp()
        teardown()
        _state.value = GameState.Failed(reason, retryable)
        if (wanted && retryable) {
            retry = scope.launch {
                delay(2000)
                synchronized(this@GameStream) { if (wanted && socket == null) connect() }
            }
        }
    }

    private fun now() = System.nanoTime() / 1_000_000

    // ---- decoder ----------------------------------------------------------------------------------

    private fun ensureCodec(w: Int, h: Int): Boolean {
        if (codec != null && codecW == w && codecH == h && codecVideo == video && codecHdr == hdr) return true
        teardown()
        val target = surface ?: return false
        if (!target.isValid) return false
        return try {
            val format = MediaFormat.createVideoFormat(video.mime, w, h).apply {
                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                if (Build.VERSION.SDK_INT >= 23) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
                    setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                }
                if (hdr) hdrPeak()?.let(::describeHdr)
            }
            val decoders = if (hdr) hdrDecoders else hardwareDecoders
            val c = decoders[video]?.let(MediaCodec::createByCodecName) ?: MediaCodec.createDecoderByType(video.mime)
            // or Android may keep the screen at 60
            if (Build.VERSION.SDK_INT >= 30 && picture.fps > 60) {
                target.setFrameRate(picture.fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            }
            c.configure(format, target, null, 0)
            c.start()
            codec = c
            codecW = w
            codecH = h
            codecVideo = video
            codecHdr = hdr
            unseen.set(0)
            renderThread = Thread({ drain(c) }, "jfconnect-game-render").apply { start() }
            true
        } catch (e: Exception) {
            codec = null
            false
        }
    }

    /** Shows the newest decoded picture right away; older ones that are waiting are dropped. */
    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (!Thread.currentThread().isInterrupted) {
                var index = c.dequeueOutputBuffer(info, 10_000)
                if (index < 0) continue // timeout, or the output format changed
                unseen.set(0)
                var pts = info.presentationTimeUs
                stats.decoded(pts)
                while (true) {
                    val newer = c.dequeueOutputBuffer(info, 0)
                    if (newer < 0) break
                    c.releaseOutputBuffer(index, false) // too late: skip it
                    stats.shown(pts, false)
                    index = newer
                    pts = info.presentationTimeUs
                    stats.decoded(pts)
                }
                c.releaseOutputBuffer(index, true)
                stats.shown(pts, true)
            }
        } catch (e: Exception) {
            // the codec was stopped: that is how this thread ends
        }
    }

    private fun teardown() {
        val c = codec ?: return
        codec = null
        try { c.stop() } catch (_: Exception) {}
        try { c.release() } catch (_: Exception) {}
        renderThread?.interrupt()
        renderThread = null
        codecW = 0
        codecH = 0
    }

    @Synchronized
    private fun feed(raw: ByteArray) {
        if (raw.size <= HEADER) return
        val flags = int(raw, 4)
        val w = short(raw, 8)
        val h = short(raw, 10)
        val pts = long(raw, 12)
        val key = flags and 1 != 0
        stats.received(raw.size, pts)
        if (needKey && !key) return // nothing to decode from until a keyframe
        if (!ensureCodec(w, h)) {
            if (giveUpFormat()) return
            waitForKey()
            return
        }
        val c = codec ?: return
        try {
            // frames come in bunches when the Wi-Fi hiccups: waiting costs less than losing one
            val index = c.dequeueInputBuffer(INPUT_WAIT_US)
            if (index < 0) {
                // dropping a frame breaks the ones after it
                waitForKey()
                return
            }
            val buffer: ByteBuffer = c.getInputBuffer(index) ?: return
            val size = raw.size - HEADER
            if (size > buffer.capacity()) {
                c.queueInputBuffer(index, 0, 0, pts, 0)
                waitForKey()
                return
            }
            buffer.clear()
            buffer.put(raw, HEADER, size)
            stats.decoding(pts)
            c.queueInputBuffer(index, 0, size, pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            if (key) needKey = false
            if (unseen.incrementAndGet() > maxOf(STUCK_FRAMES, picture.fps)) {
                // it takes frames and shows none: start a new one
                teardown()
                if (giveUpFormat()) return
                waitForKey()
                return
            }
            val playing = _state.value
            if (playing !is GameState.Playing || playing.width != w || playing.height != h) {
                _state.value = GameState.Playing(w, h, (playing as? GameState.Playing)?.encoder)
            }
        } catch (e: Exception) {
            // a decoder that broke is made again from the next keyframe
            teardown()
            if (giveUpFormat()) return
            waitForKey()
        }
    }

    private fun waitForKey() {
        if (!needKey) needKeySince = now()
        needKey = true
        askKey()
    }

    /** Asks the PC for a keyframe, not more often than [ASK_KEY_MS]. */
    private fun askKey() {
        if (now() - askedKeyAt < ASK_KEY_MS) return
        askedKeyAt = now()
        if (udp?.askKey() != true) socket?.send("keyframe")
    }

    private fun handleText(text: String) {
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return
        }
        if (json.has("waiting")) synchronized(this) {
            waiting = true
            _window.value = null
            _state.value = GameState.Waiting(json.optString("waiting"))
        }
        json.optJSONObject("window")?.let { shown -> _window.value = shown.optInt("id") }
        if (json.has("cursor")) parseCursor(json)?.let { _cursor.value = it }
        json.optJSONObject("udp")?.let(::handleUdp)
        if (json.has("pointer_locked")) _pointerLocked.value = json.optBoolean("pointer_locked")
        if (json.optBoolean("ended")) synchronized(this) {
            stopLocked()
            _state.value = GameState.Ended
        }
        json.optString("error").takeIf { it.isNotEmpty() }?.let { message ->
            // the window going away is worth another try, anything else (no encoder, private window) is not
            val again = message == "The window stream ended"
            if (!again) fatal = message
            synchronized(this) { _state.value = GameState.Failed(message, retryable = again) }
        }
        json.optJSONObject("stream")?.let { info ->
            synchronized(this) {
                // another window has a stream of its own, it starts with a keyframe
                waiting = false
                needKey = true
                needKeySince = now()
                video = VideoFormat.values().firstOrNull { it.id == info.optString("video") } ?: VideoFormat.H264
                hdr = info.optBoolean("hdr")
                stats.restart()
            }
            val encoder = info.optString("encoder").takeIf { it.isNotEmpty() }
            kind = StreamKind(video, hdr, info.optInt("fps"), encoder)
            val w = info.optInt("width")
            val h = info.optInt("height")
            if (w > 0 && h > 0) _state.value = GameState.Playing(w, h, encoder)
        }
    }

    @Synchronized
    private fun handleUdp(json: JSONObject) {
        if (json.has("key")) {
            closeUdp()
            if (!wanted) return
            val s = settings()
            val gen = generation
            udp = UdpVideo(s.serverHost, s.serverPort, json.optLong("id").toInt(), Base64.decode(json.optString("key"), Base64.DEFAULT)) {
                if (gen == generation) feed(it)
            }
            return
        }
        val epoch = json.optInt("epoch")
        // the ones on their way are lost with the change back
        if (epoch == 0) {
            needKey = true
            needKeySince = now()
        }
        udp?.begin(epoch, json.optLong("from"))
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen == generation) handleText(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (gen == generation) feed(bytes.toByteArray())
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val said = fatal
            if (said != null) lost(gen, said, retryable = false)
            else lost(gen, "The game stream ended", retryable = code != 1008)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val tls = t is javax.net.ssl.SSLException
            val linkError = if (settings().bluetooth) BluetoothBridge.lastError else null
            val reason = when {
                linkError != null -> linkError
                code == 401 -> "Unauthorized: pair this phone again"
                code == 403 && path.startsWith("/ws/play/") -> "Allow the menu for this phone on the PC to play from the library"
                code == 403 -> "This phone is not allowed to play (view-only)"
                code == 429 -> "Too many failed attempts: try again later"
                tls -> "The PC's certificate is not the one this phone was paired with: pair again"
                response != null -> "Server answered ${response.code}"
                else -> t.message ?: "Connection failed"
            }
            if (code == 404) synchronized(this@GameStream) {
                if (gen == generation) {
                    socket = null
                    teardown()
                    _state.value = GameState.Unsupported
                }
                return
            }
            lost(gen, reason, retryable = linkError != null || (code != 401 && code != 403 && code != 429 && !tls))
        }
    }

    private companion object {
        const val HEADER = 20
        const val INPUT_WAIT_US = 200_000L
        const val STUCK_FRAMES = 60
        const val ASK_KEY_MS = 500L

        fun int(b: ByteArray, o: Int) =
            ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
                ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

        fun short(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)

        fun long(b: ByteArray, o: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xff)
            return v
        }
    }
}
