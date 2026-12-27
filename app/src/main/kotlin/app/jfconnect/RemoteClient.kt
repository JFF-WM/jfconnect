package app.jfconnect

import android.os.Build
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

sealed interface Link {
    data object Disconnected : Link
    data object Connecting : Link
    data object Connected : Link
    data class Failed(val reason: String) : Link
}

/** The server's answer to one uploaded file: [text] is what it said (where it saved the file, or why it did not). */
data class UploadResult(val ok: Boolean, val text: String)

/** What the server answered to a `jff_ping`: when it arrived here, how long jfremote waited for jff, or why jff did not answer. */
private class JffPong(val arrivedNs: Long, val serverMs: Double?, val error: String?)

/** A `jff_ping` that came back: [totalMs] phone to jff and back, [serverMs] the part between jfremote and jff, [error] set when jff did not answer. */
class JffTrip(val totalMs: Double, val serverMs: Double?, val error: String?)

private const val LOST = Long.MIN_VALUE

/** touchpad_speed / scroll_speed from ~/.config/jfremote.ini on the server, whether it takes `window_touch`, Send to phone, and syncs notes. */
data class ServerConfig(val speed: Double = 20.0, val scrollSteps: Int = 3, val directTouch: Boolean = false, val phoneScreen: Boolean = false, val notes: Boolean = false, val gamepads: Int = 1, val padMotion: Boolean = false)

/**
 * The /ws websocket of the jfremote server: every command is `{"command": ..., "args": [...]}`.
 * Reconnects by itself (1 s, 2 s, 4 s, then every 5 s) until [stop] is called.
 */
