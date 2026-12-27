package app.jfconnect

import android.Manifest
import android.graphics.Color as AndroidColor
import android.app.AlertDialog
import android.content.Intent
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import android.os.Bundle
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Toast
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** A swipe over the whole of a captured touchpad, as a mouse would move, and as notches of the wheel. */
private const val TOUCHPAD_WIDTH = 1200f
private const val TOUCHPAD_NOTCHES = 20f

class MainActivity : ComponentActivity() {
    private val app get() = application as JfconnectApp

    /** By device id. */
    private val controllers = mutableMapOf<Int, Controller>()

    // Bluetooth needs the "Nearby devices" permission: asked once when the app opens with it as the connection
    private var askedBluetooth = false
    private val askBluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // it failed for want of the permission: try again now that the user decided
        if (granted) app.client.start(app.settings.value)
    }

    // Notifications to the PC: the permissions it cannot work without are asked every time the app opens
    private var askedPost = false
    private var askedBattery = false
    private var askingPost = false
    private var setupDialog: AlertDialog? = null
    private val askPostNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        askingPost = false
        // granted: on to the next step; denied: the dialog that sends the user to the app's settings
        setupNotifications()
    }

    /**
     * The forwarder is useless without two things, so the app asks for them at every start until they
     * are there: the app's own notifications (Android 13+ has a system dialog for it, and where that
     * does not show or was denied before, a dialog that opens the app's notification settings), and the
     * notification access (only the user can switch it on, so a dialog opens that screen). The dialogs
     * cannot be dismissed; the only other way out is switching the feature off, which is also what
     * Settings does. After those, running in the background is asked once per start (not required).
     */
    private fun setupNotifications() {
        val s = app.settings.value
        if (isFinishing || !s.forwardNotifications || askingPost || setupDialog?.isShowing == true) return
        val notificationsOn = NotificationManagerCompat.from(this).areNotificationsEnabled()
        if (notificationsOn) NotificationForwarder.refresh()
        if (!notificationsOn) {
            if (Build.VERSION.SDK_INT >= 33 && !askedPost) {
                askedPost = true
                askingPost = true
                askPostNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                requireSetting(
                    "Allow notifications",
                    "jfconnect needs to be allowed to show notifications: it shows one while it sends your " +
                        "phone's notifications to the PC. On the next screen turn notifications on.",
                ) {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName),
                    )
                }
            }
            return
        }
        if (!NotificationForwarder.accessGranted(this)) {
            requireSetting(
                "Notification access",
                "jfconnect needs notification access to read this phone's notifications and show them on your " +
                    "PC. Android needs you to switch it on yourself: on the next screen turn on jfconnect.",
            ) { NotificationForwarder.openAccessSettings(this) }
            return
        }
        NotificationForwarder.ensureBound(this)
        val power = getSystemService(PowerManager::class.java)
        if (!askedBattery && !power.isIgnoringBatteryOptimizations(packageName)) {
            askedBattery = true
            try {
                startActivity(
                    Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
                )
            } catch (e: Exception) {
                // no such screen on this phone: running in the background is only a help
            }
        }
    }

    /** A dialog that stays until the user opens the setting (or turns the feature off): onStart asks again when they come back. */
    private fun requireSetting(title: String, message: String, open: () -> Unit) {
        setupDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton("Open the setting") { _, _ -> open() }
            .setNegativeButton("Turn this feature off") { _, _ -> app.setForwardNotifications(false) }
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getSystemService(InputManager::class.java).registerInputDeviceListener(controllerGone, null)
        app.players.onJoin = { _, _ ->
            if (app.players.screen == null && app.players.controllers == 1) app.padUnused.tryEmit(Unit)
        }
        app.client.onPadPlayer = { player, onPc -> runOnUiThread { tellPlayer(player, onPc) } }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        setContent {
            val settings by app.settings.collectAsState()
            val pcTheme by app.pcTheme.collectAsState()
            val dark = isDarkTheme(settings.theme, pcTheme)
            // the clock and the battery have to be readable on the app's own background
            LaunchedEffect(dark) {
                val bars = if (dark) SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            JffTheme(dark, pcTheme) { Root(app) }
        }
        // the switch in Settings turned on while the app is open: ask for the permissions now, not at the next start
        lifecycleScope.launch {
            app.settings.map { it.forwardNotifications }.distinctUntilChanged().collect { on ->
                if (on && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) setupNotifications()
            }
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
        app.autoPlay.setForeground(true)
        setupNotifications()
    }

    override fun onStop() {
        super.onStop()
        setupDialog?.dismiss()
        app.autoPlay.setForeground(false)
        app.padMotion.stop()
        app.client.stop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // what is let go meanwhile is not heard: they start anew
        if (!app.gamingActive) controllers.clear()
        if (app.gamingActive) {
            if (event.device?.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC && !event.device.isVirtual) {
                if (gameKey(event)) return true
            }
            // the right button and the ones on its side are Back to Android, when nobody wants them
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        }
        if (app.gamingActive && isGamepadSource(event.source)) {
            val btn = mapGamepadButton(event.keyCode)
            if (btn != null || event.keyCode in Controller.KEYS) {
                if (event.repeatCount > 0) return true
                val down = event.action == KeyEvent.ACTION_DOWN
                val player = player(event, moved = !down) ?: return true
                if (btn != null) {
                    app.sendPad(player, "gamepad_button", btn, if (down) 1 else 0)
                } else {
                    sendAxes(player, controller(event.deviceId).key(event.keyCode, down))
                }
                return true
            }
        }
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

    /** Remembers how wide each new touch is, so view mode can tell a thin pen tip from a finger. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && app.players.screen == null) app.rumble.touched()
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val major = event.getTouchMajor(event.actionIndex)
            LastTouch.mm = if (major > 0f) major / resources.displayMetrics.density * 25.4f / 160f else 0f
        }
        return super.dispatchTouchEvent(event)
    }

    /** A key of a real keyboard, for the game. */
    private fun gameKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.keyCode == KeyEvent.KEYCODE_Z && event.isCtrlPressed && event.isAltPressed && event.isShiftPressed) {
            if (down && event.repeatCount == 0) app.mouseSwapped.value = !app.mouseSwapped.value
            return true
        }
        // the PC repeats a held key itself
        if (event.repeatCount > 0) return app.mouse.knows(event.keyCode)
        return app.mouse.key(event.keyCode, down)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && app.gamingActive) app.mouse.release()
    }

    /** Where a captured mouse's moves end up when no view takes them. */
    override fun dispatchTrackballEvent(event: MotionEvent): Boolean = capturedMouse(event) || super.dispatchTrackballEvent(event)

    private var padX = 0f
    private var padY = 0f
    private var flushing = false

    /** A mouse, or the touchpad of a keyboard, that the game has for itself: it says how it moved, not where it is. */
    fun capturedMouse(event: MotionEvent): Boolean {
        if (!app.gamingActive) return false
        val whose = app.players.whose(event.deviceId, event.device?.descriptor.orEmpty())
        if (whose != null && app.padMotion.touched(whose, event)) return true
        var dx = 0f
        var dy = 0f
        if (event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                for (i in 0 until event.historySize) {
                    dx += event.getHistoricalX(i)
                    dy += event.getHistoricalY(i)
                }
                dx += event.x
                dy += event.y
            }
        } else if (event.isFromSource(InputDevice.SOURCE_TOUCHPAD) && window.decorView.hasPointerCapture()) {
            val moved = event.actionMasked == MotionEvent.ACTION_MOVE
            val width = event.device?.getMotionRange(MotionEvent.AXIS_X)?.range?.takeIf { it > 0f } ?: 1000f
            if (moved && event.pointerCount == 1) {
                dx = (event.x - padX) / width * TOUCHPAD_WIDTH
                dy = (event.y - padY) / width * TOUCHPAD_WIDTH
            } else if (moved && event.pointerCount == 2) {
                app.mouse.scroll(0f, (padY - event.y) / width * TOUCHPAD_NOTCHES)
            }
            padX = event.x
            padY = event.y
        } else {
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            app.mouse.scroll(event.getAxisValue(MotionEvent.AXIS_HSCROLL), -event.getAxisValue(MotionEvent.AXIS_VSCROLL))
        }
        if (!app.mouse.turn(dx, dy) && !flushing) {
            flushing = true
            window.decorView.postDelayed({
                flushing = false
                app.mouse.flush()
            }, 4)
        }
        app.mouse.buttons(event.buttonState)
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_TOUCHPAD) && capturedMouse(event)) return true
        if (!app.gamingActive) controllers.clear()
        if (app.gamingActive &&
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            event.action == MotionEvent.ACTION_MOVE
        ) {
            fun stick(axis: Int): Int {
                val v = event.getAxisValue(axis)
                val clean = if (abs(v) < 0.08f) 0f else v.coerceIn(-1f, 1f)
                return (clean * 32767f).roundToInt()
            }
            fun trigger(primary: Int, fallback: Int): Int {
                val v = maxOf(event.getAxisValue(primary), event.getAxisValue(fallback)).coerceIn(0f, 1f)
                return (v * 255f).roundToInt()
            }
            val axes = intArrayOf(
                stick(MotionEvent.AXIS_X),
                stick(MotionEvent.AXIS_Y),
                stick(MotionEvent.AXIS_Z),
                stick(MotionEvent.AXIS_RZ),
                trigger(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE),
                trigger(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS),
                event.getAxisValue(MotionEvent.AXIS_HAT_X).roundToInt().coerceIn(-1, 1),
                event.getAxisValue(MotionEvent.AXIS_HAT_Y).roundToInt().coerceIn(-1, 1),
            )
            // half of the way is meant, less can be a worn stick
            val moved = axes.withIndex().none { (n, v) -> abs(v) > (if (n < 4) 16000 else if (n < 6) 127 else 0) }
            val player = player(event, moved) ?: return true
            sendAxes(player, controller(event.deviceId).moved(axes))
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun controller(device: Int) = controllers.getOrPut(device) { Controller() }

    private fun sendAxes(player: Int, axes: IntArray?) {
        if (axes != null) app.sendPad(player, "gamepad_state", *axes.toTypedArray())
    }

    private fun tellPlayer(player: Int, onPc: Int) {
        if (onPc == 0 || !app.gamingActive) return
        val device = app.players.device(player)
        val name = if (device == null) "On-screen pad" else InputDevice.getDevice(device)?.name ?: "Controller"
        val alone = device != null && app.players.screen != null && app.players.controllers == 1
        val hint = if (alone) "\nPlaying alone? Hide the pad" else ""
        Toast.makeText(applicationContext, "$name: player ${onPc + 1}$hint", if (alone) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    /** Whose controller an event is from, see [Players.of]. */
    private fun player(event: InputEvent, moved: Boolean): Int? {
        val device = event.device
        val whole = device?.hasKeys(KeyEvent.KEYCODE_BUTTON_A)?.first() == true
        val most = app.client.serverConfig.value.gamepads
        val player = app.players.of(event.deviceId, device?.descriptor.orEmpty(), whole, moved, most) ?: return null
        app.rumble.used(player, event.deviceId)
        if (whole) app.padMotion.use(player, device)
        return player
    }

    private val controllerGone = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = Unit
        override fun onInputDeviceChanged(deviceId: Int) = Unit

        /** What it held would stay held on the PC. */
        override fun onInputDeviceRemoved(deviceId: Int) {
            controllers.remove(deviceId)
            val player = app.players.at(deviceId) ?: return
            app.padMotion.stop(player)
            if (app.gamingActive) app.client.send("gamepad_reset", player)
        }
    }

    override fun onDestroy() {
        getSystemService(InputManager::class.java).unregisterInputDeviceListener(controllerGone)
        super.onDestroy()
    }

    private fun isGamepadSource(source: Int): Boolean =
        (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    private fun mapGamepadButton(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> "BTN_SOUTH"
        KeyEvent.KEYCODE_BUTTON_B -> "BTN_EAST"
        KeyEvent.KEYCODE_BUTTON_X -> "BTN_WEST"
        KeyEvent.KEYCODE_BUTTON_Y -> "BTN_NORTH"
        KeyEvent.KEYCODE_BUTTON_L1 -> "BTN_TL"
        KeyEvent.KEYCODE_BUTTON_R1 -> "BTN_TR"
        KeyEvent.KEYCODE_BUTTON_START -> "BTN_START"
        KeyEvent.KEYCODE_BUTTON_SELECT -> "BTN_SELECT"
        // what some controllers send for these two; Back would leave the game
        KeyEvent.KEYCODE_BACK -> "BTN_SELECT"
        KeyEvent.KEYCODE_MENU -> "BTN_START"
        KeyEvent.KEYCODE_BUTTON_MODE -> "BTN_MODE"
        KeyEvent.KEYCODE_BUTTON_THUMBL -> "BTN_THUMBL"
        KeyEvent.KEYCODE_BUTTON_THUMBR -> "BTN_THUMBR"
        else -> null
    }
}

@Composable
private fun Root(app: JfconnectApp) {
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val menuScope = rememberCoroutineScope()
    val start = if (app.settings.value.configured) "remote" else "settings"
    val settings by app.settings.collectAsState()
    val pcTheme by app.pcTheme.collectAsState()
    val backStack by nav.currentBackStackEntryAsState()
    val activeMode = when (val route = backStack?.destination?.route) {
        "remote" -> if (settings.airEnabled) "airmouse" else "touchpad"
        null -> if (start == "remote") (if (settings.airEnabled) "airmouse" else "touchpad") else start
        else -> route.substringBefore("/")
    }

    LaunchedEffect(activeMode) {
        app.client.updateMode(activeMode)
    }

    LaunchedEffect(Unit) {
        app.client.events.collectLatest { snackbar.showSnackbar(it) }
    }

    // a window marked "Auto" appeared on the PC: go straight to Gaming Mode, unless one is already open
    LaunchedEffect(Unit) {
        app.autoPlay.launches.collect { id ->
            val route = nav.currentDestination?.route.orEmpty()
            if (route.startsWith("game/") || route.startsWith("play/") || route.startsWith("view/") || route.startsWith("phone/")) return@collect
            nav.navigate("game/$id")
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        NavHost(nav, startDestination = start, modifier = Modifier.padding(padding)) {
            composable("remote") {
                RemoteScreen(
                    app,
                    onMenu = {
                        // the menu (apps, commands, clipboard...) stays closed until the PC allows it
                        // for this phone: a refusal shows a short message here instead of the screen
                        menuScope.launch {
                            try {
                                if (app.api.menuAllowed()) nav.navigate("menu")
                                else app.client.say("Menu is locked. Allow this phone on the PC (jfremote menu <device> on).")
                            } catch (e: Exception) {
                                app.client.say(e.message ?: "Could not check menu access")
                            }
                        }
                    },
                    onWindows = { nav.navigate("windows") },
                    onNotes = { nav.navigate("notes") },
                    onSettings = { nav.navigate("settings") },
                )
            }
            composable("notes") {
                NotesScreen(app, onBack = { nav.popBackStack() }, onOpen = { uid -> nav.navigate("note/${uid ?: "new"}") })
            }
            composable("note/{uid}") { entry ->
                NoteScreen(app, entry.arguments?.getString("uid")?.takeIf { it != "new" }, onBack = { nav.popBackStack() })
            }
            composable("windows") {
                WindowsScreen(
                    app,
                    onBack = { nav.popBackStack() },
                    onFocused = { nav.popBackStack() },
                    onPlay = { id -> nav.navigate("game/$id") },
                    onView = { id -> nav.navigate("view/$id") },
                    onPhone = { id -> nav.navigate("phone/$id") },
                )
            }
            composable(
                "phone/{windowId}",
                arguments = listOf(navArgument("windowId") { type = NavType.IntType }),
            ) { entry ->
                val windowId = entry.arguments?.getInt("windowId") ?: return@composable
                JffTheme(dark = true, pc = pcTheme) {
                    ViewModeScreen(app, windowId, ownScreen = true, onBack = { nav.popBackStack() })
                }
            }
            composable(
                "view/{windowId}",
                arguments = listOf(navArgument("windowId") { type = NavType.IntType }),
            ) { entry ->
                val windowId = entry.arguments?.getInt("windowId") ?: return@composable
                // drawn over a black screen, whatever the theme
                JffTheme(dark = true, pc = pcTheme) {
                    ViewModeScreen(
                        app = app,
                        windowId = windowId,
                        onBack = { nav.popBackStack() },
                    )
                }
            }
            composable(
                "game/{windowId}",
                arguments = listOf(navArgument("windowId") { type = NavType.IntType }),
            ) { entry ->
                val windowId = entry.arguments?.getInt("windowId") ?: return@composable
                JffTheme(dark = true, pc = pcTheme) {
                    GameScreen(
                        app = app,
                        windowId = windowId,
                        onBack = { nav.popBackStack() },
                    )
                }
            }
            composable("menu") {
                MenuScreen(
                    app,
                    onBack = { nav.popBackStack() },
                    onApps = { nav.navigate("apps") },
                    onGames = { nav.navigate("games") },
                    onCommands = { nav.navigate("commands") },
                    onMonitors = { nav.navigate("monitors") },
                    onClipboard = { nav.navigate("clipboard") },
                )
            }
            composable("apps") {
                AppsScreen(app, onBack = { nav.popBackStack() }, onLaunched = { nav.popBackStack("remote", false) })
            }
            composable("games") {
                GamesScreen(app, onBack = { nav.popBackStack() }, onPlay = { game -> nav.navigate("play/${game.id}") })
            }
            composable("play/{gameId}") { entry ->
                val gameId = entry.arguments?.getString("gameId") ?: return@composable
                JffTheme(dark = true, pc = pcTheme) {
                    // the game may end by itself just when Exit is tapped
                    GameScreen(app, windowId = null, gameId = gameId, onBack = { nav.popBackStack("games", false) })
                }
            }
            composable("commands") { CommandsScreen(app, onBack = { nav.popBackStack() }) }
            composable("monitors") { MonitorsScreen(app, onBack = { nav.popBackStack() }) }
            composable("clipboard") { ClipboardScreen(app, onBack = { nav.popBackStack() }) }
            composable("settings") {
                SettingsScreen(
                    app,
                    onDone = {
                        // first run has nothing to go back to
                        if (nav.previousBackStackEntry != null) nav.popBackStack()
                        else nav.navigate("remote") { popUpTo("settings") { inclusive = true } }
                    },
                    onConnectionTest = { nav.navigate("conntest") },
                )
            }
            composable("conntest") { ConnectionTestScreen(app, onBack = { nav.popBackStack() }) }
        }
    }
}