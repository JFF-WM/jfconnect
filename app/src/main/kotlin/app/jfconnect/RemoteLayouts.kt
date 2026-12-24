package app.jfconnect

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick as clickAction
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import kotlin.math.abs

private const val SCROLL_DP_PER_NOTCH = 10f
private const val TAP_NOTCHES = 3

/** The accent, faint enough to put text on. */
@Composable
private fun tint(strength: Float) = Jff.accent.copy(alpha = strength).compositeOver(Jff.base)

@Composable
private fun TablerIcon(icon: ImageVector, size: Dp = 24.dp, color: Color = Jff.text, name: String? = null) {
    Icon(icon, contentDescription = name, tint = color, modifier = Modifier.size(size))
}

@Composable
private fun Label(text: String, size: Int = 14, color: Color = Jff.text, weight: FontWeight = FontWeight.SemiBold, modifier: Modifier = Modifier) {
    Text(text, color = color, fontSize = size.sp, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)
}

/** The window in front (tap: every window) or what is wrong with the connection (tap: try again), Overview, Notes ([onNotes] null: none) and Settings. */
@Composable
fun RemoteTopRow(
    link: Link,
    settings: Settings,
    front: FrontWindow?,
    iconUrl: (String) -> String,
    onWindows: () -> Unit,
    onOverview: () -> Unit,
    onNotes: (() -> Unit)?,
    onRetry: () -> Unit,
    onSettings: () -> Unit,
) {
    val connected = link == Link.Connected
    val (dot, status) = when (link) {
        Link.Connected -> Jff.success to "Connected"
        Link.Connecting -> Jff.warning to "Connecting…"
        Link.Disconnected -> Jff.textDim to if (settings.configured) "Disconnected" else "Not set up"
        is Link.Failed -> Jff.error to link.reason
    }
    val shape = RoundedCornerShape(20.dp)
    // three of them would leave too little for the name of the window
    val key = Modifier.width(if (onNotes != null) 48.dp else 56.dp).fillMaxHeight()
    Row(Modifier.fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(if (onNotes != null) 8.dp else 10.dp)) {
        RemoteKey(
            Modifier.weight(1f).fillMaxHeight(),
            shape = shape,
            color = Jff.surface,
            pressedColor = Jff.raised,
            onClick = {
                if (connected) onWindows() else if (link != Link.Connecting) onRetry()
            },
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(14.dp)).background(tint(0.16f)), contentAlignment = Alignment.Center) {
                    val appId = front?.appId
                    if (connected && appId != null) {
                        SubcomposeAsyncImage(
                            model = iconUrl(appId),
                            contentDescription = null,
                            modifier = Modifier.size(26.dp),
                            error = { TablerIcon(Tabler.AppWindow, 22.dp, Jff.accent) },
                        )
                    } else {
                        TablerIcon(Tabler.AppWindow, 22.dp, Jff.accent)
                    }
                }
                Column(Modifier.weight(1f)) {
                    Label(front?.name?.takeIf { connected } ?: settings.pcLabel.ifBlank { "Your PC" }, 15)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
                        Label(status, 12, Jff.textDim, FontWeight.Normal)
                    }
                }
                when {
                    connected -> TablerIcon(Tabler.Selector, 20.dp, Jff.textDim, "Switch window")
                    link != Link.Connecting -> TablerIcon(Tabler.Refresh, 20.dp, Jff.accent, "Try again")
                }
            }
        }
        RemoteKey(key, shape = shape, color = Jff.surface, pressedColor = Jff.raised, onClick = onOverview) {
            TablerIcon(Tabler.LayoutDashboard, color = Jff.accent, name = "Overview")
        }
        if (onNotes != null) {
            RemoteKey(key, shape = shape, color = Jff.surface, pressedColor = Jff.raised, onClick = onNotes) {
                TablerIcon(Tabler.Note, name = "Notes")
            }
        }
        RemoteKey(key, shape = shape, color = Jff.surface, pressedColor = Jff.raised, onClick = onSettings) {
            TablerIcon(Tabler.AdjustmentsHorizontal, 22.dp, name = "Settings")
        }
    }
}

