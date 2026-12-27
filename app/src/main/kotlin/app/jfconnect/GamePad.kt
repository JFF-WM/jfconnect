package app.jfconnect

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TRIGGER_MAX = 255
private const val STICK_MAX = 32767f

/** A tap this short, and another one this soon after it, is a click of the stick (L3, R3). */
private const val TAP_MS = 200L
private const val DOUBLE_TAP_MS = 300L

/** How far the thumb goes from where it landed to push a stick all the way. */
private val STICK_TRAVEL = 52.dp
private val STICK_SIZE = 104.dp

/** Below the top bar and its handle. */
private val SHOULDERS_TOP = OVERLAY_HANDLE_CLEARANCE + 16.dp
private val STICKS_TOP = 148.dp

/** Sticks, triggers and D-pad go to the PC as one message: every control changes its own part of it. */
class PadAxes(private val send: (List<Int>) -> Unit) {
    enum class Stick(val at: Int) { Left(0), Right(2) }
    enum class Trigger(val at: Int) { L2(4), R2(5) }

    private val axes = IntArray(8)

    /** [push]: from -1 to 1 both ways, down is positive. */
    fun stick(stick: Stick, push: Offset) {
        set(stick.at, (push.x.coerceIn(-1f, 1f) * STICK_MAX).roundToInt(), (push.y.coerceIn(-1f, 1f) * STICK_MAX).roundToInt())
    }

    fun trigger(trigger: Trigger, down: Boolean) = set(trigger.at, if (down) TRIGGER_MAX else 0)

    fun dpad(x: Int, y: Int) = set(6, x, y)

    private fun set(at: Int, vararg values: Int) {
        if (values.indices.all { axes[at + it] == values[it] }) return
        values.copyInto(axes, at)
        send(axes.toList())
    }
}

/** [at] seen from [center], 1 long when it is [travel] away or more. */
fun pushOf(at: Offset, center: Offset, travel: Float): Offset {
    val push = (at - center) / travel
    val length = push.getDistance()
    return if (length > 1f) push / length else push
}

/** The direction of the D-pad under a finger at [at] of a pad with [size] sides: two keys on a diagonal. */
fun dpadAt(at: Offset, size: Float): Pair<Int, Int> {
    val off = at - Offset(size / 2f, size / 2f)
    val far = off.getDistance()
    if (far < size * 0.1f) return 0 to 0
    fun key(way: Float) = if (abs(way) < far * 0.4f) 0 else if (way > 0f) 1 else -1
    return key(off.x) to key(off.y)
}

/**
 * The gamepad over the game. With [floating] the left stick is wherever the thumb lands on the left,
 * and the rest of the screen is the right stick; a double tap on a side clicks its stick. Without, the
 * left stick stays in its place and the screen around the buttons is left to the touch layer.
 */
@Composable
fun BoxScope.GamePad(app: JfconnectApp, floating: Boolean) {
    val axes = remember(app) { PadAxes { axes -> app.sendScreenPad(axes.any { it != 0 }, "gamepad_state", *axes.toTypedArray()) } }
    fun press(button: String): (Boolean) -> Unit = { down -> app.sendScreenPad(down, "gamepad_button", button, if (down) 1 else 0) }

    if (floating) {
        StickZone(
            onPush = { axes.stick(PadAxes.Stick.Right, it) },
            onClick = press("BTN_THUMBR"),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(0.55f),
        )
        StickZone(
            onPush = { axes.stick(PadAxes.Stick.Left, it) },
            onClick = press("BTN_THUMBL"),
            rest = 118.dp to 124.dp,
            modifier = Modifier.align(Alignment.BottomStart).padding(top = STICKS_TOP).fillMaxHeight().fillMaxWidth(0.45f),
        )
    } else {
        StickZone(
            onPush = { axes.stick(PadAxes.Stick.Left, it) },
            onClick = press("BTN_THUMBL"),
            rest = 70.dp to 70.dp,
            fixed = true,
            modifier = Modifier.align(Alignment.BottomStart).padding(start = 48.dp, bottom = 54.dp).size(140.dp),
        )
    }

    // A thumb that holds one of these can slide off it and move the stick of its side
    val left: (Offset) -> Unit = { axes.stick(PadAxes.Stick.Left, it) }
    val right: (Offset) -> Unit = { axes.stick(PadAxes.Stick.Right, it) }
    val top = Modifier.padding(horizontal = 24.dp).padding(top = SHOULDERS_TOP)
    val under = Modifier.padding(horizontal = 24.dp).padding(top = SHOULDERS_TOP + 46.dp)
    PadButton("L2", { axes.trigger(PadAxes.Trigger.L2, it) }, top.align(Alignment.TopStart).size(86.dp, 40.dp), left)
    PadButton("L1", press("BTN_TL"), under.align(Alignment.TopStart).size(86.dp, 34.dp), left)
    PadButton("R2", { axes.trigger(PadAxes.Trigger.R2, it) }, top.align(Alignment.TopEnd).size(86.dp, 40.dp), right)
    PadButton("R1", press("BTN_TR"), under.align(Alignment.TopEnd).size(86.dp, 34.dp), right)

    DirectionPad(
        onChange = axes::dpad,
        modifier = Modifier.align(Alignment.BottomStart).padding(start = 208.dp, bottom = 14.dp).size(96.dp),
    )

    Box(Modifier.align(Alignment.BottomEnd).padding(end = 25.dp, bottom = 39.dp).size(118.dp)) {
        PadButton("Y", press("BTN_NORTH"), Modifier.align(Alignment.TopCenter).size(42.dp))
        PadButton("A", press("BTN_SOUTH"), Modifier.align(Alignment.BottomCenter).size(42.dp))
        PadButton("X", press("BTN_WEST"), Modifier.align(Alignment.CenterStart).size(42.dp))
        PadButton("B", press("BTN_EAST"), Modifier.align(Alignment.CenterEnd).size(42.dp))
    }

    Row(
        Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PadButton("SEL", press("BTN_SELECT"), Modifier.size(52.dp, 28.dp))
        PadButton("STR", press("BTN_START"), Modifier.size(52.dp, 28.dp))
    }
}

