package app.jfconnect

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

/** What the pairing QR (`jfremote://pair?v=1&host=..&port=..&fp=..&code=..`) says. */
data class Invite(val host: String, val port: Int, val fingerprint: String, val code: String)

/** The token the PC gave this phone, and what it may do ("view" or "control"). */
data class PairResult(val token: String, val permissions: String, val name: String)

fun parseInvite(text: String): Invite? {
    val uri = try {
        Uri.parse(text.trim())
    } catch (e: Exception) {
        return null
    }
    if (uri.scheme != "jfremote" || uri.host != "pair" || uri.getQueryParameter("v") != "1") return null
    val host = uri.getQueryParameter("host")?.trim().orEmpty()
    val port = uri.getQueryParameter("port")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    val fp = uri.getQueryParameter("fp")?.trim()?.lowercase().orEmpty()
    val code = uri.getQueryParameter("code")?.trim().orEmpty()
    if (host.isBlank() || code.isBlank() || !Regex("[0-9a-f]{64}").matches(fp)) return null
    return Invite(host, port, fp, code)
}

/** Trusts one certificate only: the one whose SHA-256 is [pin]. No pin, no trust. */
private class PinnedTrust(private val pin: () -> String) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("client certificates are not used")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("no certificate")
        val seen = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
            .joinToString("") { "%02x".format(it) }
        if (!MessageDigest.isEqual(seen.toByteArray(), pin().toByteArray())) {
            throw CertificateException("The PC's certificate is not the one this phone was paired with")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** [base] that talks TLS only with the certificate [pin] names (the host name does not matter: the pin is the identity). */
fun pinnedClient(base: OkHttpClient, pin: () -> String): OkHttpClient {
    val trust = PinnedTrust(pin)
    val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    return base.newBuilder()
        .sslSocketFactory(context.socketFactory, trust)
        .hostnameVerifier { _, _ -> true }
        .build()
}

/** Sends the PC's own address to [ours] and everything else (menu icons, Steam images) to [other]. */
class SplitCalls(
    private val ours: OkHttpClient,
    private val other: OkHttpClient,
    private val isOurs: (HttpUrl) -> Boolean,
) : Call.Factory {
    override fun newCall(request: Request): Call = (if (isOurs(request.url)) ours else other).newCall(request)
}

/** Trades the QR's one-time code for this phone's own token, over TLS pinned to the QR's fingerprint. */
suspend fun pairWithServer(base: OkHttpClient, invite: Invite, deviceName: String): PairResult =
    withContext(Dispatchers.IO) {
        val client = pinnedClient(base) { invite.fingerprint }
        val body = JSONObject().put("code", invite.code).put("name", deviceName).toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://${invite.host}:${invite.port}/pair").post(body).build()
        val response = try {
            client.newCall(request).execute()
        } catch (e: SSLException) {
            throw IllegalStateException("The certificate does not match the QR code: not pairing")
        } catch (e: java.io.IOException) {
            throw IllegalStateException("Could not reach the PC at ${invite.host}:${invite.port}")
        }
        response.use {
            val text = it.body?.string().orEmpty()
            val json = try {
                JSONObject(text)
            } catch (e: JSONException) {
                JSONObject()
            }
            if (!it.isSuccessful) {
                throw IllegalStateException(json.optString("error").ifBlank { "The PC answered ${it.code}" })
            }
            val token = json.optString("token")
            if (token.isBlank()) throw IllegalStateException("Unexpected reply from the PC")
            PairResult(token, json.optString("permissions", "control"), json.optString("name", deviceName))
        }
    }

/** Opens Google's code scanner (no camera permission needed); [onText] gets the QR's text. */
fun scanQr(context: Context, onText: (String) -> Unit, onError: (String) -> Unit) {
    val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    GmsBarcodeScanning.getClient(context, options).startScan()
        .addOnSuccessListener { onText(it.rawValue.orEmpty()) }
        .addOnFailureListener { onError(it.message ?: "Could not scan") }
}
