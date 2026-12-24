package app.jfconnect

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

const val SNOOZE_SECONDS = 600L

/** A note of jfshell. Times are unix seconds, [changed] is the server's number of its last change. */
data class Note(
    val uid: String,
    val title: String = "",
    /** Checklist items are lines as Markdown writes them, `- [ ] milk`. */
    val text: String = "",
    val updated: Long = 0,
    val images: List<String> = emptyList(),
    val pinned: Boolean = false,
    val remindAt: Long = 0,
    /** Seconds between the times of a reminder that comes a few times; the day of a monthly one. */
    val remindInterval: Long = 0,
    val remindRemaining: Long = 0,
    val repeat: String = "",
    val snoozeAt: Long = 0,
    val trashed: Long = 0,
    val changed: Long = 0,
) {
    val reminds: Boolean get() = remindAt > 0 && remindRemaining > 0

    /** When it is heard next, 0 for never. */
    val nextReminder: Long get() = listOfNotNull(remindAt.takeIf { reminds }, snoozeAt.takeIf { it > 0 }).minOrNull() ?: 0

    val shownTitle: String get() = title.ifBlank { preview(text) }.ifBlank { "Untitled" }
    val isBlank: Boolean get() = title.isBlank() && images.isEmpty() && preview(text).isBlank()

    fun withoutReminder() = copy(remindAt = 0, remindInterval = 0, remindRemaining = 0, repeat = "", snoozeAt = 0)
}

// ---- checklists (the same rules as jfshell's _notes_text.py) ------------------------------------

private val ITEM = Regex("""^(\s*)[-*] \[([ xX])] ?""")

/** One line of a checklist. */
data class Item(val line: Int, val done: Boolean, val text: String)

fun items(text: String): List<Item> = text.split("\n").mapIndexedNotNull { number, line ->
    val found = ITEM.find(line) ?: return@mapIndexedNotNull null
    val words = line.substring(found.range.last + 1).trim()
    if (words.isEmpty()) null else Item(number, found.groupValues[2] != " ", words)
}

/** Ticks [item], or takes the tick away, in a text that may have changed since the item was read. */
fun tick(text: String, item: Item, done: Boolean): String {
    val now = items(text).filter { it.text == item.text }.minByOrNull { abs(it.line - item.line) } ?: return text
    val lines = text.split("\n").toMutableList()
    lines[now.line] = ITEM.replaceFirst(lines[now.line], "$1- [${if (done) "x" else " "}] ")
    return lines.joinToString("\n")
}

/** The text with an open item after its last one. */
fun addItem(text: String, item: String): String {
    val lines = text.trimEnd().split("\n").toMutableList()
    val last = items(text).lastOrNull()?.line
    lines.add(if (last == null) lines.size else last + 1, "- [ ] $item")
    return lines.joinToString("\n").trimStart('\n')
}