/** Follows the finger that went down as [first] until it is lifted, wherever it goes. */
private suspend fun AwaitPointerEventScope.follow(first: PointerInputChange, onMove: (PointerInputChange) -> Unit) {
    first.consume()
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == first.id } ?: return
        change.consume()
        if (!change.pressed) return
        onMove(change)
    }
}

/** Pressed until the finger is lifted, also off the button. [onSlide]: how far it slid, as a stick. */
@Composable
private fun PadButton(
    label: String,
    onPress: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onSlide: ((Offset) -> Unit)? = null,
) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = if (pressed) 0.45f else 0.22f))
            .pointerInput(label) {
                val travel = STICK_TRAVEL.toPx()
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val first = awaitFirstDown(requireUnconsumed = false)
                    var center: Offset? = null
                    pressed = true
                    onPress(true)
                    try {
                        follow(first) { finger ->
                            if (onSlide == null) return@follow
                            // from where it left the slop, or the view would jump there
                            if (center == null && (finger.position - first.position).getDistance() > slop) center = finger.position
                            center?.let { onSlide(pushOf(finger.position, it, travel)) }
                        }
                    } finally {
                        pressed = false
                        onPress(false)
                        if (center != null) onSlide?.invoke(Offset.Zero)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * A stick that is wherever the thumb lands in this area, or in the middle of it when [fixed]. [rest]:
 * where it is drawn while nobody touches it, from the bottom left corner; without it, it is not drawn.
 */
@Composable
private fun StickZone(
    onPush: (Offset) -> Unit,
    onClick: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    rest: Pair<Dp, Dp>? = null,
    fixed: Boolean = false,
) {
    var center by remember { mutableStateOf<Offset?>(null) }
    var push by remember { mutableStateOf(Offset.Zero) }
    val travel = with(LocalDensity.current) { STICK_TRAVEL.toPx() }
    Canvas(
        modifier.pointerInput(fixed) {
            val slop = viewConfiguration.touchSlop
            var tappedAt = Long.MIN_VALUE / 2
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                if (first.type == PointerType.Mouse) return@awaitEachGesture // it is the PC's pointer
                val middle = if (fixed) Offset(size.width / 2f, size.height / 2f) else first.position
                val click = first.uptimeMillis - tappedAt < DOUBLE_TAP_MS
                var last = first.uptimeMillis
                var moved = false
                fun pushTo(at: Offset) {
                    push = pushOf(at, middle, travel)
                    onPush(push)
                }
                center = middle
                if (click) onClick(true)
                try {
                    pushTo(first.position)
                    follow(first) { finger ->
                        last = finger.uptimeMillis
                        if ((finger.position - first.position).getDistance() > slop) moved = true
                        pushTo(finger.position)
                    }
                } finally {
                    if (click) onClick(false)
                    tappedAt = if (!click && !moved && last - first.uptimeMillis < TAP_MS) last else Long.MIN_VALUE / 2
                    center = null
                    push = Offset.Zero
                    onPush(Offset.Zero)
                }
            }
        },
    ) {
        val at = center ?: rest?.let { (x, y) -> Offset(x.toPx(), size.height - y.toPx()) } ?: return@Canvas
        val radius = STICK_SIZE.toPx() / 2f
        drawCircle(Color.White.copy(alpha = 0.16f), radius, at)
        drawCircle(Color.White.copy(alpha = 0.4f), radius, at, style = Stroke(1.dp.toPx()))
        drawCircle(Color.White.copy(alpha = 0.45f), radius * 0.45f, at + push * travel)
    }
}

/** The D-pad: the finger can slide from one direction to the next, diagonals press two. */
@Composable
private fun DirectionPad(onChange: (Int, Int) -> Unit, modifier: Modifier = Modifier) {
    var held by remember { mutableStateOf(0 to 0) }
    Canvas(
        modifier.pointerInput(Unit) {
            fun hold(direction: Pair<Int, Int>) {
                if (held == direction) return
                held = direction
                onChange(direction.first, direction.second)
            }
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                try {
                    hold(dpadAt(first.position, size.width.toFloat()))
                    follow(first) { hold(dpadAt(it.position, size.width.toFloat())) }
                } finally {
                    hold(0 to 0)
                }
            }
        },
    ) {
        // the drawn cross is smaller than what can be touched
        val key = size.width / 4f
        val middle = Offset(size.width / 2f, size.height / 2f)
        val ways = listOf(0 to -1, 1 to 0, 0 to 1, -1 to 0)
        drawRect(Color.White.copy(alpha = 0.22f), middle - Offset(key / 2f, key / 2f), Size(key, key))
        ways.forEachIndexed { turn, (x, y) ->
            val down = (x != 0 && x == held.first) || (y != 0 && y == held.second)
            val at = middle + Offset(x * key, y * key)
            drawRect(Color.White.copy(alpha = if (down) 0.5f else 0.22f), at - Offset(key / 2f, key / 2f), Size(key, key))
            rotate(turn * 90f, at) {
                val arrow = Path().apply {
                    moveTo(at.x, at.y - key * 0.2f)
                    lineTo(at.x + key * 0.24f, at.y + key * 0.18f)
                    lineTo(at.x - key * 0.24f, at.y + key * 0.18f)
                    close()
                }
                drawPath(arrow, Color.White)
            }
        }
    }
}
