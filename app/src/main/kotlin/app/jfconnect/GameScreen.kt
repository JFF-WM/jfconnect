package app.jfconnect

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

/** Plays the window [windowId], or the game [gameId] of the library, which the PC starts. */
@Composable
fun GameScreen(app: JfconnectApp, windowId: Int?, gameId: String? = null, onBack: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val game by app.game.state.collectAsState()
    val picture = remember { gamePicture(app.settings.value, realScreen(context), screenRates(context)) }
    val front by app.game.window.collectAsState()
    val shown = windowId ?: front
    val muted by app.audio.muted.collectAsState()
    val audioError by app.audio.error.collectAsState()
    val frames by app.windows.frames.collectAsState()
    var showControls by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { app.padUnused.collect { showControls = false } }
    // what touching the picture does: move the gamepad's sticks, turn the camera (relative mouse motion,
    // what a game that locks the pointer understands), put the PC's pointer where the finger is (menus),
    // put the fingers themselves on the window, or nothing
    var touchMode by remember { mutableStateOf(if (gameId != null) TouchMode.Pointer else TouchMode.Sticks) }
    // the sticks belong to the pad on the screen
    val touch = if (touchMode == TouchMode.Sticks && !showControls) TouchMode.Camera else touchMode
    val serverConfig by app.client.serverConfig.collectAsState()
    var showStats by remember { mutableStateOf(app.settings.value.gameStats) }
    // the top bar folded into a handle in the corner
    var barHidden by remember { mutableStateOf(false) }
    var askClose by remember { mutableStateOf(false) }
    var closed by remember { mutableStateOf(false) }
    // a jfremote without /ws/game still shows the window, as pictures. Sticky: taking the surface
    // away stops the stream, and that must not bring the surface (and the 404) back.
    var fallback by remember { mutableStateOf(false) }
    LaunchedEffect(game) {
        if (game is GameState.Unsupported && windowId != null) fallback = true
        if (game is GameState.Ended) onBack()
    }

    var surface by remember { mutableStateOf<Surface?>(null) }
    // Android gives the same Surface object again after the app was in the background
    var surfaceCount by remember { mutableStateOf(0) }
    var appId by remember { mutableStateOf<String?>(null) }
    // the game leaves the PC's monitor for one of its own, the size of this phone; null until known
    var ownScreen by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(windowId) {
        if (windowId == null) return@LaunchedEffect
        appId = try {
            app.api.windowAppId(windowId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        ownScreen = app.client.serverConfig.value.phoneScreen && appId?.let(app::isPhoneGame) == true
    }
    LaunchedEffect(surface, surfaceCount, ownScreen) {
        val target = surface ?: return@LaunchedEffect
        if (gameId != null) {
            app.game.play(gameId, target, picture, freeze = app.settings.value.freezeOnLeave)
            return@LaunchedEffect
        }
        val own = ownScreen ?: return@LaunchedEffect
        if (windowId == null) return@LaunchedEffect
        if (own) {
            app.game.start(windowId, target, picture, phoneScale = 1f, phoneFull = true)
        } else {
            app.game.start(windowId, target, picture)
        }
    }

    // Lock landscape + immersive fullscreen while Gaming Mode is open
    DisposableEffect(windowId, gameId) {
        val activity = context as? Activity
        val prevOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        activity?.window?.let { win ->
            WindowCompat.getInsetsController(win, view).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
            if (picture.fps > 60) win.attributes = win.attributes.apply { preferredRefreshRate = picture.fps.toFloat() }
        }
        app.gamingActive = true
        // a controller or a long cutscene leaves the screen untouched
        view.keepScreenOn = true

        onDispose {
            app.gamingActive = false
            app.mouse.release()
            app.mouseSwapped.value = false
            view.keepScreenOn = false
            app.rumble.stop()
            app.padMotion.stop()
            app.players.clear()
            if (gameId != null) app.game.leave() else app.game.stop()
            app.audio.stop()
            app.client.send("gamepad_reset")
            // before the freeze: a frozen game does not follow
            if (ownScreen == true) app.client.send("phone_screen_end")
            // the game stops using the CPU, GPU and sound while nobody plays it. Playing it again
            // thaws it: the `focus` below makes jff thaw a frozen window first.
            if (windowId != null && !closed && app.settings.value.freezeOnLeave) app.client.send("window_freeze", windowId, true)
            activity?.requestedOrientation = prevOrientation
            activity?.window?.let { win ->
                WindowCompat.getInsetsController(win, view).show(WindowInsetsCompat.Type.systemBars())
                if (picture.fps > 60) win.attributes = win.attributes.apply { preferredRefreshRate = 0f }
            }
        }
    }

    // a launcher and its game are two windows
    LaunchedEffect(shown) { if (shown != null) app.audio.start(shown) else app.audio.stop() }

    // The JPEG pictures only run when the H.264 stream is not there
    DisposableEffect(fallback) {
        if (fallback) {
            app.windows.open(boxW = 1280, boxH = 720, fps = 30, owner = "game")
            app.windows.setVisible(listOfNotNull(windowId), owner = "game")
        }
        onDispose { if (fallback) app.windows.close(owner = "game") }
    }

    // Focus the game window on the PC when entering Gaming Mode (on its own screen jfremote does it)
    LaunchedEffect(windowId, ownScreen) {
        if (windowId != null && ownScreen == false) runCatching { app.api.focusWindow(windowId) }
    }

    // the picture is letterboxed inside the screen: a touch maps onto the picture, not the screen
    val aspect = if (fallback) {
        windowId?.let { frames[it] }?.let { it.width.toFloat() / it.height }
    } else {
        (game as? GameState.Playing)?.takeIf { it.height > 0 }?.let { it.width.toFloat() / it.height }
    }

    // A mouse points, like it does everywhere, until the game takes hold of the PC's pointer: then its
    // moves are all that counts, and Android shows no pointer. An older jff does not say, "Touch:
    // camera" stands in for it. The keyboard's Ctrl+Alt+Shift+Z swaps the two.
    val gameHolds by app.game.pointerLocked.collectAsState()
    val swapped by app.mouseSwapped.collectAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    // a controller's touchpad is a mouse to Android too, unless captured
    val padTouch by app.padMotion.touchpad.collectAsState()
    val capture = (gameHolds ?: (touch == TouchMode.Camera)) != swapped || padTouch && !mouseConnected()
    DisposableEffect(capture, focused) {
        if (capture && focused) {
            view.setOnCapturedPointerListener { _, event -> (context as? MainActivity)?.capturedMouse(event) == true }
            view.requestPointerCapture()
        }
        onDispose {
            view.releasePointerCapture()
            view.setOnCapturedPointerListener(null)
        }
    }
    // The video has no cursor: this phone draws the PC's, at once, where the finger or the mouse is
    val cursor by app.game.cursor.collectAsState()
    val icon = remember(cursor) { mouseIcon(context, cursor) }
    var fingerAt by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(Unit) {
        snapshotFlow { fingerAt }.collectLatest {
            if (it == null) return@collectLatest
            delay(CURSOR_STAYS_MS)
            fingerAt = null
        }
    }
    val mouseWindow by rememberUpdatedState(shown)
    val mouseAspect by rememberUpdatedState(aspect)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerHoverIcon(icon)
            .pointerInput(Unit) {
                watchMouse(app.mouse, { mouseAspect }) { x, y ->
                    mouseWindow?.let { app.client.send("window_pointer", it, x, y) }
                }
            },
    ) {
        if (!fallback) {
            val playing = game as? GameState.Playing
            // the surface keeps the window's shape: bars instead of a stretched picture
            AndroidView(
                modifier = Modifier
                    .align(Alignment.Center)
                    .then(
                        if (playing != null && playing.height > 0) {
                            Modifier.aspectRatio(playing.width.toFloat() / playing.height)
                        } else {
                            Modifier.fillMaxSize()
                        },
                    ),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                surface = holder.surface
                                surfaceCount++
                            }

                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                surface = null
                                app.game.stop()
                            }
                        })
                    }
                },
            )
            when (val state = game) {
                is GameState.Failed -> Text(
                    text = state.reason,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
                is GameState.Playing -> {}
                is GameState.Waiting -> Column(
                    // over the last picture of the window that closed
                    modifier = Modifier.fillMaxSize().background(Color.Black),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Text("Starting ${state.name}", color = MaterialTheme.colorScheme.onBackground)
                }
                is GameState.Unsupported -> Text(
                    text = "Update jfremote on the PC to play from the library",
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.align(Alignment.Center),
                )
                else -> Text(
                    text = "Waiting for window stream...",
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        } else {
            val link by app.windows.link.collectAsState()
            val error by app.windows.error.collectAsState()
            val frame = windowId?.let { frames[it] }
            if (frame != null) {
                Image(
                    bitmap = frame,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
                val problem = error ?: (link as? Link.Failed)?.reason
                if (problem != null) {
                    Text(
                        text = problem,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 64.dp)
                            .background(Color.Black.copy(alpha = 0.7f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            } else {
                val status = error ?: (link as? Link.Failed)?.reason ?: "Waiting for window stream..."
                Text(
                    text = status,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }

        // Touch layer over the picture: drawn before the pad and the top bar, so those get their
        // touches first and everything else on screen reaches the PC's pointer.
        if (touch == TouchMode.Camera) {
            val settings by app.settings.collectAsState()
            CameraTouchLayer(app.client, settings.cameraSensitivity, Modifier.fillMaxSize())
        } else if (touch != TouchMode.Off && touch != TouchMode.Sticks && shown != null) {
            if (touch == TouchMode.Direct && serverConfig.directTouch) {
                DirectTouchLayer(app.client, shown, aspect, Modifier.fillMaxSize(), mouseToo = false)
            } else {
                WindowTouchLayer(app.client, shown, aspect, Modifier.fillMaxSize(), onPoint = { fingerAt = it })
                cursor?.takeIf { gameHolds != true }?.let { CursorLayer(it, { fingerAt }, Modifier.fillMaxSize()) }
            }
        }

        // Top-center floating bar: toggle on-screen controls or exit
        CollapsibleOverlayBar(
            collapsed = barHidden,
            onCollapsedChange = { barHidden = it },
        ) {
            TextButton(onClick = { app.audio.setMuted(!muted) }) {
                Text(if (muted) "Sound off" else "Sound on", color = if (audioError != null && !muted) MaterialTheme.colorScheme.error else Color.White)
            }
            TextButton(onClick = { touchMode = touch.next(serverConfig.directTouch, showControls) }) {
                Text(touch.label, color = Color.White)
            }
            val own = ownScreen
            if (serverConfig.phoneScreen && own != null && !fallback) {
                TextButton(onClick = {
                    if (own) {
                        app.game.stop()
                        app.client.send("phone_screen_end")
                    }
                    ownScreen = !own
                    appId?.let { app.setPhoneGame(it, !own) }
                }) {
                    Text(if (own) "Screen: phone" else "Screen: PC", color = Color.White)
                }
            }
            TextButton(onClick = {
                showControls = !showControls
                if (!showControls) app.hideScreenPad()
            }) {
                Text(if (showControls) "Hide Pad" else "Show Pad", color = Color.White)
            }
            if (!fallback) TextButton(onClick = {
                showStats = !showStats
                app.setGameStats(showStats)
            }) {
                Text(if (showStats) "Hide stats" else "Stats", color = Color.White)
            }
            TextButton(onClick = { askClose = true }) {
                Text("Close game", color = Color.White)
            }
            TextButton(onClick = onBack) {
                Text("Exit", color = Color.White)
            }
        }

        if (showControls) GamePad(app, floating = touch == TouchMode.Sticks)

        if (askClose) {
            CloseGame(
                name = null,
                close = { force -> if (gameId != null) app.api.closeGame(gameId, force) else app.api.closeWindow(windowId ?: 0, force) },
                onClosed = {
                    closed = true
                    onBack()
                },
                onDismiss = { askClose = false },
            )
        }

        // between the shoulder buttons, under the bar
        if (showStats && !fallback) {
            StatsOverlay(app, Modifier.align(Alignment.TopCenter).padding(top = if (barHidden) 6.dp else 64.dp))
        }
    }
}

/** What the stream does, read once a second. It takes no touches. */
@Composable
private fun StatsOverlay(app: JfconnectApp, modifier: Modifier) {
    val view = LocalView.current
    var lines by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(Unit) {
        app.game.stats.take()
        app.audio.takeReceived()
        var asked = System.nanoTime()
        while (true) {
            delay(1000)
            val ping = app.client.ping(timeoutMs = 1000)
            val seconds = (System.nanoTime() - asked) / 1e9
            asked = System.nanoTime()
            val playing = app.game.state.value as? GameState.Playing
            lines = statsLines(
                kind = app.game.kind,
                size = playing?.let { it.width to it.height },
                reading = app.game.stats.take(),
                pingMs = ping,
                screenHz = view.display?.refreshRate ?: 0f,
                sound = app.audio.kind,
                soundKbps = (app.audio.takeReceived() * 8 / 1000 / seconds).toInt(),
                way = app.game.way(),
            )
        }
    }
    if (lines.isEmpty()) return
    Text(
        text = lines.joinToString("\n"),
        color = Color.White,
        style = MaterialTheme.typography.labelMedium,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

private enum class TouchMode(val label: String) {
    Camera("Touch: camera"),
    Pointer("Touch: pointer"),
    Sticks("Touch: sticks"),
    Direct("Touch: direct"),
    Off("Touch: off");

    /** [direct]: whether the PC can take the fingers as touches. [pad]: whether the gamepad is shown. */
    fun next(direct: Boolean, pad: Boolean): TouchMode {
        val modes = values().filter { (it != Direct || direct) && (it != Sticks || pad) }
        return modes[(modes.indexOf(this) + 1) % modes.size]
    }
}

private const val LOOK_SEND_GAP_MS = 8L

/** The cursor stays this long where the finger left it. */
private const val CURSOR_STAYS_MS = 3000L

/**
 * Camera: dragging a finger turns the view like a mouse would (`mouse_rel`, relative motion), and a
 * tap is a left click, two fingers tapped a right click (aim). The pointer is never put anywhere,
 * so a game that locks it does not see jumps.
 */
@Composable
private fun CameraTouchLayer(client: RemoteClient, sensitivity: Float, modifier: Modifier = Modifier) {
    // read when the finger moves, so the setting applies without restarting the gesture
    val sens by androidx.compose.runtime.rememberUpdatedState(sensitivity)
    Box(
        modifier.pointerInput(Unit) {
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                if (first.type == PointerType.Mouse) return@awaitEachGesture
                val startTime = first.uptimeMillis
                var endTime = startTime
                var maxFingers = 1
                var travelled = 0f
                var accX = 0f
                var accY = 0f
                var lastSend = startTime
                do {
                    val event = awaitPointerEvent()
                    val down = event.changes.filter { it.pressed }
                    endTime = event.changes.maxOf { it.uptimeMillis }
                    if (down.size > maxFingers) maxFingers = down.size
                    if (down.size == 1 && maxFingers == 1) {
                        // the first finger turns the view, a second finger would be a click, not a turn
                        val c = down[0]
                        val d = c.position - c.previousPosition
                        travelled += d.getDistance()
                        accX += d.x * sens
                        accY += d.y * sens
                    } else {
                        travelled += (down.firstOrNull()?.let { (it.position - it.previousPosition).getDistance() } ?: 0f)
                    }
                    if (endTime - lastSend >= LOOK_SEND_GAP_MS) {
                        val dx = accX.toInt()
                        val dy = accY.toInt()
                        if (dx != 0 || dy != 0) {
                            accX -= dx
                            accY -= dy
                            client.send("mouse_rel", dx, dy)
                        }
                        lastSend = endTime
                    }
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })

                val dx = accX.toInt()
                val dy = accY.toInt()
                if (dx != 0 || dy != 0) client.send("mouse_rel", dx, dy)

                val tap = endTime - startTime < TOUCH_CLICK_MS && travelled < slop
                if (tap) {
                    val button = if (maxFingers >= 2) "BTN_RIGHT" else "BTN_LEFT"
                    // a real mouse button (uinput), not jff's click: it must reach a game that locks the pointer
                    client.send("click_button", button, "press")
                    client.send("click_button", button, "release")
                }
            }
        },
    )
}

private const val TOUCH_CLICK_MS = 200L
private const val TOUCH_SCROLL_DP_PER_NOTCH = 10f
private const val TOUCH_SEND_GAP_MS = 10L

/** Touch maps onto the viewed window at the same spot (`window_pointer`), tap clicks, two fingers scroll, two-finger tap right-clicks. */
@Composable
private fun WindowTouchLayer(
    client: RemoteClient,
    windowId: Int,
    pictureAspect: Float?,
    modifier: Modifier = Modifier,
    onPoint: (Offset) -> Unit = {},
) {
    val cfg by client.serverConfig.collectAsState()
    val scrollSteps by androidx.compose.runtime.rememberUpdatedState(cfg.scrollSteps)
    val aspect by androidx.compose.runtime.rememberUpdatedState(pictureAspect)
    val id by androidx.compose.runtime.rememberUpdatedState(windowId)
    Box(
        modifier.pointerInput(Unit) {
            val density = this.density
            val slop = viewConfiguration.touchSlop

            /** The cursor to where [at] is on the picture, 0 to 1 both ways. */
            fun show(at: Offset): Offset? {
                val picture = fittedPicture(size.width.toFloat(), size.height.toFloat(), aspect)
                if (picture.width <= 0f || picture.height <= 0f) return null
                val fx = ((at.x - picture.left) / picture.width).coerceIn(0f, 1f)
                val fy = ((at.y - picture.top) / picture.height).coerceIn(0f, 1f)
                onPoint(Offset(picture.left + fx * picture.width, picture.top + fy * picture.height))
                return Offset(fx, fy)
            }

            /** The PC's pointer as well. */
            fun point(at: Offset) {
                val (fx, fy) = show(at) ?: return
                client.send("window_pointer", id, fx.toDouble(), fy.toDouble())
            }

            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                if (first.type == PointerType.Mouse) return@awaitEachGesture
                val startTime = first.uptimeMillis
                var endTime = startTime
                var maxFingers = 1
                var travelled = 0f
                var scrollDp = 0f
                var lastSend = startTime
                var unsent: Offset? = null
                point(first.position)
                do {
                    val event = awaitPointerEvent()
                    val down = event.changes.filter { it.pressed }
                    endTime = event.changes.maxOf { it.uptimeMillis }
                    if (down.size > maxFingers) {
                        maxFingers = down.size
                        // the second finger puts the pointer where the pair is, so the wheel and a right click hit there
                        if (down.size == 2) point(Offset(down.map { it.position.x }.average().toFloat(), down.map { it.position.y }.average().toFloat()))
                    }
                    if (down.size == 1 && maxFingers == 1) {
                        val c = down[0]
                        travelled += (c.position - c.previousPosition).getDistance()
                        unsent = c.position
                        show(c.position)
                    } else if (down.size >= 2) {
                        val dy = down.sumOf { (it.position.y - it.previousPosition.y).toDouble() }.toFloat() / down.size
                        travelled += abs(dy)
                        scrollDp += dy / density
                    }
                    if (endTime - lastSend >= TOUCH_SEND_GAP_MS) {
                        unsent?.let { point(it) }
                        unsent = null
                        val perNotch = TOUCH_SCROLL_DP_PER_NOTCH / scrollSteps.coerceAtLeast(1)
                        val notches = (scrollDp / perNotch).toInt()
                        if (notches != 0) {
                            client.send("scroll", if (notches < 0) "up" else "down", abs(notches))
                            scrollDp -= notches * perNotch
                        }
                        lastSend = endTime
                    }
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })

                // the pointer ends where the finger left it
                unsent?.let { point(it) }

                val tap = endTime - startTime < TOUCH_CLICK_MS && travelled < slop
                if (tap && maxFingers == 1) client.send("click_button", "BTN_LEFT", "full")
                else if (tap && maxFingers == 2) client.send("click_button", "BTN_RIGHT", "full")
            }
        },
    )
}
