package app.jfconnect

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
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
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gaming Mode's sound: the sound of one window of the PC, from the `/ws/audio/<id>` websocket of
 * jfremote. The first message is JSON (`{"audio": {rate, channels, format}}`), every following
 * binary message is a packet of Opus, or from an older jfremote raw 16 bit little endian PCM, a few
 * milliseconds of it. With 5.1 or 7.1 chosen in Settings that is what Android gets to play.
 *
 * The PCM goes through a short queue to one thread that writes it to a low-latency [AudioTrack].
 * When the network stalls and then delivers everything at once, the oldest sound is dropped
 * instead of being played late: the sound stays within about [MAX_QUEUED] chunks of the picture.
 * A silent window sends nothing: when the track has run dry, the next sound waits for a short
 * prebuffer ([PREBUFFER_MS]) before it plays again.
 */
class AudioStream(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val settings: () -> Settings,
) {
    private val _muted = MutableStateFlow(false)

    /** True while the sound is switched off on this phone (nothing is received then). */
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)

    /** Why there is no sound, null when all is well (a silent window is not an error). */
    val error: StateFlow<String?> = _error.asStateFlow()

    /** How the sound comes, null when none does. */
    @Volatile
    var kind: String? = null
        private set

    private val received = AtomicInteger()

    /** Bytes that came since the last time this was asked. */
    fun takeReceived(): Int = received.getAndSet(0)

    private var socket: WebSocket? = null
    private var generation = 0
    private var wanted = false
    private var windowId = 0
    private var retry: Job? = null

    /** What jfremote said when it could not capture: retrying will not change it. */
    @Volatile
    private var fatal: String? = null

    private val queue = LinkedBlockingQueue<ByteArray>()
    private var player: Thread? = null

    // the phone could not play one of them: not asked for again
    private var noOpus = false
    private var noSurround = false

    @Volatile
    private var opus: OpusPlayer? = null

    @Synchronized
    fun start(windowId: Int) {
        stopLocked()
        this.windowId = windowId
        wanted = true
        if (!_muted.value) connect()
    }

    @Synchronized
    fun stop() = stopLocked()

    @Synchronized
    fun setMuted(muted: Boolean) {
        _muted.value = muted
        if (!wanted) return
        if (muted) {
            generation++
            retry?.cancel()
            socket?.close(1000, null)
            socket = null
            stopPlayer()
            _error.value = null
        } else {
            connect()
        }
    }

    private fun stopLocked() {
        wanted = false
        retry?.cancel()
        generation++
        socket?.close(1000, null)
        socket = null
        stopPlayer()
        _error.value = null
    }

    private fun connect() {
        generation++
        socket?.cancel()
        socket = null
        stopPlayer()
        val s = settings()
        if (!s.configured) {
            _error.value = "Not paired with a PC"
            return
        }
        fatal = null
        _error.value = null
        try {
            val request = Request.Builder()
                .url(s.wsUrl("/ws/audio/$windowId" + if (noOpus) "" else "?codec=opus&channels=${if (noSurround) 2 else s.gameSound}"))
                .apply { if (s.token.isNotBlank()) header("Authorization", "Bearer ${s.token}") }
                .build()
            socket = http.newWebSocket(request, Listener(generation))
        } catch (e: IllegalArgumentException) {
            _error.value = "Invalid address"
        }
    }

    @Synchronized
    private fun lost(gen: Int, reason: String?, retryable: Boolean) {
        if (gen != generation) return
        socket = null
        stopPlayer()
        _error.value = reason
        if (wanted && retryable && !_muted.value) {
            retry = scope.launch {
                delay(2000)
                synchronized(this@AudioStream) { if (wanted && socket == null && !_muted.value) connect() }
            }
        }
    }

    // ---- playing ----------------------------------------------------------------------------------

    private fun startPlayer(rate: Int, channels: Int): Boolean {
        stopPlayer()
        queue.clear()
        val mask = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }
        val bytesPerMs = rate * channels * 2 / 1000
        val minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minimum, bytesPerMs * TRACK_BUFFER_MS))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (e: Exception) {
            _error.value = "Cannot play sound: ${e.message}"
            return false
        }
        player = Thread({
            try {
                val frameBytes = channels * 2
                val capacity = track.bufferSizeInFrames * frameBytes
                var playing = false
                var dryAt = 0L // when the sound written so far runs out (System.nanoTime)
                while (!Thread.currentThread().isInterrupted) {
                    val first = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                    if (playing && System.nanoTime() > dryAt) {
                        // the track ran dry (the window was silent, or the network stalled):
                        // start again with a cushion instead of a click
                        track.pause()
                        track.flush()
                        playing = false
                    }
                    if (!playing) {
                        val wanted = bytesPerMs * PREBUFFER_MS
                        val deadline = System.nanoTime() + PREBUFFER_MS * 1_000_000L
                        val parts = arrayListOf(first)
                        var held = first.size
                        while (held < wanted) {
                            val left = deadline - System.nanoTime()
                            if (left <= 0) break
                            val next = queue.poll(left, TimeUnit.NANOSECONDS) ?: break
                            parts.add(next)
                            held += next.size
                        }
                        var written = 0
                        for (part in parts) {
                            // a write blocks while the buffer is full, and nothing drains it before play()
                            if (!playing && written + part.size > capacity) {
                                track.play()
                                playing = true
                            }
                            track.write(part, 0, part.size)
                            written += part.size
                        }
                        if (!playing) track.play()
                        playing = true
                        dryAt = System.nanoTime() + held / bytesPerMs * 1_000_000L
                    } else {
                        val now = System.nanoTime()
                        track.write(first, 0, first.size) // blocks while the track's buffer is full
                        dryAt = maxOf(dryAt, now) + first.size / bytesPerMs * 1_000_000L
                    }
                }
            } catch (_: InterruptedException) {
                // stopPlayer: that is how this thread ends
            } catch (_: Exception) {
            } finally {
                try { track.stop() } catch (_: Exception) {}
                track.release()
            }
        }, "jfconnect-audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        return true
    }

    /** Opus with [head], its OpusHead. What this phone can't play is asked for again as less. */
    private fun startOpus(rate: Int, channels: Int, head: ByteArray) {
        if (startPlayer(rate, channels)) {
            opus = try {
                val gen = generation
                OpusPlayer(rate, channels, head, ::enqueue) { synchronized(this) { if (gen == generation) askForLess(channels) } }
            } catch (e: Exception) {
                null
            }
        }
        if (opus == null) askForLess(channels) else kind = "Opus ${layout(channels)}"
    }

    private fun layout(channels: Int) = GAME_SOUND.firstOrNull { it.first == channels }?.second?.lowercase() ?: "$channels channels"

    private fun askForLess(channels: Int) {
        if (channels > 2) noSurround = true else noOpus = true
        connect()
    }

    private fun stopPlayer() {
        kind = null
        opus?.stop()
        opus = null
        player?.interrupt()
        player = null
        queue.clear()
    }

    private fun enqueue(chunk: ByteArray) {
        // late sound is worse than missing sound: when the player is behind, the oldest goes
        while (queue.size >= MAX_QUEUED) queue.poll()
        queue.offer(chunk)
    }

    private fun handleText(text: String) {
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return
        }
        json.optString("error").takeIf { it.isNotEmpty() }?.let { message ->
            fatal = message
            synchronized(this) { _error.value = message }
        }
        json.optJSONObject("audio")?.let { info ->
            val rate = info.optInt("rate", 48000)
            val channels = info.optInt("channels", 2)
            val format = info.optString("format", "s16le")
            if (format == "opus") {
                val head = info.optString("head").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                synchronized(this) { startOpus(rate, channels, head) }
                return
            }
            if (format != "s16le") {
                fatal = "Unsupported sound format"
                synchronized(this) { _error.value = fatal }
                return
            }
            synchronized(this) { if (startPlayer(rate, channels)) kind = "uncompressed ${layout(channels)}" }
        }
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen == generation) handleText(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (gen != generation) return
            received.addAndGet(bytes.size)
            val decoder = opus
            if (decoder != null) decoder.feed(bytes.toByteArray()) else enqueue(bytes.toByteArray())
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val said = fatal
            if (said != null) lost(gen, said, retryable = false)
            else lost(gen, null, retryable = code != 1008)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            if (code == 404) {
                lost(gen, "This PC's jfremote has no window sound: update it", retryable = false)
                return
            }
            val reason = when (code) {
                401 -> "Unauthorized: pair this phone again"
                403 -> "This phone is not allowed to listen (view-only)"
                429 -> "Too many failed attempts: try again later"
                else -> if (t is javax.net.ssl.SSLException) "The PC's certificate changed: pair again" else t.message
            }
            lost(gen, reason, retryable = code == null || (code != 401 && code != 403 && code != 429))
        }
    }

    private companion object {
        /** About 10 ms each from the PC, so this is the most sound that waits for the player (~120 ms). */
        const val MAX_QUEUED = 12

        /** What the track holds before it runs dry: small, for the sound to stay with the picture. */
        const val TRACK_BUFFER_MS = 80

        /** What is collected before the track (re)starts playing, so that network jitter does not run it dry. */
        const val PREBUFFER_MS = 30
    }
}

