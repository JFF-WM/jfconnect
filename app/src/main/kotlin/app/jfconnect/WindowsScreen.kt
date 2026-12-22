package app.jfconnect

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Pictures a second for each window on screen. jff draws and encodes every picture on its main
 * thread, and a card one per row is big (up to [MAX_THUMB_PX] wide, so 3 or so cards on screen
 * cost a lot more per picture than six small ones did): raise this only after watching the PC while
 * the screen is open. A window that stops changing is looked at twice a second by the server,
 * whatever this says.
 */
private const val LIVE_FPS = 4

/** The widest picture asked for, in pixels: sharp on a phone, without sending more than it shows. */
private const val MAX_THUMB_PX = 960

/** The thumbnails are 16:10 boxes, the server fits each window picture inside the box asked for. */
private const val THUMB_ASPECT = 1.6f

/**
 * Every window on the PC as a thumbnail, drawn once when its card first shows (not live: that is
 * what view and play are for, and a live picture of every window slows jff down). Tap one to
 * focus it (jff switches workspace if the window is on another) and go back to the remote. The
 * server only draws pictures while this screen is open, and only for the cards that are on screen.
 */
@Composable
fun WindowsScreen(
    app: JfconnectApp,
    onBack: () -> Unit,
    onFocused: () -> Unit,
    onPlay: (Int) -> Unit,
    onView: (Int) -> Unit,
    onPhone: (Int) -> Unit,
) {
    val stream = app.windows
    val windows by stream.windows.collectAsState()
    val frames by stream.frames.collectAsState()
    val link by stream.link.collectAsState()
    val error by stream.error.collectAsState()
    val serverConfig by app.client.serverConfig.collectAsState()
    val autoRules by app.autoPlay.rules.collectAsState()
    val scope = rememberCoroutineScope()

    // ask for pictures as big as a card is wide, in pixels: nothing is wasted and nothing is blurry
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    // one card per row on a phone, so a window is big enough to see what it is about
    val columns = if (screenWidthDp >= 600) 2 else 1
    val cardDp = (screenWidthDp - 24 - 8 * (columns - 1)) / columns
    val boxW = with(LocalDensity.current) { cardDp.dp.roundToPx() }.coerceAtMost(MAX_THUMB_PX)
    val boxH = (boxW / THUMB_ASPECT).toInt()

    DisposableEffect(boxW) {
        stream.open(boxW, boxH, LIVE_FPS, owner = "windows", once = true)
        onDispose { stream.close(owner = "windows") }
    }
    // the app drops the main socket when it goes to the background: the pictures stop with it
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stream.close(owner = "windows") }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { stream.open(boxW, boxH, LIVE_FPS, owner = "windows", once = true) }

    val grid = rememberLazyGridState()
    LaunchedEffect(grid) {
        snapshotFlow { grid.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Int } }
            .distinctUntilChanged()
            .collect { stream.setVisible(it, owner = "windows") }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Windows", onBack)

        val problem = error ?: (link as? Link.Failed)?.reason
        if (problem != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(problem, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = { stream.close(owner = "windows"); stream.open(boxW, boxH, LIVE_FPS, owner = "windows", once = true) }) { Text("Retry") }
            }
        } else if (link != Link.Connected) {
            Text("Connecting…", modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        } else if (windows.isEmpty()) {
            Text("No windows open", modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = grid,
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(windows, key = { it.id }) { window ->
                WindowCard(
                    window,
                    frame = frames[window.id],
                    iconUrl = app.api.appIconUrl(window.appId.ifBlank { "application-x-executable" }),
                    onClick = {
                        scope.launch {
                            try {
                                app.api.focusWindow(window.id)
                                onFocused()
                            } catch (e: Exception) {
                                app.client.say(e.message ?: "Could not focus the window")
                            }
                        }
                    },
                    onPlay = { onPlay(window.id) },
                    onView = { onView(window.id) },
                    onPhone = if (serverConfig.phoneScreen) ({ onPhone(window.id) }) else null,
                    autoOn = autoRules.any { it.matches(window) },
                    onAuto = {
                        val name = window.title.ifBlank { window.appId }
                        if (autoRules.any { it.matches(window) }) {
                            app.autoPlay.remove(window)
                            app.client.say("Auto-play off: $name")
                        } else if (app.autoPlay.add(window)) {
                            app.client.say("Auto-play on: $name opens in Gaming Mode when it starts")
                        } else {
                            app.client.say("This window has no app id or title to recognise it by")
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun WindowCard(
    window: WindowEntry,
    frame: androidx.compose.ui.graphics.ImageBitmap?,
    iconUrl: String,
    onClick: () -> Unit,
    onPlay: () -> Unit,
    onView: () -> Unit,
    /** Null when the PC cannot send a window to the phone. */
    onPhone: (() -> Unit)?,
    autoOn: Boolean,
    onAuto: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (window.focused) Modifier.border(2.dp, Jff.accent, shape) else Modifier)
            .clickable(onClick = onClick),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(THUMB_ASPECT).background(Jff.base),
            contentAlignment = Alignment.Center,
        ) {
            if (window.private) {
                Text("Private window", style = MaterialTheme.typography.labelLarge)
            } else if (frame != null) {
                Image(
                    bitmap = frame,
                    contentDescription = window.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // before the first picture (or for a window jff cannot draw): the app's icon
                AsyncImage(model = iconUrl, contentDescription = null, modifier = Modifier.size(40.dp))
            }
            if (window.minimized) {
                Text(
                    "minimized",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Jff.base.copy(alpha = 0.8f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(model = iconUrl, contentDescription = null, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (window.private) "Private window" else window.title.ifBlank { window.appId },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val where = listOfNotNull(window.output, window.workspace?.let { "ws $it" }).joinToString(" · ")
                if (where.isNotEmpty()) {
                    Text(
                        where,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (!window.private) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                if (onPhone != null) TextButton(onClick = onPhone) { Text("To phone") }
                TextButton(onClick = onView) { Text("View") }
                TextButton(onClick = onPlay) { Text("Play") }
                TextButton(
                    onClick = onAuto,
                    modifier = if (autoOn) {
                        Modifier.clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.3f))
                    } else {
                        Modifier
                    },
                ) { Text("Auto") }
            }
        }
    }
}