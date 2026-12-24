package app.jfconnect

import android.app.Notification
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The pictures of a notification, made small enough for jfremote: a request may have 64 KB, and
 * base64 makes the pictures a third bigger. Whatever cannot be read is null, the words go without it.
 */
object NotificationPictures {
    /** Who it is from: the sender's photo, else the icon of the app. */
    fun icon(context: Context, notification: Notification, info: ApplicationInfo?): ByteArray? =
        attempt("large icon") { notification.getLargeIcon()?.loadDrawable(context)?.let(::encodeIcon) }
            ?: attempt("sender") {
                lastMessage(notification)?.person?.icon?.loadDrawable(context)?.let(::encodeIcon)
            }
            ?: appIcon(context, info)

    fun appIcon(context: Context, info: ApplicationInfo?): ByteArray? = attempt("app icon") {
        // not loadIcon: for an icon it cannot read it gives Android's own, which says nothing
        info?.takeIf { it.icon != 0 }
            ?.let { context.packageManager.getDrawable(it.packageName, it.icon, it) }
            ?.let(::encodeIcon)
    }

    /** The photo the notification shows, or the one in its last message. */
    fun picture(context: Context, notification: Notification): ByteArray? {
        val extras = notification.extras
        return attempt("picture") {
            @Suppress("DEPRECATION")
            extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)?.let(::encodePicture)
        } ?: attempt("picture icon") {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@attempt null
            @Suppress("DEPRECATION")
            val icon = extras.getParcelable<Icon>(Notification.EXTRA_PICTURE_ICON)
            (icon?.loadDrawable(context) as? BitmapDrawable)?.bitmap?.let(::encodePicture)
        } ?: attempt("message picture") {
            val message = lastMessage(notification) ?: return@attempt null
            val uri = message.dataUri ?: return@attempt null
            if (message.dataMimeType?.startsWith("image/") != true) return@attempt null
            read(context, uri)?.let(::encodePicture)
        }
    }

    private fun lastMessage(notification: Notification) =
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.messages?.lastOrNull()

    /** Android lets a notification listener read the pictures of the messages (from Android 9 on). */
    private fun read(context: Context, uri: Uri): Bitmap? {
        // the address is the other app's: never a file, nor something of jfconnect's own
        val owner = uri.authority.orEmpty().substringAfterLast('@')
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || owner.startsWith(context.packageName)) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, header, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val (width, height) = fit(header.size.width, header.size.height, PICTURE_SIDES.first())
            decoder.setTargetSize(width, height)
        }
    }

    private fun encodeIcon(drawable: Drawable): ByteArray? {
        for (side in ICON_SIDES) {
            val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            // a photo is cut to a square, not squeezed into one
            val photo = (drawable as? BitmapDrawable)?.bitmap
            if (photo != null) {
                val cut = min(photo.width, photo.height)
                val left = (photo.width - cut) / 2
                val top = (photo.height - cut) / 2
                canvas.drawBitmap(
                    software(photo), Rect(left, top, left + cut, top + cut),
                    RectF(0f, 0f, side.toFloat(), side.toFloat()), SMOOTH,
                )
            } else {
                drawable.setBounds(0, 0, side, side)
                drawable.draw(canvas)
            }
            // PNG keeps the round corners
            compress(bitmap, Bitmap.CompressFormat.PNG, 100, ICON_BYTES)?.let { return it }
        }
        return null
    }

    private fun encodePicture(source: Bitmap): ByteArray? {
        val from = software(source)
        for (side in PICTURE_SIDES) {
            val (width, height) = fit(from.width, from.height, side)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            // JPEG has no transparency
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(from, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), SMOOTH)
            for (quality in intArrayOf(80, 60, 40)) {
                compress(bitmap, Bitmap.CompressFormat.JPEG, quality, PICTURE_BYTES)?.let { return it }
            }
        }
        return null
    }

    /** A bitmap that lives in the graphics memory cannot be drawn here: a copy can. */
    private fun software(bitmap: Bitmap): Bitmap =
        if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap

    /** The size that has its longest side at [side], never larger than it is. */
    private fun fit(width: Int, height: Int, side: Int): Pair<Int, Int> {
        val scale = min(1f, side.toFloat() / max(width, height))
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    private fun compress(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        bitmap.compress(format, quality, out)
        return out.toByteArray().takeIf { it.isNotEmpty() && it.size <= limit }
    }

    private fun attempt(what: String, make: () -> ByteArray?): ByteArray? = try {
        make()
    } catch (e: Exception) {
        Log.i(TAG, "no $what: ${e.javaClass.simpleName}")
        null
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "no $what: too big")
        null
    }

    private const val TAG = "NotificationPictures"

    // both together are 56 KB in base64, the rest of the 64 KB is for the words
    private const val ICON_BYTES = 16 * 1024
    private const val PICTURE_BYTES = 26 * 1024
    private val ICON_SIDES = intArrayOf(96, 72, 48)
    // jfshell shows a large picture from 320 on
    private val PICTURE_SIDES = intArrayOf(720, 540, 400, 320)
    private val SMOOTH = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)
}
