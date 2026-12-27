package app.jfconnect

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** What the PC is asked for: a picture that fits [width] x [height], at most [fps] a second, [kbps] of video. */
data class GamePicture(val width: Int, val height: Int, val fps: Int, val kbps: Int)

/** The choices in Settings, by the short side. 0 is this phone's own size. */
val GAME_LINES = listOf(720, 1080, 1440, 0)

/** Frames a second there can be, 144 is what jfremote takes. */
private val GAME_RATES = listOf(60, 90, 120, 144)

/** Megabits a second in Settings. */
val GAME_MBPS_RANGE = 5..80

/** The [GAME_LINES] that are less than this screen has, and its own. */
fun linesFor(screen: Point): List<Int> = GAME_LINES.filter { it < minOf(screen.x, screen.y) }

/** The one of [linesFor] that [lines] means here: a size the screen does not have is its own. */
fun linesHere(lines: Int, screen: Point): Int = if (lines in linesFor(screen)) lines else 0

/** The frame rates this phone's screen can show. */
fun screenRates(context: Context): List<Int> {
    val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    val modes = displays.getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes.orEmpty()
    return GAME_RATES.filter { rate -> rate == 60 || modes.any { abs(it.refreshRate - rate) < 1f } }
}

/** What Settings asks for on a [screen] that shows [rates]. It keeps the screen's shape, or there would be bars. */
fun gamePicture(s: Settings, screen: Point, rates: List<Int>): GamePicture {
    val long = maxOf(screen.x, screen.y)
    val short = minOf(screen.x, screen.y)
    val lines = linesHere(s.gameLines, screen).takeIf { it > 0 } ?: short
    val width = (long.toFloat() * lines / short).roundToInt()
    val fps = s.gameFps.takeIf { it in rates } ?: 60
    val kbps = if (s.gameMbps > 0) s.gameMbps * 1000 else autoKbps(width, lines, fps)
    return GamePicture(width, lines, fps, kbps)
}

/** 10 Mbit/s for 1080p at 60, and less than twice that for twice the pixels: they look more alike. */
fun autoKbps(width: Int, height: Int, fps: Int): Int {
    val more = width.toDouble() * height * fps / (1920.0 * 1080 * 60)
    return (10_000 * more.pow(0.75)).roundToInt().coerceIn(5_000, 50_000)
}
