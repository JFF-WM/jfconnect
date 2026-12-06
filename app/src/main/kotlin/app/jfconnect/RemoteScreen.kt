package app.jfconnect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings as SettingsIcon
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

private fun RowScope.keyMod() = Modifier.weight(1f).height(48.dp)

// the field always holds this one invisible character, so a Backspace on an "empty" field still
// reaches onValueChange as a shorter text
private const val SENTINEL = "​"

@Composable
fun RemoteScreen(app: JfconnectApp, onMenu: () -> Unit, onWindows: () -> Unit, onSettings: () -> Unit) {
    val client = app.client
    val settings by app.settings.collectAsState()
    val link by client.link.collectAsState()

    DisposableEffect(Unit) {
        app.volumeKeysActive = true
        onDispose { app.volumeKeysActive = false }
    }

    // a window drag holds a modifier and the left button on the PC; the server lets go when the socket
    // closes, and the app lets go as soon as the screen is left
    var dragging by remember { mutableStateOf(false) }
    fun setDragging(on: Boolean) {
        dragging = on
        app.dragging = on
        if (on) client.send("drag_start", settings.dragModifier) else client.send("drag_stop")
    }
    LaunchedEffect(link) {
        if (link != Link.Connected && dragging) {
            dragging = false
            app.dragging = false
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (app.dragging) {
                app.dragging = false
                client.send("drag_stop")
            }
        }
    }

    val context = LocalContext.current
    // the switch is a saved setting; the sensors only run while the screen is in the foreground
    var foreground by remember { mutableStateOf(true) }
    val airOn = settings.airEnabled && foreground
    val sensitivity by rememberUpdatedState(settings.airSensitivity)
    val scope = rememberCoroutineScope()
    val air = remember { AirMouse(context, client, scope) { sensitivity.toFloat() } }
    DisposableEffect(airOn) {
        if (airOn) {
            if (air.start()) {
                app.airActive = true // the air mouse reads the pointer position, which also enlarges the cursor
            } else {
                app.setAirEnabled(false)
                client.say("This phone has no gyroscope")
            }
        }
        onDispose {
            air.stop()
            app.airActive = false
        }
    }
    // the sensors would keep running with the screen off: stop them, the switch stays as it is
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        foreground = false
        dragging = false // the socket closes with the app, the server drops the window
        app.dragging = false
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { foreground = true }

    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var typed by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(1))) }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StatusRow(link, settings, onRetry = { client.start(settings) }, onSettings = onSettings)

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                val size = Modifier.size(56.dp)
                AssetIcon("app/menu.svg", size.clickable(onClick = onMenu))
                AssetIcon("app/windows.svg", size.clickable(onClick = onWindows))
                AssetIcon("app/expo.svg", size.clickable { client.send("overview") })
                AssetIcon("app/fullscreen.svg", size.clickable { client.send("press_key", "KEY_F11") })
                AssetIcon("app/close.svg", size.clickable { client.send("close_view") })
            }

            Touchpad(
                client,
                settings.invertScroll,
                Modifier.weight(1f).fillMaxWidth(),
                airOn = airOn,
                dragging = dragging,
                onTouch = { air.paused = it },
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (airOn) "Air mouse: volume up/down click" else "Air mouse (point the phone)",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = settings.airEnabled, onCheckedChange = { app.setAirEnabled(it) })
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (dragging) "Dragging: move the pointer, switch off to drop"
                    else "Drag a window (holds ${dragModifierLabel(settings.dragModifier)} + left button)",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = dragging,
                    enabled = link == Link.Connected,
                    onCheckedChange = { setDragging(it) },
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KeyButton("PGUp", keyMod()) { client.send("press_key", "KEY_PAGEUP") }
                KeyButton("Back", keyMod()) { client.send("press_key", "KEY_BACK") }
                KeyButton("Forward", keyMod()) { client.send("press_key", "KEY_FORWARD") }
                KeyButton("PGDN", keyMod()) { client.send("press_key", "KEY_PAGEDOWN") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HoldKey("↑", "KEY_UP", client, keyMod())
                HoldKey("←", "KEY_LEFT", client, keyMod())
                KeyButton("Enter", keyMod()) { client.send("press_key", "KEY_ENTER") }
                HoldKey("→", "KEY_RIGHT", client, keyMod())
                HoldKey("↓", "KEY_DOWN", client, keyMod())
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KeyButton("Vol −", keyMod()) { client.send("voldown") }
                AssetIcon(
                    "app/keyboard.svg",
                    Modifier.size(64.dp).clickable {
                        focus.requestFocus()
                        keyboard?.show()
                    },
                )
                KeyButton("Vol +", keyMod()) { client.send("volup") }
            }
        }

        // invisible; only there so the soft keyboard has something to type into
        BasicTextField(
            value = typed,
            onValueChange = { new ->
                if (new.text.length < SENTINEL.length) {
                    client.send("press_key", "KEY_BACKSPACE")
                } else {
                    new.text.replace(SENTINEL, "").forEach { c ->
                        Keys.forChar(c)?.let { client.send("press_key", it) }
                    }
                }
                typed = TextFieldValue(SENTINEL, TextRange(1))
            },
            modifier = Modifier.size(1.dp).focusRequester(focus),
            textStyle = TextStyle(color = Color.Transparent),
            cursorBrush = SolidColor(Color.Transparent),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { client.send("press_key", "KEY_ENTER") }),
        )
    }
}

@Composable
private fun StatusRow(link: Link, settings: Settings, onRetry: () -> Unit, onSettings: () -> Unit) {
    val (color, text) = when (link) {
        Link.Connected -> Color(0xFF8EC07C) to "Connected to ${settings.host}"
        Link.Connecting -> Color(0xFFFABD2F) to "Connecting…"
        Link.Disconnected -> Color(0xFF928374) to if (settings.configured) "Disconnected" else "Not set up"
        is Link.Failed -> Color(0xFFFB4934) to link.reason
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        if (link is Link.Failed || link == Link.Disconnected) {
            TextButton(onClick = onRetry) { Text("Retry") }
        }
        IconButton(onClick = onSettings) {
            Icon(Icons.Default.SettingsIcon, contentDescription = "Settings")
        }
    }
}