/** Dragging scrolls the PC; a tap goes to [onTap], with whether it was on the upper half. */
@Composable
private fun Modifier.scrollDrag(client: RemoteClient, invertScroll: Boolean, hold: (Boolean) -> Unit = {}, onTap: (Boolean) -> Unit): Modifier {
    val config by client.serverConfig.collectAsState()
    val steps by rememberUpdatedState(config.scrollSteps)
    val invert by rememberUpdatedState(invertScroll)
    val held by rememberUpdatedState(hold)
    val tapped by rememberUpdatedState(onTap)
    val tick = rememberTick()
    return pointerInput(Unit) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val first = awaitFirstDown()
            first.consume()
            held(true)
            try {
                val perNotch = SCROLL_DP_PER_NOTCH * density / steps.coerceAtLeast(1)
                var pending = 0f
                var travelled = 0f
                var lifted = false
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == first.id } ?: break
                    val dy = change.position.y - change.previousPosition.y
                    travelled += abs(dy)
                    pending += dy
                    val notches = (pending / perNotch).toInt()
                    if (travelled >= slop && notches != 0) {
                        pending -= notches * perNotch
                        client.send("scroll", if ((notches < 0) != invert) "up" else "down", abs(notches))
                    }
                    if (!change.pressed) {
                        lifted = !change.isConsumed
                        break
                    }
                    change.consume()
                }
                if (lifted && travelled < slop) {
                    tick()
                    tapped(first.position.y < size.height / 2f)
                }
            } finally {
                held(false)
            }
        }
    }
}

/**
 * The phone points, so the screen is a mouse for the thumb: two buttons, a wheel, a body to scroll
 * on, and the PC's volume (the phone's volume keys click in this mode). [hold] keeps the pointer
 * still while a finger is down, which would shake it off its target.
 */
@Composable
fun ColumnScope.AirControls(client: RemoteClient, settings: Settings, dragging: Boolean, hold: (Boolean) -> Unit) {
    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(percent = 50)).background(Jff.base)) {
            val top = maxHeight * 0.43f
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth().height(top), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // held for the drag: a click would drop the window
                    ClickKey(
                        "Click", Modifier.weight(1f).fillMaxHeight(), enabled = !dragging,
                        color = tint(0.28f), pressedColor = tint(0.45f), hold = hold,
                        onClick = { client.send("click_button", "BTN_LEFT", "full") },
                    ) { MouseButton(Tabler.Pointer, "Click", Modifier.padding(top = 34.dp, end = 26.dp)) }
                    ClickKey(
                        "Right click", Modifier.weight(1f).fillMaxHeight(), enabled = !dragging, hold = hold,
                        onClick = { client.send("click_button", "BTN_RIGHT", "full") },
                    ) { MouseButton(Tabler.Click, "Right", Modifier.padding(top = 34.dp, start = 26.dp)) }
                }
                Touchpad(
                    client, settings.invertScroll, Modifier.weight(1f).fillMaxWidth().background(Jff.surface),
                    airOn = true, dragging = dragging, onTouch = hold,
                ) {
                    Column(
                        Modifier.padding(top = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TablerIcon(if (dragging) Tabler.ArrowsMove else Tabler.ArrowsMoveVertical, 30.dp, Jff.accent)
                        Label(if (dragging) "Point to move it" else "Drag to scroll", weight = FontWeight.Medium)
                    }
                }
            }
            Wheel(
                client, settings, dragging, hold,
                full = maxHeight >= 400.dp,
                modifier = Modifier.align(Alignment.TopCenter).offset(y = top * 0.16f).size(76.dp, (top * 1.05f).coerceAtLeast(148.dp)),
            )
        }
        Column(
            Modifier.width(66.dp).fillMaxHeight().clip(CircleShape).background(Jff.surface),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            VolumeKey(Tabler.Plus, "Volume up") { client.send("volup") }
            TablerIcon(Tabler.Volume, color = Jff.textDim)
            VolumeKey(Tabler.Minus, "Volume down") { client.send("voldown") }
        }
    }
}

@Composable
private fun MouseButton(icon: ImageVector, label: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TablerIcon(icon, 30.dp)
        Label(label)
    }
}

/** Drag to scroll, tap for the middle button. */
@Composable
private fun Wheel(client: RemoteClient, settings: Settings, dragging: Boolean, hold: (Boolean) -> Unit, full: Boolean, modifier: Modifier) {
    val click = { if (!dragging) client.send("click_button", "BTN_MIDDLE", "full") }
    Column(
        modifier
            .clip(CircleShape)
            .background(Jff.base)
            .padding(6.dp)
            .clip(CircleShape)
            .background(Jff.surface)
            .semantics(mergeDescendants = true) {
                contentDescription = "Middle click, drag to scroll"
                role = Role.Button
                clickAction {
                    click()
                    true
                }
            }
            .scrollDrag(client, settings.invertScroll, hold) { click() }
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        TablerIcon(Tabler.ChevronUp, 20.dp, Jff.textDim)
        if (full) Ridges()
        Column(
            Modifier.size(56.dp, 68.dp).clip(RoundedCornerShape(26.dp)).background(Jff.raised),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            TablerIcon(Tabler.Mouse)
            Label("Middle", 11, modifier = Modifier.padding(top = 3.dp))
        }
        if (full) Ridges()
        TablerIcon(Tabler.ChevronDown, 20.dp, Jff.textDim)
    }
}

