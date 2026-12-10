package app.jfconnect

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Gaming Mode's sound: the sound of one window of the PC, from the `/ws/audio/<id>` websocket of
 * jfremote. The first message is JSON (`{"audio": {rate, channels, format}}`), every following
 * binary message is raw 16 bit little endian PCM, a few milliseconds of it.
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
                .url(s.wsUrl("/ws/audio/$windowId"))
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

    private fun startPlayer(rate: Int, channels: Int) {
        stopPlayer()
        queue.clear()
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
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
            return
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
    }

    private fun stopPlayer() {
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
            if (info.optString("format", "s16le") != "s16le") {
                fatal = "Unsupported sound format"
                synchronized(this) { _error.value = fatal }
                return
            }
            val rate = info.optInt("rate", 48000)
            val channels = info.optInt("channels", 2)
            synchronized(this) { startPlayer(rate, channels) }
        }
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen == generation) handleText(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (gen == generation) enqueue(bytes.toByteArray())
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
