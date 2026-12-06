package app.jfconnect

import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The gruvbox palette the whole remote screen is drawn with. */
object Gruv {
    val Bg = Color(0xFF1D2021)
    val Panel = Color(0xFF282828)
    val PadTop = Color(0xFF312F2D)
    val PadBottom = Color(0xFF292725)
    val Key = Color(0xFF3C3836)
    val KeyDown = Color(0xFF55504B)
    val Hairline = Color(0x1FEBDBB2)
    val Cream = Color(0xFFEBDBB2)
    val Aqua = Color(0xFF458588)
    val AquaDown = Color(0xFF356568)
    val AquaLight = Color(0xFF83A598)
    val Red = Color(0xFFFB4934)
    val Green = Color(0xFF8EC07C)
    val Yellow = Color(0xFFFABD2F)
    val Gray = Color(0xFF928374)
}

@Composable
fun rememberTick(): () -> Unit {
    val view = LocalView.current
    return remember(view) {
        val tick: () -> Unit = { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
        tick
    }
}

/** Background, hairline border and a small "press in" animation shared by every key. */
@Composable
private fun Modifier.keyLook(pressed: Boolean, shape: Shape, color: Color, pressedColor: Color): Modifier {
    val bg by animateColorAsState(if (pressed) pressedColor else color, tween(90), label = "keyBg")
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, tween(90), label = "keyScale")
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clip(shape)
        .background(bg)
        .border(1.dp, Gruv.Hairline, shape)
}

