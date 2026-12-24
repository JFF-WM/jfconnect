package app.jfconnect

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import java.time.LocalDate

private val GAP = 12.dp
private val TILE = 146.dp
private const val TASKS_SHOWN = 5

/** The colours of a tile: its ground, its text, and what stands out on it. The same as jfshell's. */
private class Look(val ground: Color, val ink: Color, val mark: Color)

private val Amber = Look(Color(0xFFFAC24D), Color(0xFF241800), Color(0xFF241800))
private val Sea = Look(Color(0xFF17405A), Color(0xFFE0F3FF), Color(0xFF6FC7F2))
private val Green = Look(Color(0xFF1F4A33), Color(0xFFEAFBEF), Color(0xFF73D98C))
private val Blue = Look(Color(0xFF2857BD), Color.White, Color.White)
private val Violet = Look(Color(0xFF3A2F63), Color(0xFFECE6FF), Color(0xFFB9A8FF))
private val Looks = listOf(Violet, Blue, Green, Sea)

@Composable
private fun plainLook() = Look(Jff.surface, Jff.text, Jff.accent)

@Composable
internal fun Words(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    size: Int = 15,
    weight: FontWeight = FontWeight.Normal,
    lines: Int = 1,
    struck: Boolean = false,
) {
    Text(
        text,
        color = color,
        fontSize = size.sp,
        lineHeight = (size * 1.3f).sp,
        fontWeight = weight,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
        textDecoration = if (struck) TextDecoration.LineThrough else null,
        modifier = modifier,
    )
}

@Composable
internal fun Glyph(icon: ImageVector, color: Color, name: String? = null, size: Dp = 24.dp) {
    Icon(icon, contentDescription = name, tint = color, modifier = Modifier.size(size))
}

@Composable
internal fun RoundButton(icon: ImageVector, name: String, ground: Color, ink: Color, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).background(ground).clickable(onClickLabel = name, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Glyph(icon, ink, name, 22.dp) }
}

@Composable
internal fun PillButton(text: String, ground: Color, ink: Color, modifier: Modifier = Modifier, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(
        modifier.height(48.dp).clip(CircleShape).background(ground).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Glyph(icon, ink, size = 20.dp)
        Words(text, ink, weight = FontWeight.SemiBold)
    }
}

/** The box of a list item. */
@Composable
internal fun TickBox(done: Boolean, color: Color = Jff.accent, tick: Color = Jff.onAccent) {
    val shape = RoundedCornerShape(7.dp)
    Box(
        Modifier.size(24.dp).clip(shape)
            .then(if (done) Modifier.background(color) else Modifier.border(2.dp, Jff.textDim, shape)),
        contentAlignment = Alignment.Center,
    ) { if (done) Glyph(Tabler.Check, tick, size = 18.dp) }
}

/**
 * jfshell's notes on the phone: what comes next, the list to tick and the notes as tiles, and a line
 * to write. All of it works without the PC, which gets the changes when it is back.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NotesScreen(app: JfconnectApp, onBack: () -> Unit, onOpen: (String?) -> Unit) {
    val state by app.notes.state.collectAsState()
    val link by app.client.link.collectAsState()
    val now by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(15_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    val notes = remember(state.notes) { shownNotes(state.notes) }
    // null: not searching
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(enabled = query != null) { query = null }
    LaunchedEffect(Unit) { app.notes.syncSoon(0) }

    Column(
        Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.navigationBars).imePadding()
            .padding(start = 16.dp, end = 16.dp, top = 10.dp),
        verticalArrangement = Arrangement.spacedBy(GAP),
    ) {
        Header(query, status(state, link == Link.Connected), onQuery = { query = it }, onBack = onBack)
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GAP),
            contentPadding = PaddingValues(bottom = GAP),
        ) {
            val words = query?.trim().orEmpty()
            if (words.isNotEmpty()) {
                val found = notes.filter { it.matches(words) }
                if (found.isEmpty()) item { Words("No note says that", Jff.textDim, Modifier.padding(8.dp)) }
                pairs(app, found, now, 0, onOpen)
            } else {
                val board = board(notes)
                // two small tiles stand beside the list
                val beside = listOfNotNull(board.progress, board.later).toMutableList()
                val rest = board.rest.toMutableList()
                while (beside.size < 2 && rest.isNotEmpty()) beside += rest.removeAt(0)
                item(key = "next") { NextTile(app, board.next, now, onOpen) }
                item(key = "tasks") {
                    Row(
                        Modifier.fillMaxWidth().height(TILE * 2 + GAP),
                        horizontalArrangement = Arrangement.spacedBy(GAP),
                    ) {
                        TasksTile(app, board.tasks, Modifier.weight(1f).fillMaxHeight(), onOpen)
                        if (beside.isNotEmpty()) {
                            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(GAP)) {
                                beside.forEachIndexed { place, note ->
                                    SmallTile(app, note, now, if (place == 0) Sea else Green, Modifier.weight(1f).fillMaxWidth(), onOpen)
                                }
                            }
                        }
                    }
                }
                pairs(app, rest, now, 0, onOpen)
            }
        }
        val trashed by app.trashedNote.collectAsState()
        trashed?.let { uid ->
            LaunchedEffect(uid) {
                delay(8000)
                app.trashedNote.value = null
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Jff.raised).padding(start = 20.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Words("Moved to the trash", Jff.text, Modifier.weight(1f))
                PillButton("Undo", Color.Transparent, Jff.accent) {
                    app.notes.setTrashed(uid, false)
                    app.trashedNote.value = null
                }
            }
        }
        WriteBar(
            onNote = { app.notes.add(it) },
            onTask = { app.notes.addTask(it) },
            onEmpty = { onOpen(null) },
        )
    }
}

/** What to know about the PC, null when all is well. */
private fun status(state: NotesState, connected: Boolean): String? = when {
    connected && state.error != null -> state.error
    state.waiting > 0 && !connected ->
        if (state.waiting == 1) "1 change waits for the PC" else "${state.waiting} changes wait for the PC"
    !state.synced && !connected -> "Connect to the PC once to get its notes"
    !connected -> "Without the PC"
    else -> null
}

