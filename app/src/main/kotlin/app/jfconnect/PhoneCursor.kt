package app.jfconnect

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import org.json.JSONObject
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val BIGGEST = 512

/**
 * The PC's cursor as the game wants it, which is not in the video. [picture] is null while the game shows
 * none, [scale] of its pixels are one of the PC's, which is drawn as one dp.
 */
class PhoneCursor(val picture: Bitmap?, val hotX: Int = 0, val hotY: Int = 0, val scale: Float = 1f)

/** What jfremote says in `cursor`, null for a picture that can't be one. */
fun parseCursor(json: JSONObject): PhoneCursor? {
    val info = json.optJSONObject("cursor") ?: return PhoneCursor(null)
    val width = info.optInt("width")
    val height = info.optInt("height")
    val scale = info.optDouble("scale", 1.0).toFloat()
    if (width !in 1..BIGGEST || height !in 1..BIGGEST || !(scale > 0f)) return null
    val pixels = try {
        Base64.decode(info.optString("rgba"), Base64.DEFAULT)
    } catch (e: IllegalArgumentException) {
        return null
    }
    if (pixels.size != width * height * 4) return null
    val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    picture.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
    return PhoneCursor(picture, info.optInt("hot_x").coerceIn(0, width - 1), info.optInt("hot_y").coerceIn(0, height - 1), scale)
}

/** Draws the cursor with its tip at [at], read only while drawing: a move costs no more than that. */
@Composable
fun CursorLayer(cursor: PhoneCursor, at: () -> Offset?, modifier: Modifier = Modifier) {
    val picture = cursor.picture ?: return
    val image = remember(picture) { picture.asImageBitmap() }
    Canvas(modifier) {
        val tip = at() ?: return@Canvas
        val by = density / cursor.scale
        drawImage(
            image,
            dstOffset = IntOffset((tip.x - cursor.hotX * by).roundToInt(), (tip.y - cursor.hotY * by).roundToInt()),
            dstSize = IntSize((image.width * by).roundToInt().coerceAtLeast(1), (image.height * by).roundToInt().coerceAtLeast(1)),
            filterQuality = FilterQuality.Medium,
        )
    }
}

/** The same for the pointer Android shows for a mouse. */
fun mouseIcon(context: Context, cursor: PhoneCursor?): PointerIcon {
    if (cursor == null) return PointerIcon.Default // an older PC
    val picture = cursor.picture
        ?: return PointerIcon(android.view.PointerIcon.getSystemIcon(context, android.view.PointerIcon.TYPE_NULL))
    val by = context.resources.displayMetrics.density / cursor.scale
    val width = (picture.width * by).roundToInt().coerceAtLeast(1)
    val height = (picture.height * by).roundToInt().coerceAtLeast(1)
    val sized = Bitmap.createScaledBitmap(picture, width, height, true)
    val hotX = (cursor.hotX * by).coerceIn(0f, width - 1f)
    val hotY = (cursor.hotY * by).coerceIn(0f, height - 1f)
    return PointerIcon(android.view.PointerIcon.create(sized, hotX, hotY))
}
