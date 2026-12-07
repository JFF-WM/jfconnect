package app.jfconnect

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Turns the phone into an air mouse: the gyroscope rates become pointer moves, sent as
 * `move_cursor_rel` over the same websocket as everything else (no extra open port).
 * `move_cursor_rel` moves the pointer from where it is, so the phone does not have to know the
 * pointer position: the server stops the pointer at the screen edge and the next turn of the
 * phone moves it from there. The phone never asks for the pointer position.
 *
 * Point the top edge of the phone at the screen. Turning it left/right moves the pointer
 * sideways, tipping it up/down moves it vertically. The left/right turn is measured around the
 * world's vertical axis (found with the gravity sensor), so it works whether the phone is flat
 * like a mouse or tilted like a remote.
 *
 * [sensitivity] is pixels of pointer per radian of turn (2500 is about 1900 px for a 45 degree turn).
 */
class AirMouse(
    context: Context,
    private val client: RemoteClient,
    private val scope: CoroutineScope,
    private val sensitivity: () -> Float,
) : SensorEventListener {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravity: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /**
     * While true the pointer stands still (a finger is on the touch area, tapping shakes the phone).
     * When it goes back to false the pointer position is read from the server again.
     */
    @Volatile
    var paused = false
        set(value) {
            val wasPaused = field
            field = value
            if (wasPaused && !value) {
                // lifting the finger shakes the phone: the pointer stays put a moment longer
                resumeNs = SystemClock.elapsedRealtimeNanos() + SETTLE_NS
                if (running) sync()
            }
        }

    // gyroscope events before this time (elapsedRealtime, ns) are ignored
    @Volatile
    private var resumeNs = 0L

    @Volatile
    private var running = false

    // "up" in the phone's own axes; a phone lying face up has it at (0, 0, 1)
    private var upX = 0f
    private var upY = 0f
    private var upZ = 1f
    private var lastNs = 0L
    private var lastSentNs = 0L
    private var pendingX = 0f
    private var pendingY = 0f

    // LOG_RATE: gyroscope events and move_cursor_rel messages per second, in logcat under the tag "AirMouse"
    private var statSinceNs = 0L
    private var statGyro = 0
    private var statSent = 0

    // tremor filter: two one-pole low-pass stages per axis (yaw = x, pitch = y)
    private var f1x = 0f
    private var f1y = 0f
    private var f2x = 0f
    private var f2y = 0f

    // gyroscope zero offset, learnt while the phone lies still
    private var biasX = 0f
    private var biasY = 0f
    private var biasZ = 0f
    private var stillSeconds = 0f

    /** False when the phone has no gyroscope. */
    fun start(): Boolean {
        if (gyro == null) return false
        lastNs = 0L
        lastSentNs = 0L
        pendingX = 0f
        pendingY = 0f
        clearFilter()
        stillSeconds = 0f
        running = true
        sync()
        sensors.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
        gravity?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        return true
    }

    fun stop() {
        running = false
        sensors.unregisterListener(this)
    }

    /** Forgets the sub-pixel rest of the last turn, so the pointer starts from standing still. */
    private fun sync() {
        pendingX = 0f
        pendingY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val length = sqrt(x * x + y * y + z * z)
                if (length > 1f) {
                    // smoothed, the accelerometer also feels the hand shaking
                    upX += (x / length - upX) * 0.1f
                    upY += (y / length - upY) * 0.1f
                    upZ += (z / length - upZ) * 0.1f
                }
            }
            Sensor.TYPE_GYROSCOPE -> onGyro(event)
        }
    }

    private fun clearFilter() {
        f1x = 0f
        f1y = 0f
        f2x = 0f
        f2y = 0f
    }

    private fun onGyro(event: SensorEvent) {
        val now = event.timestamp
        val dt = if (lastNs == 0L) 0f else minOf((now - lastNs) / 1e9f, 0.1f)
        lastNs = now
        if (paused || now < resumeNs) {
            clearFilter()
            return
        }

        if (LOG_RATE) {
            statGyro++
            if (now - statSinceNs >= 1_000_000_000L) {
                Log.d("AirMouse", "gyro events/s=$statGyro  move_cursor_rel sent/s=$statSent")
                statSinceNs = now
                statGyro = 0
                statSent = 0
            }
        }

        val rawX = event.values[0]
        val rawY = event.values[1]
        val rawZ = event.values[2]

        // a phone that lies (nearly) still for a second shows its zero offset: learn it slowly
        if (sqrt(rawX * rawX + rawY * rawY + rawZ * rawZ) < STILL_RATE) {
            stillSeconds += dt
            if (stillSeconds > 1f) {
                biasX = (biasX + (rawX - biasX) * BIAS_RATE).coerceIn(-MAX_BIAS, MAX_BIAS)
                biasY = (biasY + (rawY - biasY) * BIAS_RATE).coerceIn(-MAX_BIAS, MAX_BIAS)
                biasZ = (biasZ + (rawZ - biasZ) * BIAS_RATE).coerceIn(-MAX_BIAS, MAX_BIAS)
            }
        } else {
            stillSeconds = 0f
        }

        val wx = rawX - biasX
        val wy = rawY - biasY
        val wz = rawZ - biasZ
        val yaw = wx * upX + wy * upY + wz * upZ // turn around the vertical axis, left is positive
        val pitch = wx // nose up is positive

        // Hand tremor is a 4-12 Hz wobble. Slow movements get a low cutoff (the wobble is mostly
        // gone), fast ones a high cutoff (no lag when you really swing the phone).
        val fast = (hypot(f1x, f1y) / FAST_RATE).coerceIn(0f, 1f)
        val cutoff = MIN_CUTOFF_HZ + (MAX_CUTOFF_HZ - MIN_CUTOFF_HZ) * fast
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        val alpha = dt / (dt + tau)
        f1x += alpha * (yaw - f1x)
        f1y += alpha * (pitch - f1y)
        f2x += alpha * (f1x - f2x)
        f2y += alpha * (f1y - f2y)

        val scale = sensitivity()
        pendingX += -deadZone(f2x) * dt * scale
        pendingY += -deadZone(f2y) * dt * scale

        // at most ~80 messages a second, with the sub-pixel rest carried over
        if (now - lastSentNs < 12_000_000L) return
        val dx = pendingX.toInt()
        val dy = pendingY.toInt()
        if (dx == 0 && dy == 0) return
        pendingX -= dx
        pendingY -= dy
        lastSentNs = now
        if (LOG_RATE) statSent++
        // the server adds the move to where the pointer is and stops it at the screen edge
        // sensor timestamps are elapsedRealtime in ns: convert to uptime ms for the lag log
        client.noteInput(SystemClock.uptimeMillis() - (SystemClock.elapsedRealtimeNanos() - now) / 1_000_000)
        client.send("move_cursor_rel", dx, dy)
    }

    // below this (rad/s) the phone counts as still, so the pointer does not creep; above it the
    // pointer starts smoothly from zero (the dead zone is subtracted, not jumped over)
    private fun deadZone(rate: Float): Float = when {
        rate > DEAD_ZONE -> rate - DEAD_ZONE
        rate < -DEAD_ZONE -> rate + DEAD_ZONE
        else -> 0f
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        // true: log the message rate once a second (Logcat, filter "AirMouse")
        const val LOG_RATE = false

        // tremor filter: the cutoff goes from MIN to MAX as the turn rate (rad/s) goes from 0 to FAST_RATE
        const val MIN_CUTOFF_HZ = 2f
        const val MAX_CUTOFF_HZ = 15f
        const val FAST_RATE = 0.8f

        const val DEAD_ZONE = 0.012f // rad/s, applied after the filter
        const val SETTLE_NS = 250_000_000L // pointer rests this long after a finger left the touch area

        const val STILL_RATE = 0.03f // rad/s: below this the phone counts as lying still
        const val BIAS_RATE = 0.01f
        const val MAX_BIAS = 0.05f
    }
}