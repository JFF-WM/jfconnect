package app.jfconnect

import android.app.Application
import android.view.InputDevice
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Holds the one websocket client, the HTTP api and the settings for the whole process. */
class JfconnectApp : Application(), ImageLoaderFactory {
    private lateinit var prefs: Prefs
    private lateinit var http: OkHttpClient
    private lateinit var plain: OkHttpClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var settings: MutableStateFlow<Settings>
        private set
    lateinit var api: Api
        private set

    /** The `theme { }` block of the PC's jff config, null when it has none. */
    lateinit var pcTheme: MutableStateFlow<PcTheme?>
        private set
    lateinit var client: RemoteClient
        private set

    /** jfshell's notes, kept on this phone too. */
    lateinit var notes: NotesRepo
        private set

    /** The note that just went to the trash, while it can be taken back. */
    val trashedNote = MutableStateFlow<String?>(null)

    /** Tracks the outbound local IP, MAC address, and transport used to connect to the PC. */
    lateinit var connectionTracker: ConnectionTracker
        private set

    /** Carries the connection over Bluetooth when the settings say so. */
    lateinit var bridge: BluetoothBridge
        private set

    /** The window list with live thumbnails; only open while the windows screen is showing. */
    lateinit var windows: WindowStream
        private set

    /** Opens Gaming Mode by itself for the windows the user marked "Auto". */
    lateinit var autoPlay: AutoPlay
        private set

    /** Gaming Mode's picture: one window as H.264, decoded onto a surface. */
    lateinit var game: GameStream
        private set

    /** Gaming Mode's sound: the sound of the same window as raw PCM. */
    lateinit var audio: AudioStream
        private set
    lateinit var mouse: GameMouse
        private set

    /** The keyboard's shortcut: a mouse that turns the view points instead, and the other way round. */
    val mouseSwapped = MutableStateFlow(false)

    /** Gaming Mode's controllers: the first one used is the first player. */
    val players = Players { InputDevice.getDevice(it) != null }

    /** The first controller is used, and nobody has touched the on-screen pad. */
    val padUnused = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    fun sendPad(player: Int, command: String, vararg args: Any) {
        if (player == 0) client.send(command, *args) else client.send(command, *args, player)
    }

    /** The on-screen pad. Who uses it is a player of their own, from the first press on ([presses]). */
    fun sendScreenPad(presses: Boolean, command: String, vararg args: Any) {
        if (!presses && players.screen == null) return
        val player = players.useScreen(client.serverConfig.value.gamepads) ?: return
        rumble.screen(player)
        sendPad(player, command, *args)
    }

    /** It is put away: a controller that is left alone is the first player's then. */
    fun hideScreenPad() {
        val player = players.screen ?: return
        val alone = players.leaveScreen()
        client.send("gamepad_reset", player, 1)
        rumble.screen(null)
        if (alone != null) {
            padMotion.stop(alone)
            client.send("gamepad_reset", alone, 1)
        }
    }

    /** Gaming Mode's vibration. */
    lateinit var rumble: Rumble
        private set

    /** The players' gyro and touchpad. */
    val padMotion = ControllerMotion({ command, args -> client.send(command, *args) }) {
        settings.value.padMotion && client.serverConfig.value.padMotion
    }

    /** Casts the phone's screen to the PC as a window (see ScreenMirror). */
    lateinit var mirror: ScreenMirror
        private set

    /** True while the remote screen is showing: the phone's volume keys then control the PC. */
    @Volatile
    var volumeKeysActive = false

    /** True while the air mouse is on: the phone's volume keys then click (up = left, down = right). */
    @Volatile
    var airActive = false

    /** True while a window is being dragged (modifier + left button held on the PC): taps and volume clicks must not let go. */
    @Volatile
    var dragging = false

    /** True while Gaming Mode is open: physical gamepads attached to the phone forward to the PC. */
    @Volatile
    var gamingActive = false

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        settings = MutableStateFlow(prefs.load())
        pcTheme = MutableStateFlow(prefs.loadPcTheme())
        bridge = BluetoothBridge(this)
        useBridge(settings.value)
        connectionTracker = ConnectionTracker({ settings.value }) {
            if (::client.isInitialized) client.sendClientInfo()
        }

        // the token only goes to the jfremote server, never to the image hosts the menu cards use
        plain = OkHttpClient.Builder().build()
        // the PC is reached over TLS pinned to the certificate from the pairing QR, nothing else is trusted
        http = pinnedClient(plain) { settings.value.pin }.newBuilder()
            .eventListener(connectionTracker)
            .addInterceptor(Interceptor { chain ->
                val s = settings.value
                val request = chain.request()
                val ours = request.url.host == s.serverHost && request.url.port == s.serverPort
                if (ours) {
                    val info = connectionTracker.snapshot()
                    val mode = if (::client.isInitialized) client.currentMode else "remote"
                    val builder = request.newBuilder()
                        .header("X-Client-Mode", mode)
                        .header("X-Client-Transport", info.transport)
                    if (info.clientIp.isNotEmpty()) builder.header("X-Client-IP", info.clientIp)
                    if (!info.macAddress.isNullOrEmpty()) builder.header("X-Client-Mac", info.macAddress)
                    if (s.token.isNotBlank() && request.header("Authorization") == null) {
                        builder.header("Authorization", "Bearer ${s.token}")
                    }
                    chain.proceed(builder.build())
                } else {
                    chain.proceed(request)
                }
            })
            .build()

