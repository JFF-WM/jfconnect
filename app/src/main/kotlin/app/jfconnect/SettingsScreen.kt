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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun SettingsScreen(app: JfconnectApp, onDone: () -> Unit) {
    val saved by app.settings.collectAsState()
    val link by app.client.link.collectAsState()
    var host by remember { mutableStateOf(saved.host) }
    var port by remember { mutableStateOf(saved.port.toString()) }
    var token by remember { mutableStateOf(saved.token) }
    var invert by remember { mutableStateOf(saved.invertScroll) }
    var volume by remember { mutableStateOf(saved.volumeKeys) }
    var air by remember { mutableStateOf(saved.airSensitivity.toFloat()) }
    var dragModifier by remember { mutableStateOf(saved.dragModifier) }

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
            OutlinedTextField(
                value = token,
                onValueChange = { token = it.trim() },
                label = { Text("Token (api_token in jfremote.ini)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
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
            Button(
                enabled = host.isNotBlank() && portNumber != null,
                onClick = {
                    app.applySettings(Settings(host, portNumber ?: 5000, token, invert, volume, air.toInt(), saved.airEnabled, dragModifier))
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
