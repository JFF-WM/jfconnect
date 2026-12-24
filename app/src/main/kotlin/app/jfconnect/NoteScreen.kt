package app.jfconnect

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import coil.compose.AsyncImage
import kotlinx.coroutines.delay

private const val SAVE_DELAY_MS = 600L

/** What is in the editor. */
private class Page(val title: String, val blocks: List<Block>) {
    val text: String get() = joinBlocks(blocks)
}

/** One note to read and write; [uid] null is a new one, stored once something is written. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NoteScreen(app: JfconnectApp, uid: String?, onBack: () -> Unit) {
    val repo = app.notes
    val state by repo.state.collectAsState()
    var id by rememberSaveable { mutableStateOf(uid) }
    val stored = remember(state, id) { state.notes.firstOrNull { it.uid == id } }

    val ids = remember { longArrayOf(0) }
    fun newId() = ids[0]++
    fun read(note: Note) = Page(note.title, blocks(note.text, ::newId))

    // the note as it was when the page was filled: what the PC changed since is found by it
    var from by remember { mutableStateOf(stored ?: Note("")) }
    var page by remember { mutableStateOf(read(from)) }
    var dirty by remember { mutableStateOf(false) }
    var focus by remember { mutableStateOf<Long?>(null) }
    val tooLong = from.text.length > NOTE_MAX_TEXT

    fun save() {
        if (!dirty) return
        dirty = false
        val text = page.text
        val known = id
        if (known != null) {
            repo.write(known, from, page.title, text)
        } else {
            if (page.title.isBlank() && preview(text).isBlank()) return
            id = repo.add(page.title, text)
        }
        from = id?.let(repo::note) ?: from
    }

    fun edit(title: String = page.title, blocks: List<Block> = page.blocks) {
        val next = Page(title.take(NOTE_MAX_TITLE), blocks)
        if (next.text.length > NOTE_MAX_TEXT) return
        page = next
        dirty = true
    }

    LaunchedEffect(page) {
        if (dirty) {
            delay(SAVE_DELAY_MS)
            save()
        }
    }
    // written on the PC meanwhile
    LaunchedEffect(stored) {
        if (stored == null || dirty) return@LaunchedEffect
        if (stored.text != page.text || stored.title != page.title.replace(Regex("\\s+"), " ").trim()) page = read(stored)
        from = stored
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { save() }
    DisposableEffect(Unit) { onDispose { save() } }

    /** An empty item after the last one, or in the place of an empty text. */
    fun addItemBlock() {
        val item = Block(newId(), "", done = false)
        val list = page.blocks.toMutableList()
        val last = list.indexOfLast { it.done != null }
        when {
            last >= 0 -> list.add(last + 1, item)
            list.last().text.isBlank() -> list[list.lastIndex] = item
            else -> list.add(item)
        }
        focus = item.id
        edit(blocks = list)
    }

    /** Enter in an item starts the next one, in an empty item it ends the list. */
    fun writeItem(place: Int, value: String) {
        val list = page.blocks.toMutableList()
        val block = list[place]
        val parts = value.split("\n")
        if (parts.size > 1 && parts.all { it.isBlank() } && block.text.isBlank()) {
            list[place] = Block(newId(), "").also { focus = it.id }
        } else {
            list[place] = block.copy(text = parts[0])
            val more = parts.drop(1).map { Block(newId(), it, done = false, indent = block.indent) }
            list.addAll(place + 1, more)
            more.lastOrNull()?.let { focus = it.id }
        }
        edit(blocks = list)
    }

    Column(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.navigationBars).imePadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(Tabler.ArrowLeft, "Back", Jff.surface, Jff.text, onBack)
            Spacer(Modifier.weight(1f))
            val known = id
            if (known != null && stored != null) {
                RoundButton(
                    Tabler.Pin, if (stored.pinned) "Unpin" else "Pin",
                    if (stored.pinned) Jff.accent else Jff.surface, if (stored.pinned) Jff.onAccent else Jff.text,
                ) { repo.setPinned(known, !stored.pinned) }
                RoundButton(Tabler.Trash, "Move to the trash", Jff.surface, Jff.text) {
                    save()
                    repo.setTrashed(known, true)
                    app.trashedNote.value = known
                    onBack()
                }
            }
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Field(page.title, "Title", 26, FontWeight.SemiBold, readOnly = tooLong) { edit(title = it.replace("\n", " ")) }
            stored?.takeIf { it.nextReminder > 0 }?.let { ReminderRow(repo, it) }
            stored?.images?.takeIf { it.isNotEmpty() }?.let { Pictures(app, it) }
            if (tooLong) Words("This note is too long to change on the phone", Jff.textDim, size = 14, lines = 2)
            page.blocks.forEachIndexed { place, block ->
                key(block.id) {
                    val requester = remember { FocusRequester() }
                    LaunchedEffect(focus) {
                        if (focus == block.id) {
                            requester.requestFocus()
                            focus = null
                        }
                    }
                    val at = Modifier.focusRequester(requester)
                    if (block.done == null) {
                        val hint = if (page.blocks.size == 1) "Write something" else ""
                        Field(block.text, hint, 17, readOnly = tooLong, modifier = at) { value ->
                            edit(blocks = page.blocks.map { if (it.id == block.id) it.copy(text = value) else it })
                        }
                    } else {
                        ItemRow(
                            block, tooLong, at,
                            onTick = { done -> edit(blocks = page.blocks.map { if (it.id == block.id) it.copy(done = done) else it }) },
                            onWrite = { writeItem(place, it) },
                            onRemove = {
                                val left = page.blocks.filter { it.id != block.id }
                                edit(blocks = left.ifEmpty { listOf(Block(newId(), "")) })
                            },
                        )
                    }
                }
            }
        }
        if (!tooLong) PillButton("Add item", Jff.surface, Jff.text, icon = Tabler.Checkbox) { addItemBlock() }
    }
}

