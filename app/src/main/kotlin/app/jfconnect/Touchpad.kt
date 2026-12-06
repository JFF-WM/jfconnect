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
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

private const val CLICK_MS = 200L

// air mouse: finger travel (dp) for one scroll step, which turns the wheel scroll_speed notches
private const val SCROLL_STEP_DP = 14f

private class LastTarget {
    var value: Pair<Double, Double>? = null
}

/**
 * The touch area, same gestures as the web UI:
 *  - one finger moves the pointer (server position at touch start + finger travel in dp * touchpad_speed)
 *  - a short tap is a left click
 *  - two fingers scroll (scroll_speed wheel notches per move, jff's `scroll`)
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
    val scope = rememberCoroutineScope()
    val moves = remember { Channel<Pair<Double, Double>>(Channel.CONFLATED) }
    val last = remember { LastTarget() }

    // at most ~100 move_cursor per second, always the newest target
    LaunchedEffect(moves) {
        for (target in moves) {
            client.send("move_cursor", target.first, target.second)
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
                    val origin = first.position
                    val startTime = first.uptimeMillis
                    var endTime = startTime
                    var fingers = 1
                    var travelled = 0f
                    var latest = origin
                    var base: Pair<Double, Double>? = null
                    var scrollCarry = 0f

                    fun move() {
                        val b = base ?: return
                        val target = Pair(
                            b.first + (latest.x - origin.x) / density * speed,
                            b.second + (latest.y - origin.y) / density * speed,
                        )
                        last.value = target
                        moves.trySend(target)
                    }

                    // the pointer only starts following once the server said where it is
                    touchChanged(true)
                    val baseJob = scope.launch {
                        if (air) return@launch // the gyroscope moves the pointer, the finger only clicks and scrolls
                        base = client.cursorPosition() ?: last.value
                        if (latest != origin) move()
                    }

                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size > fingers) fingers = pressed.size
                        endTime = event.changes.maxOf { it.uptimeMillis }

                        when {
                            fingers >= 3 -> Unit
                            pressed.size == 2 -> {
                                val dy = pressed.map { it.position.y - it.previousPosition.y }.average().toFloat() / density
                                val up = if (invert) "down" else "up"
                                val down = if (invert) "up" else "down"
                                if (dy < -1f) client.send("scroll", up, scrollSteps)
                                else if (dy > 1f) client.send("scroll", down, scrollSteps)
                            }
                            pressed.size == 1 && fingers == 1 -> {
                                val p = pressed[0]
                                travelled += (p.position - p.previousPosition).getDistance()
                                latest = p.position
                                if (air) {
                                    scrollCarry += (p.position.y - p.previousPosition.y) / density
                                    val steps = (abs(scrollCarry) / SCROLL_STEP_DP).toInt()
                                    if (steps > 0) {
                                        // same direction as the two finger scroll
                                        val direction = if ((scrollCarry < 0) != invert) "up" else "down"
                                        client.send("scroll", direction, steps * scrollSteps)
                                        scrollCarry -= sign(scrollCarry) * steps * SCROLL_STEP_DP
                                    }
                                } else {
                                    move()
                                }
                            }
                        }
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })

                    baseJob.cancel()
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
                "move · tap to click · two fingers scroll · three right-click",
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
