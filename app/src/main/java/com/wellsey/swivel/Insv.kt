package com.wellsey.swivel

import java.nio.ByteBuffer
import java.nio.ByteOrder

// Reads what an Insta360 camera adds to the end of its .insv files: which camera it was, how its two
// lenses were measured in the factory, and every reading of its motion sensor.
// The layout comes from telemetry-parser (MIT/Apache-2.0) and web360 (MIT); see docs/CREDITS.md.

/** A file that can be read from anywhere in it. */
interface Bytes {
    val size: Long
    /** Reads exactly [count] bytes from [at]. */
    fun read(at: Long, count: Int): ByteArray
}

class NotInsta360 : Exception("This isn't an original Insta360 file")

class Telemetry(
    val model: String,
    val lenses: List<Lens>?,
    /** Microseconds on the camera's clock at the middle of the first frame. */
    val firstFrame: Long,
    val times: LongArray,
    /** Three numbers a sample: how fast it's turning, in radians a second. */
    val gyro: FloatArray,
    /** Three numbers a sample: which way it's being pulled, in g. */
    val accel: FloatArray,
    val tracksReversed: Boolean,
)

object Insv {
    private const val MAGIC = "8db42d694ccc418790edff439fe026bf"
    private const val FOOTER = 72
    private const val INFO = 1
    private const val GYRO = 3
    private const val MAX_RECORD = 400 shl 20

    /** [brief] reads only the first moments of motion, which is enough to know which way up the camera was. */
    fun read(file: Bytes, brief: Boolean = false): Telemetry {
        val records = records(file)
        val info = Message(load(file, records[INFO] ?: throw NotInsta360()))
        val raw = info.number(62) != 0L
        val gyro = records[GYRO]?.let { file.read(it.at, if (brief) minOf(it.size, 28_000) else it.size) } ?: ByteArray(0)
        val ranges = info.message(65)
        val accRange = ranges?.number(1)?.takeIf { it > 0 }?.toDouble() ?: 32.0
        val gyroRange = ranges?.number(2)?.takeIf { it > 0 }?.toDouble() ?: 2000.0

        val step = if (raw) 20 else 56
        val n = gyro.size / step
        val times = LongArray(n); val g = FloatArray(n * 3); val a = FloatArray(n * 3)
        val b = ByteBuffer.wrap(gyro).order(ByteOrder.LITTLE_ENDIAN)
        // Older firmware counts in milliseconds and stores plain numbers
        for (i in 0 until n) {
            val at = i * step
            times[i] = b.getLong(at) * if (raw) 1 else 1000
            for (k in 0..2) {
                if (raw) {
                    a[i * 3 + k] = (((b.getShort(at + 8 + k * 2).toInt() and 0xffff) - 32768) / 32768.0 * accRange).toFloat()
                    g[i * 3 + k] = Math.toRadians(((b.getShort(at + 14 + k * 2).toInt() and 0xffff) - 32768) / 32768.0 * gyroRange).toFloat()
                } else {
                    a[i * 3 + k] = b.getDouble(at + 8 + k * 8).toFloat()
                    g[i * 3 + k] = b.getDouble(at + 32 + k * 8).toFloat()
                }
            }
        }
        // The sensor reads its picture out row by row, so the middle of a frame is taken half that time later.
        // Measured on an X3: the picture and the motion line up best about 11 ms after the stated time, most of which is this.
        val middle = (info.real(25).coerceIn(0.0, 40.0) * 500).toLong()
        val crop = info.message(27)
        // The newest calibration describes the lenses best
        val lenses = listOf(54, 53, 5).firstNotNullOfOrNull { Lens.parse(info.text(it), crop) }
        return Telemetry(info.text(2), lenses, info.number(24) * (if (raw) 1 else 1000) + middle, times, g, a, info.number(80) == 1L)
    }

    private class Place(val at: Long, val size: Int)

    private fun load(f: Bytes, p: Place) = f.read(p.at, p.size)

    private fun records(f: Bytes): Map<Int, Place> {
        if (f.size < FOOTER) throw NotInsta360()
        val foot = f.read(f.size - FOOTER, FOOTER)
        if (String(foot, FOOTER - 32, 32, Charsets.ISO_8859_1) != MAGIC) throw NotInsta360()
        val total = ByteBuffer.wrap(foot).order(ByteOrder.LITTLE_ENDIAN).getInt(32).toLong() and 0xffffffffL
        if (total < FOOTER || total > f.size) throw NotInsta360()
        val start = f.size - total
        val out = HashMap<Int, Place>()
        var head = f.size - FOOTER - 6
        var first = true
        while (head >= start && out.size < 256) {
            val h = ByteBuffer.wrap(f.read(head, 6)).order(ByteOrder.LITTLE_ENDIAN)
            val id = h.get(1).toInt() and 0xff
            val size = h.getInt(2).toLong() and 0xffffffffL
            if (size > MAX_RECORD || head - size < start) break
            if (first && id == 0) {
                val index = ByteBuffer.wrap(f.read(head - size, size.toInt())).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until size.toInt() / 10) {
                    val slot = index.get(i * 10).toInt() and 0xff
                    val len = index.getInt(i * 10 + 2).toLong() and 0xffffffffL
                    val at = index.getInt(i * 10 + 6).toLong() and 0xffffffffL
                    if (slot != 0 && len in 1..MAX_RECORD && at + len <= total) out[slot] = Place(start + at, len.toInt())
                }
                if (out.isNotEmpty()) return out
            }
            first = false
            out.putIfAbsent(id, Place(head - size, size.toInt()))
            head -= size + 6
        }
        return out
    }
}

/** Just enough of protobuf to read the camera's info record. */
class Message(private val b: ByteArray) {
    private val numbers = HashMap<Int, Long>()
    private val blocks = HashMap<Int, ByteArray>()
    private val reals = HashMap<Int, Double>()

    init {
        var at = 0
        fun varint(): Long {
            var v = 0L; var shift = 0
            while (at < b.size && shift < 64) {
                val c = b[at++].toInt()
                v = v or ((c and 0x7f).toLong() shl shift)
                if (c and 0x80 == 0) break
                shift += 7
            }
            return v
        }
        while (at < b.size) {
            val tag = varint()
            val field = (tag ushr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> numbers[field] = varint()
                1 -> { if (at + 8 <= b.size) reals[field] = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getDouble(at); at += 8 }
                2 -> {
                    val n = varint()
                    if (n < 0 || n > b.size - at) break
                    blocks[field] = b.copyOfRange(at, at + n.toInt()); at += n.toInt()
                }
                5 -> at += 4
                else -> break
            }
        }
    }

    fun number(field: Int) = numbers[field] ?: 0L
    fun real(field: Int) = reals[field]?.takeIf { it.isFinite() } ?: 0.0
    fun text(field: Int) = blocks[field]?.let { String(it, Charsets.UTF_8) } ?: ""
    fun message(field: Int) = blocks[field]?.let { Message(it) }
}
