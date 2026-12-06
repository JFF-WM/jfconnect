package app.jfconnect

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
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
    lateinit var client: RemoteClient
        private set

    /** The window list with live thumbnails; only open while the windows screen is showing. */
    lateinit var windows: WindowStream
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

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        settings = MutableStateFlow(prefs.load())

        // the token only goes to the jfremote server, never to the image hosts the menu cards use
        plain = OkHttpClient.Builder().build()
        // the PC is reached over TLS pinned to the certificate from the pairing QR, nothing else is trusted
        http = pinnedClient(plain) { settings.value.pin }.newBuilder()
            .addInterceptor(Interceptor { chain ->
                val s = settings.value
                val request = chain.request()
                val ours = request.url.host == s.host && request.url.port == s.port
                if (ours && s.token.isNotBlank() && request.header("Authorization") == null) {
                    chain.proceed(request.newBuilder().header("Authorization", "Bearer ${s.token}").build())
                } else {
                    chain.proceed(request)
                }
            })
            .build()

        // /api/steam asks the Steam store once per game, so it can take a while
        api = Api(http.newBuilder().readTimeout(120, TimeUnit.SECONDS).build()) { settings.value }
        val sockets = http.newBuilder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
        client = RemoteClient(scope, sockets)
        windows = WindowStream(scope, sockets) { settings.value }
    }

    /** The plain client the pairing request starts from; it pins the QR's fingerprint itself. */
    fun pairingClient(): OkHttpClient = plain

    /** Remembers the air mouse switch (no reconnect, unlike [applySettings]). */
    fun setAirEnabled(on: Boolean) {
        val s = settings.value.copy(airEnabled = on)
        prefs.save(s)
        settings.value = s
    }

    fun applySettings(s: Settings) {
        prefs.save(s)
        settings.value = s
        client.start(s)
    }

    // the PC's own icons go through the pinned client, menu and Steam pictures through the normal one
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .callFactory(SplitCalls(http, plain) { url -> settings.value.let { url.host == it.host && url.port == it.port } })
        .components { add(SvgDecoder.Factory()) }
        .crossfade(true)
        .build()
}
