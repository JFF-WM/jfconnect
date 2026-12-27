package app.jfconnect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

/** The PC's games: a tap plays one here, on a screen of its own on the PC. */
@Composable
fun GamesScreen(app: JfconnectApp, onBack: () -> Unit, onPlay: (LibraryGame) -> Unit) {
    val settings by app.settings.collectAsState()
    var games by remember { mutableStateOf<Loaded<List<LibraryGame>>>(Loaded.Loading) }
    var query by rememberSaveable { mutableStateOf("") }

    var closing by remember { mutableStateOf<LibraryGame?>(null) }
    var changed by remember { mutableStateOf(0) }

    LaunchedEffect(settings, changed) { games = load { app.api.games() } }

    Box(Modifier.fillMaxSize()) {
        GamesList(games, query, { query = it }, onBack, onPlay, onClose = { closing = it })
        closing?.let { game ->
            CloseGame(
                game.name,
                close = { force -> app.api.closeGame(game.id, force) },
                onClosed = {
                    closing = null
                    changed++
                },
                onDismiss = { closing = null },
            )
        }
    }
}

@Composable
private fun GamesList(
    games: Loaded<List<LibraryGame>>,
    query: String,
    onQuery: (String) -> Unit,
    onBack: () -> Unit,
    onPlay: (LibraryGame) -> Unit,
    onClose: (LibraryGame) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        TopBar("Games", onBack)
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            placeholder = { Text("Search games") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        )
        LoadedBox(games) { all ->
            val shown = all.filter { it.name.contains(query.trim(), ignoreCase = true) }
            if (shown.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (all.isEmpty()) "No games found on the PC" else "No game with that name")
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(108.dp),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(shown, key = { it.id }) { game -> GameCard(game, onClick = { onPlay(game) }, onClose = { onClose(game) }) }
                }
            }
        }
    }
}

@Composable
private fun GameCard(game: LibraryGame, onClick: () -> Unit, onClose: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            // what is left when the picture cannot be had
            Text(
                game.name.take(1).uppercase(),
                style = MaterialTheme.typography.displaySmall,
                color = Jff.textDim,
            )
            if (game.icon != null) {
                // an application: a small square picture
                AsyncImage(
                    model = game.cover ?: game.icon,
                    contentDescription = null,
                    modifier = Modifier.size(72.dp).background(MaterialTheme.colorScheme.surfaceVariant),
                )
            } else if (game.cover != null) {
                AsyncImage(
                    model = game.cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (game.running) {
                Text(
                    "Continue",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.primary)
                        .padding(vertical = 4.dp),
                )
                Text(
                    "✕",
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .clickable(onClickLabel = "Close ${game.name}", onClick = onClose)
                        .padding(6.dp)
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f))
                        .padding(top = 5.dp),
                )
            }
        }
        Text(
            game.name,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 2.dp, end = 2.dp, top = 6.dp),
        )
        Text(
            if (game.minutes >= 60) "${game.store} · ${game.minutes / 60} h" else game.store,
            style = MaterialTheme.typography.labelSmall,
            color = Jff.textDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}