@Composable
private fun Ridges() {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        listOf(Jff.textDim, Jff.accent).forEach { Box(Modifier.size(20.dp, 3.dp).clip(CircleShape).background(it)) }
    }
}

@Composable
private fun VolumeKey(icon: ImageVector, name: String, onTick: () -> Unit) {
    RepeatKey(Modifier.fillMaxWidth().height(96.dp), shape = CircleShape, color = Jff.surface, name = name, onTick = onTick) { TablerIcon(icon) }
}

/** The finger points: a touchpad with a scroll strip, and the three buttons along its edge. */
@Composable
fun ColumnScope.TouchControls(client: RemoteClient, settings: Settings, dragging: Boolean) {
    Column(
        Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(40.dp)).background(Jff.base),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Jff.surface)) {
            // the strip lies over the pad, not in it: its touches must not move the pointer
            Touchpad(client, settings.invertScroll, Modifier.fillMaxSize(), dragging = dragging) { PadPicture() }
            Label(
                if (dragging) "Move your finger to move the window" else "Tap to click, pinch to zoom",
                12, Jff.textDim, FontWeight.Normal,
                Modifier.align(Alignment.BottomStart).padding(start = 24.dp, bottom = 18.dp),
            )
            ScrollStrip(client, settings.invertScroll, Modifier.align(Alignment.CenterEnd).padding(12.dp).width(56.dp).fillMaxHeight())
        }
        Row(Modifier.fillMaxWidth().height(64.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ClickKey(
                "Click", Modifier.weight(1.2f).fillMaxHeight(), enabled = !dragging, color = tint(0.28f), pressedColor = tint(0.45f),
                onClick = { client.send("click_button", "BTN_LEFT", "full") },
            ) { PadButton(Tabler.Pointer, "Click") }
            ClickKey(
                "Middle click", Modifier.weight(1f).fillMaxHeight(), enabled = !dragging,
                onClick = { client.send("click_button", "BTN_MIDDLE", "full") },
            ) { PadButton(Tabler.Mouse, "Middle") }
            ClickKey(
                "Right click", Modifier.weight(1f).fillMaxHeight(), enabled = !dragging,
                onClick = { client.send("click_button", "BTN_RIGHT", "full") },
            ) { PadButton(Tabler.Click, "Right") }
        }
    }
}

@Composable
private fun PadButton(icon: ImageVector, label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TablerIcon(icon, 21.dp)
        Label(label, 13)
    }
}

/** Rings around the pointer. */
@Composable
private fun PadPicture() {
    val line = Jff.text
    val accent = Jff.accent
    Canvas(Modifier.fillMaxSize()) {
        val c = Offset((size.width - 66.dp.toPx()) / 2f, size.height * 0.46f)
        listOf(52 to 0.3f, 96 to 0.17f, 148 to 0.1f, 208 to 0.06f).forEach { (r, alpha) ->
            drawCircle(line.copy(alpha = alpha), r.dp.toPx(), c, style = Stroke(1.dp.toPx()))
        }
        val u = 1.dp.toPx()
        val arrow = Path().apply {
            moveTo(c.x - 16 * u, c.y - 28 * u)
            relativeLineTo(0f, 50 * u)
            relativeLineTo(13 * u, -12 * u)
            relativeLineTo(9 * u, 21 * u)
            relativeLineTo(9 * u, -4 * u)
            relativeLineTo(-9 * u, -20 * u)
            relativeLineTo(18 * u, 0f)
            close()
        }
        drawPath(arrow, accent)
    }
}

/** One finger along it scrolls; a tap on its upper or lower half scrolls a little. */
@Composable
private fun ScrollStrip(client: RemoteClient, invertScroll: Boolean, modifier: Modifier) {
    Column(
        modifier
            .clip(CircleShape)
            .background(Jff.raised)
            .scrollDrag(client, invertScroll) { upper -> client.send("scroll", if (upper) "up" else "down", TAP_NOTCHES) }
            .padding(vertical = 18.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TablerIcon(Tabler.ChevronUp, 22.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TablerIcon(Tabler.ArrowsMoveVertical, 22.dp, Jff.textDim)
            Label("Scroll", 11, Jff.textDim, FontWeight.Medium)
        }
        TablerIcon(Tabler.ChevronDown, 22.dp)
    }
}

/** The keys both layouts have. */
@Composable
fun KeyRow(client: RemoteClient, dragging: Boolean, onDrag: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val key = Modifier.weight(1f)
        IconKey(Tabler.ArrowLeft, "Back", key) { client.send("press_key", "KEY_BACK") }
        IconKey(Tabler.ArrowRight, "Forward", key) { client.send("press_key", "KEY_FORWARD") }
        IconKey(Tabler.CornerDownLeft, "Enter", key) { client.send("press_key", "KEY_ENTER") }
        IconKey(Tabler.Maximize, "Full", key) { client.send("press_key", "KEY_F11") }
        IconKey(Tabler.ArrowsMove, if (dragging) "Drop" else "Drag", key, on = dragging) { onDrag(!dragging) }
    }
}

