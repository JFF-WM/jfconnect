package app.jfconnect

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The server refused the menu (the admin has not allowed it for this phone). */
class MenuOffException(message: String) : IllegalStateException(message)

data class MenuCard(val name: String, val icon: String, val url: String)
data class AppEntry(val name: String, val command: String, val icon: String)

/**
 * An installed game of the PC, from any store. [cover] is a portrait picture, [icon] what an application
 * has instead. [lastPlayed] is in seconds since 1970, 0 when nobody knows.
 */
data class LibraryGame(
    val id: String,
    val name: String,
    val store: String,
    val cover: String?,
    val icon: String?,
    val lastPlayed: Long,
    val minutes: Int,
    /** It has a window on the PC, often a frozen one: playing it goes on where it was left. */
    val running: Boolean,
)

data class Script(val filename: String, val label: String)

/** A monitor jff knows: lit, or connected but switched off (then it has no size). */
data class Monitor(val name: String, val width: Int?, val height: Int?, val enabled: Boolean)

/** The HTTP side of the jfremote server (the lists the web UI renders as HTML). */
/** [name] as people know it ("Firefox"), [appId] for its icon. */
data class FrontWindow(val name: String, val appId: String?)

class Api(private val http: OkHttpClient, private val settings: () -> Settings) {

    /** Turns "/static/x.svg" into a full url; full urls stay as they are. */
    fun absolute(url: String): String =
        if (url.startsWith("http://") || url.startsWith("https://")) url else settings().baseUrl + url

    fun appIconUrl(icon: String): String = settings().baseUrl + "/app_icon/" + android.net.Uri.encode(icon)

    /**
     * Asks the server whether this phone may use the menu, before any menu screen is opened.
     * True when allowed, false when the server says the menu is off; other failures (offline,
     * unpaired) are thrown as they are.
     */
    suspend fun menuAllowed(): Boolean = try {
        call(Request.Builder().url(settings().baseUrl + "/api/menu").build())
        true
    } catch (e: MenuOffException) {
        false
    }

    suspend fun menu(): List<MenuCard> = getArray("/api/menu").map {
        MenuCard(it.getString("name"), it.getString("icon"), it.getString("url"))
    }

    suspend fun apps(): List<AppEntry> = getArray("/api/apps").map {
        AppEntry(it.getString("name"), it.getString("command"), it.optString("icon"))
    }

    /** The games installed on the PC: the running ones first, then those played last. */
    suspend fun games(): List<LibraryGame> = getArray("/api/games").map {
        fun url(key: String) = if (it.isNull(key)) null else it.optString(key).ifBlank { null }?.let { path -> absolute(path) }
        LibraryGame(
            id = it.getString("id"),
            name = it.getString("name"),
            store = it.optString("store"),
            cover = url("cover"),
            icon = url("icon"),
            lastPlayed = it.optLong("last_played"),
            minutes = it.optInt("minutes"),
            running = it.optBoolean("running"),
        )
    }.sortedWith(
        compareByDescending<LibraryGame> { it.running }
            .thenByDescending { it.lastPlayed }
            .thenBy { it.name.lowercase() },
    )

    suspend fun scripts(): List<Script> = getArray("/scripts").map {
        Script(it.getString("filename"), it.optString("label", it.getString("filename")))
    }

    suspend fun monitors(): List<Monitor> = getArray("/api/monitors").map {
        Monitor(
            it.getString("name"),
            it.optInt("width", 0).takeIf { w -> w > 0 },
            it.optInt("height", 0).takeIf { h -> h > 0 },
            it.getBoolean("enabled"),
        )
    }

    /** The app id of a window, null when it is gone or has none. */
    suspend fun windowAppId(id: Int): String? =
        getArray("/api/windows").firstOrNull { it.optInt("id", -1) == id }?.optString("app_id")?.ifBlank { null }

    /** The window in front, null when none has the focus. */
    suspend fun frontWindow(): FrontWindow? {
        val window = getArray("/api/windows").firstOrNull { it.optBoolean("focused") } ?: return null
        if (window.optBoolean("private")) return FrontWindow("Private window", null)
        // org.mozilla.firefox: the last part is the name
        val id = window.optString("app_id")
        // a Steam game's id is only a number, its title says more
        val name = if (id.startsWith("steam_app_")) "" else id.removeSuffix(".desktop").substringAfterLast('.')
        val shown = name.ifBlank { window.optString("title") }.ifBlank { return null }
        return FrontWindow(shown.replaceFirstChar { it.uppercase() }, id.ifBlank { null })
    }

