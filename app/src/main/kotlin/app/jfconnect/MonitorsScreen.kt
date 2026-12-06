package app.jfconnect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Switch monitors on and off (jff's `output on|off|toggle`): with several monitors, the ones you
 * are not watching can go dark. jff keeps at least one lit and forgets the choice when it reloads
 * its config.
 */
@Composable
fun MonitorsScreen(app: JfconnectApp, onBack: () -> Unit) {
    val settings by app.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var monitors by remember { mutableStateOf<List<Monitor>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    suspend fun refresh() {
        try {
            monitors = app.api.monitors()
            error = null
        } catch (e: Exception) {
            error = e.message ?: "Request failed"
        }
    }

    LaunchedEffect(settings) { refresh() }

    /** Runs the switching, then reads the list again; a refusal from jff is shown as a message. */
    fun run(block: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                block()
            } catch (e: Exception) {
                app.client.say(e.message ?: "Request failed")
            }
            refresh()
            busy = false
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Monitors", onBack)
        Text(
            "Switch off the monitors you do not need, for example to watch a movie on just one. " +
                "At least one stays lit.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
        }

        val list = monitors
        if (list != null) {
            if (list.any { !it.enabled }) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = { run { list.filter { !it.enabled }.forEach { app.api.setMonitor(it.name, "on") } } },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                ) { Text("Switch all on") }
            }
            if (list.isEmpty() && error == null) {
                Text("No monitors found", modifier = Modifier.padding(16.dp))
            }
            LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(list, key = { it.name }) { monitor ->
                    MonitorRow(
                        monitor,
                        busy = busy,
                        // "only this one" needs another lit monitor to switch off
                        canFocus = list.any { it.enabled && it.name != monitor.name },
                        onSwitch = { on -> run { app.api.setMonitor(monitor.name, if (on) "on" else "off") } },
                        onFocus = {
                            run {
                                // light this one first so there is always a screen
                                if (!monitor.enabled) app.api.setMonitor(monitor.name, "on")
                                list.filter { it.enabled && it.name != monitor.name }
                                    .forEach { app.api.setMonitor(it.name, "off") }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MonitorRow(
    monitor: Monitor,
    busy: Boolean,
    canFocus: Boolean,
    onSwitch: (Boolean) -> Unit,
    onFocus: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(monitor.name, style = MaterialTheme.typography.titleMedium)
            val size = if (monitor.width != null && monitor.height != null) "${monitor.width}\u00d7${monitor.height}" else null
            Text(
                listOfNotNull(size, if (monitor.enabled) "on" else "off").joinToString(" \u00b7 "),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (canFocus) {
            TextButton(enabled = !busy, onClick = onFocus) { Text("Only this") }
        }
        Switch(checked = monitor.enabled, enabled = !busy, onCheckedChange = onSwitch)
    }
}
