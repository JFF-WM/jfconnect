package app.jfconnect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The window list the watcher asks for: pictures are never wanted, so the box is tiny and slow. */
private const val WATCH_BOX_W = 160
private const val WATCH_BOX_H = 100
private const val WATCH_FPS = 1

/**
 * What identifies a window the user wants opened in Gaming Mode as soon as it appears.
 *
 * A window id only lives as long as the window, so it is not enough on its own: a game started
 * tomorrow gets another one. The app id and the title are what the PC's window manager reports for
 * the same game every time, so those decide ([matches]). The id and the output are kept to show
 * where the rule came from, and the id also recognises the very window the rule was saved from
 * after its title changed (a game that puts its level in the title, say).
 */
data class AutoPlayRule(
    val appId: String,
    val title: String,
    val windowId: Int,
    val output: String?,
    val savedAt: Long,
) {
    /** True when [w] is the window this rule stands for. */
    fun matches(w: WindowEntry): Boolean {
        if (w.private) return false
        if (appId.isNotBlank() && w.appId != appId) return false
        if (appId.isNotBlank() && w.id == windowId) return true
        return title.isBlank() || w.title == title
    }

    companion object {
        /** A window with neither an app id nor a title cannot be told from any other. */
        fun canIdentify(w: WindowEntry) = !w.private && (w.appId.isNotBlank() || w.title.isNotBlank())

        fun of(w: WindowEntry) = AutoPlayRule(w.appId, w.title, w.id, w.output, System.currentTimeMillis())
    }
}

/**
 * Opens Gaming Mode by itself when a window that has a saved [AutoPlayRule] appears on the PC.
 *
 * It watches the window list over a socket of its own, with no pictures, while the app is on screen
 * and at least one rule exists. Windows that were already open when the watching began never
 * trigger it (opening the app must not throw you into a game that has been running for an hour),
 * and each window triggers it once: leaving Gaming Mode does not bring you back into it.
 */
class AutoPlay(
    private val scope: CoroutineScope,
    private val stream: WindowStream,
    private val settings: StateFlow<Settings>,
    private val prefs: Prefs,
) {
    private val _rules = MutableStateFlow(prefs.loadAutoPlay())
    val rules: StateFlow<List<AutoPlayRule>> = _rules.asStateFlow()

    private val foreground = MutableStateFlow(false)

    private val _launches = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    /** The id of each window to open in Gaming Mode. */
    val launches: SharedFlow<Int> = _launches.asSharedFlow()

    // only touched by the watching coroutine below
    private var known: MutableSet<Int>? = null
    private val handled = HashSet<Int>()

    private data class Watch(val active: Boolean, val connection: List<Any>)

    init {
        scope.launch {
            combine(_rules, foreground, settings) { rules, fg, s ->
                Watch(
                    active = rules.isNotEmpty() && fg && s.configured,
                    connection = listOf(s.host, s.port, s.token, s.pin, s.bluetooth, s.btAddress),
                )
            }.distinctUntilChanged().collectLatest { watch ->
                if (!watch.active) return@collectLatest
                known = null
                handled.clear()
                stream.open(WATCH_BOX_W, WATCH_BOX_H, WATCH_FPS)
                stream.setVisible(emptyList())
                try {
                    stream.windows.collect { list ->
                        // the list is cleared and refilled around a reconnect: only a live one counts
                        if (stream.link.value == Link.Connected) look(list)
                    }
                } finally {
                    stream.close()
                }
            }
        }
    }

    /** The app is on screen (true) or gone to the background (false). */
    fun setForeground(on: Boolean) {
        foreground.value = on
    }

    /** Saves a rule for [w]; false when nothing about the window could tell it from another. */
    fun add(w: WindowEntry): Boolean {
        if (!AutoPlayRule.canIdentify(w)) return false
        edit { old -> old.filterNot { it.matches(w) } + AutoPlayRule.of(w) }
        return true
    }

    /** Drops every rule that stands for [w]. */
    fun remove(w: WindowEntry) = edit { old -> old.filterNot { it.matches(w) } }

    fun removeRule(rule: AutoPlayRule) = edit { old -> old - rule }

    private fun edit(change: (List<AutoPlayRule>) -> List<AutoPlayRule>) {
        _rules.update(change)
        prefs.saveAutoPlay(_rules.value)
    }

    private fun look(list: List<WindowEntry>) {
        val ids = list.mapTo(HashSet()) { it.id }
        val before = known
        if (before == null) {
            known = ids // what is open now is not a launch
            return
        }
        before.retainAll(ids)
        handled.retainAll(ids)

        val rules = _rules.value
        // a window can match a while after it appeared (a launcher that renames itself), so a new
        // window is looked at on every update until it matches, then never again
        val hits = list.filter { it.id !in before && it.id !in handled && rules.any { r -> r.matches(it) } }
        if (hits.isEmpty()) return
        // all of them are spent now, but only one can be opened: the others must not queue up behind it
        hits.forEach { handled += it.id }
        _launches.tryEmit(hits.first().id)
    }
}
