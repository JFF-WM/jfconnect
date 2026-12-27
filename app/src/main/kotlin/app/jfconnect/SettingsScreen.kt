package app.jfconnect

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlin.math.roundToInt

/** Whether the user has allowed notification access to jfconnect (what [NotificationForwarder] needs). */
private fun notificationAccessGranted(context: android.content.Context) = NotificationForwarder.accessGranted(context)

@Composable
fun SettingsScreen(app: JfconnectApp, onDone: () -> Unit, onConnectionTest: () -> Unit) {
    val saved by app.settings.collectAsState()
    val link by app.client.link.collectAsState()
    val pcTheme by app.pcTheme.collectAsState()
    var host by remember { mutableStateOf(saved.host) }
    var port by remember { mutableStateOf(saved.port.toString()) }
    var pasted by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var pairMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var bluetooth by remember { mutableStateOf(saved.bluetooth) }
    var btAddress by remember { mutableStateOf(saved.btAddress) }
    var btName by remember { mutableStateOf(saved.btName) }
    var manualMac by remember { mutableStateOf(saved.manualMac) }
    var btAllowed by remember { mutableStateOf(BluetoothBridge.hasPermission(context)) }
    var btDevices by remember { mutableStateOf(BluetoothBridge.pairedDevices(context)) }
    // the user said no to Android's question (it may not be shown again), and what waits for the answer
    var btDenied by remember { mutableStateOf(false) }
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val btPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        btAllowed = granted
        btDenied = !granted
        btDevices = BluetoothBridge.pairedDevices(context)
        val next = afterPermission
        afterPermission = null
        if (granted) next?.invoke()
    }

    /** Runs [then] once Bluetooth may be used: now, or after Android's question is answered with yes. Not Bluetooth: now. */
    fun needsBluetooth(then: () -> Unit) {
        if (!bluetooth || BluetoothBridge.hasPermission(context)) {
            btAllowed = true
            then()
        } else {
            afterPermission = then
            btPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    fun pairWith(text: String) {
        val invite = parseInvite(text)
        if (invite == null) {
            pairMessage = "That is not a jfremote pairing link"
            return
        }
        // over Bluetooth the QR says which adapter to look for, else the device picked in the list
        val address = if (bluetooth) invite.btAddress.ifBlank { btAddress } else ""
        if (bluetooth && address.isBlank()) {
            pairMessage = "Pick the PC in the Bluetooth list first (this QR has no Bluetooth address: turn bluetooth on in jfremote.ini)"
            return
        }
        pairing = true
        pairMessage = "Pairing…"
        scope.launch {
            try {
                // the bridge must reach the PC before the pairing request goes through it
                if (bluetooth) app.bridge.use(address)
                val result = pairWithServer(
                    app.pairingClient(),
                    invite,
                    phoneName(context),
                    viaBluetooth = bluetooth,
                    manualMac = manualMac,
                    mode = app.client.currentMode,
                )
                host = invite.host
                port = invite.port.toString()
                if (bluetooth) {
                    btAddress = address
                    btName = btDevices.firstOrNull { it.second.equals(address, ignoreCase = true) }?.first ?: btName
                }
                pasted = ""
                app.applySettings(
                    app.settings.value.copy(
                        host = invite.host,
                        port = invite.port,
                        token = result.token,
                        pin = invite.fingerprint,
                        bluetooth = bluetooth,
                        btAddress = btAddress,
                        btName = btName,
                        manualMac = manualMac.trim().lowercase(),
                    ),
                )
                pairMessage = "Paired as ${result.name} (${if (result.permissions == "view") "view only" else "full control"})"
            } catch (e: Exception) {
                pairMessage = e.message ?: "Pairing failed"
                // a failed pairing leaves the connection as it was
                app.bridge.use(if (saved.bluetooth) saved.btAddress else null)
            } finally {
                pairing = false
            }
        }
    }
    var invert by remember { mutableStateOf(saved.invertScroll) }
    var volume by remember { mutableStateOf(saved.volumeKeys) }
    var air by remember { mutableStateOf(saved.airSensitivity.toFloat()) }
    var camera by remember { mutableStateOf(saved.cameraSensitivity) }
    var freezeOnLeave by remember { mutableStateOf(saved.freezeOnLeave) }
    var rumble by remember { mutableStateOf(saved.rumble) }
    var padMotion by remember { mutableStateOf(saved.padMotion) }
    var gameVideo by remember { mutableStateOf(saved.gameVideo) }
    var gameHdr by remember { mutableStateOf(saved.gameHdr) }
    val screen = remember { realScreen(context) }
    val rates = remember { screenRates(context) }
    var gameLines by remember { mutableStateOf(linesHere(saved.gameLines, screen)) }
    var gameFps by remember { mutableStateOf(saved.gameFps.takeIf { it in rates } ?: 60) }
    var gameMbps by remember { mutableStateOf(saved.gameMbps) }
    var gameSound by remember { mutableStateOf(saved.gameSound) }
    val showsHdr = remember { hdrPeak(context) != null }
    var dragModifier by remember { mutableStateOf(saved.dragModifier) }
    var uploadFolder by remember { mutableStateOf(saved.uploadFolder) }
    var scaleOn by remember { mutableStateOf(saved.outputScale > 0) }
    var outputScale by remember { mutableStateOf(if (saved.outputScale > 0) saved.outputScale.toFloat() else 1.5f) }
    var hideLayers by remember { mutableStateOf(saved.hideLayers) }
    var cursorSizeOn by remember { mutableStateOf(saved.cursorSize > 0) }
    var cursorSize by remember { mutableStateOf(if (saved.cursorSize > 0) saved.cursorSize.toFloat() else 64f) }

    // allowed in Android's own settings, which the user comes back from
    var notificationAccess by remember { mutableStateOf(notificationAccessGranted(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { notificationAccess = notificationAccessGranted(context) }
    var notificationMessage by remember { mutableStateOf<String?>(null) }
    // Android 13+: without this the service runs, but its status-bar notification is hidden
    var canPost by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    var serviceStatus by remember { mutableStateOf(NotificationForwarder.status()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        canPost = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (canPost) NotificationForwarder.refresh()
        NotificationForwarder.ensureBound(context)
        serviceStatus = NotificationForwarder.status()
    }
    val postPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        canPost = granted
        if (granted) NotificationForwarder.refresh()
        serviceStatus = NotificationForwarder.status()
    }

    val portNumber = port.toIntOrNull()?.takeIf { it in 1..65535 }

    Column(Modifier.fillMaxSize()) {
        TopBar("Settings", onBack = onDone)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Connection to the PC")
            listOf(false to "Network (Wi-Fi, IP address)", true to "Bluetooth").forEach { (isBluetooth, label) ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        bluetooth = isBluetooth
                        if (isBluetooth && !btAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            btPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        }
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = bluetooth == isBluetooth,
                        onClick = {
                            bluetooth = isBluetooth
                            if (isBluetooth && !btAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                btPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                            }
                        },
                    )
                    Text(label)
                }
            }
            if (bluetooth) {
                Text(
                    "Pair the PC with this phone in Android's Bluetooth settings first, then pick it here. " +
                        "jfremote needs bluetooth = true in its ini. Slower than Wi-Fi: window thumbnails and file sends take longer. " +
                        "Android asks for the \"Nearby devices\" permission: jfconnect only uses it to connect to the PC you pick, it does not scan.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (!btAllowed) {
                    Text(
                        if (btDenied) {
                            "Android did not allow \"Nearby devices\", and Bluetooth cannot work without it. " +
                                "Open the app settings > Permissions > Nearby devices > Allow, come back and tap Allow again."
                        } else {
                            "jfconnect needs the \"Nearby devices\" permission to use Bluetooth: tap Allow and answer Android's question. " +
                                "If none appears, Android has stopped asking: use the app settings."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = {
                            // allowed meanwhile in Android's settings: nothing to ask
                            if (BluetoothBridge.hasPermission(context)) {
                                btAllowed = true
                                btDevices = BluetoothBridge.pairedDevices(context)
                            } else {
                                btPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Allow Bluetooth for jfconnect") }
                    OutlinedButton(
                        onClick = {
                            context.startActivity(
                                android.content.Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.parse("package:${context.packageName}"),
                                ),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Open the app settings") }
                }
                btDevices.forEach { (name, address) ->
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            btAddress = address
                            btName = name
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = btAddress.equals(address, ignoreCase = true),
                            onClick = {
                                btAddress = address
                                btName = name
                            },
                        )
                        Text("$name  ($address)")
                    }
                }
                if (btAllowed && btDevices.isEmpty()) {
                    Text("No paired Bluetooth devices: pair the PC in Android's settings.", style = MaterialTheme.typography.bodySmall)
                }
                if (btAddress.isNotBlank() && btDevices.none { it.second.equals(btAddress, ignoreCase = true) }) {
                    Text("Selected: ${btName.ifBlank { btAddress }} ($btAddress)", style = MaterialTheme.typography.bodySmall)
                }
            } else {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it.trim() },
                    label = { Text("PC address (IP or name)") },
                    placeholder = { Text("192.168.50.10") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit) },
                    label = { Text("Port") },
                    singleLine = true,
                    isError = portNumber == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Text(
                if (saved.configured) "Paired with this PC (certificate ${saved.pin.take(16).chunked(4).joinToString(" ")}…)"
                else "Not paired: run `python jfremote.py pair` on the PC and scan the QR code",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                enabled = !pairing,
                onClick = { needsBluetooth { scanQr(context, ::pairWith) { pairMessage = it } } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Scan the pairing QR") }
            OutlinedTextField(
                value = pasted,
                onValueChange = { pasted = it.trim() },
                label = { Text("Or paste the pairing link") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                enabled = !pairing && pasted.isNotBlank(),
                onClick = { needsBluetooth { pairWith(pasted) } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Pair with the link") }
            if (saved.configured) {
                OutlinedButton(
                    onClick = {
                        app.applySettings(app.settings.value.copy(token = "", pin = ""))
                        pairMessage = "Forgot this PC"
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Forget this PC") }
            }
            pairMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text("Theme")
            THEMES.forEach { (id, label) ->
                Row(
                    Modifier.fillMaxWidth().clickable { app.setTheme(id) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = saved.theme == id, onClick = { app.setTheme(id) })
                    Text(label)
                }
            }
            Text(
                if (pcTheme != null) "The colours come from the theme block of the PC's jff config."
                else "The PC's jff config has no theme block (or jfremote is too old to send it): the app uses its own colours.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Invert two-finger scroll", Modifier.weight(1f))
                Switch(checked = invert, onCheckedChange = { invert = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Phone volume keys change the PC volume", Modifier.weight(1f))
                Switch(checked = volume, onCheckedChange = { volume = it })
            }
            Text("Air mouse sensitivity: ${air.toInt()} px per radian")
            Slider(value = air, onValueChange = { air = it }, valueRange = 500f..8000f)
            Text("Gaming Mode camera sensitivity: ${"%.1f".format(camera)}x")
            Slider(value = camera, onValueChange = { camera = it }, valueRange = CAMERA_SENSITIVITY_RANGE)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Freeze the game when leaving Gaming Mode", Modifier.weight(1f))
                Switch(checked = freezeOnLeave, onCheckedChange = { freezeOnLeave = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Vibrate with the game in Gaming Mode", Modifier.weight(1f))
                Switch(checked = rumble, onCheckedChange = { rumble = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Gyro and touchpad of controllers")
                    Text(
                        "The game sees a PlayStation controller. Off for a game that does not know it.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = padMotion, onCheckedChange = { padMotion = it })
            }
            Text("Picture in Gaming Mode")
            linesFor(screen).forEach { lines ->
                Row(
                    Modifier.fillMaxWidth().clickable { gameLines = lines },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = gameLines == lines, onClick = { gameLines = lines })
                    Text(if (lines > 0) "${lines}p" else "This screen (${maxOf(screen.x, screen.y)} × ${minOf(screen.x, screen.y)})")
                }
            }
            if (rates.size > 1) {
                Text("Frames a second")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    rates.forEach { rate ->
                        RadioButton(selected = gameFps == rate, onClick = { gameFps = rate })
                        Text("$rate", Modifier.clickable { gameFps = rate })
                    }
                }
            }
            val auto = gamePicture(saved.copy(gameLines = gameLines, gameFps = gameFps, gameMbps = 0), screen, rates).kbps / 1000
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Choose the bitrate myself", Modifier.weight(1f))
                Switch(checked = gameMbps > 0, onCheckedChange = { gameMbps = if (it) auto else 0 })
            }
            Text("Bitrate: ${if (gameMbps > 0) gameMbps else auto} Mbit/s" + if (gameMbps > 0) "" else " (automatic)")
            if (gameMbps > 0) {
                Slider(
                    value = gameMbps.toFloat(),
                    onValueChange = { gameMbps = it.roundToInt() },
                    valueRange = GAME_MBPS_RANGE.first.toFloat()..GAME_MBPS_RANGE.last.toFloat(),
                )
            }
            Text(
                "More looks better and asks more of the PC, the Wi-Fi and the battery. A Wi-Fi that is too slow lowers the bitrate by itself.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("Video in Gaming Mode")
            GAME_VIDEO.filter { (id, _) -> id == "auto" || id == "h264" || hardwareDecoders.keys.any { it.id == id } }
                .forEach { (id, label) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { gameVideo = id },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = gameVideo == id, onClick = { gameVideo = id })
                        Text(label)
                    }
                }
            Text(
                "H.265 and AV1 look better at the same speed, when the PC's graphics card can make them. Try H.264 if the game feels late.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (showsHdr) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("HDR in Gaming Mode", Modifier.weight(1f))
                    Switch(checked = gameHdr && gameVideo != "h264", onCheckedChange = { gameHdr = it }, enabled = gameVideo != "h264")
                }
                Text(
                    "For games started from the library that have HDR: turn it on in the game's own settings too. " +
                        "Needs H.265 or AV1. Turn it off if a game does not start.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text("Sound in Gaming Mode")
            Row(verticalAlignment = Alignment.CenterVertically) {
                GAME_SOUND.forEach { (channels, label) ->
                    RadioButton(selected = gameSound == channels, onClick = { gameSound = channels })
                    Text(label, Modifier.clickable { gameSound = channels })
                }
            }
            Text(
                "5.1 and 7.1 are for games started from the library, with headphones that have spatial audio or a TV on the phone. " +
                    "The PC is silent meanwhile. On the phone's own speakers Stereo sounds the same.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("Key held to drag windows (with the left button)")
            DRAG_MODIFIERS.forEach { (id, label) ->
                Row(
                    Modifier.fillMaxWidth().clickable { dragModifier = id },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = dragModifier == id, onClick = { dragModifier = id })
                    Text(label)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Scale the PC's monitors while connected", Modifier.weight(1f))
                Switch(checked = scaleOn, onCheckedChange = { scaleOn = it })
            }
            if (scaleOn) {
                Text("Monitor scale: ${outputScale}× (${(outputScale * 100).roundToInt()} %)")
                Slider(
                    value = outputScale,
                    onValueChange = { outputScale = (it * 4).roundToInt() / 4f },
                    valueRange = 0.5f..3f,
                    steps = 9,
                )
            }
            Text(
                "Everything on the PC is drawn at this scale while the app is open and connected. " +
                    "The PC puts the monitors back when you close the app or the connection is lost. " +
                    "Needs a jff with the output-scale command.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Cursor size while the pointer moves", Modifier.weight(1f))
                Switch(checked = cursorSizeOn, onCheckedChange = { cursorSizeOn = it })
            }
            if (cursorSizeOn) {
                Text("Cursor size: ${cursorSize.roundToInt()} px")
                Slider(
                    value = cursorSize,
                    onValueChange = { cursorSize = (it / 8).roundToInt() * 8f },
                    valueRange = CURSOR_SIZE_RANGE.first.toFloat()..CURSOR_SIZE_RANGE.last.toFloat(),
                    steps = (CURSOR_SIZE_RANGE.last - CURSOR_SIZE_RANGE.first) / 8 - 1,
                )
            }
            Text(
                "The PC's cursor grows to this size while you move the pointer and goes back to normal when it rests. " +
                    "Off: the size set on the PC (temporary_cursor_size).",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Hide the PC's panels while connected", Modifier.weight(1f))
                Switch(checked = hideLayers, onCheckedChange = { hideLayers = it })
            }
            Text(
                "Bars, docks and launchers on the PC are hidden and the windows use their room while " +
                    "the app is open and connected. The PC brings them back when you close the app or " +
                    "the connection is lost. Needs a jff with the layer-all command.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("Notifications on the PC", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Show this phone's notifications on the PC", Modifier.weight(1f))
                Switch(
                    checked = saved.forwardNotifications,
                    // MainActivity asks for the permissions by itself when this turns on
                    onCheckedChange = { app.setForwardNotifications(it) },
                )
            }
            Text(
                "Each notification that makes a sound or pops up on the phone (a chat message, a finished build) also " +
                    "appears on the PC's desktop, with its app, title and text, while this switch is on. Silent, ongoing " +
                    "(music, downloads) and lock-screen-secret notifications are not sent. The text goes to the PC over " +
                    "the same pinned connection as everything else, and is not kept there. Turn the switch off to stop " +
                    "sending at once. jfremote can also refuse them with phone_notifications = false in its ini.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (saved.forwardNotifications && !canPost) {
                Text(
                    "jfconnect is not allowed to show its own notification, so the status bar icon that shows the " +
                        "service is running is hidden. Allow notifications for jfconnect.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = {
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            postPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            context.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Allow jfconnect to show notifications") }
            }
            if (saved.forwardNotifications && !notificationAccess) {
                Text(
                    "Android has to allow it first: tap the button, pick jfconnect in the list and switch it on. " +
                        "If Android says the setting is restricted (the app was not installed from a store), open the " +
                        "app settings, tap the three dots at the top and choose Allow restricted settings.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(
                    onClick = { NotificationForwarder.openAccessSettings(context) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Allow notification access") }
                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:${context.packageName}"),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Open the app settings") }
            }
            if (saved.forwardNotifications) {
                Text("Service: $serviceStatus", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(
                enabled = saved.configured,
                onClick = {
                    notificationMessage = "Sending…"
                    scope.launch {
                        notificationMessage = try {
                            app.api.phoneNotification(
                                "jfconnect", "Test notification", "This one came from your phone.",
                                icon = NotificationPictures.appIcon(context, context.applicationInfo),
                            )
                            "Sent: it should show on the PC now"
                        } catch (e: Exception) {
                            e.message ?: "Could not send it"
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Send a test notification to the PC") }
            notificationMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            val autoRules by app.autoPlay.rules.collectAsState()
            Text("Auto-play windows", style = MaterialTheme.typography.titleMedium)
            Text(
                "A window marked Auto on the Windows screen opens in Gaming Mode by itself when it starts " +
                    "on the PC, while this app is open. Windows already open when the app starts are left alone. " +
                    "Removing one takes effect at once.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (autoRules.isEmpty()) {
                Text("None yet: tap Auto on a window's card.", style = MaterialTheme.typography.bodySmall)
            }
            autoRules.forEach { rule ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(rule.title.ifBlank { rule.appId }, maxLines = 1)
                        if (rule.title.isNotBlank() && rule.appId.isNotBlank()) {
                            Text(rule.appId, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                    }
                    TextButton(onClick = { app.autoPlay.removeRule(rule) }) { Text("Remove") }
                }
            }
            OutlinedTextField(
                value = uploadFolder,
                onValueChange = { uploadFolder = it },
                label = { Text("Folder on the PC for files you send") },
                placeholder = { Text("Empty: the PC's default (~/Downloads)") },
                supportingText = {
                    Text("Used by Share > Send to PC and the Commands upload. A relative path is inside the PC's home folder; it is created if missing.")
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = manualMac,
                onValueChange = { manualMac = it.trim() },
                label = { Text("Phone MAC address (optional)") },
                placeholder = { Text("aa:bb:cc:dd:ee:ff") },
                supportingText = {
                    Text("Fallback sent to the PC on Android 10+, where Android hides the Wi-Fi MAC from apps.")
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = if (bluetooth) btAddress.isNotBlank() else host.isNotBlank() && portNumber != null,
                onClick = {
                    needsBluetooth {
                        app.applySettings(
                            app.settings.value.copy(
                                host = host,
                                port = portNumber ?: 5000,
                                bluetooth = bluetooth,
                                btAddress = btAddress,
                                btName = btName,
                                manualMac = manualMac.trim().lowercase(),
                                invertScroll = invert,
                                volumeKeys = volume,
                                airSensitivity = air.toInt(),
                                cameraSensitivity = camera,
                                freezeOnLeave = freezeOnLeave,
                                rumble = rumble,
                                padMotion = padMotion,
                                gameVideo = gameVideo,
                                gameHdr = gameHdr,
                                gameLines = gameLines,
                                gameFps = gameFps,
                                gameMbps = gameMbps,
                                gameSound = gameSound,
                                dragModifier = dragModifier,
                                uploadFolder = uploadFolder.trim(),
                                outputScale = if (scaleOn) outputScale.toDouble() else 0.0,
                                hideLayers = hideLayers,
                                cursorSize = if (cursorSizeOn) cursorSize.roundToInt() else 0,
                            ),
                        )
                        onDone()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save and connect") }

            Text(
                when (val l = link) {
                    Link.Connected -> "Connected"
                    Link.Connecting -> "Connecting…"
                    Link.Disconnected -> "Not connected"
                    is Link.Failed -> l.reason
                },
                style = MaterialTheme.typography.bodySmall,
            )

            OutlinedButton(
                enabled = link == Link.Connected,
                onClick = onConnectionTest,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Connection test") }
        }
    }
}
