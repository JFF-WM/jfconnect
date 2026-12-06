package app.jfconnect

import android.content.Context
import androidx.core.content.edit

/** The keys that can be held while dragging a window: (id the server knows, name shown). */
val DRAG_MODIFIERS = listOf("super" to "Super", "alt" to "Alt", "ctrl" to "Ctrl", "shift" to "Shift")

fun dragModifierLabel(id: String) = DRAG_MODIFIERS.firstOrNull { it.first == id }?.second ?: id

/** What the user typed on the settings screen. */
data class Settings(
    val host: String = "",
    val port: Int = 5000,
    /** This phone's own token, from pairing. */
    val token: String = "",
    /** SHA-256 of the PC's certificate (lowercase hex), from the pairing QR: the only certificate the app trusts. */
    val pin: String = "",
    val invertScroll: Boolean = false,
    val volumeKeys: Boolean = true,
    val airSensitivity: Int = 2500,
    /** The air mouse switch on the remote screen: stays as the user left it until they switch it off. */
    val airEnabled: Boolean = false,
    /** Held together with the left button to drag a window (the compositor's "move window" key). */
    val dragModifier: String = "super",
    /** Folder on the PC for files sent from the phone (Share menu, Commands). Empty: the server's own choice. */
    val uploadFolder: String = "",
) {
    val configured: Boolean get() = host.isNotBlank() && token.isNotBlank() && pin.isNotBlank()
    val baseUrl: String get() = "https://$host:$port"
    fun wsUrl(path: String): String = "wss://$host:$port$path"
}

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("jfconnect", Context.MODE_PRIVATE)

    fun load() = Settings(
        host = sp.getString("host", "") ?: "",
        port = sp.getInt("port", 5000),
        token = sp.getString("token", "") ?: "",
        pin = sp.getString("pin", "") ?: "",
        invertScroll = sp.getBoolean("invert_scroll", false),
        volumeKeys = sp.getBoolean("volume_keys", true),
        airSensitivity = sp.getInt("air_sensitivity", 2500),
        airEnabled = sp.getBoolean("air_enabled", false),
        dragModifier = (sp.getString("drag_modifier", null) ?: "super").takeIf { id -> DRAG_MODIFIERS.any { it.first == id } } ?: "super",
        uploadFolder = sp.getString("upload_folder", "") ?: "",
    )

    fun save(s: Settings) = sp.edit {
        putString("host", s.host)
        putInt("port", s.port)
        putString("token", s.token)
        putString("pin", s.pin)
        putBoolean("invert_scroll", s.invertScroll)
        putBoolean("volume_keys", s.volumeKeys)
        putInt("air_sensitivity", s.airSensitivity)
        putBoolean("air_enabled", s.airEnabled)
        putString("drag_modifier", s.dragModifier)
        putString("upload_folder", s.uploadFolder)
    }
}
