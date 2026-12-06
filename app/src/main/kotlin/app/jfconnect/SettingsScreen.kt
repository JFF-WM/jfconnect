package app.jfconnect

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

@Composable
fun SettingsScreen(app: JfconnectApp, onDone: () -> Unit) {
    val saved by app.settings.collectAsState()
    val link by app.client.link.collectAsState()
    var host by remember { mutableStateOf(saved.host) }
    var port by remember { mutableStateOf(saved.port.toString()) }
    var pasted by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var pairMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun pairWith(text: String) {
        val invite = parseInvite(text)
        if (invite == null) {
            pairMessage = "That is not a jfremote pairing link"
            return
        }
        pairing = true
        pairMessage = "Pairing…"
        scope.launch {
            try {
                val result = pairWithServer(app.pairingClient(), invite, android.os.Build.MODEL)
                host = invite.host
                port = invite.port.toString()
                pasted = ""
                app.applySettings(
                    app.settings.value.copy(host = invite.host, port = invite.port, token = result.token, pin = invite.fingerprint),
                )
                pairMessage = "Paired as ${result.name} (${if (result.permissions == "view") "view only" else "full control"})"
            } catch (e: Exception) {
                pairMessage = e.message ?: "Pairing failed"
            } finally {
                pairing = false
            }
        }
    }
    var invert by remember { mutableStateOf(saved.invertScroll) }
    var volume by remember { mutableStateOf(saved.volumeKeys) }
    var air by remember { mutableStateOf(saved.airSensitivity.toFloat()) }
    var dragModifier by remember { mutableStateOf(saved.dragModifier) }
    var uploadFolder by remember { mutableStateOf(saved.uploadFolder) }

    val portNumber = port.toIntOrNull()?.takeIf { it in 1..65535 }

    Column(Modifier.fillMaxSize()) {
        TopBar("Settings", onBack = onDone)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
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
            Text(
                if (saved.configured) "Paired with this PC (certificate ${saved.pin.take(16).chunked(4).joinToString(" ")}…)"
                else "Not paired: run `python jfremote.py pair` on the PC and scan the QR code",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                enabled = !pairing,
                onClick = { scanQr(context, ::pairWith) { pairMessage = it } },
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
                onClick = { pairWith(pasted) },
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
            Button(
                enabled = host.isNotBlank() && portNumber != null,
                onClick = {
                    app.applySettings(
                        app.settings.value.copy(
                            host = host,
                            port = portNumber ?: 5000,
                            invertScroll = invert,
                            volumeKeys = volume,
                            airSensitivity = air.toInt(),
                            dragModifier = dragModifier,
                            uploadFolder = uploadFolder.trim(),
                        ),
                    )
                    onDone()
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
        }
    }
}
