package app.jfconnect

import java.nio.ByteBuffer
import java.util.TreeMap

/** GF(256) as jfremote's video_link.py has it. */
private object Galois {
    val exp = IntArray(510)
    private val log = IntArray(256)

    init {
        var value = 1
        for (power in 0 until 255) {
            exp[power] = value
            exp[power + 255] = value
            log[value] = power
            value = value shl 1
            if (value and 0x100 != 0) value = value xor 0x11D
        }
    }

    fun times(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    fun inverse(a: Int) = exp[255 - log[a]]

    /** What data shard [data] of a block counts for in its spare shard [spare]. */
    fun factor(spare: Int, data: Int) = inverse(255 - spare xor data)

    /** [to] += [from] * [factor], where minus is plus. */
    fun add(to: ByteArray, from: ByteArray, factor: Int) {
        if (factor == 0) return
        val times = ByteArray(256) { times(factor, it).toByte() }
        for (n in to.indices) to[n] = (to[n].toInt() xor times[from[n].toInt() and 0xff].toInt()).toByte()
    }
}

/**
 * Puts the frames of a stream together from the packets of jfremote's video_link.py, and makes the lost
 * ones from the spare ones. Frames come out in their order. One that stays incomplete holds up the ones
 * after it, which are made from it, until there is a keyframe to go on from. Times in milliseconds.
 */
class FrameAssembler {
    /** The shards [indexes] of [frame] that are missing, all of it when null. */
    class Missing(val frame: Long, val indexes: IntArray?)

    private class Frame(val epoch: Int, val key: Boolean, val data: Int, val spare: Int, val size: Int, val shard: Int) {
        val blocks = (data + BLOCK - 1) / BLOCK
        val shards = arrayOfNulls<ByteArray>(data + spare * blocks)
        val had = IntArray(blocks)
        var newest = 0L
        var bytes: ByteArray? = null

        fun dataIn(block: Int) = (data - block + blocks - 1) / blocks
        fun enough(block: Int) = had[block] >= dataIn(block)
        val complete get() = (0 until blocks).all(::enough)
    }

    private val frames = TreeMap<Long, Frame>()
    private val askedAt = HashMap<Long, Long>()
    private var epoch = 0
    private var next = 0L
    private var newest = -1L

    /** Since when the next frame is overdue, null when it is not. */
    private var stuckSince: Long? = null

    /** The decoder lost its place, only a keyframe helps. */
    private var wantsKey = false

    /** What the next frame is made from never came. */
    private var broken = false

    /** Frames that the spare packets completed, and frames that were given up. */
    @get:Synchronized
    var repaired = 0
        private set

    @get:Synchronized
    var skipped = 0
        private set

    /** Another stream, or the start: its frames are of [epoch], the first one is [from]. 0 for none. */
    @Synchronized
    fun begin(epoch: Int, from: Long) {
        this.epoch = epoch
        next = from
        newest = maxOf(newest, from - 1)
        stuckSince = null
        wantsKey = false
        broken = false
        askedAt.clear()
        if (epoch == 0) frames.clear() else {
            frames.headMap(from).clear()
            frames.values.removeAll { it.epoch != epoch }
        }
    }

    @Synchronized
    fun wantKey(): Boolean {
        if (epoch == 0) return false
        wantsKey = true
        return true
    }

    /** The content of a video packet, without its first byte. [key]: of a keyframe. */
    @Synchronized
    fun packet(content: ByteBuffer, key: Boolean, now: Long) {
        if (content.remaining() < HEADER) return
        val epoch = content.get().toInt() and 0xff
        val number = content.int.toLong() and 0xffffffffL
        val index = content.short.toInt() and 0xffff
        val data = content.short.toInt() and 0xffff
        val spare = content.get().toInt() and 0xff
        val size = content.int
        // the first frames can be here before the websocket said that they come
        if (number < next) return
        if (data == 0 || size <= 0 || size > LARGEST || content.remaining() != (size + data - 1) / data) return
        val frame = frames.getOrPut(number) {
            Frame(epoch, key, data, spare, size, content.remaining())
        }
        if (frame.epoch != epoch || frame.data != data || frame.size != size || index >= frame.shards.size) return
        if (this.epoch != 0 && number > next + AHEAD) {
            // away for long: the ones that were waiting are of no use any more
            skipped += (number - next).toInt()
            next = number
            frames.headMap(next).clear()
            broken = true
            wantsKey = true
        }
        while (frames.size > AHEAD) frames.pollFirstEntry()
        newest = maxOf(newest, number)
        frame.newest = now
        val block = (if (index < data) index else index - data) % frame.blocks
        if (frame.bytes != null || frame.shards[index] != null || frame.enough(block)) return
        frame.shards[index] = ByteArray(content.remaining()).also(content::get)
        frame.had[block]++
        if (frame.complete) frame.bytes = join(frame)
    }

