package app.jfconnect

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangedIgnoreConsumed
import org.json.JSONArray

/** Where a picture of [aspect] (width / height) is drawn when it is fitted into [w] x [h]. */
fun fittedPicture(w: Float, h: Float, aspect: Float?): Rect {
    if (aspect == null || aspect <= 0f || w <= 0f || h <= 0f) return Rect(0f, 0f, w, h)
    return if (w / h > aspect) {
        val pw = h * aspect
        Rect((w - pw) / 2f, 0f, (w + pw) / 2f, h)
    } else {
        val ph = w / aspect
        Rect(0f, (h - ph) / 2f, w, (h + ph) / 2f)
    }
}

/**
 * Every finger on the picture is a finger on the PC's window (`window_touch`): the app over there
 * tells a tap from a drag, a scroll or a pinch, nothing is decided here. A finger that lands on
 * the bars beside the picture is left out, and so is a mouse without [mouseToo].
 */
@Composable
fun DirectTouchLayer(client: RemoteClient, windowId: Int, pictureAspect: Float?, modifier: Modifier = Modifier, mouseToo: Boolean = true) {
    val aspect by rememberUpdatedState(pictureAspect)

    // another touch mode was picked, or the screen was left, with fingers still down
    DisposableEffect(client, windowId) {
        onDispose { client.send("window_touch_cancel") }
    }

    Box(
        modifier.pointerInput(client, windowId) {
            awaitPointerEventScope {
                val down = mutableSetOf<Int>()
                while (true) {
                    val event = awaitPointerEvent()
                    if (!mouseToo && event.changes.all { it.type == PointerType.Mouse }) continue
                    val picture = fittedPicture(size.width.toFloat(), size.height.toFloat(), aspect)
                    if (picture.width <= 0f || picture.height <= 0f) continue

                    val changes = JSONArray()
                    fun add(phase: String, finger: Int, c: PointerInputChange) {
                        val fx = ((c.position.x - picture.left) / picture.width).coerceIn(0f, 1f)
                        val fy = ((c.position.y - picture.top) / picture.height).coerceIn(0f, 1f)
                        changes.put(JSONArray().put(phase).put(finger).put(fx.toDouble()).put(fy.toDouble()))
                    }

                    var cancelled = false
                    for (c in event.changes) {
                        val finger = (c.id.value and 0x7fffffffL).toInt()
                        when {
                            c.changedToDownIgnoreConsumed() ->
                                if (picture.contains(c.position) && down.add(finger)) add("down", finger, c)
                            c.changedToUpIgnoreConsumed() -> if (down.remove(finger)) {
                                // Compose reports a gesture Android took away as lifts that are consumed already
                                if (c.isConsumed) cancelled = true else add("up", finger, c)
                            }
                            finger in down && c.positionChangedIgnoreConsumed() -> add("move", finger, c)
                        }
                        c.consume()
                    }
                    if (cancelled) {
                        down.clear()
                        client.send("window_touch_cancel")
                    } else if (changes.length() > 0) {
                        client.send("window_touch", windowId, event.changes.maxOf { it.uptimeMillis }, changes)
                    }
                }
            }
        },
    )
}