/** The first line that says something, without its box. */
fun preview(text: String): String =
    text.lineSequence().map { it.replaceFirst(ITEM, "").trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

/** The text for reading, on one paragraph. */
fun plain(text: String): String = text.split("\n").joinToString(" ") { line ->
    val found = ITEM.find(line)
    val words = line.replaceFirst(ITEM, "").trim()
    if (found == null || words.isEmpty()) words else (if (found.groupValues[2] == " ") "☐ " else "☑ ") + words
}.replace(Regex(" +"), " ").trim()

/** A piece of a note in the editor: an item, or the plain lines between items. */
data class Block(val id: Long, val text: String, val done: Boolean? = null, val indent: String = "")

fun blocks(text: String, newId: () -> Long): List<Block> {
    val found = mutableListOf<Block>()
    for (line in text.split("\n")) {
        val item = ITEM.find(line)
        val last = found.lastOrNull()
        when {
            item != null -> found += Block(newId(), line.substring(item.range.last + 1), item.groupValues[2] != " ", item.groupValues[1])
            last != null && last.done == null -> found[found.lastIndex] = last.copy(text = last.text + "\n" + line)
            else -> found += Block(newId(), line)
        }
    }
    return found
}

/** Back to the stored text; items without words are left out. */
fun joinBlocks(blocks: List<Block>): String = blocks.mapNotNull { block ->
    when {
        block.done == null -> block.text
        block.text.isBlank() -> null
        else -> "${block.indent}- [${if (block.done) "x" else " "}] ${block.text.trim()}"
    }
}.joinToString("\n").trimEnd()

// ---- reminders (jfshell's _notes_manager.py and _notes_dates.py) --------------------------------

/** The next time of a repeating reminder that is after [now]; [anchor] is the day a monthly one was set for. */
fun nextAfter(at: Long, repeat: String, now: Long, anchor: Int = 0, zone: ZoneId = ZoneId.systemDefault()): Long {
    var time = LocalDateTime.ofInstant(Instant.ofEpochSecond(at), zone)
    val day = if (anchor in 1..31) anchor else time.dayOfMonth
    fun seconds() = time.atZone(zone).toEpochSecond()
    while (seconds() <= now) {
        time = when (repeat) {
            "daily" -> time.plusDays(1)
            "weekly" -> time.plusWeeks(1)
            else -> {
                val month = YearMonth.from(time).plusMonths(1)
                month.atDay(minOf(day, month.lengthOfMonth())).atTime(time.toLocalTime())
            }
        }
    }
    return seconds()
}

/** The note once its reminder of [now] was heard. */
private fun afterReminder(note: Note, now: Long, zone: ZoneId): Note {
    val quiet = note.copy(snoozeAt = 0)
    if (!note.reminds || note.remindAt > now) return quiet
    if (note.repeat.isNotEmpty()) {
        val anchor = if (note.repeat == "monthly") note.remindInterval.toInt() else 0
        return quiet.copy(remindAt = nextAfter(note.remindAt, note.repeat, now, anchor, zone))
    }
    val left = note.remindRemaining - 1
    return quiet.copy(remindAt = if (left > 0) now + note.remindInterval else 0, remindRemaining = left)
}

/** Dealt with, maybe before its time: moves on to the next time, or ends. */
fun reminderDone(note: Note, now: Long, zone: ZoneId = ZoneId.systemDefault()): Note =
    if (note.repeat.isEmpty() && note.remindRemaining <= 1) note.withoutReminder()
    else afterReminder(note, maxOf(note.nextReminder, now), zone)

/** Ten minutes after its time, or after [now] when that is over. */
fun reminderLater(note: Note, now: Long, zone: ZoneId = ZoneId.systemDefault()): Note =
    afterReminder(note, note.nextReminder, zone).copy(snoozeAt = maxOf(note.nextReminder, now) + SNOOZE_SECONDS)

/** `now`, `12 min`, `2:40` or `3 days` until [at]. */
fun countdown(at: Long, now: Long): String {
    val minutes = (at - now + 59) / 60
    if (minutes <= 0) return "now"
    if (minutes < 60) return "$minutes min"
    if (minutes < 24 * 60) return "${minutes / 60}:${(minutes % 60).toString().padStart(2, '0')}"
    val days = (minutes / 1440f).roundToInt()
    return if (days == 1) "1 day" else "$days days"
}

/** `Today 15:00`, `Friday 15:00, every week`, `5 Jan 09:00`. */
fun describeTime(at: Long, repeat: String, now: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String {
    val time = LocalDateTime.ofInstant(Instant.ofEpochSecond(at), zone)
    val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
    val day = when (val days = time.toLocalDate().toEpochDay() - today.toEpochDay()) {
        0L -> "Today"
        1L -> "Tomorrow"
        -1L -> "Yesterday"
        else -> if (days in 2..6) weekday(time.toLocalDate(), locale)
        else "${time.dayOfMonth} ${time.month.getDisplayName(TextStyle.SHORT, locale)}" + if (time.year == today.year) "" else " ${time.year}"
    }
    val every = mapOf("daily" to ", every day", "weekly" to ", every week", "monthly" to ", every month")[repeat].orEmpty()
    return "$day ${time.format(DateTimeFormatter.ofPattern("HH:mm"))}$every"
}

fun weekday(day: LocalDate, locale: Locale = Locale.getDefault()): String =
    day.dayOfWeek.getDisplayName(TextStyle.FULL, locale).substringBefore('-').replaceFirstChar { it.uppercase(locale) }

// ---- the overview -------------------------------------------------------------------------------

/** What stands where. A note is there once, except the list to tick, which can also be what comes next. */
data class Board(
    val next: Note?,
    val tasks: Note?,
    val progress: Note?,
    val later: Note?,
    /** Every other note, pinned first, then the last changed. */
    val rest: List<Note>,
)

fun Note.hasOpenItems() = items(text).any { !it.done }

/** The notes to show, in jfshell's order. */
fun shownNotes(all: Collection<Note>): List<Note> = all.filter { it.trashed == 0L && !it.isBlank }
    .sortedWith(compareByDescending<Note> { it.pinned }.thenByDescending { it.updated }.thenByDescending { it.changed })

/** The list new tasks go to: one with something left, else one that is done. */
fun mainList(notes: List<Note>): Note? =
    notes.firstOrNull { it.hasOpenItems() } ?: notes.firstOrNull { items(it.text).isNotEmpty() }

fun board(notes: List<Note>): Board {
    val timed = notes.filter { it.nextReminder > 0 }.sortedBy { it.nextReminder }
    val next = timed.firstOrNull()
    val tasks = mainList(notes)
    val used = mutableSetOf<String>()
    listOfNotNull(next, tasks).forEach { used += it.uid }
    val later = timed.firstOrNull { it.uid !in used }?.also { used += it.uid }
    val progress = notes.firstOrNull { it.uid !in used && it.hasOpenItems() }?.also { used += it.uid }
    return Board(next, tasks, progress, later, notes.filter { it.uid !in used })
}

/** Whether every word of [query] is in the note. */
fun Note.matches(query: String): Boolean {
    val whole = "$title\n$text".lowercase()
    return query.lowercase().split(' ').all { it in whole }
}