    private fun join(frame: Frame): ByteArray {
        var lost = false
        for (block in 0 until frame.blocks) lost = solve(frame, block) || lost
        if (lost) repaired++
        val out = ByteArray(frame.size)
        for (n in 0 until frame.data) {
            val at = n * frame.shard
            if (at < frame.size) frame.shards[n]!!.copyInto(out, at, 0, minOf(frame.shard, frame.size - at))
        }
        frame.shards.fill(null)
        return out
    }

    /** Makes the data shards of a block that are missing. False when none is. */
    private fun solve(frame: Frame, block: Int): Boolean {
        fun data(n: Int) = block + n * frame.blocks
        val count = frame.dataIn(block)
        val gone = (0 until count).filter { frame.shards[data(it)] == null }
        if (gone.isEmpty()) return false
        val spare = (0 until frame.spare).filter { frame.shards[frame.data + it * frame.blocks + block] != null }.take(gone.size)
        // what the missing ones add up to in each of the spare ones
        val sums = spare.map { row ->
            val sum = frame.shards[frame.data + row * frame.blocks + block]!!.copyOf()
            for (n in 0 until count) frame.shards[data(n)]?.let { Galois.add(sum, it, Galois.factor(row, n)) }
            sum
        }
        val rows = spare.map { row -> IntArray(gone.size) { Galois.factor(row, gone[it]) } }.toMutableList()
        val out = sums.toMutableList()
        for (n in gone.indices) {
            val pivot = (n until gone.size).first { rows[it][n] != 0 }
            rows[n] = rows[pivot].also { rows[pivot] = rows[n] }
            out[n] = out[pivot].also { out[pivot] = out[n] }
            val scale = Galois.inverse(rows[n][n])
            for (m in gone.indices) rows[n][m] = Galois.times(rows[n][m], scale)
            out[n] = ByteArray(frame.shard).also { Galois.add(it, out[n], scale) }
            for (other in gone.indices) {
                val factor = rows[other][n]
                if (other == n || factor == 0) continue
                for (m in gone.indices) rows[other][m] = rows[other][m] xor Galois.times(factor, rows[n][m])
                Galois.add(out[other], out[n], factor)
            }
        }
        for (n in gone.indices) frame.shards[data(gone[n])] = out[n]
        return true
    }

    /** The next frame for the decoder, null while there is none. */
    @Synchronized
    fun take(): ByteArray? {
        if (epoch == 0) return null
        var number = next
        var bytes = if (broken) null else frames[next]?.bytes
        if (bytes == null) {
            // a keyframe needs none of the ones before it
            val key = frames.entries.firstOrNull { it.value.bytes?.let(::isKey) == true } ?: return null
            number = key.key
            bytes = key.value.bytes
            skipped += (number - next).toInt()
        }
        if (isKey(bytes!!)) {
            wantsKey = false
            broken = false
        }
        next = number + 1
        frames.headMap(next).clear()
        askedAt.keys.removeAll { it < next }
        stuckSince = null
        return bytes
    }

    private fun isKey(frame: ByteArray) = frame.size > 7 && frame[7].toInt() and 1 != 0

    private fun late(number: Long, now: Long): Boolean {
        val frame = frames[number] ?: return number < newest
        return frame.bytes == null && (number < newest || now - frame.newest > QUIET_MS)
    }

    /** What to ask for again. The network takes [rtt] there and back. */
    @Synchronized
    fun missing(now: Long, rtt: Long): List<Missing> {
        if (epoch == 0 || !late(next, now)) return emptyList()
        val since = stuckSince ?: now.also { stuckSince = it }
        val hopeless = now - since > GIVE_UP_MS + 2 * rtt || newest - next > HOPELESS
        if (hopeless) wantsKey = true
        // then only the keyframe that is on its way, and what is made from it
        val from = if (hopeless || broken) frames.descendingMap().entries.firstOrNull { it.value.key }?.key ?: return emptyList() else next
        val again = maxOf(12, rtt * 3 / 2 + 4)
        return (from..newest).filter { late(it, now) && now - (askedAt[it] ?: -again) >= again }.take(FRAMES_AT_ONCE).map { number ->
            askedAt[number] = now
            val frame = frames[number] ?: return@map Missing(number, null)
            val indexes = (0 until frame.blocks).flatMap { block ->
                (0 until frame.dataIn(block)).map { block + it * frame.blocks }
                    .filter { frame.shards[it] == null }
                    .take(maxOf(0, frame.dataIn(block) - frame.had[block]))
            }
            Missing(number, indexes.take(INDEXES_AT_ONCE).toIntArray())
        }
    }

    /** Whether the PC should make a keyframe. */
    @get:Synchronized
    val needsKey get() = wantsKey

    private companion object {
        const val HEADER = 14
        const val BLOCK = 48
        const val LARGEST = 16 shl 20

        /** Frames that wait for an earlier one, or for the websocket. */
        const val AHEAD = 240

        /** The end of a frame that no other one follows is overdue after this long. */
        const val QUIET_MS = 8
        const val GIVE_UP_MS = 90
        const val HOPELESS = 15
        const val FRAMES_AT_ONCE = 12
        const val INDEXES_AT_ONCE = 200
    }
}
