package app.jfconnect

import android.view.KeyEvent

private const val TRIGGER_FULL = 255

/**
 * Sticks, triggers and D-pad of one controller, as the eight numbers of `gamepad_state`. Some
 * controllers have no axes for the triggers and the D-pad and send them as buttons, others send both.
 */
class Controller {
    private val axes = IntArray(8)
    private val held = mutableSetOf<Int>()
    private val analog = BooleanArray(2)
    private var sent = IntArray(8)

    /** What its axes say now. Returns what to send, null when nothing changed. */
    fun moved(values: IntArray): IntArray? {
        values.copyInto(axes)
        for (side in 0..1) if (values[TRIGGERS + side] > 0) analog[side] = true
        return changed()
    }

    /** One of [KEYS] went [down] or up. Returns what to send, null when nothing changed. */
    fun key(code: Int, down: Boolean): IntArray? {
        if (down) held += code else held -= code
        return changed()
    }

    private fun changed(): IntArray? {
        val now = axes.copyOf()
        // a trigger with an axis tells more by it than by its button
        if (KeyEvent.KEYCODE_BUTTON_L2 in held && !analog[0]) now[TRIGGERS] = TRIGGER_FULL
        if (KeyEvent.KEYCODE_BUTTON_R2 in held && !analog[1]) now[TRIGGERS + 1] = TRIGGER_FULL
        way(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)?.let { now[HAT] = it }
        way(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)?.let { now[HAT + 1] = it }
        if (now.contentEquals(sent)) return null
        sent = now
        return now
    }

    /** Null when neither is held. */
    private fun way(less: Int, more: Int): Int? {
        if (less !in held && more !in held) return null
        return (if (more in held) 1 else 0) - (if (less in held) 1 else 0)
    }

    companion object {
        private const val TRIGGERS = 4
        private const val HAT = 6

        /** The buttons that are sent as axes. */
        val KEYS = setOf(
            KeyEvent.KEYCODE_BUTTON_L2,
            KeyEvent.KEYCODE_BUTTON_R2,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
        )
    }
}
