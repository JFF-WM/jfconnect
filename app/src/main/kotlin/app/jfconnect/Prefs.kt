package app.jfconnect

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The keys that can be held while dragging a window: (id the server knows, name shown). */
val DRAG_MODIFIERS = listOf("super" to "Super", "alt" to "Alt", "ctrl" to "Ctrl", "shift" to "Shift")

/** What the camera sensitivity slider offers (mouse counts per pixel of finger travel). */
val GAME_SOUND = listOf(2 to "Stereo", 6 to "5.1", 8 to "7.1")
val CAMERA_SENSITIVITY_RANGE = 0.5f..12f

/** What the server accepts for the monitors' scale (jfremote's `set_output_scale`). */
val OUTPUT_SCALE_RANGE = 0.5..4.0

/** The cursor sizes (px) the app offers while the pointer moves (jfremote's `set_cursor_size`, jff takes 1 to 512). */
val CURSOR_SIZE_RANGE = 16..256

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
    /** Gaming Mode camera: PC mouse counts per pixel the finger travels (touch layer, see GameScreen). */
    val cameraSensitivity: Float = 3.5f,
    /** Freeze the game (the PC's `toggle-freeze`) when Gaming Mode is left, playing it again thaws it. */
    val freezeOnLeave: Boolean = true,
    /** Vibrate with the game in Gaming Mode (see [Rumble]). */
    val rumble: Boolean = true,
    /** The gyro and the touchpad of a controller, see [ControllerMotion]. */
    val padMotion: Boolean = true,
    /** What Gaming Mode asks the PC to send, see [GAME_VIDEO]. */
    val gameVideo: String = "auto",
    /** Start games in HDR, when this phone shows it (see [hdrPeak]). */
    val gameHdr: Boolean = false,
    /** Gaming Mode's picture, see [gamePicture]: its short side (0 for the phone's own), frames a second, and Mbit/s (0: by itself). */
    val gameLines: Int = 1080,
    val gameFps: Int = 60,
    val gameMbps: Int = 0,
    /** Channels of Gaming Mode's sound, see [GAME_SOUND]. */
    val gameSound: Int = 2,
    /** The stats over the game, switched in its top bar. */
    val gameStats: Boolean = false,
    /** The air mouse switch on the remote screen: stays as the user left it until they switch it off. */
    val airEnabled: Boolean = false,
    /** The app's colours: "pc", "dark", "light" or "system" (see [THEMES]). */
    val theme: String = "pc",
    /** View mode sends the fingers as touches (see DirectTouchLayer) instead of moving the PC's pointer. */
    val viewDirectTouch: Boolean = false,
    /** Held together with the left button to drag a window (the compositor's "move window" key). */
    val dragModifier: String = "super",
    /** Folder on the PC for files sent from the phone (Share menu, Commands). Empty: the server's own choice. */
    val uploadFolder: String = "",
    /**
     * Scale the PC's monitors are drawn at while this app is connected (the server puts them back
     * when the connection ends), 0 to leave them alone.
     */
    val outputScale: Double = 0.0,
    /** Hide the PC's panels while this app is connected (the server brings them back when the connection ends). */
    val hideLayers: Boolean = false,
    /** Size (px) of the PC's cursor while the pointer moves, 0 for the size the PC is set to (`temporary_cursor_size`). */
    val cursorSize: Int = 0,
    /** Reach the PC over Bluetooth (see [BluetoothBridge]) instead of [host] and [port]. */
    val bluetooth: Boolean = false,
    /** The PC's Bluetooth address, and the name Android knows it by, when [bluetooth]. */
    val btAddress: String = "",
    val btName: String = "",
    /** Optional manual MAC address fallback for Android 10+ where the OS hides hardware MACs. */
    val manualMac: String = "",
    /** Send the phone's notifications to the PC's desktop (see [NotificationForwarder]); needs notification access. */
    val forwardNotifications: Boolean = true,
) {
    val configured: Boolean
        get() = (if (bluetooth) btAddress.isNotBlank() else host.isNotBlank()) && token.isNotBlank() && pin.isNotBlank()

    /** Where the app's requests go: the PC, or over Bluetooth this phone's own bridge to it. */
    val serverHost: String get() = if (bluetooth) "127.0.0.1" else host
    val serverPort: Int get() = if (bluetooth) BluetoothBridge.localPort else port
    val baseUrl: String get() = "https://$serverHost:$serverPort"
    fun wsUrl(path: String): String = "wss://$serverHost:$serverPort$path"

    /** What the PC is called on screen. */
    val pcLabel: String get() = if (bluetooth) "${btName.ifBlank { btAddress }} (Bluetooth)" else host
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
        cameraSensitivity = sp.getFloat("camera_sensitivity", 3.5f).takeIf { it in CAMERA_SENSITIVITY_RANGE } ?: 3.5f,
        freezeOnLeave = sp.getBoolean("freeze_on_leave", true),
        rumble = sp.getBoolean("rumble", true),
        padMotion = sp.getBoolean("pad_motion", true),
        gameVideo = sp.getString("game_video", null)?.takeIf { id -> GAME_VIDEO.any { it.first == id } } ?: "auto",
        gameHdr = sp.getBoolean("game_hdr", false),
        gameLines = sp.getInt("game_lines", 1080).takeIf { it in GAME_LINES } ?: 1080,
        gameFps = sp.getInt("game_fps", 60),
        gameStats = sp.getBoolean("game_stats", false),
        gameSound = sp.getInt("game_sound", 2).takeIf { n -> GAME_SOUND.any { it.first == n } } ?: 2,
        gameMbps = sp.getInt("game_mbps", 0).takeIf { it in GAME_MBPS_RANGE } ?: 0,
        airEnabled = sp.getBoolean("air_enabled", false),
        theme = sp.getString("theme_choice", null)?.takeIf { id -> THEMES.any { it.first == id } } ?: "pc",
        viewDirectTouch = sp.getBoolean("view_direct_touch", false),
        dragModifier = (sp.getString("drag_modifier", null) ?: "super").takeIf { id -> DRAG_MODIFIERS.any { it.first == id } } ?: "super",
        uploadFolder = sp.getString("upload_folder", "") ?: "",
        outputScale = sp.getFloat("output_scale", 0f).toDouble().takeIf { it in OUTPUT_SCALE_RANGE } ?: 0.0,
        hideLayers = sp.getBoolean("hide_layers", false),
        cursorSize = sp.getInt("cursor_size", 0).takeIf { it in CURSOR_SIZE_RANGE } ?: 0,
        bluetooth = sp.getBoolean("bluetooth", false),
        btAddress = sp.getString("bt_address", "") ?: "",
        btName = sp.getString("bt_name", "") ?: "",
        manualMac = sp.getString("manual_mac", "") ?: "",
        forwardNotifications = sp.getBoolean("forward_notifications", true),
    )

    fun save(s: Settings) = sp.edit {
        putString("host", s.host)
        putInt("port", s.port)
        putString("token", s.token)
        putString("pin", s.pin)
        putBoolean("invert_scroll", s.invertScroll)
        putBoolean("volume_keys", s.volumeKeys)
        putInt("air_sensitivity", s.airSensitivity)
        putFloat("camera_sensitivity", s.cameraSensitivity)
        putBoolean("freeze_on_leave", s.freezeOnLeave)
        putBoolean("rumble", s.rumble)
        putBoolean("pad_motion", s.padMotion)
        putString("game_video", s.gameVideo)
        putBoolean("game_hdr", s.gameHdr)
        putInt("game_lines", s.gameLines)
        putInt("game_fps", s.gameFps)
        putInt("game_mbps", s.gameMbps)
        putInt("game_sound", s.gameSound)
        putBoolean("game_stats", s.gameStats)
        putBoolean("air_enabled", s.airEnabled)
        putString("theme_choice", s.theme)
        putBoolean("view_direct_touch", s.viewDirectTouch)
        putString("drag_modifier", s.dragModifier)
        putString("upload_folder", s.uploadFolder)
        putFloat("output_scale", s.outputScale.toFloat())
        putBoolean("hide_layers", s.hideLayers)
        putInt("cursor_size", s.cursorSize)
        putBoolean("bluetooth", s.bluetooth)
        putString("bt_address", s.btAddress)
        putString("bt_name", s.btName)
        putString("manual_mac", s.manualMac)
        putBoolean("forward_notifications", s.forwardNotifications)
    }

    /** App ids of the games that Gaming Mode gives a screen of their own. */
    fun loadPhoneGames(): Set<String> = sp.getStringSet("phone_games", null).orEmpty().toSet()

    fun savePhoneGames(games: Set<String>) = sp.edit { putStringSet("phone_games", games) }

    /** The PC's theme as jfremote last sent it, so the app opens in the right colours before it connects. */
    fun loadPcTheme(): PcTheme? = sp.getString("pc_theme", null)?.let {
        try {
            PcTheme.parse(JSONObject(it))
        } catch (e: JSONException) {
            null
        }
    }

    fun savePcTheme(json: JSONObject?) = sp.edit {
        if (json == null) remove("pc_theme") else putString("pc_theme", json.toString())
    }

    /** The windows to open in Gaming Mode by themselves (see [AutoPlay]). */
    fun loadAutoPlay(): List<AutoPlayRule> {
        val text = sp.getString("auto_play", null) ?: return emptyList()
        return try {
            val array = JSONArray(text)
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                AutoPlayRule(
                    appId = o.optString("app_id"),
                    title = o.optString("title"),
                    windowId = o.optInt("window_id", -1),
                    output = if (o.isNull("output")) null else o.optString("output"),
                    savedAt = o.optLong("saved_at"),
                )
            }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    fun saveAutoPlay(rules: List<AutoPlayRule>) = sp.edit {
        val array = JSONArray()
        rules.forEach {
            array.put(
                JSONObject()
                    .put("app_id", it.appId)
                    .put("title", it.title)
                    .put("window_id", it.windowId)
                    .put("output", it.output ?: JSONObject.NULL)
                    .put("saved_at", it.savedAt),
            )
        }
        putString("auto_play", array.toString())
    }
}
