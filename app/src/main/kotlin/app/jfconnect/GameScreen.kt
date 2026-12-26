package app.jfconnect

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** The picture is asked for at the phone's own size, but never above this (the PC encodes it). */
private const val GAME_MAX_W = 1920
private const val GAME_MAX_H = 1080
private const val GAME_FPS = 60
private const val GAME_BITRATE_KBPS = 10_000

/** Plays the window [windowId], or the game [gameId] of the library, which the PC starts. */
@Composable
fun GameScreen(app: JfconnectApp, windowId: Int?, gameId: String? = null, onBack: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val game by app.game.state.collectAsState()
    val front by app.game.window.collectAsState()
    val shown = windowId ?: front
    val muted by app.audio.muted.collectAsState()
    val audioError by app.audio.error.collectAsState()
    val frames by app.windows.frames.collectAsState()
    var showControls by remember { mutableStateOf(true) }
    // what touching the picture does: turn the camera (relative mouse motion, what a game that locks
    // the pointer understands), put the PC's pointer where the finger is (menus), put the fingers
    // themselves on the window, or nothing
    var touchMode by remember { mutableStateOf(if (gameId != null) TouchMode.Pointer else TouchMode.Camera) }
    val serverConfig by app.client.serverConfig.collectAsState()
    // the top bar folded into a handle in the corner
    var barHidden by remember { mutableStateOf(false) }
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
        val real = realScreen(context)
        val long = maxOf(real.x, real.y)
        val short = minOf(real.x, real.y)
        // the phone's exact shape, or there would be bars again
        val fit = (GAME_MAX_W / long.toFloat()).coerceAtMost(1f)
        if (gameId != null) {
            app.game.play(
                gameId, target, (long * fit).toInt(), (short * fit).toInt(), GAME_FPS, GAME_BITRATE_KBPS,
                freeze = app.settings.value.freezeOnLeave,
            )
            return@LaunchedEffect
        }
        val own = ownScreen ?: return@LaunchedEffect
        if (windowId == null) return@LaunchedEffect
        if (own) {
            app.game.start(
                windowId, target, (long * fit).toInt(), (short * fit).toInt(), GAME_FPS, GAME_BITRATE_KBPS,
                phoneScale = 1f, phoneFull = true,
            )
        } else {
            app.game.start(
                windowId, target, long.coerceAtMost(GAME_MAX_W), short.coerceAtMost(GAME_MAX_H), GAME_FPS, GAME_BITRATE_KBPS,
            )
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
        }
        app.gamingActive = true

        onDispose {
            app.gamingActive = false
            app.rumble.stop()
            if (gameId != null) app.game.leave() else app.game.stop()
            app.audio.stop()
            app.client.send("gamepad_reset")
            // before the freeze: a frozen game does not follow
            if (ownScreen == true) app.client.send("phone_screen_end")
            // the game stops using the CPU, GPU and sound while nobody plays it. Playing it again
            // thaws it: the `focus` below makes jff thaw a frozen window first.
            if (windowId != null && app.settings.value.freezeOnLeave) app.client.send("window_freeze", windowId, true)
            activity?.requestedOrientation = prevOrientation
            activity?.window?.let { win ->
                WindowCompat.getInsetsController(win, view).show(WindowInsetsCompat.Type.systemBars())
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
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
        if (touchMode == TouchMode.Camera) {
            val settings by app.settings.collectAsState()
            CameraTouchLayer(app.client, settings.cameraSensitivity, Modifier.fillMaxSize())
        } else if (touchMode != TouchMode.Off && shown != null) {
            // the picture is letterboxed inside the screen: the touch maps onto the picture, not the screen
            val aspect = if (fallback) {
                windowId?.let { frames[it] }?.let { it.width.toFloat() / it.height }
            } else {
                (game as? GameState.Playing)?.takeIf { it.height > 0 }?.let { it.width.toFloat() / it.height }
            }
            if (touchMode == TouchMode.Direct && serverConfig.directTouch) {
                DirectTouchLayer(app.client, shown, aspect, Modifier.fillMaxSize())
            } else {
                WindowTouchLayer(app.client, shown, aspect, Modifier.fillMaxSize())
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
            TextButton(onClick = { touchMode = touchMode.next(serverConfig.directTouch) }) {
                Text(touchMode.label, color = Color.White)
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
            TextButton(onClick = { showControls = !showControls }) {
                Text(if (showControls) "Hide Pad" else "Show Pad", color = Color.White)
            }
            TextButton(onClick = onBack) {
                Text("Exit", color = Color.White)
            }
        }

        if (showControls) {
            // Left virtual thumbstick
            VirtualStick(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 28.dp, bottom = 24.dp)
                    .size(140.dp),
                onMove = { x, y ->
                    app.client.send("gamepad_state", x, y, 0, 0, 0, 0, 0, 0)
                },
            )

            // Shoulder buttons
            PadButton(
                label = "L1",
                button = "BTN_TL",
                client = app.client,
                modifier = Modifier.align(Alignment.TopStart).padding(16.dp).size(64.dp, 40.dp),
            )
            PadButton(
                label = "R1",
                button = "BTN_TR",
                client = app.client,
                modifier = Modifier.align(Alignment.TopEnd).padding(start = 16.dp, end = 16.dp, top = OVERLAY_HANDLE_CLEARANCE, bottom = 16.dp).size(64.dp, 40.dp),
            )

            // Start / Select
            Row(
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                PadButton("SEL", "BTN_SELECT", app.client, Modifier.size(64.dp, 36.dp))
                PadButton("STR", "BTN_START", app.client, Modifier.size(64.dp, 36.dp))
            }

            // Right face buttons (A/B/X/Y diamond)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 24.dp, bottom = 20.dp)
                    .size(164.dp),
            ) {
                PadButton("Y", "BTN_NORTH", app.client, Modifier.align(Alignment.TopCenter).size(52.dp))
                PadButton("A", "BTN_SOUTH", app.client, Modifier.align(Alignment.BottomCenter).size(52.dp))
                PadButton("X", "BTN_WEST", app.client, Modifier.align(Alignment.CenterStart).size(52.dp))
                PadButton("B", "BTN_EAST", app.client, Modifier.align(Alignment.CenterEnd).size(52.dp))
            }
        }
    }
}

@Composable
private fun PadButton(label: String, button: String, client: RemoteClient, modifier: Modifier = Modifier) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = if (pressed) 0.45f else 0.22f))
            .pointerInput(button) {
                detectTapGestures(onPress = {
                    pressed = true
                    client.send("gamepad_button", button, 1)
                    try {
                        tryAwaitRelease()
                    } finally {
                        pressed = false
                        client.send("gamepad_button", button, 0)
                    }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun VirtualStick(modifier: Modifier = Modifier, onMove: (Int, Int) -> Unit) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    Canvas(
        modifier = modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxR = minOf(size.width, size.height) / 2f
                fun update(pos: Offset) {
                    val dx = pos.x - center.x
                    val dy = pos.y - center.y
                    val dist = hypot(dx, dy)
                    val clamped = if (dist > maxR && dist > 0f) Offset(dx / dist * maxR, dy / dist * maxR) else Offset(dx, dy)
                    knob = clamped
                    onMove((clamped.x / maxR * 32767f).roundToInt(), (clamped.y / maxR * 32767f).roundToInt())
                }
                update(down.position)
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    change.consume()
                    update(change.position)
                }
                knob = Offset.Zero
                onMove(0, 0)
            }
        },
    ) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = minOf(size.width, size.height) / 2f
        drawCircle(Color.White.copy(alpha = 0.18f), radius = radius, center = center)
        drawCircle(Color.White.copy(alpha = 0.45f), radius = radius * 0.42f, center = center + knob)
    }
}


