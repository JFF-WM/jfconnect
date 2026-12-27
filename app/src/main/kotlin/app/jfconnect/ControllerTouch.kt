package app.jfconnect

/** The touchpad of one controller, for the PC. [send]: a finger, 0 or 1, whether it is down, and where from 0 to 1. */
class ControllerTouch(private val send: (finger: Int, down: Boolean, x: Double, y: Double) -> Unit) {
    private class Finger(val id: Int, var x: Float, var y: Float)

    private val fingers = arrayOfNulls<Finger>(2)

    /** Finger [id] of Android's is at [x], [y]. A third one is not looked at. */
    fun at(id: Int, x: Float, y: Float) {
        var finger = fingers.indexOfFirst { it?.id == id }
        if (finger >= 0) {
            val before = fingers[finger]!!
            if (before.x == x && before.y == y) return
            before.x = x
            before.y = y
        } else {
            finger = fingers.indexOf(null)
            if (finger < 0) return
            fingers[finger] = Finger(id, x, y)
        }
        send(finger, true, x.toDouble(), y.toDouble())
    }

    fun up(id: Int) {
        val finger = fingers.indexOfFirst { it?.id == id }
        val was = fingers.getOrNull(finger) ?: return
        fingers[finger] = null
        send(finger, false, was.x.toDouble(), was.y.toDouble())
    }

    fun allUp() = fingers.mapNotNull { it?.id }.forEach(::up)
}
