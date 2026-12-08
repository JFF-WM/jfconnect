package app.jfconnect

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp

private val WsColor = Color(0xFF458588)
private val JffColor = Color(0xFFD79921)
private val LostColor = Color(0xFFCC241D)

/** A probe slower than this counts as a stall. */
private const val STALL_MS = 100.0

/** The area to check how stable the connection to the PC is: see [ConnectionTest]. */
@Composable
fun ConnectionTestScreen(app: JfconnectApp, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val test = remember { ConnectionTest(scope, app.client) }
    val running by test.running.collectAsState()
    val samples by test.samples.collectAsState()
    val totals by test.totals.collectAsState()
    val link by app.client.link.collectAsState()
    val view = LocalView.current

    // the test is only meant to run while this screen is in front, and the screen stays on meanwhile
    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(Unit) { onDispose { test.stop() } }

    Column(Modifier.fillMaxSize()) {
        TopBar("Connection test", onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = running || link == Link.Connected,
                    onClick = { if (running) test.stop() else test.start() },
                    modifier = Modifier.weight(1f),
                ) { Text(if (running) "Stop" else "Start") }
                OutlinedButton(onClick = { test.reset() }, modifier = Modifier.weight(1f)) { Text("Reset") }
            }
            Text(
                when {
                    link != Link.Connected -> "Not connected to the PC"
                    running -> "Probing ten times a second: ping (phone ↔ jfremote) and jff ping (phone ↔ jfremote ↔ jff)"
                    else -> "Leave it running while the lag happens, then look for the red marks and the peaks"
                },
                style = MaterialTheme.typography.bodySmall,
            )

            Graph(samples)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("● ping", color = WsColor, style = MaterialTheme.typography.labelMedium)
                Text("● jff ping", color = JffColor, style = MaterialTheme.typography.labelMedium)
                Text("▌ no answer", color = LostColor, style = MaterialTheme.typography.labelMedium)
            }

            val ws = samples.mapNotNull { it.ws }
            val jff = samples.mapNotNull { it.jff }
            val server = samples.mapNotNull { it.server }
            Stats(
                "Last 60 s (ms)",
                listOf(
                    StatRow("ping", ws, samples.lastOrNull()?.ws, WsColor),
                    StatRow("jff ping", jff, samples.lastOrNull()?.jff, JffColor),
                    StatRow("jfremote ↔ jff", server, samples.lastOrNull()?.server, JffColor),
                ),
            )

            Text(
                "Since the start: ${totals.sent} probes, ${totals.wsLost} pings and ${totals.jffLost} jff pings without " +
                    "an answer in 2 s, connection dropped ${totals.drops} times. Worst: ping ${totals.worstWs.toInt()} ms, " +
                    "jff ping ${totals.worstJff.toInt()} ms.",
                style = MaterialTheme.typography.bodyMedium,
            )
            samples.lastOrNull { it.jffError != null }?.let {
                Text("jff did not answer: ${it.jffError}", color = MaterialTheme.colorScheme.error)
            }
            Text(
                "Both slow: the network or jfremote's message loop. Only jff ping slow: jff or its pointer stream " +
                    "(the last row says how much of it is between jfremote and jff).",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun Graph(samples: List<PingSample>) {
    val grid = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(160.dp)
            .background(MaterialTheme.colorScheme.surface),
    ) {
        // the scale grows when something is slow, never below 100 ms, never above 1 s
        val top = (samples.maxOfOrNull { maxOf(it.ws ?: 0.0, it.jff ?: 0.0) } ?: 0.0).coerceIn(100.0, 1000.0)
        val stepX = size.width / (ConnectionTest.WINDOW - 1)
        fun y(ms: Double) = size.height - (ms.coerceAtMost(top) / top * size.height).toFloat()

        drawLine(grid, Offset(0f, y(STALL_MS)), Offset(size.width, y(STALL_MS)), strokeWidth = 1f)

        // the newest sample is at the right edge
        val first = ConnectionTest.WINDOW - samples.size
        fun series(color: Color, pick: (PingSample) -> Double?) {
            val path = Path()
            var open = false
            samples.forEachIndexed { i, sample ->
                val value = pick(sample)
                if (value == null) {
                    open = false
                } else {
                    val x = (first + i) * stepX
                    if (open) path.lineTo(x, y(value)) else path.moveTo(x, y(value))
                    open = true
                }
            }
            drawPath(path, color, style = Stroke(width = 2f))
        }
        series(WsColor) { it.ws }
        series(JffColor) { it.jff }

        samples.forEachIndexed { i, sample ->
            if (sample.ws == null || (sample.jff == null && sample.jffError == null)) {
                val x = (first + i) * stepX
                drawLine(LostColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2f)
            }
        }
    }
    val scale = (samples.maxOfOrNull { maxOf(it.ws ?: 0.0, it.jff ?: 0.0) } ?: 0.0).coerceIn(100.0, 1000.0).toInt()
    Text("0 to $scale ms, 60 s wide, the grey line is ${STALL_MS.toInt()} ms", style = MaterialTheme.typography.labelSmall)
}

private class StatRow(val name: String, val values: List<Double>, val last: Double?, val color: Color)

@Composable
private fun Stats(title: String, rows: List<StatRow>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        StatLine("", listOf("last", "avg", "p95", "max", ">100"), MaterialTheme.colorScheme.onSurface)
        rows.forEach { row ->
            val v = row.values
            val sorted = v.sorted()
            StatLine(
                row.name,
                listOf(
                    row.last?.let { fmt(it) } ?: "–",
                    if (v.isEmpty()) "–" else fmt(v.average()),
                    if (v.isEmpty()) "–" else fmt(sorted[minOf(sorted.size - 1, (sorted.size * 0.95).toInt())]),
                    if (v.isEmpty()) "–" else fmt(sorted.last()),
                    v.count { it > STALL_MS }.toString(),
                ),
                row.color,
            )
        }
    }
}

private fun fmt(ms: Double) = if (ms < 10) "%.1f".format(ms) else ms.toInt().toString()

@Composable
private fun StatLine(name: String, cells: List<String>, color: Color) {
    Row(Modifier.fillMaxWidth()) {
        Text(name, Modifier.weight(2.2f), color = color, style = MaterialTheme.typography.bodyMedium)
        cells.forEach { Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium) }
    }
}