class RemoteClient(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val connectionTracker: ConnectionTracker? = null,
    private val deviceName: () -> String = { Build.MODEL },
) {
    private val _link = MutableStateFlow<Link>(Link.Disconnected)
    val link: StateFlow<Link> = _link.asStateFlow()

    private val _config = MutableStateFlow(ServerConfig())
    val serverConfig: StateFlow<ServerConfig> = _config.asStateFlow()

    private val _events = MutableSharedFlow<String>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Text for a snackbar: server errors and messages, plus whatever [say] was given. */
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var settings = Settings()
    // false for a short visit (the share card), which must not make the monitors jump
    private var applyScale = true
    private var socket: WebSocket? = null
    private var generation = 0
    private var wanted = false
    private var backoff = 1000L
    private var retry: Job? = null

    // lag diagnosis (logcat, tag "JfLag"): see LagProbe
    private val lag = LagProbe()
    private var pinger: Job? = null

    // replies carry no id, but the server answers in order, so the oldest waiter gets the next array
    private val cursorWaiters = ConcurrentLinkedQueue<CompletableDeferred<Pair<Double, Double>?>>()
    private val clipboardWaiters = ConcurrentLinkedQueue<CompletableDeferred<String?>>()
    private val uploadWaiters = ConcurrentLinkedQueue<CompletableDeferred<UploadResult>>()

    // the connection test's probes: the reply carries what the probe sent (System.nanoTime), so it finds its waiter
    private val pongWaiters = ConcurrentHashMap<Long, CompletableDeferred<Long>>()
    private val jffWaiters = ConcurrentHashMap<Long, CompletableDeferred<JffPong>>()

    @Synchronized
    fun start(s: Settings, applyScale: Boolean = true) {
        settings = s
        this.applyScale = applyScale
        wanted = true
        backoff = 1000
        retry?.cancel()
        open()
    }

    @Synchronized
    fun stop() {
        wanted = false
        retry?.cancel()
        generation++
        pinger?.cancel()
        socket?.close(1000, null)
        socket = null
        failWaiters()
        _link.value = Link.Disconnected
    }

    fun say(text: String) {
        _events.tryEmit(text)
    }

    suspend fun awaitConnected(timeoutMs: Long = 5000): Boolean =
        withTimeoutOrNull(timeoutMs) { link.first { it is Link.Connected } } != null

    /** Told the PC's theme on every connect and when it changes, null when the PC's jff config has none. */
    @Volatile
    var onTheme: (JSONObject?) -> Unit = {}

    /** Told the number of the last change of the notes, on every connect and when one changes. */
    @Volatile
    var onNotes: (Long) -> Unit = {}

    /** Told how the virtual gamepad vibrates: the heavy and the light motor (0 to 255), and for how many ms. */
    @Volatile
    var onRumble: (player: Int, strong: Int, weak: Int, ms: Long) -> Unit = { _, _, _, _ -> }

    /** Told which of the PC's players one of this phone's is: other phones have theirs. */
    @Volatile
    var onPadPlayer: (player: Int, onPc: Int) -> Unit = { _, _ -> }

    /** False when the message could not be queued (not connected, or too big). */
    fun send(command: String, vararg args: Any): Boolean {
        val msg = JSONObject().put("command", command)
        if (args.isNotEmpty()) {
            if (args.any { it is Double && (it.isNaN() || it.isInfinite()) }) return false
            msg.put("args", JSONArray(args.toList()))
        }
        val ws = socket ?: return false
        val ok = ws.send(msg.toString())
        if (command == "move_cursor_rel") {
            lag.sent(ws.queueSize(), inputAgeMs(inputEventMs))
            inputEventMs = 0L
        }
        return ok
    }

    @Volatile
    private var inputEventMs = 0L

    /** The finger or gyroscope event behind the next move, in SystemClock.uptimeMillis: how stale it is when sent. */
    fun noteInput(eventUptimeMs: Long) {
        inputEventMs = eventUptimeMs
    }

    private fun inputAgeMs(eventMs: Long) = if (eventMs == 0L) 0L else (SystemClock.uptimeMillis() - eventMs).coerceAtLeast(0)

    /** Milliseconds for a `ping` to reach jfremote's message loop and come back, null when no `pong` came within [timeoutMs]. */
    suspend fun ping(timeoutMs: Long = 2000): Double? {
        val sentNs = System.nanoTime()
        val waiter = CompletableDeferred<Long>()
        pongWaiters[sentNs] = waiter
        try {
            if (!send("ping", sentNs)) return null
            val arrivedNs = withTimeoutOrNull(timeoutMs) { waiter.await() } ?: return null
            return if (arrivedNs == LOST) null else (arrivedNs - sentNs) / 1_000_000.0
        } finally {
            pongWaiters.remove(sentNs)
        }
    }

    /** A `jff_ping`: jfremote sends `ping` to jff and answers when jff has. Null when nothing came within [timeoutMs]. */
    suspend fun jffPing(timeoutMs: Long = 2000): JffTrip? {
        val sentNs = System.nanoTime()
        val waiter = CompletableDeferred<JffPong>()
        jffWaiters[sentNs] = waiter
        try {
            if (!send("jff_ping", sentNs)) return null
            val pong = withTimeoutOrNull(timeoutMs) { waiter.await() } ?: return null
            if (pong.arrivedNs == LOST) return null
            return JffTrip((pong.arrivedNs - sentNs) / 1_000_000.0, pong.serverMs, pong.error)
        } finally {
            jffWaiters.remove(sentNs)
        }
    }

    /** For upload_file, whose args is an object and not a list. */
    fun sendObject(command: String, args: JSONObject): Boolean {
        val msg = JSONObject().put("command", command).put("args", args)
        return socket?.send(msg.toString()) ?: false
    }

    @Volatile
    var currentMode: String = "touchpad"
        private set

    /** Updates the active smartphone mode (e.g. "touchpad", "airmouse", "game", "view") and notifies the server. */
    fun updateMode(mode: String) {
        val normalized = mode.trim().ifEmpty { "remote" }
        if (currentMode == normalized) return
        currentMode = normalized
        sendClientInfo()
    }

    /** Sends the phone's current mode, outbound IP, MAC address, and transport over /ws. */
    fun sendClientInfo(ws: WebSocket? = socket): Boolean {
        val target = ws ?: return false
        val info = connectionTracker?.snapshot() ?: ConnectionEndpointInfo("", null, "network")
        val args = JSONObject()
            .put("mode", currentMode)
            .put("client_ip", info.clientIp)
            .put("mac", info.macAddress ?: JSONObject.NULL)
            .put("transport", info.transport)
            .put("model", deviceName())
        val msg = JSONObject().put("command", "client_info").put("args", args)
        return target.send(msg.toString())
    }

    /**
     * Sends one file and waits for the server to say it is saved. [folder] is a folder on the PC
     * (empty: the server's default). One file at a time: the answers carry no id, they arrive in order.
     */
    suspend fun upload(filename: String, bytes: ByteArray, folder: String): UploadResult {
        if (!awaitConnected(10_000)) return UploadResult(false, "Not connected to the PC")
        val data = withContext(Dispatchers.Default) { Base64.encodeToString(bytes, Base64.NO_WRAP) }
        val args = JSONObject().put("filename", filename).put("file_data", data)
        if (folder.isNotBlank()) args.put("folder", folder.trim())
        val waiter = CompletableDeferred<UploadResult>()
        uploadWaiters.add(waiter)
        try {
            if (!sendObject("upload_file", args)) return UploadResult(false, "Could not send the file: connection lost or file too big")
            return withTimeoutOrNull(60_000) { waiter.await() } ?: UploadResult(false, "The PC did not answer")
        } finally {
            uploadWaiters.remove(waiter)
        }
    }

    /** Where the server thinks the pointer is, unless [quiet] also makes the server enlarge the cursor for a while. */
    suspend fun cursorPosition(quiet: Boolean = false): Pair<Double, Double>? {
        val waiter = CompletableDeferred<Pair<Double, Double>?>()
        cursorWaiters.add(waiter)
        try {
            // quiet: just the position, the server does not enlarge the cursor (for frequent polling)
            val sent = if (quiet) send("get_cursor_position", "quiet") else send("get_cursor_position")
            if (!sent) return null
            return withTimeoutOrNull(800) { waiter.await() }
        } finally {
            cursorWaiters.remove(waiter)
        }
    }

    /** The text on the PC's clipboard ("" when empty), null when the PC did not answer or could not read it. */
    suspend fun pcClipboard(): String? {
        val waiter = CompletableDeferred<String?>()
        clipboardWaiters.add(waiter)
        try {
            if (!send("get_clipboard")) return null
            return withTimeoutOrNull(4000) { waiter.await() }
        } finally {
            clipboardWaiters.remove(waiter)
        }
    }

    private fun open() {
        generation++
        socket?.cancel()
        socket = null
        failWaiters()
        if (!settings.configured) {
            _link.value = Link.Disconnected
            return
        }
        _link.value = Link.Connecting
        try {
            val request = Request.Builder().url(settings.wsUrl("/ws")).apply {
                if (settings.token.isNotBlank()) header("Authorization", "Bearer ${settings.token}")
            }.build()
            socket = http.newWebSocket(request, Listener(generation))
        } catch (e: IllegalArgumentException) {
            _link.value = Link.Failed("Invalid address")
        }
    }

    private fun failWaiters() {
        while (true) cursorWaiters.poll()?.complete(null) ?: break
        while (true) clipboardWaiters.poll()?.complete(null) ?: break
        while (true) uploadWaiters.poll()?.complete(UploadResult(false, "Connection lost")) ?: break
        for (key in pongWaiters.keys.toList()) pongWaiters.remove(key)?.complete(LOST)
        for (key in jffWaiters.keys.toList()) jffWaiters.remove(key)?.complete(JffPong(LOST, null, "Connection lost"))
    }

    @Synchronized
    private fun lost(gen: Int, reason: String, retryable: Boolean) {
        if (gen != generation) return
        socket = null
        _link.value = Link.Failed(reason)
        failWaiters()
        if (wanted && retryable) {
            val wait = backoff
            backoff = minOf(backoff * 2, 5000)
            retry = scope.launch {
                delay(wait)
                synchronized(this@RemoteClient) { if (wanted) open() }
            }
        }
    }

    private fun handle(text: String) {
        val value = try {
            JSONTokener(text).nextValue()
        } catch (e: JSONException) {
            return
        }
        when (value) {
            is JSONArray -> if (value.length() == 2) {
                cursorWaiters.poll()?.complete(value.optDouble(0) to value.optDouble(1))
            }
            is JSONObject -> when {
                value.has("touchpad_speed") -> {
                    val old = _config.value
                    val speed = value.optDouble("touchpad_speed", Double.NaN)
                    val steps = value.optInt("scroll_speed", -1)
                    _config.value = ServerConfig(
                        speed = if (speed.isNaN() || speed <= 0) old.speed else speed,
                        scrollSteps = if (steps <= 0) old.scrollSteps else steps,
                        directTouch = value.optBoolean("window_touch", false),
                        phoneScreen = value.optBoolean("phone_screen", false),
                        notes = value.optBoolean("notes", false),
                        gamepads = value.optInt("gamepads", 1),
                        padMotion = value.optBoolean("gamepad_motion", false),
                    )
                }
                value.has("theme") -> onTheme(value.optJSONObject("theme"))
                value.has("notes") -> onNotes(value.optLong("notes"))
                value.has("rumble") -> value.optJSONArray("rumble")?.let { onRumble(it.optInt(3), it.optInt(0), it.optInt(1), it.optLong(2)) }
                value.has("pad_player") -> value.optJSONArray("pad_player")?.let { onPadPlayer(it.optInt(0), it.optInt(1)) }
                value.has("pong") -> {
                    val sentNs = value.optLong("pong", 0L)
                    if (sentNs != 0L) {
                        val arrivedNs = System.nanoTime()
                        pongWaiters.remove(sentNs)?.complete(arrivedNs)
                        lag.pong((arrivedNs - sentNs) / 1_000_000)
                    }
                }
                value.has("jff_pong") -> {
                    val sentNs = value.optLong("jff_pong", 0L)
                    val serverMs = if (value.has("jff_ms")) value.optDouble("jff_ms") else null
                    jffWaiters.remove(sentNs)?.complete(
                        JffPong(System.nanoTime(), serverMs, value.optString("failed").ifBlank { null }),
                    )
                }
                // a jfremote older than jff_ping: the test says so, the snackbar would repeat it ten times a second
                value.optString("error") == "Unknown command: jff_ping" -> {
                    for (key in jffWaiters.keys.toList()) {
                        jffWaiters.remove(key)?.complete(JffPong(System.nanoTime(), null, "jfremote has no jff_ping: update it"))
                    }
                }
                // a jfremote older than client_info: ignore silently instead of flashing a snackbar
                value.optString("error") == "Unknown command: client_info" -> Unit
                value.has("clipboard") -> clipboardWaiters.poll()?.complete(value.optString("clipboard"))
                value.has("error") -> {
                    val error = value.optString("error")
                    if (error.startsWith("Failed to read the clipboard") || error == "menu access is off for this device") {
                        clipboardWaiters.poll()?.complete(null)
                    }
                    if (error.startsWith("Failed to get cursor position")) cursorWaiters.poll()?.complete(null)
                    // an upload that someone is waiting for is answered there, not in a snackbar
                    val upload = error.startsWith("Failed to upload file") || error.startsWith("Invalid arguments for upload_file")
                    if (!(upload && uploadWaiters.poll()?.complete(UploadResult(false, error)) == true)) _events.tryEmit(error)
                }
                value.has("message") -> {
                    val message = value.optString("message")
                    val upload = message.startsWith("File uploaded successfully")
                    if (!(upload && uploadWaiters.poll()?.complete(UploadResult(true, message)) == true)) _events.tryEmit(message)
                }
            }
        }
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(this@RemoteClient) {
                if (gen != generation) return
                backoff = 1000
                _link.value = Link.Connected
            }
            // a ping a second: it queues behind the moves, so its round trip is the pointer's delay
            pinger?.cancel()
            pinger = scope.launch {
                while (true) {
                    delay(1000)
                    if (gen != generation) break
                    webSocket.send(JSONObject().put("command", "ping").put("args", JSONArray().put(System.nanoTime())).toString())
                }
            }
            webSocket.send("""{"command":"get_config_value"}""")
            sendClientInfo(webSocket)
            // the server holds the scale until this socket closes, then puts the monitors back
            val scale = settings.outputScale
            if (applyScale && scale in OUTPUT_SCALE_RANGE) {
                webSocket.send(
                    JSONObject().put("command", "set_output_scale").put("args", JSONArray().put(scale)).toString(),
                )
            }
            // the size the cursor gets while the pointer moves (the server keeps it, the PC's own setting otherwise)
            if (settings.cursorSize in CURSOR_SIZE_RANGE) {
                webSocket.send(
                    JSONObject().put("command", "set_cursor_size").put("args", JSONArray().put(settings.cursorSize)).toString(),
                )
            }
            // same for the panels: hidden until this socket closes, then the server brings them back
            if (applyScale && settings.hideLayers) {
                webSocket.send("""{"command":"set_hide_layers"}""")
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen == generation) handle(text)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            lost(gen, "Connection closed", retryable = true)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val tls = t is javax.net.ssl.SSLException
            // over Bluetooth a failed link to the PC arrives here as a broken TLS handshake: say why instead
            val linkError = if (settings.bluetooth) BluetoothBridge.lastError else null
            val reason = when {
                linkError != null -> linkError
                code == 401 -> "Unauthorized: pair this phone again"
                code == 403 -> "This phone can only view windows"
                code == 429 -> "Too many failed attempts: try again later"
                tls -> "The PC's certificate is not the one this phone was paired with: pair again"
                response != null -> "Server answered ${response.code}"
                else -> t.message ?: "Connection failed"
            }
            lost(gen, reason, retryable = linkError != null || (code != 401 && code != 403 && code != 429 && !tls))
        }
    }
}
