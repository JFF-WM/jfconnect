package app.jfconnect

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class Closing { Ask, Busy, StillOpen, Failed }

/**
 * Asks, then closes a game on the PC with [close], which gets whether to force it and says whether it is
 * gone. Drawn over the screen and not a dialog: a window of its own would bring the system bars back
 * over the game.
 */
@Composable
fun CloseGame(name: String?, close: suspend (force: Boolean) -> Boolean, onClosed: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val game = name ?: "the game"
    var step by remember { mutableStateOf(Closing.Ask) }
    var problem by remember { mutableStateOf("") }

    fun go(force: Boolean) {
        step = Closing.Busy
        scope.launch {
            try {
                if (close(force)) onClosed() else step = Closing.StillOpen
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message ?: "The PC did not answer"
                step = Closing.Failed
            }
        }
    }

    val dismiss = { if (step != Closing.Busy) onDismiss() }
    BackHandler(onBack = dismiss)
    Box(
        Modifier
            .fillMaxSize()
            // above the bar and the gamepad
            .zIndex(2f)
            .background(Color.Black.copy(alpha = 0.6f))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = dismiss),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .padding(24.dp)
                .widthIn(max = 360.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surface)
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                when (step) {
                    Closing.Ask -> "Close $game?"
                    Closing.Busy -> "Closing $game"
                    Closing.StillOpen -> "${game.replaceFirstChar { it.uppercase() }} is still open"
                    Closing.Failed -> "It could not be closed"
                },
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (step == Closing.Busy) {
                CircularProgressIndicator(Modifier.padding(bottom = 12.dp).size(32.dp))
                return@Column
            }
            Text(
                when (step) {
                    Closing.StillOpen -> "It may be asking something first. Forcing it ends it at once, and what is not saved is lost."
                    Closing.Failed -> problem
                    else -> "What is not saved is lost."
                },
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(if (step == Closing.Failed) "OK" else "Keep it open") }
                if (step != Closing.Failed) {
                    TextButton(onClick = { go(force = step == Closing.StillOpen) }) {
                        Text(if (step == Closing.StillOpen) "Force it" else "Close", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}