    /** Switches a monitor ("on", "off" or "toggle"); returns whether it is lit afterwards. */
    suspend fun setMonitor(name: String, op: String): Boolean {
        val url = settings().baseUrl + "/api/monitors/" + android.net.Uri.encode(name) + "/" + op
        val text = call(Request.Builder().url(url).post("".toRequestBody(null)).build())
        return try {
            JSONObject(text).getBoolean("enabled")
        } catch (e: JSONException) {
            throw IllegalStateException("Unexpected reply from the server")
        }
    }

    /** Raises a window on the PC and gives it the keyboard (jff switches workspace if needed). */
    suspend fun focusWindow(id: Int) {
        call(Request.Builder().url(settings().baseUrl + "/api/windows/$id/focus").post("".toRequestBody(null)).build())
    }

    /** Closes a game of the library, [force] ends it without asking. Returns whether it is gone. */
    suspend fun closeGame(id: String, force: Boolean): Boolean = close("/api/games/" + android.net.Uri.encode(id), force)

    /** The same for any window. */
    suspend fun closeWindow(id: Int, force: Boolean): Boolean = close("/api/windows/$id", force)

    private suspend fun close(path: String, force: Boolean): Boolean {
        val body = JSONObject().put("force", force).toString().toRequestBody("application/json".toMediaType())
        val text = try {
            call(Request.Builder().url(settings().baseUrl + path + "/close").post(body).build())
        } catch (e: IllegalStateException) {
            // an older jfremote does not know it
            throw if (e.message == "Server answered 404") IllegalStateException("Update jfremote on the PC to close games from here") else e
        }
        return try {
            JSONObject(text).getBoolean("closed")
        } catch (e: JSONException) {
            throw IllegalStateException("Unexpected reply from the server")
        }
    }

    /** Gives up fast: a PC that is off or away is not worth the 120 seconds the lists get. */
    private val quick by lazy {
        http.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Shows a notification of this phone on the PC's desktop (jfremote's `/api/phone_notification`).
     * The pictures come from [NotificationPictures], which keeps them small enough for one request.
     */
    suspend fun phoneNotification(
        app: String,
        title: String,
        text: String,
        icon: ByteArray? = null,
        picture: ByteArray? = null,
    ) {
        // JSON writes "/" as "\/": the URL-safe letters have none, so the size stays what it is
        fun base64(data: ByteArray) =
            android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
        // jfremote shows less than this, a long mail must not use up the room of the pictures
        val json = JSONObject().put("app", app).put("title", title.take(300)).put("text", text.take(1000))
        icon?.let { json.put("icon", base64(it)) }
        picture?.let { json.put("picture", base64(it)) }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        call(Request.Builder().url(settings().baseUrl + "/api/phone_notification").post(body).build(), quick)
    }

    /** The phone's changes to the notes, for what is new on the PC (see [NotesRepo]). */
    suspend fun syncNotes(body: String): String =
        call(Request.Builder().url(settings().baseUrl + "/api/notes/sync").post(body.toRequestBody("application/json".toMediaType())).build(), quick)

    fun noteImageUrl(name: String): String = settings().baseUrl + "/api/notes/images/" + android.net.Uri.encode(name)

    suspend fun launchApp(command: String) {
        val body = JSONObject().put("command", command).toString()
            .toRequestBody("application/json".toMediaType())
        call(Request.Builder().url(settings().baseUrl + "/launch_app").post(body).build())
    }

    private suspend fun getArray(path: String): List<JSONObject> {
        val text = call(Request.Builder().url(settings().baseUrl + path).build())
        try {
            val array = JSONArray(text)
            return List(array.length()) { array.getJSONObject(it) }
        } catch (e: JSONException) {
            throw IllegalStateException("Unexpected reply from the server (is it patched with the API routes?)")
        }
    }

    private suspend fun call(request: Request, client: OkHttpClient = http): String = withContext(Dispatchers.IO) {
        val response = try {
            client.newCall(request).execute()
        } catch (e: javax.net.ssl.SSLException) {
            throw IllegalStateException("The PC's certificate is not the one this phone was paired with: pair again")
        }
        response.use { response ->
            val text = response.body?.string().orEmpty()
            when {
                response.code == 403 && serverError(text)?.contains("menu access is off") == true ->
                    throw MenuOffException("Menu access is off for this phone")
                response.code == 401 -> throw IllegalStateException("Unauthorized: pair this phone again")
                // the server explains itself ({"error": "..."}), e.g. why a monitor cannot be switched off
                !response.isSuccessful -> throw IllegalStateException(serverError(text) ?: "Server answered ${response.code}")
            }
            text
        }
    }

    private fun serverError(body: String): String? = try {
        JSONObject(body).optString("error").ifBlank { null }
    } catch (e: JSONException) {
        null
    }
}
