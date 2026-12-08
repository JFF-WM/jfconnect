package app.jfconnect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One probe of the connection test, in milliseconds. A null time is a reply that did not come in time.
 *  - [ws]: phone -> jfremote's message loop -> phone
 *  - [jff]: phone -> jfremote -> jff (`ping` on its pointer stream) -> jfremote -> phone
 *  - [server]: the jfremote -> jff -> jfremote part of [jff], as jfremote timed it
 *  - [jffError]: why jff did not answer (too old for `ping`, not running...)
 */
data class PingSample(val atMs: Long, val ws: Double?, val jff: Double?, val server: Double?, val jffError: String?)

/** What the test has seen since it was started or reset (the samples only keep the last [ConnectionTest.WINDOW]). */
data class ConnectionTotals(
    val sent: Int = 0,
    val wsLost: Int = 0,
    val jffLost: Int = 0,
    /** Times the connection to the PC dropped while the test ran. */
    val drops: Int = 0,
    val worstWs: Double = 0.0,
    val worstJff: Double = 0.0,
)

/**
 * Checks how stable the connection to the PC is: every [INTERVAL_MS] it sends a `ping` to jfremote and a
 * `jff_ping` (jfremote asks jff), both at once, and keeps how long each took. A probe does not wait for
 * the one before it, so a stall shows up as several slow or lost probes in a row.
 *
 * Reading it: both slow = the network or jfremote's message loop; only `jff` slow = jff (or its pointer
 * stream); `server` is the share of `jff` spent between jfremote and jff.
 */
class ConnectionTest(private val scope: CoroutineScope, private val client: RemoteClient) {
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _samples = MutableStateFlow<List<PingSample>>(emptyList())
    val samples: StateFlow<List<PingSample>> = _samples.asStateFlow()

    private val _totals = MutableStateFlow(ConnectionTotals())
    val totals: StateFlow<ConnectionTotals> = _totals.asStateFlow()

    private var loop: Job? = null
    private var links: Job? = null

    fun start() {
        if (loop != null) return
        _running.value = true
        links = scope.launch {
            var was = client.link.value is Link.Connected
            client.link.collect { link ->
                val now = link is Link.Connected
                if (was && !now) _totals.update { it.copy(drops = it.drops + 1) }
                was = now
            }
        }
        loop = scope.launch {
            while (true) {
                // nothing to measure while there is no connection (the drop is counted above)
                if (client.link.value is Link.Connected) launch { probe() }
                delay(INTERVAL_MS)
            }
        }
    }

    fun stop() {
        loop?.cancel()
        links?.cancel()
        loop = null
        links = null
        _running.value = false
    }

    fun reset() {
        _samples.value = emptyList()
        _totals.value = ConnectionTotals()
    }

    private suspend fun probe() {
        val at = System.currentTimeMillis()
        val (ws, jff) = coroutineScope {
            val a = async { client.ping(TIMEOUT_MS) }
            val b = async { client.jffPing(TIMEOUT_MS) }
            a.await() to b.await()
        }
        val jffMs = if (jff != null && jff.error == null) jff.totalMs else null
        val sample = PingSample(at, ws, jffMs, jff?.serverMs, jff?.error)
        // a late answer finishes after newer probes: keep them in the order they were sent
        _samples.update { (it + sample).sortedBy { s -> s.atMs }.takeLast(WINDOW) }
        _totals.update {
            it.copy(
                sent = it.sent + 1,
                wsLost = it.wsLost + if (ws == null) 1 else 0,
                jffLost = it.jffLost + if (jff == null) 1 else 0,
                worstWs = maxOf(it.worstWs, ws ?: 0.0),
                worstJff = maxOf(it.worstJff, jffMs ?: 0.0),
            )
        }
    }

    companion object {
        const val INTERVAL_MS = 100L
        const val TIMEOUT_MS = 2000L

        /** Samples kept for the graph and the numbers: 60 s at one probe per 100 ms. */
        const val WINDOW = 600
    }
}