@Composable
private fun Header(query: String?, status: String?, onQuery: (String?) -> Unit, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundButton(Tabler.ArrowLeft, "Back", Jff.surface, Jff.text) { if (query != null) onQuery(null) else onBack() }
        if (query == null) {
            Column(Modifier.weight(1f)) {
                Words(weekday(LocalDate.now()), Jff.text, size = 24, weight = FontWeight.SemiBold)
                if (status != null) Words(status, Jff.textDim, size = 13)
            }
            RoundButton(Tabler.Search, "Search", Jff.surface, Jff.text) { onQuery("") }
        } else {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            Box(Modifier.weight(1f).height(48.dp).clip(CircleShape).background(Jff.surface).padding(horizontal = 20.dp), contentAlignment = Alignment.CenterStart) {
                Line(query, "Search", Jff.text, Jff.textDim, Modifier.focusRequester(focus)) { onQuery(it) }
            }
        }
    }
}

/** One line to write in, with [hint] while it is empty. */
@Composable
private fun Line(
    value: String,
    hint: String,
    ink: Color,
    dim: Color,
    modifier: Modifier = Modifier,
    size: Int = 16,
    onDone: () -> Unit = {},
    onChange: (String) -> Unit,
) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        textStyle = LocalTextStyle.current.copy(color = ink, fontSize = size.sp),
        cursorBrush = SolidColor(ink),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        decorationBox = { field ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Words(hint, dim, size = size)
                field()
            }
        },
    )
}

// ---- tiles ----------------------------------------------------------------------------------------

@Composable
private fun Tile(look: Look, modifier: Modifier, onClick: (() -> Unit)? = null, pad: Dp = 18.dp, content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(26.dp)).background(look.ground)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(pad),
        content = content,
    )
}

/** What reminds next, with the time that is left. */
@Composable
private fun NextTile(app: JfconnectApp, note: Note?, now: Long, onOpen: (String?) -> Unit) {
    if (note == null) {
        Tile(Amber, Modifier.fillMaxWidth()) {
            Column {
                Words("Nothing planned", Amber.ink, size = 22, weight = FontWeight.SemiBold)
                Words("Reminders count down here", Amber.ink, size = 14)
            }
        }
        return
    }
    val at = note.nextReminder
    Tile(Amber, Modifier.fillMaxWidth(), onClick = { onOpen(note.uid) }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Words(describeTime(at, "", now), Amber.ink, weight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Words(note.shownTitle, Amber.ink, size = 26, weight = FontWeight.SemiBold, lines = 2)
                    val about = preview(note.text)
                    if (about.isNotEmpty() && about != note.shownTitle) Words(about, Amber.ink, size = 14)
                }
                val left = countdown(at, now)
                Words(left, Amber.ink, size = if (' ' in left) 30 else 52, weight = FontWeight.SemiBold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Done", Amber.ink, Color(0xFFFFE6AE), Modifier.weight(1f), Tabler.Check) { app.notes.reminderDone(note.uid) }
                PillButton("10 min later", Amber.ink.copy(alpha = 0.14f), Amber.ink, Modifier.weight(1f)) { app.notes.reminderLater(note.uid) }
            }
        }
    }
}

