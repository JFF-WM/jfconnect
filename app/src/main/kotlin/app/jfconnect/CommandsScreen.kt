package app.jfconnect

import android.net.Uri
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
import kotlinx.coroutines.launch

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
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val results = uploadUris(app, context, uris)
            val failed = results.filter { !it.ok }
            app.client.say(
                when {
                    failed.isEmpty() -> results.last().text
                    else -> failed.first().text
                },
            )
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Commands", onBack)
        Button(
            onClick = { picker.launch(arrayOf("*/*")) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        ) { Text("Upload files to the PC") }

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
