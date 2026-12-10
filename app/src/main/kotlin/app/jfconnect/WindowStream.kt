package app.jfconnect

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A window on the PC, as the server lists it. */
data class WindowEntry(
    val id: Int,
    val appId: String,
    val title: String,
    val focused: Boolean,
    val minimized: Boolean,
    val output: String?,
    val workspace: Int?,
    /** A private app's window: the server sends no title and no picture. */
    val private: Boolean = false,
)

/**
 * The /ws/windows websocket of the jfremote server: the window list and a thumbnail of each
 * window on screen, live or (with `once`) drawn a single time.
 *
 * The server only draws thumbnails while this socket is open, so [open] when the window screen
 * appears and [close] when it goes: nothing is asked of jff in between. Reconnects by itself
 * (2 s apart) while open.
 */
class WindowStream(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val settings: () -> Settings,
) {
    private val _link = MutableStateFlow<Link>(Link.Disconnected)
    val link: StateFlow<Link> = _link.asStateFlow()

    private val _windows = MutableStateFlow<List<WindowEntry>>(emptyList())
    val windows: StateFlow<List<WindowEntry>> = _windows.asStateFlow()

    /** The newest picture of each window, by window id. */
    private val _frames = MutableStateFlow<Map<Int, ImageBitmap>>(emptyMap())
    val frames: StateFlow<Map<Int, ImageBitmap>> = _frames.asStateFlow()

    /** What jff said when it could not list the windows, null while all is well. */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private var socket: WebSocket? = null
    private var generation = 0
    private var wanted = false
    private data class Params(val w: Int, val h: Int, val fps: Int, val once: Boolean)

    private var params: Params? = null
    private var visible: List<Int>? = null
    private var retry: Job? = null
    private var owner: Any? = null

    /**
     * Starts the stream: pictures that fit [boxW] x [boxH] pixels, at most [fps] a second for each
     * window on screen, or with [once] a single picture of each (a live picture of every window
     * is heavy for jff: use it only where the picture is what the user came for). Does nothing
     * when it already runs with the same numbers.
     */
    @Synchronized
    fun open(boxW: Int, boxH: Int, fps: Int, owner: Any? = null, once: Boolean = false) {
        val wantedParams = Params(boxW, boxH, fps, once)
        this.owner = owner
        if (wanted && params == wantedParams && socket != null) return
        wanted = true
        params = wantedParams
        retry?.cancel()
        connect()
    }

    @Synchronized
    fun close(owner: Any? = null) {
        if (owner != null && this.owner != owner) return
        this.owner = null
        wanted = false
        retry?.cancel()
        generation++
        socket?.close(1000, null)
        socket = null
        // `visible` stays: the screen only reports it when it changes, and a reopen has to say it again
        _link.value = Link.Disconnected
        _windows.value = emptyList()
        _frames.value = emptyMap()
        _error.value = null
    }

    /** Tells the server which windows are on screen: the others are not drawn. */
    @Synchronized
    fun setVisible(ids: List<Int>, owner: Any? = null) {
        if (owner != null && this.owner != owner) return
        visible = ids
        sendVisible()
    }

    private fun sendVisible() {
        val ids = visible ?: return
        socket?.send(JSONObject().put("visible", JSONArray(ids)).toString())
    }

    private fun connect() {
        generation++
        socket?.cancel()
        socket = null
        val s = settings()
        val (w, h, fps, once) = params ?: return
        if (!s.configured) {
            _link.value = Link.Disconnected
            return
        }
        _link.value = Link.Connecting
        try {
            val request = Request.Builder()
                .url(s.wsUrl("/ws/windows?w=$w&h=$h&fps=$fps" + if (once) "&once=1" else ""))
                .apply { if (s.token.isNotBlank()) header("Authorization", "Bearer ${s.token}") }
                .build()
            socket = http.newWebSocket(request, Listener(generation))
        } catch (e: IllegalArgumentException) {
            _link.value = Link.Failed("Invalid address")
        }
    }

    @Synchronized
    private fun lost(gen: Int, reason: String, retryable: Boolean) {
        if (gen != generation) return
        socket = null
        _link.value = Link.Failed(reason)
        if (wanted && retryable) {
            retry = scope.launch {
                delay(2000)
                synchronized(this@WindowStream) { if (wanted && socket == null) connect() }
            }
        }
    }

    private fun handleText(text: String) {
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return
        }
        json.optJSONArray("windows")?.let { array ->
            val list = List(array.length()) { i ->
                val w = array.getJSONObject(i)
                WindowEntry(
                    id = w.getInt("id"),
                    appId = w.optString("app_id"),
                    title = w.optString("title"),
                    focused = w.optBoolean("focused"),
                    minimized = w.optBoolean("minimized"),
                    output = if (w.isNull("output")) null else w.optString("output"),
                    workspace = if (w.isNull("workspace")) null else w.optInt("workspace"),
                    private = w.optBoolean("private"),
                )
            }
            _error.value = null
            _windows.value = list
            // a window that is gone takes its picture with it
            val alive = list.filterNot { it.private }.mapTo(HashSet()) { it.id }
            _frames.update { old -> old.filterKeys { it in alive } }
        }
        if (json.has("error")) _error.value = json.optString("error")
    }

    /** 4 bytes window id (big endian), then the picture (JPEG, or PNG when the server could not make a JPEG). */
    private fun handleFrame(bytes: ByteString) {
        val raw = bytes.toByteArray()
        if (raw.size <= 4) return
        val id = ((raw[0].toInt() and 0xff) shl 24) or ((raw[1].toInt() and 0xff) shl 16) or
                ((raw[2].toInt() and 0xff) shl 8) or (raw[3].toInt() and 0xff)
        val bitmap = BitmapFactory.decodeByteArray(raw, 4, raw.size - 4) ?: return
        _frames.update { it + (id to bitmap.asImageBitmap()) }
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(this@WindowStream) {
                if (gen != generation) return
                _link.value = Link.Connected
                sendVisible() // after a reconnect the server starts from "everything"
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen == generation) handleText(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (gen == generation) handleFrame(bytes)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            lost(gen, "Connection closed", retryable = true)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val tls = t is javax.net.ssl.SSLException
            // over Bluetooth a failed link to the PC arrives here as a broken TLS handshake: say why instead
            val linkError = if (settings().bluetooth) BluetoothBridge.lastError else null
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