private enum class TouchMode(val label: String) {
    Camera("Touch: camera"),
    Pointer("Touch: pointer"),
    Direct("Touch: direct"),
    Off("Touch: off");

    /** [direct]: whether the PC can take the fingers as touches. */
    fun next(direct: Boolean): TouchMode {
        val modes = values().filter { it != Direct || direct }
        return modes[(modes.indexOf(this) + 1) % modes.size]
    }
}

private const val LOOK_SEND_GAP_MS = 8L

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
) {
    val cfg by client.serverConfig.collectAsState()
    val scrollSteps by androidx.compose.runtime.rememberUpdatedState(cfg.scrollSteps)
    val aspect by androidx.compose.runtime.rememberUpdatedState(pictureAspect)
    val id by androidx.compose.runtime.rememberUpdatedState(windowId)
    Box(
        modifier.pointerInput(Unit) {
            val density = this.density
            val slop = viewConfiguration.touchSlop

            /** The PC's pointer to where [at] is on the picture. */
            fun point(at: Offset) {
                var left = 0f
                var top = 0f
                var w = size.width.toFloat()
                var h = size.height.toFloat()
                val a = aspect
                if (a != null && a > 0f && w > 0f && h > 0f) {
                    if (w / h > a) {
                        val pw = h * a
                        left = (w - pw) / 2f
                        w = pw
                    } else {
                        val ph = w / a
                        top = (h - ph) / 2f
                        h = ph
                    }
                }
                if (w <= 0f || h <= 0f) return
                val fx = ((at.x - left) / w).coerceIn(0f, 1f)
                val fy = ((at.y - top) / h).coerceIn(0f, 1f)
                client.send("window_pointer", id, fx.toDouble(), fy.toDouble())
            }

            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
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
