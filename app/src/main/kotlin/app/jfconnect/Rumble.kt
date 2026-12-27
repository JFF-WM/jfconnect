package app.jfconnect

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.CombinedVibration
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.InputDevice
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The game's vibration in Gaming Mode: in the gamepad of each player when it has motors, and in the phone
 * for who plays on its screen: the first player, who also gets it for a gamepad without. Every one ends by itself, jfremote says a long one again.
 */
class Rumble(private val context: Context) {
    private class Playing(val motors: List<Int>, val pad: Int?, val until: Long)

    /** The gamepad of each player, none for the first when they touch the screen instead. */
    private val pads = ConcurrentHashMap<Int, Int>()
    private val playing = mutableMapOf<Int, Playing>()

    /** Whom the phone vibrates for. */
    private var onScreen = 0

    fun used(player: Int, pad: Int) {
        pads[player] = pad
    }

    fun touched() {
        pads.remove(0)
    }

    /** Which player has the on-screen pad, null for nobody. */
    @Synchronized
    fun screen(player: Int?) {
        if (player != null) pads.remove(player)
        if (onScreen == (player ?: 0)) return
        stop(onScreen)
        onScreen = player ?: 0
        stop(onScreen)
    }

    /** Motors from 0 (off) to 255: [strong] the heavy one, [weak] the light one. */
    @Synchronized
    fun play(player: Int, strong: Int, weak: Int, ms: Long) {
        val motors = listOf(strong.coerceIn(0, 255), weak.coerceIn(0, 255))
        if (ms <= 0 || motors.all { it == 0 }) {
            stop(player)
            return
        }
        val pad = pads[player]
        val end = SystemClock.uptimeMillis() + ms
        val before = playing[player]
        // starting it again can be felt: not for the same strength that lasts long enough
        val same = before != null && before.pad == pad && motors.indices.all { abs(motors[it] - before.motors[it]) < 8 }
        if (same && before!!.until >= end - 20) return
        if (before != null && before.pad != pad) stop(player)
        if ((pad == null || !playOnPad(pad, motors, ms)) && player == onScreen) playOnPhone(motors, ms)
        playing[player] = Playing(motors, pad, end)
    }

    @Synchronized
    fun stop() {
        playing.keys.toList().forEach(::stop)
        pads.clear()
        onScreen = 0
    }

    private fun stop(player: Int) {
        val was = playing.remove(player) ?: return
        was.pad?.let(InputDevice::getDevice)?.let { device ->
            if (Build.VERSION.SDK_INT >= 31) device.vibratorManager.cancel() else oldVibrator(device).cancel()
        }
        if (player == onScreen) phone().cancel()
    }

    /** False when the gamepad is gone or has no motor. */
    private fun playOnPad(id: Int, motors: List<Int>, ms: Long): Boolean {
        val device = InputDevice.getDevice(id) ?: return false
        if (Build.VERSION.SDK_INT >= 31) {
            val manager = device.vibratorManager
            val ids = manager.vibratorIds
            if (ids.size < 2) return ids.isNotEmpty() && playOn(manager.getVibrator(ids[0]), motors, ms)
            val both = CombinedVibration.startParallel()
            for (n in 0..1) {
                if (motors[n] > 0) both.addVibrator(ids[n], VibrationEffect.createOneShot(ms, motors[n]))
            }
            manager.vibrate(both.combine())
            return true
        }
        return playOn(oldVibrator(device), motors, ms)
    }

    private fun playOnPhone(motors: List<Int>, ms: Long) = playOn(phone(), motors, ms)

    /** One motor for both: the light one is felt less. */
    private fun playOn(vibrator: Vibrator, motors: List<Int>, ms: Long): Boolean {
        if (!vibrator.hasVibrator()) return false
        val amplitude = maxOf(motors[0], motors[1] * 2 / 3)
        if (!vibrator.hasAmplitudeControl() && amplitude < 40) {
            vibrator.cancel() // it only knows full strength
            return true
        }
        val effect = VibrationEffect.createOneShot(ms, amplitude.coerceAtLeast(1))
        // as a game, or a phone set to silent does not vibrate
        val game = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build()
        @Suppress("DEPRECATION")
        vibrator.vibrate(effect, game)
        return true
    }

    @Suppress("DEPRECATION")
    private fun phone() = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

    @Suppress("DEPRECATION")
    private fun oldVibrator(device: InputDevice): Vibrator = device.vibrator
}
