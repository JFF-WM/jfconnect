package app.jfconnect

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.CombinedVibration
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.InputDevice
import kotlin.math.abs

/**
 * The game's vibration in Gaming Mode: in the gamepad attached to the phone when it has motors,
 * else in the phone. Every one ends by itself, jfremote says a long one again.
 */
class Rumble(private val context: Context) {
    /** The gamepad last used, null when the player touches the screen instead. */
    @Volatile
    var pad: Int? = null

    private var playing: List<Int> = emptyList()
    private var playingOn: Int? = null
    private var until = 0L

    /** Motors from 0 (off) to 255: [strong] the heavy one, [weak] the light one. */
    @Synchronized
    fun play(strong: Int, weak: Int, ms: Long) {
        val on = pad
        val motors = listOf(strong.coerceIn(0, 255), weak.coerceIn(0, 255))
        if (ms <= 0 || motors.all { it == 0 }) {
            stop()
            return
        }
        val end = SystemClock.uptimeMillis() + ms
        // starting it again can be felt: not for the same strength that lasts long enough
        val same = on == playingOn && playing.size == 2 && motors.indices.all { abs(motors[it] - playing[it]) < 8 }
        if (same && until >= end - 20) return
        if (on != playingOn) stop()
        if (on == null || !playOnPad(on, motors, ms)) playOnPhone(motors, ms)
        playing = motors
        playingOn = on
        until = end
    }

    @Synchronized
    fun stop() {
        if (playing.isEmpty()) return
        playing = emptyList()
        until = 0L
        playingOn?.let(InputDevice::getDevice)?.let { device ->
            if (Build.VERSION.SDK_INT >= 31) device.vibratorManager.cancel() else oldVibrator(device).cancel()
        }
        phone().cancel()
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
