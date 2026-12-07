package app.jfconnect

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlin.math.abs

private const val CLICK_MS = 200L

// finger travel (dp) that turns the wheel one notch when scroll_speed is 1 (scroll_speed 3: 1 notch per 3.3 dp)
private const val SCROLL_DP_PER_NOTCH = 10f

// zoom (jff's screen magnifier) in percent for each dp the distance between two fingers changes
private const val ZOOM_PERCENT_PER_DP = 0.5f

/** Finger travel (already scaled to pointer pixels) not sent to the server yet. */
private class PadMotion {
    var x = 0.0
    var y = 0.0
    var scroll = 0f // finger travel in dp, negative is up, not turned into notches yet
    var zoom = 0f // change of the distance between two fingers in dp, positive is apart, not turned into percent yet
    var eventMs = 0L // uptime of the oldest finger event not sent yet (lag diagnosis)
}

/**
 * The touch area, same gestures as the web UI:
 *  - one finger moves the pointer (the finger's travel in dp * touchpad_speed, sent as `move_cursor_rel`)
 *  - a short tap is a left click
 *  - two fingers scroll (scroll_speed wheel notches per move, jff's `scroll`)
 *  - two fingers spreading apart zoom the screen in, coming together zoom it out (jff's `zoom`)
 *  - a three finger tap is a right click
 *
 * With the air mouse on the gyroscope owns the pointer, so one finger dragging up or down scrolls
 * instead (a short tap still clicks).
 */
