package app.jfconnect

import android.util.Log

/**
 * Finds where pointer lag comes from. Logcat, filter "JfLag". A line is written (Warn) only while
 * something is slow, worst value of the last second:
 *
 *  - queue    bytes OkHttp holds for the socket (~50 B per move): grows when the network (or the PC)
 *             stops taking data. OkHttp accepts up to 16 MB without complaining, so the pointer lags
 *             by however long it takes to drain, then catches up
 *  - input    ms from the finger/gyroscope event to the moment its move is handed to the socket
 *             (high: this phone's main thread was busy)
 *  - sendGap  ms between two moves handed to the socket in the middle of continuous motion
 *  - rtt      ms for a `ping` to come back as a `pong`: phone -> network -> jfremote's message loop
 *             (behind the moves) -> network -> phone
 *
 * Reading it: rtt high + queue high = network or PC not taking data; rtt high + queue 0 = the reply
 * path or jfremote's loop (compare with the PC's "[lag]" lines); input/sendGap high = the phone itself.
 * [LOG_ALL] also writes a line every second while moves are sent.
 */
class LagProbe {
    private var windowStart = System.nanoTime()
    private var moves = 0
    private var queue = 0L
    private var input = 0L
    private var sendGap = 0L
    private var rtt = 0L
    private var lastSendNs = 0L
    private var streak = 0

    /** A move was handed to the socket; [queueBytes] is what OkHttp still holds, [inputMs] the event's age. */
    @Synchronized
    fun sent(queueBytes: Long, inputMs: Long) {
        val now = System.nanoTime()
        moves++
        if (queueBytes > queue) queue = queueBytes
        if (inputMs > input) input = inputMs
        if (lastSendNs != 0L) {
            val gap = (now - lastSendNs) / 1_000_000
            if (gap < 40) streak++
            else {
                if (gap > GAP_LIMIT_MS && streak >= 5 && gap > sendGap) sendGap = gap
                streak = 0
            }
        }
        lastSendNs = now
        report(now)
    }

    @Synchronized
    fun pong(rttMs: Long) {
        if (rttMs > rtt) rtt = rttMs
        report(System.nanoTime())
    }

    private fun report(now: Long) {
        if (now - windowStart < 1_000_000_000L) return
        val slow = queue > QUEUE_LIMIT || input > INPUT_LIMIT || sendGap > 0 || rtt > RTT_LIMIT
        if (slow || (LOG_ALL && moves > 0)) {
            val why = buildList {
                if (queue > QUEUE_LIMIT) add("queue")
                if (input > INPUT_LIMIT) add("input")
                if (sendGap > 0) add("sendGap")
                if (rtt > RTT_LIMIT) add("rtt")
            }
            Log.w("JfLag", "moves/s=$moves queue=${queue}B input=${input}ms sendGap=${sendGap}ms rtt=${rtt}ms" +
                if (why.isEmpty()) "" else " SLOW: ${why.joinToString(",")}")
        }
        windowStart = now
        moves = 0
        queue = 0
        input = 0
        sendGap = 0
        rtt = 0
    }

    private companion object {
        const val LOG_ALL = false
        const val QUEUE_LIMIT = 1500L
        const val INPUT_LIMIT = 40L
        const val GAP_LIMIT_MS = 120L
        const val RTT_LIMIT = 120L
    }
}