        // /api/games reads every store of the PC, on a slow disk that can take a while
        api = Api(http.newBuilder().readTimeout(120, TimeUnit.SECONDS).build()) { settings.value }
        val sockets = http.newBuilder().socketFactory(NoDelayFactory()).pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
        client = RemoteClient(scope, sockets, connectionTracker) { phoneName(this) }
        client.onTheme = { json ->
            prefs.savePcTheme(json)
            pcTheme.value = json?.let(PcTheme::parse)
        }
        notes = NotesRepo(scope, filesDir, api::syncNotes)
        notes.open(settings.value.pin)
        client.onNotes = notes::onPcChange
        rumble = Rumble(this)
        client.onRumble = { player, strong, weak, ms ->
            if (gamingActive && settings.value.rumble) rumble.play(player, strong, weak, ms)
        }
        windows = WindowStream(scope, sockets) { settings.value }
        // its own socket: the windows screen opens and closes `windows` at will
        autoPlay = AutoPlay(scope, WindowStream(scope, sockets) { settings.value }, settings, prefs)
        game = GameStream(scope, sockets, { settings.value }, { hdrPeak(this) })
        audio = AudioStream(scope, sockets) { settings.value }
        mouse = GameMouse({ command, args -> client.send(command, *args) })
        mirror = ScreenMirror(this, sockets) { settings.value }

        // Wi-Fi power save off while the PC is connected (pointer lag experiment, see LowLatency.kt)
        val wifi = WifiLatencyLock(this)
        scope.launch { client.link.collect { wifi.set(it is Link.Connected) } }
        // what was written without the PC
        scope.launch {
            client.link.collect { if (it is Link.Connected && notes.state.value.waiting > 0) notes.syncSoon(0) }
        }
    }

    /** The plain client the pairing request starts from; it pins the QR's fingerprint itself. */
    fun pairingClient(): OkHttpClient = plain

    /** Remembers the air mouse switch (no reconnect, unlike [applySettings]). */
    fun setAirEnabled(on: Boolean) {
        val s = settings.value.copy(airEnabled = on)
        prefs.save(s)
        settings.value = s
    }

    /** The theme choice of the settings screen: applies at once, no reconnect. */
    fun setTheme(theme: String) {
        val s = settings.value.copy(theme = theme)
        prefs.save(s)
        settings.value = s
    }

    fun isPhoneGame(appId: String): Boolean = appId in prefs.loadPhoneGames()

    /** Remembers Gaming Mode's screen button for this game. */
    fun setPhoneGame(appId: String, on: Boolean) {
        val games = prefs.loadPhoneGames()
        prefs.savePhoneGames(if (on) games + appId else games - appId)
    }

    /** Remembers Gaming Mode's stats button. */
    fun setGameStats(on: Boolean) {
        val s = settings.value.copy(gameStats = on)
        prefs.save(s)
        settings.value = s
    }

    /** Remembers View mode's touch button (no reconnect, unlike [applySettings]). */
    fun setViewDirectTouch(on: Boolean) {
        val s = settings.value.copy(viewDirectTouch = on)
        prefs.save(s)
        settings.value = s
    }

    /** The notification switch of the settings screen: applies at once, no reconnect. */
    fun setForwardNotifications(on: Boolean) {
        val s = settings.value.copy(forwardNotifications = on)
        prefs.save(s)
        settings.value = s
    }

    fun applySettings(s: Settings) {
        prefs.save(s)
        settings.value = s
        useBridge(s)
        notes.open(s.pin)
        connectionTracker.refreshFromSettings()
        client.start(s)
    }

    private fun useBridge(s: Settings) = bridge.use(if (s.bluetooth) s.btAddress else null)

    // the PC's own icons go through the pinned client, menu icons and game covers through the normal one
    // image hosts such as Wikimedia refuse OkHttp's default User-Agent with a 403, so the menu icons
    // (and covers) are asked for with a descriptive one
    private fun imageHostClient(): OkHttpClient = plain.newBuilder()
        .addInterceptor(Interceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", "jfconnect/1.0 (Android)").build())
        })
        .build()

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .callFactory(SplitCalls(http, imageHostClient()) { url -> settings.value.let { url.host == it.serverHost && url.port == it.serverPort } })
        .components { add(SvgDecoder.Factory()) }
        .crossfade(true)
        .build()
}
