package app.jfconnect

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow

/** 200 times a second. Android wants a permission for more. */
private const val SENSOR_GAP_US = 5_000

/**
 * The gyro and the touchpad of the players' controllers. The PC makes the gamepad of a player who has
 * one of them a PlayStation controller. [on]: whether the PC can and the user wants it.
 */
class ControllerMotion(private val send: (String, Array<Any>) -> Unit, private val on: () -> Boolean) {
    private inner class Pad(val device: Int, val player: Int) : SensorEventListener {
        val touch = ControllerTouch { finger, down, x, y -> send("gamepad_touch", arrayOf(finger, down, x, y, player)) }
        var clicked = false
        var sensors: SensorManager? = null
        var hasTouchpad = false

        // lying on a table, for a controller that only has a gyro
        private var pull = floatArrayOf(0f, SensorManager.GRAVITY_EARTH, 0f)

        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                pull = event.values.copyOf(3)
                return
            }
            val turn = event.values.take(3).map { short(Math.toDegrees(it.toDouble())) }
            send("gamepad_motion", arrayOf(event.timestamp / 1000, *turn.toTypedArray(), *pull.map { short(it.toDouble()) }.toTypedArray(), player))
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        private fun short(value: Double) = (value * 100).roundToInt() / 100.0
    }

    private val pads = mutableMapOf<Int, Pad>()

    /** Whether a player's controller has a touchpad: its fingers are only told while the pointer is captured. */
    val touchpad = MutableStateFlow(false)

    /** This [device] is the controller of a [player] now. */
    fun use(player: Int, device: InputDevice?) {
        if (device == null || pads[player]?.device == device.id || !on()) return
        stop(player)
        val pad = Pad(device.id, player)
        pads[player] = pad
        // older phones show the parts of one controller as devices of their own
        val parts = if (device.descriptor.isNullOrEmpty()) listOf(device) else {
            InputDevice.getDeviceIds().toList().mapNotNull(InputDevice::getDevice).filter { it.descriptor == device.descriptor }
        }
        // until the pointer is captured Android calls a touchpad a mouse
        pad.hasTouchpad = parts.any { it.supportsSource(InputDevice.SOURCE_TOUCHPAD) || it.supportsSource(InputDevice.SOURCE_MOUSE) }
        val manager = if (Build.VERSION.SDK_INT >= 31) {
            parts.map { it.sensorManager }.firstOrNull { it.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null }
        } else {
            null
        }
        // before the first button, which would make a plain one
        send("gamepad_plug", arrayOf(pad.hasTouchpad || manager != null, player))
        if (manager != null) {
            pad.sensors = manager
            for (type in intArrayOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE)) {
                manager.getDefaultSensor(type)?.let { manager.registerListener(pad, it, SENSOR_GAP_US) }
            }
        }
        touchpad.value = pads.values.any { it.hasTouchpad }
    }

    /** What the fingers do on the touchpad of a [player]'s controller. False when it is not that. */
    fun touched(player: Int, event: MotionEvent): Boolean {
        val pad = pads[player] ?: return false
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) return false
        val across = event.device?.getMotionRange(MotionEvent.AXIS_X, event.source) ?: return true
        val along = event.device?.getMotionRange(MotionEvent.AXIS_Y, event.source) ?: return true
        if (across.range <= 0f || along.range <= 0f) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pad.touch.allUp()
            MotionEvent.ACTION_POINTER_UP -> pad.touch.up(event.getPointerId(event.actionIndex))
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> for (n in 0 until event.pointerCount) {
                pad.touch.at(
                    event.getPointerId(n),
                    ((event.getX(n) - across.min) / across.range).coerceIn(0f, 1f),
                    ((event.getY(n) - along.min) / along.range).coerceIn(0f, 1f),
                )
            }
        }
        val clicked = event.buttonState and MotionEvent.BUTTON_PRIMARY != 0
        if (clicked != pad.clicked) {
            pad.clicked = clicked
            send("gamepad_button", arrayOf("TOUCHPAD", if (clicked) 1 else 0, player))
        }
        return true
    }

    fun stop(player: Int) {
        val pad = pads.remove(player) ?: return
        pad.sensors?.unregisterListener(pad)
        touchpad.value = pads.values.any { it.hasTouchpad }
    }

    fun stop() = pads.keys.toList().forEach { stop(it) }
}

/** Whether a mouse is connected that is not a part of a controller. */
fun mouseConnected(): Boolean {
    val devices = InputDevice.getDeviceIds().toList().mapNotNull(InputDevice::getDevice).filter { !it.isVirtual }
    val controllers = devices.filter { it.supportsSource(InputDevice.SOURCE_GAMEPAD) }.map { it.descriptor }
    return devices.any {
        (it.supportsSource(InputDevice.SOURCE_MOUSE) || it.supportsSource(InputDevice.SOURCE_TOUCHPAD)) && it.descriptor !in controllers
    }
}
