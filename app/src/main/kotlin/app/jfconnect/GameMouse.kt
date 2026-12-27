package app.jfconnect

import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.isForwardPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import kotlin.math.abs

/** Android's button bits and what jfremote calls the buttons (left, middle, right, side, extra). */
private val MOUSE_BUTTONS = listOf(
    MotionEvent.BUTTON_PRIMARY to 0,
    MotionEvent.BUTTON_TERTIARY to 1,
    MotionEvent.BUTTON_SECONDARY to 2,
    MotionEvent.BUTTON_BACK to 3,
    MotionEvent.BUTTON_FORWARD to 4,
)

/** As far as jfremote takes a move. */
private const val FARTHEST = 2000

/** A mouse is asked a thousand times a second, the PC is told a few hundred times. */
private const val MOVE_GAP_NS = 4_000_000L

/** A mouse and a keyboard on the phone, on their way to the PC. [send]: a command and its arguments. */
class GameMouse(private val send: (String, Array<Any>) -> Unit, private val now: () -> Long = System::nanoTime) {
    private var held = 0
    private var turnX = 0f
    private var turnY = 0f
    private var wheelX = 0f
    private var wheelY = 0f
    private var sentAt = 0L
    private var used = false

    /** The mouse moved this much. False when a part of it waits: [flush] it a little later. */
    fun turn(dx: Float, dy: Float): Boolean {
        turnX += dx
        turnY += dy
        if (now() - sentAt < MOVE_GAP_NS) return turnX.toInt() == 0 && turnY.toInt() == 0
        flush()
        return true
    }

    fun flush() {
        val x = turnX.toInt().coerceIn(-FARTHEST, FARTHEST)
        val y = turnY.toInt().coerceIn(-FARTHEST, FARTHEST)
        if (x == 0 && y == 0) return
        turnX -= x
        turnY -= y
        sentAt = now()
        send("mouse_rel", arrayOf(x, y))
    }

    /** The buttons that are down now, as Android's bits. */
    fun buttons(state: Int) {
        if (state == held) return
        flush()
        used = true
        for ((bit, number) in MOUSE_BUTTONS) {
            if ((state xor held) and bit != 0) send("screen_button", arrayOf(number, state and bit != 0))
        }
        held = state
    }

    /** Notches of the wheel, down and to the right are positive. */
    fun scroll(dx: Float, dy: Float) {
        wheelX += dx
        wheelY += dy
        val x = wheelX.toInt()
        val y = wheelY.toInt()
        wheelX -= x
        wheelY -= y
        if (y != 0) send("scroll", arrayOf(if (y > 0) "down" else "up", abs(y)))
        if (x != 0) send("scroll", arrayOf(if (x > 0) "right" else "left", abs(x)))
    }

    fun knows(code: Int) = code in KEY_CODES

    /** One of [KEY_CODES]. False for any other key, which stays with the phone. */
    fun key(code: Int, down: Boolean): Boolean {
        val name = KEY_CODES[code] ?: return false
        used = true
        send("key_event", arrayOf(name, down))
        return true
    }

    /** Nothing is held any more. */
    fun release() {
        if (!used) return
        used = false
        held = 0
        turnX = 0f
        turnY = 0f
        send("release_keys", emptyArray())
    }
}

private fun PointerButtons.bits(): Int =
    (if (isPrimaryPressed) MotionEvent.BUTTON_PRIMARY else 0) or
        (if (isSecondaryPressed) MotionEvent.BUTTON_SECONDARY else 0) or
        (if (isTertiaryPressed) MotionEvent.BUTTON_TERTIARY else 0) or
        (if (isBackPressed) MotionEvent.BUTTON_BACK else 0) or
        (if (isForwardPressed) MotionEvent.BUTTON_FORWARD else 0)

/**
 * A mouse that Android shows a pointer for: the PC's goes to the same spot of the picture ([onPoint],
 * from 0 to 1). For the parent of all that is on the screen, a click that one of them took is theirs.
 */
suspend fun PointerInputScope.watchMouse(mouse: GameMouse, aspect: () -> Float?, onPoint: (Double, Double) -> Unit) {
    awaitPointerEventScope {
        var last: Offset? = null
        var theirs = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
            if (change.changedToDownIgnoreConsumed()) theirs = change.isConsumed
            if (event.type == PointerEventType.Scroll) {
                mouse.scroll(change.scrollDelta.x, change.scrollDelta.y)
                continue
            }
            if (event.type == PointerEventType.Exit) continue
            if (theirs) {
                if (!change.pressed) theirs = false
                continue
            }
            val picture = fittedPicture(size.width.toFloat(), size.height.toFloat(), aspect())
            if (picture.width <= 0f || picture.height <= 0f) continue
            if (change.position != last) {
                last = change.position
                onPoint(
                    ((change.position.x - picture.left) / picture.width).coerceIn(0f, 1f).toDouble(),
                    ((change.position.y - picture.top) / picture.height).coerceIn(0f, 1f).toDouble(),
                )
            }
            mouse.buttons(event.buttons.bits())
        }
    }
}