/** Android's own decoder: packets go in with [feed], [onPcm] gets what comes out, from a thread of its own. */
private class OpusPlayer(rate: Int, channels: Int, head: ByteArray, onPcm: (ByteArray) -> Unit, onBroken: () -> Unit) {
    private val codec: MediaCodec
    private val reader: Thread
    private var fed = 0L

    @Volatile
    private var stopped = false

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, channels)
        // the samples to leave out at the start, as nanoseconds, and none after a seek
        val skip = ((head[10].toLong() and 0xff) or ((head[11].toLong() and 0xff) shl 8)) * 1_000_000_000L / rate
        format.setByteBuffer("csd-0", ByteBuffer.wrap(head))
        format.setByteBuffer("csd-1", nanos(skip))
        format.setByteBuffer("csd-2", nanos(0))
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        codec = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        reader = Thread({
            val info = MediaCodec.BufferInfo()
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val index = codec.dequeueOutputBuffer(info, 20_000)
                    if (index < 0) continue
                    if (info.size > 0) codec.getOutputBuffer(index)?.let { buffer ->
                        val pcm = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(pcm)
                        onPcm(pcm)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            } catch (_: Exception) {
                if (!stopped) onBroken()
            } finally {
                codec.release()
            }
        }, "jfconnect-opus").apply { start() }
    }

    private fun nanos(value: Long): ByteBuffer {
        val buffer = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value)
        buffer.flip()
        return buffer
    }

    fun feed(packet: ByteArray) {
        try {
            val index = codec.dequeueInputBuffer(20_000)
            if (index < 0) return
            codec.getInputBuffer(index)?.apply {
                clear()
                put(packet)
            }
            codec.queueInputBuffer(index, 0, packet.size, fed, 0)
            fed += 10_000
        } catch (_: IllegalStateException) {
            // stopped meanwhile
        }
    }

    fun stop() {
        stopped = true
        reader.interrupt()
    }
}