@Composable
fun Touchpad(
    client: RemoteClient,
    invertScroll: Boolean,
    modifier: Modifier = Modifier,
    airOn: Boolean = false,
    /** A window is being dragged (the left button is held on the PC): taps must not click and let go. */
    dragging: Boolean = false,
    onTouch: (Boolean) -> Unit = {},
) {
    val cfg by client.serverConfig.collectAsState()
    val speed by rememberUpdatedState(cfg.speed)
    val scrollSteps by rememberUpdatedState(cfg.scrollSteps)
    val invert by rememberUpdatedState(invertScroll)
    val air by rememberUpdatedState(airOn)
    val drag by rememberUpdatedState(dragging)
    val touchChanged by rememberUpdatedState(onTouch)
    val moves = remember { Channel<Unit>(Channel.CONFLATED) }
    val motion = remember { PadMotion() }

    // at most ~100 move_cursor_rel per second: whatever the finger travelled since the last one,
    // in whole pixels (the fraction stays for the next one), so no motion is lost
    LaunchedEffect(moves) {
        for (tick in moves) {
            val dx: Int
            val dy: Int
            synchronized(motion) {
                dx = motion.x.toInt()
                dy = motion.y.toInt()
                motion.x -= dx
                motion.y -= dy
            }
            if (dx != 0 || dy != 0) {
                client.noteInput(synchronized(motion) { motion.eventMs.also { motion.eventMs = 0L } })
                client.send("move_cursor_rel", dx, dy)
            }
            // the scroll travels the same way: one message with every notch since the last one
            val perNotch = SCROLL_DP_PER_NOTCH / scrollSteps.coerceAtLeast(1)
            val notches = synchronized(motion) {
                val n = (motion.scroll / perNotch).toInt()
                motion.scroll -= n * perNotch
                n
            }
            if (notches != 0) {
                val up = (notches < 0) != invert
                client.send("scroll", if (up) "up" else "down", abs(notches))
            }
            // and the zoom: one message with the whole percentage since the last one (jff takes whole numbers)
            val zoomPercent = synchronized(motion) {
                val n = (motion.zoom * ZOOM_PERCENT_PER_DP).toInt()
                motion.zoom -= n / ZOOM_PERCENT_PER_DP
                n
            }
            if (zoomPercent != 0) client.send("zoom", zoomPercent)
            delay(10)
        }
    }

    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(28.dp))
            .background(Brush.verticalGradient(listOf(Gruv.PadTop, Gruv.PadBottom)))
            .border(1.dp, Gruv.Hairline, RoundedCornerShape(28.dp))
            .drawBehind {
                // a faint dot grid, so the surface reads as a pad and not an empty box
                val step = 24.dp.toPx()
                val r = 1.2.dp.toPx()
                var y = step / 2
                while (y < size.height) {
                    var x = step / 2
                    while (x < size.width) {
                        drawCircle(Color(0x12EBDBB2), r, Offset(x, y))
                        x += step
                    }
                    y += step
                }
            }
            .pointerInput(Unit) {
                val density = this.density
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val first = awaitFirstDown(requireUnconsumed = false)
                    val startTime = first.uptimeMillis
                    var endTime = startTime
                    var fingers = 1
                    var travelled = 0f
                    synchronized(motion) {
                        motion.scroll = 0f
                        motion.zoom = 0f
                    }

                    fun scroll(dyDp: Float) {
                        synchronized(motion) { motion.scroll += dyDp }
                        moves.trySend(Unit)
                    }

                    fun zoom(spreadDp: Float) {
                        synchronized(motion) { motion.zoom += spreadDp }
                        moves.trySend(Unit)
                    }

                    fun move(step: Offset, eventMs: Long) {
                        synchronized(motion) {
                            if (motion.eventMs == 0L) motion.eventMs = eventMs
                            motion.x += step.x / density * speed
                            motion.y += step.y / density * speed
                        }
                        moves.trySend(Unit)
                    }

                    // the pointer follows at once: a relative move needs no position from the server
                    touchChanged(true)

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size > fingers) fingers = pressed.size
                        endTime = event.changes.maxOf { it.uptimeMillis }

                        when {
                            fingers >= 3 -> Unit
                            pressed.size == 2 -> {
                                val dy = pressed.map { it.position.y - it.previousPosition.y }.average().toFloat() / density
                                // how much the fingers moved apart (+) or together (-) since the last event
                                val spread = (
                                    (pressed[0].position - pressed[1].position).getDistance() -
                                        (pressed[0].previousPosition - pressed[1].previousPosition).getDistance()
                                    ) / density
                                // fingers moving apart or together zoom, fingers moving the same way scroll
                                if (abs(spread) > abs(dy)) zoom(spread) else scroll(dy)
                            }
                            pressed.size == 1 && fingers == 1 -> {
                                val p = pressed[0]
                                travelled += (p.position - p.previousPosition).getDistance()
                                if (air) {
                                    scroll((p.position.y - p.previousPosition.y) / density)
                                } else {
                                    move(p.position - p.previousPosition, p.uptimeMillis)
                                }
                            }
                        }
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })

                    touchChanged(false)
                    if (drag) {
                        // the left button is held for the drag: a click would drop the window
                    } else if (fingers >= 3) {
                        client.send("click_button", "BTN_RIGHT", "full")
                    } else if (fingers == 1 && endTime - startTime < CLICK_MS && travelled < slop) {
                        client.send("click_button", "BTN_LEFT", "full")
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AssetIcon("app/cursor.svg", Modifier.size(120.dp).alpha(if (dragging || airOn) 1f else 0.8f))
        when {
            dragging -> PadPill(
                if (airOn) "Dragging a window · point the phone to move it" else "Dragging a window · move your finger",
                Modifier.align(Alignment.TopCenter),
            )
            airOn -> PadPill("Air mouse on · drag to scroll", Modifier.align(Alignment.TopCenter))
            else -> Text(
                "move · tap to click · two fingers scroll or pinch to zoom · three right-click",
                color = Gruv.Cream.copy(alpha = 0.38f),
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 14.dp),
            )
        }
    }
}

@Composable
private fun PadPill(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier
            .padding(12.dp)
            .clip(RoundedCornerShape(50))
            .background(Gruv.Aqua.copy(alpha = 0.28f))
            .border(1.dp, Gruv.Aqua.copy(alpha = 0.7f), RoundedCornerShape(50))
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Text(text, color = Gruv.Cream, fontSize = 12.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}