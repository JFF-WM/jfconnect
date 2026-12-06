package app.jfconnect

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private const val MAX_BYTES = 1024 * 1024

/**
 * Clipboard text both ways. Android lets an app read the clipboard only while it is in front,
 * so each direction is a tap on a button.
 */
@Composable
fun ClipboardScreen(app: JfconnectApp, onBack: () -> Unit) {
    val client = app.client
    val link by client.link.collectAsState()
    val context = LocalContext.current
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize()) {
        TopBar("Clipboard", onBack)
        Column(
            Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                enabled = link == Link.Connected,
                onClick = {
                    scope.launch {
                        val text = client.pcClipboard()
                        status = when {
                            text == null -> "Could not read the PC clipboard"
                            text.isEmpty() -> "The PC clipboard has no text"
                            else -> {
                                clipboard.setPrimaryClip(ClipData.newPlainText("jfremote", text))
                                "Copied ${text.length} characters from the PC"
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Copy from PC to this phone") }

            Button(
                enabled = link == Link.Connected,
                onClick = {
                    val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    status = when {
                        text.isEmpty() -> "This phone's clipboard has no text"
                        text.toByteArray().size > MAX_BYTES -> "The clipboard text is over 1 MB"
                        client.send("set_clipboard", text) -> "Sent ${text.length} characters to the PC"
                        else -> "Not connected"
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Send this phone's clipboard to the PC") }

            status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
