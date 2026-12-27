package app.jfconnect

/**
 * Which player each controller is, from 0, in the order they are first used. One that went away gets
 * its place back when it returns, unless somebody took it meanwhile. [connected] is asked by device id.
 */
class Players(private val connected: (Int) -> Boolean) {
    private class Seat(val controller: String, val device: Int)

    private val seats = arrayOfNulls<Seat>(MOST)

    /** Told when a controller gets a place. */
    var onJoin: (player: Int, device: Int) -> Unit = { _, _ -> }

    /**
     * The player of a [device], null for one that is not in: every place is taken, or it only [moved] a
     * stick, which a worn one does by itself. [controller] is the same for all the devices of one
     * controller. A part of it, or a remote, is not [whole] and never takes a place. The PC has [most]
     * gamepads: with an old jfremote there is one, for all.
     */
    fun of(device: Int, controller: String, whole: Boolean, moved: Boolean, most: Int): Int? {
        if (most <= 1) return 0
        val seated = at(device)
        if (seated != null) return seated
        val same = seats.indexOfFirst { it?.controller == controller }
        if (!whole) return same.coerceAtLeast(0)
        // two controllers of one cheap model can have the same name for themselves
        val back = same >= 0 && !connected(seats[same]!!.device)
        if (!back && moved && seats.any { it != null }) return null
        val player = if (back) same else (0 until minOf(most, MOST)).firstOrNull { free(it) } ?: return null
        seats[player] = Seat(controller, device)
        onJoin(player, device)
        return player
    }

    /** The player whose controller a [device] is, or is a part of. */
    fun whose(device: Int, controller: String): Int? =
        at(device) ?: seats.indexOfFirst { it?.controller == controller }.takeIf { it >= 0 }

    /** Null for a device that has no place. */
    fun at(device: Int): Int? = seats.indexOfFirst { it?.device == device }.takeIf { it >= 0 }

    fun clear() = seats.fill(null)

    private fun free(player: Int) = seats[player].let { it == null || !connected(it.device) }

    private companion object {
        const val MOST = 4
    }
}