@Composable
private fun Field(
    value: String,
    hint: String,
    size: Int,
    weight: FontWeight = FontWeight.Normal,
    color: Color = Jff.text,
    struck: Boolean = false,
    readOnly: Boolean = false,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    val style: TextStyle = LocalTextStyle.current.copy(
        color = color,
        fontSize = size.sp,
        lineHeight = (size * 1.4f).sp,
        fontWeight = weight,
        textDecoration = if (struck) TextDecoration.LineThrough else null,
    )
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth(),
        readOnly = readOnly,
        textStyle = style,
        cursorBrush = SolidColor(Jff.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        decorationBox = { field ->
            Box {
                if (value.isEmpty() && hint.isNotEmpty()) Words(hint, Jff.textDim, size = size, weight = weight)
                field()
            }
        },
    )
}

@Composable
private fun ItemRow(
    block: Block,
    readOnly: Boolean,
    field: Modifier,
    onTick: (Boolean) -> Unit,
    onWrite: (String) -> Unit,
    onRemove: () -> Unit,
) {
    val done = block.done == true
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = (block.indent.length * 8).coerceAtMost(48).dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(48.dp).toggleable(value = done, enabled = !readOnly, role = Role.Checkbox, onValueChange = onTick),
            contentAlignment = Alignment.CenterStart,
        ) { TickBox(done) }
        Box(Modifier.weight(1f)) {
            Field(block.text, "Item", 17, color = if (done) Jff.textDim else Jff.text, struck = done, readOnly = readOnly, modifier = field, onChange = onWrite)
        }
        if (!readOnly) RoundButton(Tabler.X, "Remove", Color.Transparent, Jff.textDim, onRemove)
    }
}

@Composable
private fun ReminderRow(repo: NotesRepo, note: Note) {
    val now = System.currentTimeMillis() / 1000
    val ink = Color(0xFF241800)
    Column(
        Modifier.fillMaxWidth().padding(vertical = 10.dp).clip(RoundedCornerShape(22.dp)).background(Color(0xFFFAC24D)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(Tabler.Bell, ink, size = 20.dp)
            Words(describeTime(note.nextReminder, note.repeat, now), ink, weight = FontWeight.SemiBold)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Done", ink, Color(0xFFFFE6AE), Modifier.weight(1f), Tabler.Check) { repo.reminderDone(note.uid) }
            PillButton("10 min later", ink.copy(alpha = 0.14f), ink, Modifier.weight(1f)) { repo.reminderLater(note.uid) }
        }
    }
}

@Composable
private fun Pictures(app: JfconnectApp, names: List<String>) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for (name in names) {
            AsyncImage(
                model = app.api.noteImageUrl(name),
                contentDescription = "Picture",
                modifier = Modifier.height(200.dp).clip(RoundedCornerShape(20.dp)).background(Jff.raised),
                contentScale = ContentScale.FillHeight,
            )
        }
    }
}