@Composable
private fun TasksTile(app: JfconnectApp, note: Note?, modifier: Modifier, onOpen: (String?) -> Unit) {
    val look = plainLook()
    Tile(look, modifier, onClick = note?.let { { onOpen(it.uid) } }, pad = 0.dp) {
        Column(Modifier.padding(top = 16.dp, bottom = 10.dp)) {
            Words(
                note?.shownTitle ?: "Tasks", look.ink,
                Modifier.padding(horizontal = 18.dp).padding(bottom = 6.dp), size = 19, weight = FontWeight.SemiBold,
            )
            if (note == null) {
                Words("Nothing to do. Write the first one below.", Jff.textDim, Modifier.padding(horizontal = 18.dp), size = 14, lines = 3)
                return@Column
            }
            val all = items(note.text).sortedBy { it.done }
            for (item in all.take(TASKS_SHOWN)) {
                Row(
                    Modifier.fillMaxWidth().height(42.dp)
                        .toggleable(value = item.done, role = Role.Checkbox) { app.notes.setDone(note.uid, item, it) }
                        .padding(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TickBox(item.done)
                    Words(item.text, if (item.done) Jff.textDim else look.ink, Modifier.weight(1f), struck = item.done)
                }
            }
            if (all.size > TASKS_SHOWN) {
                Words("${all.size - TASKS_SHOWN} more", look.mark, Modifier.padding(horizontal = 18.dp, vertical = 4.dp), size = 14, weight = FontWeight.SemiBold)
            }
        }
    }
}

/** A note on a small tile: its picture, its list, its reminder or its text. */
@Composable
private fun SmallTile(app: JfconnectApp, note: Note, now: Long, look: Look, modifier: Modifier, onOpen: (String?) -> Unit) {
    val open = { onOpen(note.uid) }
    val picture = note.images.firstOrNull()
    if (picture != null) {
        Tile(Blue, modifier, open, pad = 0.dp) {
            AsyncImage(
                model = app.api.noteImageUrl(picture),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
            Box(Modifier.align(Alignment.BottomStart).padding(10.dp).clip(RoundedCornerShape(13.dp)).background(Color(0xFF0B1020)).padding(horizontal = 12.dp, vertical = 6.dp)) {
                Words(note.shownTitle, Color(0xFFF2F2F7), size = 14, weight = FontWeight.SemiBold)
            }
        }
        return
    }
    val list = items(note.text)
    Tile(look, modifier, open) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Words(note.shownTitle, look.ink, Modifier.weight(1f), size = 17, weight = FontWeight.SemiBold, lines = 2)
                if (note.pinned) Glyph(Tabler.Pin, look.mark, "Pinned", 18.dp)
            }
            when {
                note.nextReminder > 0 -> Words(describeTime(note.nextReminder, note.repeat, now), look.ink.copy(alpha = 0.8f), size = 14, lines = 2)
                list.isNotEmpty() -> Words("${list.count { it.done }} of ${list.size} done", look.ink.copy(alpha = 0.8f), size = 14)
                else -> {
                    val text = plain(note.text)
                    if (text.isNotEmpty() && text != note.shownTitle) Words(text, look.ink.copy(alpha = 0.86f), size = 14, lines = 4)
                }
            }
        }
        Box(Modifier.align(Alignment.BottomEnd)) {
            when {
                note.nextReminder > 0 -> Glyph(if (note.repeat.isEmpty()) Tabler.Bell else Tabler.Repeat, look.mark, size = 34.dp)
                list.isNotEmpty() -> Ring(list.count { it.done } / list.size.toFloat(), look.mark)
            }
        }
    }
}

@Composable
private fun Ring(part: Float, color: Color) {
    Canvas(Modifier.size(54.dp)) {
        val line = 9.dp.toPx()
        val from = Offset(line / 2, line / 2)
        val box = Size(size.width - line, size.height - line)
        drawArc(color.copy(alpha = 0.22f), 0f, 360f, false, from, box, style = Stroke(line))
        if (part > 0f) drawArc(color, -90f, 360f * part, false, from, box, style = Stroke(line, cap = StrokeCap.Round))
    }
}

/** Notes in rows of two. */
private fun androidx.compose.foundation.lazy.LazyListScope.pairs(
    app: JfconnectApp,
    notes: List<Note>,
    now: Long,
    first: Int,
    onOpen: (String?) -> Unit,
) {
    val rows = notes.chunked(2).mapIndexed { place, pair -> place * 2 + first to pair }
    items(rows, key = { it.second.first().uid }) { (place, pair) ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GAP)) {
            pair.forEachIndexed { side, note ->
                SmallTile(app, note, now, Looks[(place + side) % Looks.size], Modifier.weight(1f).height(TILE), onOpen)
            }
            if (pair.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}

// ---- writing --------------------------------------------------------------------------------------

/** What's on your mind: becomes a note or a task. Empty, the button opens an empty note. */
@Composable
private fun WriteBar(onNote: (String) -> Unit, onTask: (String) -> Unit, onEmpty: () -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val ink = Jff.onAccent
    fun take(use: (String) -> Unit) {
        val line = text.trim()
        text = ""
        if (line.isNotEmpty()) use(line)
    }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(32.dp)).background(Jff.accent).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.height(48.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Line(text, "What’s on your mind?", ink, ink.copy(alpha = 0.85f), Modifier.weight(1f), 17, onDone = { take(onNote) }) {
                text = it.take(NOTE_MAX_TITLE)
            }
            if (text.isBlank()) RoundButton(Tabler.Note, "New note", ink, Jff.accent, onEmpty)
        }
        if (text.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Add task", ink, Jff.accent, Modifier.weight(1f), Tabler.Checkbox) { take(onTask) }
                PillButton("Add note", ink, Jff.accent, Modifier.weight(1f), Tabler.Note) { take(onNote) }
            }
        }
    }
}
