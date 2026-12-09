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
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.hypot
import kotlin.math.roundToInt

/** The picture is asked for at the phone's own size, but never above this (the PC encodes it). */
private const val GAME_MAX_W = 1920
private const val GAME_MAX_H = 1080
private const val GAME_FPS = 60
private const val GAME_BITRATE_KBPS = 10_000

@Composable
fun GameScreen(app: JfconnectApp, windowId: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val game by app.game.state.collectAsState()
    val muted by app.audio.muted.collectAsState()
    val audioError by app.audio.error.collectAsState()
    var showControls by remember { mutableStateOf(true) }
    // a jfremote without /ws/game still shows the window, as pictures. Sticky: taking the surface
    // away stops the stream, and that must not bring the surface (and the 404) back.
    var fallback by remember { mutableStateOf(false) }
    LaunchedEffect(game) { if (game is GameState.Unsupported) fallback = true }

    // Lock landscape + immersive fullscreen while Gaming Mode is open
    DisposableEffect(windowId) {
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
        app.audio.start(windowId)

        onDispose {
            app.gamingActive = false
            app.game.stop()
            app.audio.stop()
            app.client.send("gamepad_reset")
            activity?.requestedOrientation = prevOrientation
            activity?.window?.let { win ->
                WindowCompat.getInsetsController(win, view).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // The JPEG pictures only run when the H.264 stream is not there
    DisposableEffect(fallback) {
        if (fallback) {
            app.windows.open(boxW = 1280, boxH = 720, fps = 30, owner = "game")
            app.windows.setVisible(listOf(windowId), owner = "game")
        }
        onDispose { if (fallback) app.windows.close(owner = "game") }
    }

    // Focus the game window on the PC when entering Gaming Mode
    LaunchedEffect(windowId) {
        runCatching { app.api.focusWindow(windowId) }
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
                                val metrics = ctx.resources.displayMetrics
                                val w = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtMost(GAME_MAX_W)
                                val h = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtMost(GAME_MAX_H)
                                app.game.start(windowId, holder.surface, w, h, GAME_FPS, GAME_BITRATE_KBPS)
                            }

                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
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
                else -> Text(
                    text = "Waiting for window stream...",
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        } else {
            val frames by app.windows.frames.collectAsState()
            val link by app.windows.link.collectAsState()
            val error by app.windows.error.collectAsState()
            val frame = frames[windowId]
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

        // Top-center floating bar: toggle on-screen controls or exit
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 8.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = { app.audio.setMuted(!muted) }) {
                Text(if (muted) "Sound off" else "Sound on", color = if (audioError != null && !muted) MaterialTheme.colorScheme.error else Color.White)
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
                modifier = Modifier.align(Alignment.TopEnd).padding(16.dp).size(64.dp, 40.dp),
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