@Composable
private fun IconKey(icon: ImageVector, label: String, modifier: Modifier, on: Boolean = false, onClick: () -> Unit) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        RemoteKey(
            Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(20.dp),
            color = if (on) Jff.accent else Jff.raised,
            onClick = onClick,
        ) { TablerIcon(icon, color = if (on) Jff.onAccent else Jff.text, name = label) }
        Label(label, 12, Jff.textDim, FontWeight.Medium)
    }
}

/** Which layout the screen has, the keyboard, [voice] and everything else. */
@Composable
fun BottomBar(
    air: Boolean,
    onMode: (Boolean) -> Unit,
    onKeyboard: () -> Unit,
    onMore: () -> Unit,
    voice: @Composable (Modifier) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(76.dp).clip(CircleShape).background(Jff.surface).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.clip(CircleShape).background(Jff.base).padding(4.dp).selectableGroup()) {
            ModeKey(Tabler.DeviceRemote, "Air", air) { onMode(true) }
            ModeKey(Tabler.HandFinger, "Touch", !air) { onMode(false) }
        }
        val key = Modifier.weight(1f).height(56.dp)
        RemoteKey(key, shape = CircleShape, color = Jff.surface, pressedColor = Jff.raised, onClick = onKeyboard) {
            TablerIcon(Tabler.Keyboard, 26.dp, name = "Keyboard")
        }
        voice(key)
        RemoteKey(key, shape = CircleShape, color = Jff.surface, pressedColor = Jff.raised, onClick = onMore) {
            TablerIcon(Tabler.GridDots, name = "More")
        }
    }
}

@Composable
private fun ModeKey(icon: ImageVector, label: String, on: Boolean, onClick: () -> Unit) {
    val tick = rememberTick()
    Row(
        Modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(if (on) Jff.accent else Jff.base)
            .selectable(selected = on, role = Role.Tab) {
                if (!on) {
                    tick()
                    onClick()
                }
            }
            .padding(horizontal = 15.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TablerIcon(icon, 22.dp, if (on) Jff.onAccent else Jff.textDim, if (on) null else label)
        if (on) Label(label, color = Jff.onAccent)
    }
}

/** What is used less often. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreSheet(
    client: RemoteClient,
    casting: Boolean,
    castEnabled: Boolean,
    castCaption: String,
    onCast: (Boolean) -> Unit,
    onMenu: () -> Unit,
    onClose: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Jff.surface,
        contentColor = Jff.text,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                DPad(client, Modifier.size(152.dp))
                Row(Modifier.weight(1f).height(152.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val key = Modifier.weight(1f).fillMaxHeight()
                    GlyphKey("Page up", Glyph.DoubleUp, key) { client.send("press_key", "KEY_PAGEUP") }
                    GlyphKey("Page down", Glyph.DoubleDown, key) { client.send("press_key", "KEY_PAGEDOWN") }
                }
            }
            Row(
                Modifier.fillMaxWidth().height(60.dp).clip(CircleShape).background(Jff.raised),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val key = Modifier.width(96.dp).fillMaxHeight()
                RepeatKey(key, shape = CircleShape, name = "Volume down", onTick = { client.send("voldown") }) { TablerIcon(Tabler.Minus) }
                TablerIcon(Tabler.Volume, 22.dp, Jff.textDim)
                RepeatKey(key, shape = CircleShape, name = "Volume up", onTick = { client.send("volup") }) { TablerIcon(Tabler.Plus) }
            }
            ToggleCard(
                title = "Cast screen",
                caption = castCaption,
                icon = Tabler.Cast,
                checked = casting,
                enabled = castEnabled,
                onChange = onCast,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val key = Modifier.weight(1f).fillMaxHeight()
                RemoteKey(key, shape = RoundedCornerShape(20.dp), onClick = { onClose(); onMenu() }) { PadButton(Tabler.LayoutDashboard, "PC menu") }
                RemoteKey(
                    key,
                    shape = RoundedCornerShape(20.dp),
                    color = Jff.error.copy(alpha = 0.16f),
                    pressedColor = Jff.error.copy(alpha = 0.34f),
                    onClick = { client.send("close_view"); onClose() },
                ) { Label("Close window", color = Jff.error) }
            }
        }
    }
}
