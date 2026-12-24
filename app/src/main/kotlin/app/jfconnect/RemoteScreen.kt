package app.jfconnect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.Modifier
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

// the field always holds this one invisible character, so a Backspace on an "empty" field still
// reaches onValueChange as a shorter text
private const val SENTINEL = "​"

@Composable
fun RemoteScreen(app: JfconnectApp, onMenu: () -> Unit, onWindows: () -> Unit, onNotes: () -> Unit, onSettings: () -> Unit) {
    val client = app.client
    val settings by app.settings.collectAsState()
    val serverConfig by client.serverConfig.collectAsState()
    val notes by app.notes.state.collectAsState()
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

    fun setCasting(on: Boolean) {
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
    }

    DisposableEffect(Unit) {
        app.volumeKeysActive = true
        onDispose { app.volumeKeysActive = false }
    }

    var more by remember { mutableStateOf(false) }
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
            air.paused = false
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
    // the phone is being read and tapped, not pointed
    LaunchedEffect(more) { air.paused = more }

    // the name in the top row; asked again and again because jff's focus changes on its own
    var front by remember { mutableStateOf<FrontWindow?>(null) }
    LaunchedEffect(link, foreground, settings.bluetooth) {
        if (link != Link.Connected || !foreground) return@LaunchedEffect
        while (true) {
            front = try {
                app.api.frontWindow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            delay(if (settings.bluetooth) 5000 else 2000)
        }
    }

    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var typed by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(1))) }
    var forwarded by remember { mutableStateOf("") }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            RemoteTopRow(
                link, settings, front,
                iconUrl = { app.api.appIconUrl(it) },
                onWindows = onWindows,
                onOverview = { client.send("overview") },
                // also without the PC, once it has synced
                onNotes = onNotes.takeIf { serverConfig.notes || notes.synced },
                onRetry = { client.start(settings) },
                onSettings = onSettings,
            )
            if (settings.airEnabled) {
                AirControls(client, settings, dragging, hold = { air.paused = it })
            } else {
                TouchControls(client, settings, dragging)
            }
            KeyRow(client, dragging, onDrag = { if (link == Link.Connected || !it) setDragging(it) })
            BottomBar(
                air = settings.airEnabled,
                onMode = { on ->
                    if (dragging) setDragging(false)
                    app.setAirEnabled(on)
                },
                onKeyboard = {
                    focus.requestFocus()
                    keyboard?.show()
                },
                onMore = { more = true },
            ) { VoiceInputButton(app = app, modifier = it) }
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

        if (more) {
            MoreSheet(
                client = client,
                casting = mirrorState is MirrorState.Starting || mirrorState is MirrorState.Live,
                castEnabled = link == Link.Connected && !settings.bluetooth,
                castCaption = when (val m = mirrorState) {
                    MirrorState.Idle -> "Show the phone on the PC"
                    MirrorState.Starting -> "Starting..."
                    is MirrorState.Live -> "On the PC, ${m.width}x${m.height}"
                    is MirrorState.Failed -> m.reason
                },
                onCast = ::setCasting,
                onMenu = onMenu,
                onClose = { more = false },
            )
        }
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
