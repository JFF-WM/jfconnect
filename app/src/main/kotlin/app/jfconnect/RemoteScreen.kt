package app.jfconnect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

// the field always holds this one invisible character, so a Backspace on an "empty" field still
// reaches onValueChange as a shorter text
private const val SENTINEL = "​"

@Composable
fun RemoteScreen(app: JfconnectApp, onMenu: () -> Unit, onWindows: () -> Unit, onSettings: () -> Unit) {
    val client = app.client
    val settings by app.settings.collectAsState()
    val link by client.link.collectAsState()
    val mirrorState by app.mirror.state.collectAsState()
    val castContext = LocalContext.current
    // the user's consent to capture the whole screen, asked every time; then the service takes over
    val captureLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            MirrorService.start(castContext, result.resultCode, data)
        }
    }
    fun askCapture() {
        val manager = castContext.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE)
            as android.media.projection.MediaProjectionManager
        // Android 14+: the entire screen only, no single app
        val intent = if (android.os.Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        captureLauncher.launch(intent)
    }
    // The phone's sound needs RECORD_AUDIO (Android 10+); without it the cast runs, silently
    val audioLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { askCapture() }
    fun askCaptureWithSound() {
        if (android.os.Build.VERSION.SDK_INT >= 29 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                castContext, android.Manifest.permission.RECORD_AUDIO,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            audioLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        } else {
            askCapture()
        }
    }
    // Android 13+: the notification (with its Stop button) needs a permission; the cast runs without it
    val notificationLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { askCaptureWithSound() }

    DisposableEffect(Unit) {
        app.volumeKeysActive = true
        onDispose { app.volumeKeysActive = false }
    }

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
    var foreground by remember { mutableStateOf(true) }
    val airOn = settings.airEnabled && foreground
    val sensitivity by rememberUpdatedState(settings.airSensitivity)
    val scope = rememberCoroutineScope()
    val air = remember { AirMouse(context, client, scope) { sensitivity.toFloat() } }
    DisposableEffect(airOn) {
        if (airOn) {
            if (air.start()) {
                app.airActive = true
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
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        foreground = false
        dragging = false
        app.dragging = false
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { foreground = true }

    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var typed by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(1))) }
    var forwarded by remember { mutableStateOf("") }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StatusRow(link, settings, onRetry = { client.start(settings) }, onSettings = onSettings)

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val tile = Modifier.weight(1f).height(68.dp)
                ActionTile(
                    "Menu", "app/menu.svg", tile, iconSize = 34.dp,
                    color = Gruv.Aqua, pressedColor = Gruv.AquaDown, onClick = onMenu,
                )
                ActionTile("Windows", "app/windows.svg", tile, iconSize = 28.dp, onClick = onWindows)
                ActionTile("Overview", "app/expo.svg", tile, iconSize = 28.dp) { client.send("overview") }
                ActionTile("Fullscreen", "app/fullscreen.svg", tile, iconSize = 37.dp) {
                    client.send("press_key", "KEY_F11")
                }
                ActionTile(
                    "Close", "app/close.svg", tile, iconSize = 44.dp,
                    color = Gruv.Red.copy(alpha = 0.18f), pressedColor = Gruv.Red.copy(alpha = 0.38f),
                ) { client.send("close_view") }
            }

            Touchpad(
                client,
                settings.invertScroll,
                Modifier.weight(1f).fillMaxWidth(),
                airOn = airOn,
                dragging = dragging,
                onTouch = { air.paused = it },
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ToggleCard(
                    title = "Air mouse",
                    caption = if (airOn) "Vol keys click" else "Point the phone",
                    icon = "app/air.svg",
                    checked = settings.airEnabled,
                    onChange = { app.setAirEnabled(it) },
                    modifier = Modifier.weight(1f),
                )
                ToggleCard(
                    title = "Drag window",
                    caption = if (dragging) "Switch off to drop" else "${dragModifierLabel(settings.dragModifier)} + click",
                    icon = "app/drag.svg",
                    checked = dragging,
                    enabled = link == Link.Connected,
                    onChange = { setDragging(it) },
                    modifier = Modifier.weight(1f),
                )
            }

            ToggleCard(
                title = "Cast screen",
                caption = when (val m = mirrorState) {
                    MirrorState.Idle -> "Show the phone on the PC"
                    MirrorState.Starting -> "Starting..."
                    is MirrorState.Live -> "On the PC, ${m.width}x${m.height}"
                    is MirrorState.Failed -> m.reason
                },
                icon = "app/windows.svg",
                checked = mirrorState is MirrorState.Starting || mirrorState is MirrorState.Live,
                enabled = link == Link.Connected && !settings.bluetooth,
                onChange = { on ->
                    if (!on) {
                        app.mirror.stop()
                    } else if (android.os.Build.VERSION.SDK_INT >= 33 &&
                        androidx.core.content.ContextCompat.checkSelfPermission(
                            castContext, android.Manifest.permission.POST_NOTIFICATIONS,
                        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        askCaptureWithSound()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DPad(client, Modifier.size(152.dp))
                Column(Modifier.weight(1f).height(152.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GlyphKey("Page Up", Glyph.DoubleUp, Modifier.weight(1f).fillMaxHeight()) {
                            client.send("press_key", "KEY_PAGEUP")
                        }
                        GlyphKey("Page Down", Glyph.DoubleDown, Modifier.weight(1f).fillMaxHeight()) {
                            client.send("press_key", "KEY_PAGEDOWN")
                        }
                    }
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GlyphKey("Back", Glyph.Left, Modifier.weight(1f).fillMaxHeight()) {
                            client.send("press_key", "KEY_BACK")
                        }
                        GlyphKey("Forward", Glyph.Right, Modifier.weight(1f).fillMaxHeight()) {
                            client.send("press_key", "KEY_FORWARD")
                        }
                    }
                }
            }

            // --- bottom bar: Vol -, Voice, Keyboard, Vol + ---
            Row(
                Modifier.fillMaxWidth().height(56.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RepeatKey(Modifier.weight(1f).fillMaxHeight(), shape = RoundedCornerShape(28.dp), onTick = { client.send("voldown") }) {
                    Text("Vol −", color = Gruv.Cream, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }

                // Voice button moved directly into the layout
                VoiceInputButton(app = app, modifier = Modifier.width(76.dp).fillMaxHeight())

                RemoteKey(
                    Modifier.width(76.dp).fillMaxHeight(),
                    shape = RoundedCornerShape(28.dp),
                    color = Gruv.Aqua,
                    pressedColor = Gruv.AquaDown,
                    onClick = {
                        focus.requestFocus()
                        keyboard?.show()
                    },
                ) {
                    AssetIcon("app/keyboard.svg", Modifier.size(32.dp))
                }

                RepeatKey(Modifier.weight(1f).fillMaxHeight(), shape = RoundedCornerShape(28.dp), onTick = { client.send("volup") }) {
                    Text("Vol +", color = Gruv.Cream, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        BasicTextField(
            value = typed,
            onValueChange = { new ->
                val wanted = new.text.replace(SENTINEL, "")
                if (new.text.isEmpty() && forwarded.isEmpty()) {
                    client.send("press_key", "KEY_BACKSPACE")
                } else {
                    var common = 0
                    val max = minOf(forwarded.length, wanted.length)
                    while (common < max && forwarded[common] == wanted[common]) common++
                    val removed = forwarded.substring(common)
                    repeat(removed.codePointCount(0, removed.length)) { client.send("press_key", "KEY_BACKSPACE") }
                    typeText(client, wanted.substring(common))
                }
                if (new.composition == null) {
                    forwarded = ""
                    typed = TextFieldValue(SENTINEL, TextRange(1))
                } else {
                    forwarded = wanted
                    typed = new
                }
            },
            modifier = Modifier.size(1.dp).focusRequester(focus),
            textStyle = TextStyle(color = Color.Transparent),
            cursorBrush = SolidColor(Color.Transparent),
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Text,
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Send,
            ),
            keyboardActions = KeyboardActions(onSend = { client.send("press_key", "KEY_ENTER") }),
        )
    }
}

private fun typeText(client: RemoteClient, text: String) {
    if (text.isEmpty()) return
    if (Keys.canType(text)) {
        text.forEach { c -> Keys.forChar(c)?.let { client.send("press_key", it) } }
    } else {
        client.send("type_text", text)
    }
}

@Composable
private fun StatusRow(link: Link, settings: Settings, onRetry: () -> Unit, onSettings: () -> Unit) {
    val (color, text) = when (link) {
        Link.Connected -> Gruv.Green to "Connected to ${settings.pcLabel}"
        Link.Connecting -> Gruv.Yellow to "Connecting…"
        Link.Disconnected -> Gruv.Gray to if (settings.configured) "Disconnected" else "Not set up"
        is Link.Failed -> Gruv.Red to link.reason
    }
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .height(40.dp)
                .clip(RoundedCornerShape(50))
                .background(Gruv.Panel)
                .border(1.dp, Gruv.Hairline, RoundedCornerShape(50))
                .padding(start = 14.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(16.dp).clip(CircleShape).background(color.copy(alpha = 0.22f)))
                Box(Modifier.size(8.dp).clip(CircleShape).background(color))
            }
            Text(
                text,
                color = Gruv.Cream,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            if (link is Link.Failed || link == Link.Disconnected) {
                TextButton(onClick = onRetry) { Text("Retry", color = Gruv.AquaLight) }
            }
        }
        RemoteKey(
            Modifier.padding(start = 10.dp).size(40.dp),
            shape = CircleShape,
            onClick = onSettings,
        ) {
            Icon(Icons.Default.SettingsIcon, contentDescription = "Settings", tint = Gruv.Cream, modifier = Modifier.size(22.dp))
        }
    }
}