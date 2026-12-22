package app.jfconnect

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import org.json.JSONObject

/** The colours of jff's `theme { }` block, under the same names. */
@Immutable
data class JffPalette(
    val base: Color,
    val surface: Color,
    val raised: Color,
    val border: Color,
    val text: Color,
    val textDim: Color,
    val accent: Color,
    val onAccent: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
)

val JffDark = JffPalette(
    base = Color(0xFF14171F),
    surface = Color(0xFF1C1C23),
    raised = Color(0xFF2A2B36),
    border = Color(0xFF4A4C5C),
    text = Color(0xFFF2F2F7),
    textDim = Color(0xFFA3A3B2),
    accent = Color(0xFF6B9BF5),
    onAccent = Color(0xFF0B1020),
    success = Color(0xFF73D98C),
    warning = Color(0xFFFAC24D),
    error = Color(0xFFF07070),
)

val JffLight = JffPalette(
    base = Color(0xFFE9EAF0),
    surface = Color(0xFFFAFAFC),
    raised = Color(0xFFE1E3EB),
    border = Color(0xFF8A8D9E),
    text = Color(0xFF1C1C23),
    textDim = Color(0xFF5A5B6B),
    accent = Color(0xFF2857BD),
    onAccent = Color(0xFFFFFFFF),
    success = Color(0xFF1A6B35),
    warning = Color(0xFF855700),
    error = Color(0xFFB52828),
)

private val LocalPalette = staticCompositionLocalOf { JffDark }

/** The palette in use: `Jff.accent` and so on. */
val Jff: JffPalette
    @Composable
    @ReadOnlyComposable
    get() = LocalPalette.current

/** What Settings offers: (id kept in the prefs, name shown). */
val THEMES = listOf("pc" to "Same as the PC", "dark" to "Dark", "light" to "Light", "system" to "Same as the phone")

/** The `theme { }` block of the PC's jff config; the colours it leaves out are the app's own. */
@Immutable
data class PcTheme(val isDark: Boolean, val dark: JffPalette, val light: JffPalette) {
    companion object {
        /** From jfremote's `{"mode": "dark", "dark": {"base": "#14171f", ...}, "light": {...}}`. */
        fun parse(json: JSONObject): PcTheme = PcTheme(
            isDark = json.optString("mode") != "light",
            dark = palette(json.optJSONObject("dark"), JffDark),
            light = palette(json.optJSONObject("light"), JffLight),
        )

        private fun palette(json: JSONObject?, own: JffPalette): JffPalette {
            if (json == null) return own
            fun pick(name: String, fallback: Color): Color {
                val hex = json.optString(name).removePrefix("#")
                val rgb = hex.takeIf { it.length == 6 }?.toLongOrNull(16) ?: return fallback
                return Color(0xFF000000L or rgb)
            }
            return JffPalette(
                base = pick("base", own.base),
                surface = pick("surface", own.surface),
                raised = pick("raised", own.raised),
                border = pick("border", own.border),
                text = pick("text", own.text),
                textDim = pick("text-dim", own.textDim),
                accent = pick("accent", own.accent),
                onAccent = pick("on-accent", own.onAccent),
                success = pick("success", own.success),
                warning = pick("warning", own.warning),
                error = pick("error", own.error),
            )
        }
    }
}

/** Whether [choice] (an id of [THEMES]) is dark right now. The PC's mode counts only for "pc", its colours always. */
@Composable
fun isDarkTheme(choice: String, pc: PcTheme?): Boolean = when (choice) {
    "light" -> false
    "dark" -> true
    "system" -> isSystemInDarkTheme()
    else -> pc?.isDark ?: true
}

private val Sora = FontFamily(
    Font(R.font.sora_regular, FontWeight.Normal),
    Font(R.font.sora_medium, FontWeight.Medium),
    Font(R.font.sora_semibold, FontWeight.SemiBold),
)

private fun TextStyle.sora() = copy(fontFamily = Sora)

private val SoraTypography = Typography().run {
    Typography(
        displayLarge = displayLarge.sora(),
        displayMedium = displayMedium.sora(),
        displaySmall = displaySmall.sora(),
        headlineLarge = headlineLarge.sora(),
        headlineMedium = headlineMedium.sora(),
        headlineSmall = headlineSmall.sora(),
        titleLarge = titleLarge.sora(),
        titleMedium = titleMedium.sora(),
        titleSmall = titleSmall.sora(),
        bodyLarge = bodyLarge.sora(),
        bodyMedium = bodyMedium.sora(),
        bodySmall = bodySmall.sora(),
        labelLarge = labelLarge.sora(),
        labelMedium = labelMedium.sora(),
        labelSmall = labelSmall.sora(),
    )
}

@Composable
fun JffTheme(dark: Boolean, pc: PcTheme?, content: @Composable () -> Unit) {
    val p = if (dark) pc?.dark ?: JffDark else pc?.light ?: JffLight
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = p.accent,
        onPrimary = p.onAccent,
        primaryContainer = p.raised,
        onPrimaryContainer = p.text,
        secondary = p.raised,
        onSecondary = p.text,
        secondaryContainer = p.raised,
        onSecondaryContainer = p.text,
        tertiary = p.accent,
        onTertiary = p.onAccent,
        background = p.base,
        onBackground = p.text,
        surface = p.surface,
        onSurface = p.text,
        surfaceVariant = p.raised,
        onSurfaceVariant = p.textDim,
        surfaceTint = p.surface,
        surfaceContainerLowest = p.base,
        surfaceContainerLow = p.surface,
        surfaceContainer = p.surface,
        surfaceContainerHigh = p.raised,
        surfaceContainerHighest = p.raised,
        inverseSurface = p.raised,
        inverseOnSurface = p.text,
        inversePrimary = p.accent,
        outline = p.border,
        outlineVariant = p.border,
        error = p.error,
        onError = p.base,
    )
    MaterialTheme(colorScheme = scheme, typography = SoraTypography) {
        CompositionLocalProvider(LocalPalette provides p, LocalContentColor provides p.text, content = content)
    }
}
