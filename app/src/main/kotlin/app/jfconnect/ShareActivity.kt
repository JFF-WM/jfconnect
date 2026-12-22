package app.jfconnect

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the small card in the middle of the screen says. */
private sealed interface ShareState {
    data class Working(val text: String) : ShareState
    data class Done(val text: String) : ShareState
    data class Failed(val text: String) : ShareState
}

/**
 * The "Send to PC" entry of the Android share sheet. Shows a small card over the app the person came
 * from, sends the shared files (or the shared text, to the PC clipboard) and closes itself.
 */
class ShareActivity : ComponentActivity() {
    private val app get() = application as JfconnectApp
    private var state by mutableStateOf<ShareState>(ShareState.Working("Connecting to the PC…"))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val pcTheme = app.pcTheme.value
            JffTheme(isDarkTheme(app.settings.value.theme, pcTheme), pcTheme) { ShareCard(state, onDismiss = { finish() }) }
        }
        // a rotation or a second share must not run it twice
        if (savedInstanceState == null) lifecycleScope.launch { share(intent) }
    }

    // the same connection the remote screen uses; it is dropped again when this card closes
    override fun onStart() {
        super.onStart()
        // no monitor scaling for a share: the card is open for a moment
        app.client.start(app.settings.value, applyScale = false)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) app.client.stop()
    }

    private suspend fun share(intent: Intent) {
        if (!app.settings.value.configured) {
            state = ShareState.Failed("This phone is not paired with a PC yet. Open jfconnect and pair first.")
            delay(3500)
            finish()
            return
        }

        val uris = sharedUris(intent)
        val text = if (uris.isEmpty()) intent.getStringExtra(Intent.EXTRA_TEXT) else null

        when {
            uris.isNotEmpty() -> {
                val results = uploadUris(app, this, uris) { n, total, name ->
                    state = ShareState.Working(if (total == 1) "Sending $name…" else "Sending $n of $total: $name…")
                }
                val failed = results.filter { !it.ok }
                if (failed.isEmpty()) {
                    val sent = results.size
                    state = ShareState.Done(
                        if (sent == 1) results[0].text.removePrefix("File uploaded successfully: ").let { "Sent: $it" }
                        else "Sent $sent files to the PC",
                    )
                    delay(1500)
                } else {
                    val ok = results.size - failed.size
                    state = ShareState.Failed(
                        (if (ok > 0) "Sent $ok of ${results.size}. " else "") + failed.first().text.removePrefix("Failed to upload file: "),
                    )
                    delay(4500)
                }
            }
            !text.isNullOrBlank() -> {
                // a link or some text shared from another app: it lands on the PC clipboard
                if (app.client.awaitConnected(10_000) && app.client.send("set_clipboard", text)) {
                    state = ShareState.Done("Text copied to the PC clipboard")
                    delay(1500)
                } else {
                    state = ShareState.Failed("Not connected to the PC")
                    delay(3500)
                }
            }
            else -> {
                state = ShareState.Failed("Nothing to send")
                delay(2500)
            }
        }
        finish()
    }

    /** The files of a share: EXTRA_STREAM (one or several), else whatever the clip data carries. */
    private fun sharedUris(intent: Intent): List<Uri> {
        val streams = when (intent.action) {
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        }
        if (streams.isNotEmpty()) return streams
        val clip = intent.clipData ?: return emptyList()
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    }
}

@Composable
private fun ShareCard(state: ShareState, onDismiss: () -> Unit) {
    val accent = when (state) {
        is ShareState.Working -> Jff.accent
        is ShareState.Done -> Jff.success
        is ShareState.Failed -> Jff.error
    }
    val text = when (state) {
        is ShareState.Working -> state.text
        is ShareState.Done -> state.text
        is ShareState.Failed -> state.text
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .padding(32.dp)
                .widthIn(max = 320.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(Jff.surface)
                .border(1.dp, Jff.border, RoundedCornerShape(28.dp))
                // taps on the card itself do not close it
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            AssetIcon("app/menu.svg", Modifier.size(44.dp))
            Text("Send to PC", color = Jff.textDim, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Text(text, color = Jff.text, fontSize = 15.sp, textAlign = TextAlign.Center)
            if (state is ShareState.Working) {
                CircularProgressIndicator(color = accent, strokeWidth = 3.dp, modifier = Modifier.size(28.dp))
            } else {
                Box(Modifier.clip(RoundedCornerShape(50)).background(accent.copy(alpha = 0.25f)).padding(horizontal = 14.dp, vertical = 4.dp)) {
                    Text(if (state is ShareState.Done) "Done" else "Not sent", color = accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
