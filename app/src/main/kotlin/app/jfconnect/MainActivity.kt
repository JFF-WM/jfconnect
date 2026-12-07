package app.jfconnect

import android.Manifest
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.collectLatest

private val Cream = Color(0xFFEBDBB2)
private val Dark = Color(0xFF1D2021)

private val Colors = darkColorScheme(
    primary = Color(0xFF458588),
    onPrimary = Cream,
    secondary = Cream,
    onSecondary = Dark,
    background = Dark,
    onBackground = Cream,
    surface = Color(0xFF282828),
    onSurface = Cream,
    surfaceVariant = Color(0xFF333130),
    onSurfaceVariant = Cream,
)

class MainActivity : ComponentActivity() {
    private val app get() = application as JfconnectApp

    // Bluetooth needs the "Nearby devices" permission: asked once when the app opens with it as the connection
    private var askedBluetooth = false
    private val askBluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // it failed for want of the permission: try again now that the user decided
        if (granted) app.client.start(app.settings.value)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        setContent {
            MaterialTheme(colorScheme = Colors) { Root(app) }
        }
    }

    // a phone in your hand is a fine remote: connect while visible, drop the socket in the background
    override fun onStart() {
        super.onStart()
        val s = app.settings.value
        if (s.bluetooth && s.configured && !askedBluetooth && !BluetoothBridge.hasPermission(this) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        ) {
            askedBluetooth = true
            askBluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
        app.client.start(s)
    }

    override fun onStop() {
        super.onStop()
        app.client.stop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isVolume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (isVolume && app.airActive && !app.dragging) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val button = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) "BTN_LEFT" else "BTN_RIGHT"
                app.client.send("click_button", button, "full")
            }
            return true
        }
        val volume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (volume && app.volumeKeysActive && app.settings.value.volumeKeys) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                app.client.send(if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) "volup" else "voldown")
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
private fun Root(app: JfconnectApp) {
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val start = if (app.settings.value.configured) "remote" else "settings"

    LaunchedEffect(Unit) {
        app.client.events.collectLatest { snackbar.showSnackbar(it) }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        NavHost(nav, startDestination = start, modifier = Modifier.padding(padding)) {
            composable("remote") {
                RemoteScreen(
                    app,
                    onMenu = { nav.navigate("menu") },
                    onWindows = { nav.navigate("windows") },
                    onSettings = { nav.navigate("settings") },
                )
            }
            composable("windows") {
                WindowsScreen(app, onBack = { nav.popBackStack() }, onFocused = { nav.popBackStack() })
            }
            composable("menu") {
                MenuScreen(
                    app,
                    onBack = { nav.popBackStack() },
                    onApps = { nav.navigate("apps") },
                    onSteam = { nav.navigate("steam") },
                    onCommands = { nav.navigate("commands") },
                    onMonitors = { nav.navigate("monitors") },
                    onClipboard = { nav.navigate("clipboard") },
                )
            }
            composable("apps") {
                AppsScreen(app, onBack = { nav.popBackStack() }, onLaunched = { nav.popBackStack("remote", false) })
            }
            composable("steam") { SteamScreen(app, onBack = { nav.popBackStack() }) }
            composable("commands") { CommandsScreen(app, onBack = { nav.popBackStack() }) }
            composable("monitors") { MonitorsScreen(app, onBack = { nav.popBackStack() }) }
            composable("clipboard") { ClipboardScreen(app, onBack = { nav.popBackStack() }) }
            composable("settings") {
                SettingsScreen(app, onDone = {
                    // first run has nothing to go back to
                    if (nav.previousBackStackEntry != null) nav.popBackStack()
                    else nav.navigate("remote") { popUpTo("settings") { inclusive = true } }
                })
            }
        }
    }
}