/** A key that acts on release, like a normal button. */
@Composable
fun RemoteKey(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(18.dp),
    color: Color = Gruv.Key,
    pressedColor: Color = Gruv.KeyDown,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val tick = rememberTick()
    Box(
        modifier
            .keyLook(pressed, shape, color, pressedColor)
            .clickable(interactionSource = source, indication = null) {
                tick()
                onClick()
            },
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/** Acts once on touch, then every 100 ms after 400 ms for as long as the finger stays down. */
fun Modifier.repeatPress(onPressed: (Boolean) -> Unit, onTick: () -> Unit): Modifier = composed {
    val scope = rememberCoroutineScope()
    val haptic = rememberTick()
    val action by rememberUpdatedState(onTick)
    val changed by rememberUpdatedState(onPressed)
    pointerInput(Unit) {
        detectTapGestures(onPress = {
            changed(true)
            haptic()
            action()
            val repeat = scope.launch {
                delay(400)
                while (true) {
                    action()
                    delay(100)
                }
            }
            try {
                tryAwaitRelease()
            } finally {
                repeat.cancel()
                changed(false)
            }
        })
    }
}

/** Same look as [RemoteKey] but repeats while held (volume). */
@Composable
fun RepeatKey(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(18.dp),
    onTick: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier
            .keyLook(pressed, shape, Gruv.Key, Gruv.KeyDown)
            .repeatPress({ pressed = it }, onTick),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

enum class Glyph { Up, Down, Left, Right, DoubleUp, DoubleDown }

private fun DrawScope.chevron(color: Color, strokeWidth: Float, half: Float, dy: Float) {
    val path = Path().apply {
        moveTo(center.x - half, center.y + dy + half * 0.5f)
        lineTo(center.x, center.y + dy - half * 0.5f)
        lineTo(center.x + half, center.y + dy + half * 0.5f)
    }
    drawPath(path, color, style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** Crisp drawn chevrons, so the arrows do not depend on a font. */
@Composable
fun GlyphIcon(glyph: Glyph, modifier: Modifier = Modifier, color: Color = Gruv.Cream, stroke: Dp = 2.4.dp) {
    Canvas(modifier) {
        val half = size.minDimension * 0.3f
        val sw = stroke.toPx()
        val angle = when (glyph) {
            Glyph.Up, Glyph.DoubleUp -> 0f
            Glyph.Right -> 90f
            Glyph.Down, Glyph.DoubleDown -> 180f
            Glyph.Left -> 270f
        }
        rotate(angle) {
            if (glyph == Glyph.DoubleUp || glyph == Glyph.DoubleDown) {
                chevron(color, sw, half, -half * 0.55f)
                chevron(color, sw, half, half * 0.55f)
            } else {
                chevron(color, sw, half, 0f)
            }
        }
    }
}

/** A square key with a glyph above a small label (Page Up, Back, ...). */
@Composable
fun GlyphKey(label: String, glyph: Glyph, modifier: Modifier = Modifier, onClick: () -> Unit) {
    RemoteKey(modifier, onClick = onClick) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            GlyphIcon(glyph, Modifier.size(24.dp))
            Text(
                label,
                color = Gruv.Cream,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

/** One of the quick actions across the top: an icon over a tiny label. */
@Composable
fun ActionTile(
    label: String,
    icon: String,
    modifier: Modifier = Modifier,
    iconSize: Dp = 28.dp,
    color: Color = Gruv.Key,
    pressedColor: Color = Gruv.KeyDown,
    onClick: () -> Unit,
) {
    RemoteKey(modifier, shape = RoundedCornerShape(20.dp), color = color, pressedColor = pressedColor, onClick = onClick) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                // the SVGs have different margins around the drawing, so each one gets its own size
                AssetIcon(icon, Modifier.requiredSize(iconSize))
            }
            Text(
                label,
                color = Gruv.Cream.copy(alpha = 0.75f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

/** Round pad: four arrows around an Enter button. The arrows repeat while held. */
@Composable
fun DPad(client: RemoteClient, modifier: Modifier = Modifier) {
    Box(
        modifier
            .aspectRatio(1f)
            .clip(CircleShape)
            .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0xFF34312F), Color(0xFF2A2827))))
            .border(1.dp, Gruv.Hairline, CircleShape),
    ) {
        @Composable
        fun Arrow(key: String, glyph: Glyph, zone: Modifier) {
            var pressed by remember { mutableStateOf(false) }
            val overlay by animateColorAsState(
                if (pressed) Color(0x33EBDBB2) else Color.Transparent,
                tween(80),
                label = "arrowBg",
            )
            Box(
                zone
                    .clip(RoundedCornerShape(18.dp))
                    .background(overlay)
                    .repeatPress({ pressed = it }) { client.send("press_key", key) },
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(glyph, Modifier.size(26.dp))
            }
        }

        Arrow("KEY_UP", Glyph.Up, Modifier.align(Alignment.TopCenter).fillMaxWidth(0.42f).fillMaxHeight(0.31f))
        Arrow("KEY_DOWN", Glyph.Down, Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.42f).fillMaxHeight(0.31f))
        Arrow("KEY_LEFT", Glyph.Left, Modifier.align(Alignment.CenterStart).fillMaxWidth(0.31f).fillMaxHeight(0.42f))
        Arrow("KEY_RIGHT", Glyph.Right, Modifier.align(Alignment.CenterEnd).fillMaxWidth(0.31f).fillMaxHeight(0.42f))

        RemoteKey(
            Modifier.align(Alignment.Center).fillMaxWidth(0.36f).aspectRatio(1f),
            shape = CircleShape,
            color = Gruv.Cream,
            pressedColor = Color(0xFFC9BA94),
            onClick = { client.send("press_key", "KEY_ENTER") },
        ) {
            Text("Enter", color = Gruv.Bg, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

/** A tappable card with a switch, for the two modes under the touch area. */
@Composable
fun ToggleCard(
    title: String,
    caption: String,
    icon: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(20.dp)
    val bg by animateColorAsState(if (checked) Gruv.Aqua.copy(alpha = 0.22f) else Gruv.Panel, tween(150), label = "toggleBg")
    val border by animateColorAsState(if (checked) Gruv.Aqua else Gruv.Hairline, tween(150), label = "toggleBorder")
    Row(
        modifier
            .height(60.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(start = 12.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AssetIcon(icon, Modifier.size(24.dp))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(title, color = Gruv.Cream, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(
                caption,
                color = Gruv.Cream.copy(alpha = 0.6f),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Start,
            )
        }
        // a Switch is 52x32dp; scaled down inside a smaller box so it does not eat the text's room
        Box(Modifier.size(width = 40.dp, height = 26.dp), contentAlignment = Alignment.Center) {
            Switch(
                checked = checked,
                onCheckedChange = null,
                modifier = Modifier.requiredSize(52.dp, 32.dp).scale(0.78f),
                colors = SwitchDefaults.colors(
                    checkedTrackColor = Gruv.Aqua,
                    checkedThumbColor = Gruv.Cream,
                    checkedBorderColor = Gruv.Aqua,
                    uncheckedTrackColor = Gruv.Key,
                    uncheckedThumbColor = Gruv.Gray,
                    uncheckedBorderColor = Color(0xFF665C54),
                ),
            )
        }
    }
}
