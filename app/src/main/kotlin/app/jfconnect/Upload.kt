package app.jfconnect

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

// base64 grows the file by a third and OkHttp queues at most 16 MiB of websocket messages
const val MAX_UPLOAD_BYTES = 11 * 1024 * 1024

/** A file picked or shared on the phone: [bytes] is set when it was read, otherwise [problem] says why not. */
class UploadFile(val name: String, val bytes: ByteArray?, val problem: String? = null)

/** Reads a shared or picked file, refusing early what is too big to send. */
fun readForUpload(context: Context, uri: Uri): UploadFile {
    val resolver = context.contentResolver
    var name: String? = null
    var size: Long? = null
    try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                name = it.getString(0)
                if (!it.isNull(1)) size = it.getLong(1)
            }
        }
    } catch (e: Exception) {
        // some providers answer nothing: the last part of the uri is a good enough name
    }
    // the server joins this onto the upload folder, so no path separators
    val safe = (name ?: uri.lastPathSegment ?: "upload").replace('/', '_').replace('\\', '_')
    if (size != null && size!! > MAX_UPLOAD_BYTES) return UploadFile(safe, null, "$safe is too big (11 MB limit)")
    return try {
        val bytes = resolver.openInputStream(uri)?.use { readLimited(it, MAX_UPLOAD_BYTES) }
        when {
            bytes == null -> UploadFile(safe, null, "Could not read $safe or it is over the 11 MB limit")
            else -> UploadFile(safe, bytes)
        }
    } catch (e: Exception) {
        UploadFile(safe, null, "Could not read $safe")
    }
}

/** Null when the stream holds more than [limit] bytes. */
private fun readLimited(stream: InputStream, limit: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val n = stream.read(buffer)
        if (n < 0) break
        out.write(buffer, 0, n)
        if (out.size() > limit) return null
    }
    return out.toByteArray()
}

/**
 * Sends the files one after the other into the folder of the settings ([onProgress]: number being sent, total, name).
 * One [UploadResult] per file, in order.
 */
suspend fun uploadUris(
    app: JfconnectApp,
    context: Context,
    uris: List<Uri>,
    onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
): List<UploadResult> = uris.mapIndexed { index, uri ->
    val file = withContext(Dispatchers.IO) { readForUpload(context, uri) }
    onProgress(index + 1, uris.size, file.name)
    if (file.bytes == null) UploadResult(false, file.problem ?: "Could not read ${file.name}")
    else app.client.upload(file.name, file.bytes, app.settings.value.uploadFolder)
}
