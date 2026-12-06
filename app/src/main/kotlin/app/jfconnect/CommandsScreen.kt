package app.jfconnect

import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// base64 grows the file by a third and OkHttp queues at most 16 MiB of websocket messages
private const val MAX_UPLOAD_BYTES = 11 * 1024 * 1024

@Composable
fun CommandsScreen(app: JfconnectApp, onBack: () -> Unit) {
    val settings by app.settings.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var scripts by remember { mutableStateOf<List<Script>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(settings) {
        try {
            scripts = app.api.scripts()
            error = null
        } catch (e: Exception) {
            error = e.message ?: "Request failed"
        }
    }

    // the picker pauses the activity, which drops the socket until onStart brings it back
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val file = withContext(Dispatchers.IO) { readFile(context, uri) }
            when {
                file == null -> app.client.say("Could not read that file")
                file.second.size > MAX_UPLOAD_BYTES -> app.client.say("File too big (11 MB limit)")
                else -> {
                    val data = withContext(Dispatchers.Default) { Base64.encodeToString(file.second, Base64.NO_WRAP) }
                    val args = JSONObject().put("filename", file.first).put("file_data", data)
                    if (!app.client.awaitConnected() || !app.client.sendObject("upload_file", args)) {
                        app.client.say("Upload failed: not connected")
                    }
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Commands", onBack)
        Button(
            onClick = { picker.launch(arrayOf("*/*")) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        ) { Text("Upload file to the PC (Downloads)") }

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
        }
        LazyColumn(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(scripts, key = { it.filename }) { script ->
                OutlinedButton(
                    onClick = { app.client.send("execute_script", script.filename) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(script.label) }
            }
        }
    }
}

/** (display name, bytes) of a picked document, or null when it cannot be read. */
private fun readFile(context: android.content.Context, uri: Uri): Pair<String, ByteArray>? = try {
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: uri.lastPathSegment ?: "upload"
    // the server joins this onto ~/Downloads, so no path separators
    val safe = name.replace('/', '_').replace('\\', '_')
    resolver.openInputStream(uri)?.use { Pair(safe, it.readBytes()) }
} catch (e: Exception) {
    null
}
