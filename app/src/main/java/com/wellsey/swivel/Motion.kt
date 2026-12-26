package com.wellsey.swivel

import kotlin.math.*

/** How the picture is held steady. */
enum class Steady { FOLLOW, LOCK, OFF }

/**
 * Which way the camera was facing at every moment, worked out from its motion sensor.
 *
 * The world has z up. The levelling idea (average gravity over seconds, never frame by frame) is from
 * web360, MIT.
 */
class Motion(t: Telemetry) {
    private val step = 2000L                     // one attitude every 2 ms is plenty
    private val first = t.firstFrame
    private val origin: Long
    private val q: FloatArray                    // four numbers a step
    private val count: Int
    private val headings: DoubleArray            // the smoothed way it faces, every 0.1 s
    private val still: Rot
    val works: Boolean

    init {
        val n = t.times.size
        var ok = n > 100 && t.times[n - 1] > t.times[0] && t.times[n - 1] - t.times[0] < 6L * 3600 * 1_000_000
        origin = if (n > 0) t.times[0] else 0
        val steps = if (ok) ((t.times[n - 1] - origin) / step + 1).toInt() else 1
        count = steps
        q = FloatArray(steps * 4)
        if (!ok) {
            works = false; headings = DoubleArray(1); still = upright(V3(0.0, -1.0, 0.0))
        } else {
            // 1. Add up every turn
            var att = upright(average(t, 0, min(n, 400)))
            var next = 0
            val bins = ((t.times[n - 1] - origin) / BIN + 1).toInt()
            val up = Array(bins) { DoubleArray(3) }
            for (i in 0 until n) {
                if (i > 0) {
                    val dt = (t.times[i] - t.times[i - 1]) / 1e6
                    if (dt > 0 && dt < 0.5) att = (att * Rot.by(rig(t.gyro, i) * dt)).unit()
                }
                val at = ((t.times[i] - origin) / step).toInt()
                while (next <= at && next < steps) put(next++, att)
                // 2. Note which way is up, trusting it only when the camera isn't being thrown about
                val pull = rig(t.accel, i); val g = pull.length
                if (g > 0.05) {
                    val off = (g - 1) / 0.2
                    val w = exp(-off * off) / g
                    val u = att * pull
                    val bin = up[((t.times[i] - origin) / BIN).toInt().coerceIn(0, bins - 1)]
                    bin[0] += u.x * w; bin[1] += u.y * w; bin[2] += u.z * w
                }
            }
            while (next < steps) put(next++, att)
            // 3. Tip everything so that up, averaged over several seconds, really is up
            val smooth = blur(up, 40.0)
            val tips = Array(bins) { i ->
                val u = V3(smooth[i][0], smooth[i][1], smooth[i][2])
                if (u.length < 1e-6) Rot.ONE else Rot.between(u, UP)
            }
            for (i in 0 until steps) {
                val p = (i * step).toDouble() / BIN - 0.5
                val k = floor(p).toInt()
                val tip = Rot.mix(tips[k.coerceIn(0, bins - 1)], tips[(k + 1).coerceIn(0, bins - 1)], p - k)
                put(i, (tip * get(i)).unit())
            }
            // 4. The way it faces, smoothed so that shake goes but turns stay
            val face = Array(bins) { i ->
                val f = get((i * BIN / step).toInt().coerceIn(0, steps - 1)) * AHEAD
                doubleArrayOf(f.x, f.y, 0.0)
            }
            val calm = blur(face, 7.0)
            headings = DoubleArray(bins)
            var last = 0.0
            for (i in 0 until bins) {
                if (hypot(calm[i][0], calm[i][1]) > 0.02) {
                    val h = atan2(calm[i][1], calm[i][0])
                    last += Math.IEEEremainder(h - last, 2 * PI)
                }
                headings[i] = last
            }
            ok = q.all { it.isFinite() }
            works = ok
            still = upright(get(time(0)).inverse * UP)
        }
    }

    /**
     * Takes a direction in the steadied world (x ahead, y left, z up) into the camera's own frame, for the
     * frame [us] microseconds into the video.
     */
    fun toCamera(us: Long, steady: Steady): Rot {
        if (!works || steady == Steady.OFF) return still.inverse
        val at = (first + us - origin).toDouble()
        val p = at / step
        val k = floor(p).toInt()
        val now = Rot.mix(get(k), get(k + 1), (p - k).coerceIn(0.0, 1.0))
        val h = if (steady == Steady.LOCK) heading(first - origin) else heading(first + us - origin)
        return (now.inverse * Rot.z(h)).unit()
    }

    private fun time(us: Long) = ((first + us - origin) / step).toInt()

    private fun heading(at: Long): Double {
        val p = at.toDouble() / BIN
        val k = floor(p).toInt()
        val a = headings[k.coerceIn(0, headings.size - 1)]; val b = headings[(k + 1).coerceIn(0, headings.size - 1)]
        return a + (b - a) * (p - k)
    }

    private fun put(i: Int, r: Rot) {
        q[i * 4] = r.w.toFloat(); q[i * 4 + 1] = r.x.toFloat(); q[i * 4 + 2] = r.y.toFloat(); q[i * 4 + 3] = r.z.toFloat()
    }

    private fun get(i: Int): Rot {
        val k = i.coerceIn(0, count - 1) * 4
        return Rot(q[k].toDouble(), q[k + 1].toDouble(), q[k + 2].toDouble(), q[k + 3].toDouble())
    }

    private fun average(t: Telemetry, from: Int, to: Int): V3 {
        var s = V3(0.0, 0.0, 0.0)
        for (i in from until to) s += rig(t.accel, i)
        return if (s.length < 1e-6) V3(0.0, -1.0, 0.0) else s.unit()
    }

    companion object {
        private const val BIN = 100_000L
        private val UP = V3(0.0, 0.0, 1.0)
        private val AHEAD = V3(0.0, 0.0, 1.0)    // out through the first lens

        /**
         * From the motion sensor's axes to the camera's. Measured on X3 footage: of the 24 square ways it could sit,
         * this is the one where turning by the gyro best matches how the picture moved, and it's within about a degree.
         */
        fun rig(a: FloatArray, i: Int) = V3(-a[i * 3 + 2].toDouble(), a[i * 3].toDouble(), -a[i * 3 + 1].toDouble())

        /** Camera to world, for a camera that feels up along [up] and faces x. */
        fun upright(up: V3): Rot {
            val z = up.unit()
            var x = AHEAD - z * (AHEAD dot z)
            if (x.length < 0.05) x = V3(0.0, -1.0, 0.0) - z * (V3(0.0, -1.0, 0.0) dot z)
            x = x.unit()
            // Rows are the world's axes seen from the camera, so this is world to camera; turn it round
            return Rot.columns(x, z cross x, z).inverse
        }

        private fun blur(v: Array<DoubleArray>, sigma: Double): Array<DoubleArray> {
            val reach = ceil(3 * sigma).toInt()
            val w = DoubleArray(reach + 1) { exp(-(it / sigma).pow(2) / 2) }
            return Array(v.size) { i ->
                val s = DoubleArray(3)
                for (k in max(0, i - reach)..min(v.size - 1, i + reach)) for (c in 0..2) s[c] += v[k][c] * w[abs(k - i)]
                s
            }
        }
    }
}
