package app.jfconnect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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

/** What a screen got from the server: still loading, a list, or the reason it failed. */
private sealed interface Loaded<out T> {
    data object Loading : Loaded<Nothing>
    data class Ok<T>(val value: T) : Loaded<T>
    data class Err(val message: String) : Loaded<Nothing>
}

@Composable
private fun <T> LoadedBox(state: Loaded<List<T>>, content: @Composable (List<T>) -> Unit) {
    when (state) {
        Loaded.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        is Loaded.Err -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(state.message, color = MaterialTheme.colorScheme.error)
        }
        is Loaded.Ok -> content(state.value)
    }
}

private suspend fun <T> load(block: suspend () -> List<T>): Loaded<List<T>> =
    try {
        Loaded.Ok(block())
    } catch (e: Exception) {
        Loaded.Err(e.message ?: "Request failed")
    }

@Composable
fun MenuScreen(
    app: JfconnectApp,
    onBack: () -> Unit,
    onApps: () -> Unit,
    onSteam: () -> Unit,
    onCommands: () -> Unit,
    onMonitors: () -> Unit,
    onClipboard: () -> Unit,
) {
    val settings by app.settings.collectAsState()
    var cards by remember { mutableStateOf<Loaded<List<MenuCard>>>(Loaded.Loading) }
    var url by remember { mutableStateOf("") }

    LaunchedEffect(settings) { cards = load { app.api.menu() } }

    Column(Modifier.fillMaxSize()) {
        TopBar("Applications", onBack)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                placeholder = { Text("Paste your URL here") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                enabled = url.isNotBlank(),
                onClick = {
                    app.client.send("open_custom_url", url.trim())
                    onBack()
                },
            ) { Text("Open") }
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(104.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item {
                IconCard("Applications Menu", "file:///android_asset/icons/menu.svg", onClick = onApps)
            }
            item {
                IconCard("Monitors", "file:///android_asset/icons/monitors.svg", onClick = onMonitors)
            }
            item {
                IconCard("Clipboard", "file:///android_asset/icons/clipboard.svg", onClick = onClipboard)
            }
            when (val state = cards) {
                Loaded.Loading -> Unit
                is Loaded.Err -> item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                    Text(state.message, color = MaterialTheme.colorScheme.error)
                }
                is Loaded.Ok -> items(state.value) { card ->
                    IconCard(card.name, app.api.absolute(card.icon)) {
                        when {
                            card.url == "/steam" -> onSteam()
                            card.url == "/commands" -> onCommands()
                            card.url == "/apps" -> onApps()
                            card.url.startsWith("http") -> {
                                app.client.send("open_url", card.url)
                                onBack()
                            }
                            else -> app.client.say("Unknown menu card: ${card.url}")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AppsScreen(app: JfconnectApp, onBack: () -> Unit, onLaunched: () -> Unit) {
    val settings by app.settings.collectAsState()
    var apps by remember { mutableStateOf<Loaded<List<AppEntry>>>(Loaded.Loading) }
    var query by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(settings) { apps = load { app.api.apps() } }

    Column(Modifier.fillMaxSize()) {
        TopBar("Apps", onBack)
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Type to search apps...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        )
        LoadedBox(apps) { all ->
            val shown = all.filter { it.name.contains(query, ignoreCase = true) }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(92.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(shown, key = { it.command }) { entry ->
                    IconCard(entry.name, app.api.appIconUrl(entry.icon), iconSize = 48) {
                        scope.launch {
                            try {
                                app.api.launchApp(entry.command)
                                onLaunched()
                            } catch (e: Exception) {
                                app.client.say(e.message ?: "Launch failed")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SteamScreen(app: JfconnectApp, onBack: () -> Unit) {
    val settings by app.settings.collectAsState()
    var games by remember { mutableStateOf<Loaded<List<SteamGame>>>(Loaded.Loading) }

    LaunchedEffect(settings) { games = load { app.api.steam() } }

    Column(Modifier.fillMaxSize()) {
        TopBar("Steam", onBack) {
            AssetIcon("app/fullscreen.svg", Modifier.size(40.dp).clickable { app.client.send("set_fullscreen") })
        }
        LoadedBox(games) { all ->
            if (all.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No Steam games found") }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(160.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(all, key = { it.appId }) { game ->
                    // the store header images are 460x215
                    if (game.imageUrl != null) {
                        coil.compose.AsyncImage(
                            model = game.imageUrl,
                            contentDescription = game.name,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(460f / 215f)
                                .clip16()
                                .clickable { openGame(app, game) },
                        )
                    } else {
                        IconCard(game.name, null, modifier = Modifier.aspectRatio(460f / 215f)) {
                            openGame(app, game)
                        }
                    }
                }
            }
        }
    }
}

private fun Modifier.clip16() =
    this.then(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)))

// the server closes the focused window first, like the web UI did
private fun openGame(app: JfconnectApp, game: SteamGame) {
    app.client.send("open_steam_game", game.appId)
    app.client.say("Launching ${game.name}")
}
