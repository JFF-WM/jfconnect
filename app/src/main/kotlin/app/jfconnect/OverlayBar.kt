package app.jfconnect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/** Size of the collapsed handle plus its margin: other overlays keep clear of this corner strip. */
val OVERLAY_HANDLE_CLEARANCE = 44.dp

/**
 * The floating bar of view mode and play mode. "Hide" folds it into a small round handle in the
 * top-right corner; tapping the handle brings the bar back. Drawn over the picture, so the whole
 * screen is the PC's window while it is folded. Above everything else there, the gamepad too: that takes
 * the touches of the whole screen.
 */
@Composable
fun BoxScope.CollapsibleOverlayBar(
    collapsed: Boolean,
    onCollapsedChange: (Boolean) -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    if (collapsed) {
        Text(
            text = "☰",
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .zIndex(1f)
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .size(32.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable { onCollapsedChange(false) }
                .padding(top = 5.dp),
        )
    } else {
        Row(
            modifier = Modifier
                .zIndex(1f)
                .align(Alignment.TopCenter)
                // the game may have none
                .pointerHoverIcon(PointerIcon.Default)
                .padding(top = 8.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.Black.copy(alpha = 0.55f))
                // on a narrow phone the last buttons would be off the screen
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            content()
            TextButton(onClick = { onCollapsedChange(true) }) {
                Text("Hide", color = Color.White.copy(alpha = 0.7f))
            }
        }
    }
}
