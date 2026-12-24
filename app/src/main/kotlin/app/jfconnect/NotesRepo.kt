package app.jfconnect

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** What the PC takes (jfremote's notes_sync.py). */
const val NOTE_MAX_TITLE = 500
const val NOTE_MAX_TEXT = 20_000

/** What fits in one request: jfremote reads no more than 64 KB. */
private const val MAX_REQUEST_BYTES = 56_000
private const val MAX_CHANGE_BYTES = 50_000
private const val EDIT_DELAY_MS = 700L

data class NotesState(
    /** Every note, the ones in the trash too, with this phone's changes in them. */
    val notes: List<Note> = emptyList(),
    /** How many changes the PC does not have yet. */
    val waiting: Int = 0,
    /** Whether the PC has answered at least once. */
    val synced: Boolean = false,
    val error: String? = null,
)

/**
 * A change this phone made. Once it was sent it stays as it is: the PC knows it by [op] and makes
 * it once, however often it is sent.
 */
private class Change(val op: String, val uid: String, val base: Long, val was: JSONObject, val set: JSONObject, var sent: Boolean) {
    fun request(): JSONObject = JSONObject(set.toString()).put("op", op).put("uid", uid).put("base", base).put("was", was)

    fun stored(): JSONObject =
        JSONObject().put("op", op).put("uid", uid).put("base", base).put("was", was).put("set", set).put("sent", sent)

    companion object {
        fun parse(json: JSONObject) = Change(
            json.getString("op"), json.getString("uid"), json.getLong("base"),
            json.getJSONObject("was"), json.getJSONObject("set"), json.getBoolean("sent"),
        )
    }
}

/**
 * jfshell's notes on this phone: a copy of what the PC has, and the changes the PC does not have
 * yet. What is shown is the copy with the changes on top, so everything works without the PC too.
 * [exchange] sends a request to jfremote's `/api/notes/sync` and gives its answer.
 */
class NotesRepo(
    private val scope: CoroutineScope,
    private val folder: File,
    private val exchange: suspend (String) -> String,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val _state = MutableStateFlow(NotesState())
    val state: StateFlow<NotesState> = _state.asStateFlow()

    private val lock = Any()
    private val syncing = Mutex()
    private var file: File? = null
    private var copies = LinkedHashMap<String, Note>()
    private var changes = mutableListOf<Change>()
    private var cursor = 0L
    private var error: String? = null
    private var later: Job? = null

    /** The notes of the PC with this certificate [pin]: each paired PC has its own. */
    fun open(pin: String) = synchronized(lock) {
        val wanted = pin.take(24).filter { it.isLetterOrDigit() }.ifEmpty { null }?.let { File(folder, "notes-$it.json") }
        if (wanted == file && file != null) return
        later?.cancel()
        file = wanted
        copies = LinkedHashMap()
        changes = mutableListOf()
        cursor = 0
        error = null
        val text = try {
            wanted?.takeIf { it.exists() }?.readText()
        } catch (e: IOException) {
            null
        }
        if (text != null) {
            try {
                val json = JSONObject(text)
                val notes = json.getJSONArray("notes")
                for (i in 0 until notes.length()) parseNote(notes.getJSONObject(i)).let { copies[it.uid] = it }
                val waiting = json.getJSONArray("changes")
                for (i in 0 until waiting.length()) changes += Change.parse(waiting.getJSONObject(i))
                cursor = json.getLong("cursor")
            } catch (e: JSONException) {
                // the PC has everything but the changes that were not sent
                copies.clear()
                cursor = 0
            }
        }
        publish()
    }

    // ---- what the user does -----------------------------------------------------------------------

    fun note(uid: String): Note? = synchronized(lock) { shown(uid) }

    /** A new note; gives its uid. */
    fun add(title: String, text: String = ""): String {
        val uid = newId()
        write(uid, Note(uid), title, text)
        return uid
    }

    /** What was written into the note as it was in [from]. */
    fun write(uid: String, from: Note, title: String, text: String) = synchronized(lock) {
        val set = JSONObject()
        val new = shown(uid) == null
        // as the PC stores them
        val oneLine = title.replace(Regex("\\s+"), " ").trim().take(NOTE_MAX_TITLE)
        if (new || oneLine != from.title) set.put("title", oneLine)
        if (new || text.trimEnd() != from.text) set.put("text", text.trimEnd())
        if (set.length() > 0) change(uid, from, set)
    }

    /** Changes the text as it is now. */
    private fun rewrite(uid: String, edit: (String) -> String) {
        val now = shown(uid) ?: return
        val text = edit(now.text)
        if (text != now.text) change(uid, now, JSONObject().put("text", text))
    }

    fun setDone(uid: String, item: Item, done: Boolean) = synchronized(lock) { rewrite(uid) { tick(it, item, done) } }

    /** An item in the list of the overview, or in a new one. */
    fun addTask(text: String) {
        synchronized(lock) {
            val list = mainList(shownNotes(_state.value.notes))
            if (list == null) add("Tasks", "- [ ] $text") else rewrite(list.uid) { addItem(it, text) }
        }
    }

    fun setPinned(uid: String, pinned: Boolean) = synchronized(lock) {
        shown(uid)?.let { change(uid, it, JSONObject().put("pinned", pinned)) }
    }

    /** Into the trash of jfshell, which keeps it for some weeks, or back out of it. */
    fun setTrashed(uid: String, trashed: Boolean) = synchronized(lock) {
        shown(uid)?.let { change(uid, it, JSONObject().put("trashed", if (trashed) clock() else 0L)) }
    }

    fun reminderDone(uid: String) = moveReminder(uid) { reminderDone(it, clock()) }

    fun reminderLater(uid: String) = moveReminder(uid) { reminderLater(it, clock()) }

    private fun moveReminder(uid: String, move: (Note) -> Note) = synchronized(lock) {
        val note = shown(uid)?.takeIf { it.nextReminder > 0 } ?: return@synchronized
        val after = move(note)
        val set = JSONObject()
            .put("remind_at", after.remindAt)
            .put("remind_interval", after.remindInterval)
            .put("remind_remaining", after.remindRemaining)
            .put("repeat", after.repeat)
            .put("snooze_at", after.snoozeAt)
        change(uid, note, set)
    }

    private fun change(uid: String, from: Note, set: JSONObject) {
        if (set.toString().toByteArray().size + from.text.toByteArray().size > MAX_CHANGE_BYTES) {
            error = "This note is too long to change on the phone"
            publish()
            return
        }
        val waiting = changes.lastOrNull { it.uid == uid }?.takeIf { !it.sent }
        if (waiting != null) {
            for (name in set.keys()) waiting.set.put(name, set.get(name))
        } else {
            val was = JSONObject()
            // both, so that a note the PC deleted meanwhile can come back whole
            if (from.changed > 0 || changes.any { it.uid == uid }) was.put("title", from.title).put("text", from.text)
            changes += Change(newId(), uid, from.changed, was, set, sent = false)
        }
        save()
        publish()
        syncSoon()
    }

    // ---- the PC -----------------------------------------------------------------------------------

    /** The PC said that its last change has this number. */
    fun onPcChange(number: Long) {
        if (synchronized(lock) { number != cursor }) syncSoon(0)
    }

    fun syncSoon(delayMs: Long = EDIT_DELAY_MS) = synchronized(lock) {
        if (file == null) return@synchronized
        later?.cancel()
        later = scope.launch {
            delay(delayMs)
            // a new edit stops the waiting, not a request that is on its way
            scope.launch { sync() }
        }
    }

    /** Sends the changes and gets the news. False when the PC could not be asked. */
    suspend fun sync(): Boolean = syncing.withLock {
        do {
            val target = synchronized(lock) { file } ?: return false
            val batch = synchronized(lock) { nextBatch() }
            val request = synchronized(lock) {
                JSONObject().put("since", cursor).put("changes", JSONArray().also { all -> batch.forEach { all.put(it.request()) } })
            }
            val answer = try {
                JSONObject(exchange(request.toString()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(lock) {
                    if (file == target) {
                        error = e.message ?: "The PC did not answer"
                        publish()
                    }
                }
                return false
            }
            val more = synchronized(lock) {
                if (file != target) return false // another PC meanwhile
                try {
                    take(answer, batch)
                } catch (e: JSONException) {
                    error = "Unexpected reply from the PC"
                    publish()
                    return false
                }
                changes.isNotEmpty()
            }
        } while (more)
        true
    }

    /** As many changes as fit in a request, marked as sent before they are. */
    private fun nextBatch(): List<Change> {
        val batch = mutableListOf<Change>()
        var size = 100
        for (change in changes) {
            size += change.request().toString().toByteArray().size + 1
            if (batch.isNotEmpty() && size > MAX_REQUEST_BYTES) break
            batch += change
        }
        if (batch.any { !it.sent }) {
            batch.forEach { it.sent = true }
            save()
        }
        return batch
    }

    private fun take(answer: JSONObject, batch: List<Change>) {
        val notes = answer.getJSONArray("notes")
        val fresh = List(notes.length()) { parseNote(notes.getJSONObject(it)) }
        val gone = answer.getJSONArray("deleted")
        val last = answer.getLong("cursor")
        if (answer.getBoolean("full")) copies.clear()
        for (i in 0 until gone.length()) copies.remove(gone.getString(i))
        fresh.forEach { copies[it.uid] = it }
        cursor = last
        changes.removeAll(batch)
        error = null
        save()
        publish()
    }

    // ---- keeping ----------------------------------------------------------------------------------

    private fun shown(uid: String): Note? {
        var note = copies[uid]
        for (change in changes) if (change.uid == uid) note = change.on(note)
        return note
    }

    /** The change made on [note], null when it is about a note that is gone. */
    private fun Change.on(note: Note?): Note? {
        val texts = set.has("title") || set.has("text")
        val old = note ?: if (texts) Note(uid, was.optString("title"), was.optString("text")) else return null
        return old.copy(
            title = if (set.has("title")) set.getString("title") else old.title,
            text = if (set.has("text")) set.getString("text") else old.text,
            updated = if (texts) clock() else old.updated,
            pinned = if (set.has("pinned")) set.getBoolean("pinned") else old.pinned,
            trashed = if (set.has("trashed")) set.getLong("trashed") else old.trashed,
            remindAt = if (set.has("remind_at")) set.getLong("remind_at") else old.remindAt,
            remindInterval = if (set.has("remind_interval")) set.getLong("remind_interval") else old.remindInterval,
            remindRemaining = if (set.has("remind_remaining")) set.getLong("remind_remaining") else old.remindRemaining,
            repeat = if (set.has("repeat")) set.getString("repeat") else old.repeat,
            snoozeAt = if (set.has("snooze_at")) set.getLong("snooze_at") else old.snoozeAt,
        )
    }

    private fun publish() {
        val uids = LinkedHashSet(copies.keys).apply { changes.forEach { add(it.uid) } }
        _state.value = NotesState(uids.mapNotNull { shown(it) }, changes.size, cursor > 0 || copies.isNotEmpty(), error)
    }

    private fun save() {
        val target = file ?: return
        val json = JSONObject()
            .put("cursor", cursor)
            .put("notes", JSONArray().also { all -> copies.values.forEach { all.put(noteJson(it)) } })
            .put("changes", JSONArray().also { all -> changes.forEach { all.put(it.stored()) } })
        try {
            // whole or not at all: a phone that dies meanwhile keeps the old file
            val half = File(folder, target.name + ".tmp")
            half.writeText(json.toString())
            if (!half.renameTo(target)) throw IOException("could not replace ${target.name}")
        } catch (e: IOException) {
            error = "This phone could not keep the notes: ${e.message}"
        }
    }

    private fun newId() = UUID.randomUUID().toString().replace("-", "")

    private companion object {
        /** A note as jfremote sends it, and as it is kept here. */
        fun parseNote(json: JSONObject): Note {
            val images = json.getJSONArray("images")
            return Note(
                uid = json.getString("uid"),
                title = json.getString("title"),
                text = json.getString("text"),
                updated = json.getLong("updated"),
                images = List(images.length()) { images.getString(it) },
                pinned = json.getBoolean("pinned"),
                remindAt = json.getLong("remind_at"),
                remindInterval = json.getLong("remind_interval"),
                remindRemaining = json.getLong("remind_remaining"),
                repeat = json.getString("repeat"),
                snoozeAt = json.getLong("snooze_at"),
                trashed = json.getLong("trashed"),
                changed = json.getLong("changed"),
            )
        }

        fun noteJson(note: Note): JSONObject = JSONObject()
            .put("uid", note.uid)
            .put("title", note.title)
            .put("text", note.text)
            .put("updated", note.updated)
            .put("images", JSONArray(note.images))
            .put("pinned", note.pinned)
            .put("remind_at", note.remindAt)
            .put("remind_interval", note.remindInterval)
            .put("remind_remaining", note.remindRemaining)
            .put("repeat", note.repeat)
            .put("snooze_at", note.snoozeAt)
            .put("trashed", note.trashed)
            .put("changed", note.changed)
    }
}