/**
 * The keys of a keyboard by their place, as browsers name it (KeyboardEvent.code): the PC's layout says
 * what they type. Volume and media keys, Home and Back are the phone's.
 */
private val KEY_CODES: Map<Int, String> = buildMap {
    for (n in 0..25) put(KeyEvent.KEYCODE_A + n, "Key${'A' + n}")
    for (n in 0..9) put(KeyEvent.KEYCODE_0 + n, "Digit$n")
    for (n in 0..9) put(KeyEvent.KEYCODE_NUMPAD_0 + n, "Numpad$n")
    for (n in 1..12) put(KeyEvent.KEYCODE_F1 + n - 1, "F$n")
    put(KeyEvent.KEYCODE_ESCAPE, "Escape")
    put(KeyEvent.KEYCODE_DEL, "Backspace")
    put(KeyEvent.KEYCODE_TAB, "Tab")
    put(KeyEvent.KEYCODE_ENTER, "Enter")
    put(KeyEvent.KEYCODE_SPACE, "Space")
    put(KeyEvent.KEYCODE_MINUS, "Minus")
    put(KeyEvent.KEYCODE_EQUALS, "Equal")
    put(KeyEvent.KEYCODE_LEFT_BRACKET, "BracketLeft")
    put(KeyEvent.KEYCODE_RIGHT_BRACKET, "BracketRight")
    put(KeyEvent.KEYCODE_BACKSLASH, "Backslash")
    put(KeyEvent.KEYCODE_SEMICOLON, "Semicolon")
    put(KeyEvent.KEYCODE_APOSTROPHE, "Quote")
    put(KeyEvent.KEYCODE_GRAVE, "Backquote")
    put(KeyEvent.KEYCODE_COMMA, "Comma")
    put(KeyEvent.KEYCODE_PERIOD, "Period")
    put(KeyEvent.KEYCODE_SLASH, "Slash")
    put(KeyEvent.KEYCODE_RO, "IntlRo")
    put(KeyEvent.KEYCODE_YEN, "IntlYen")
    put(KeyEvent.KEYCODE_CAPS_LOCK, "CapsLock")
    put(KeyEvent.KEYCODE_NUM_LOCK, "NumLock")
    put(KeyEvent.KEYCODE_SCROLL_LOCK, "ScrollLock")
    put(KeyEvent.KEYCODE_SHIFT_LEFT, "ShiftLeft")
    put(KeyEvent.KEYCODE_SHIFT_RIGHT, "ShiftRight")
    put(KeyEvent.KEYCODE_CTRL_LEFT, "ControlLeft")
    put(KeyEvent.KEYCODE_CTRL_RIGHT, "ControlRight")
    put(KeyEvent.KEYCODE_ALT_LEFT, "AltLeft")
    put(KeyEvent.KEYCODE_ALT_RIGHT, "AltRight")
    put(KeyEvent.KEYCODE_META_LEFT, "MetaLeft")
    put(KeyEvent.KEYCODE_META_RIGHT, "MetaRight")
    put(KeyEvent.KEYCODE_MENU, "ContextMenu")
    put(KeyEvent.KEYCODE_DPAD_UP, "ArrowUp")
    put(KeyEvent.KEYCODE_DPAD_DOWN, "ArrowDown")
    put(KeyEvent.KEYCODE_DPAD_LEFT, "ArrowLeft")
    put(KeyEvent.KEYCODE_DPAD_RIGHT, "ArrowRight")
    put(KeyEvent.KEYCODE_MOVE_HOME, "Home")
    put(KeyEvent.KEYCODE_MOVE_END, "End")
    put(KeyEvent.KEYCODE_PAGE_UP, "PageUp")
    put(KeyEvent.KEYCODE_PAGE_DOWN, "PageDown")
    put(KeyEvent.KEYCODE_INSERT, "Insert")
    put(KeyEvent.KEYCODE_FORWARD_DEL, "Delete")
    put(KeyEvent.KEYCODE_SYSRQ, "PrintScreen")
    put(KeyEvent.KEYCODE_BREAK, "Pause")
    put(KeyEvent.KEYCODE_NUMPAD_ADD, "NumpadAdd")
    put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, "NumpadSubtract")
    put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, "NumpadMultiply")
    put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, "NumpadDivide")
    put(KeyEvent.KEYCODE_NUMPAD_DOT, "NumpadDecimal")
    put(KeyEvent.KEYCODE_NUMPAD_COMMA, "NumpadComma")
    put(KeyEvent.KEYCODE_NUMPAD_ENTER, "NumpadEnter")
    put(KeyEvent.KEYCODE_NUMPAD_EQUALS, "NumpadEqual")
}
