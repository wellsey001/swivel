package com.wellsey.swivel

import kotlin.math.*

/**
 * One of the camera's two fisheye lenses, as measured in the factory.
 *
 * The camera's own frame has x to the right, y down and z out through the first lens (the one on the
 * back of the camera). [turn] takes a direction in that frame into this lens's.
 */
class Lens(
    val index: Int,
    val turn: Rot,
    /** Poly: pixels = p0 t + p1 t^2 + p2 t^3 + p3 t^4, with t the angle from straight ahead. */
    val poly: DoubleArray?,
    /** Unified sphere: how far back it's seen from, then the distortion k1 k2 k3 p1 p2. */
    val xi: Double, val dist: DoubleArray,
    val focal: DoubleArray, val centre: DoubleArray,
    /** The size of this lens's picture in calibration pixels. */
    val width: Double, val height: Double,
) {
    /** Where a direction in the lens's frame lands in its picture, 0 to 1 from the top left. */
    fun land(v: V3): DoubleArray {
        val d = v.unit()
        var x: Double; var y: Double
        if (poly != null) {
            val s = hypot(d.x, d.y)
            val t = atan2(s, d.z)
            val r = t * (poly[0] + t * (poly[1] + t * (poly[2] + t * poly[3])))
            x = if (s < 1e-9) 0.0 else d.x / s * r
            y = if (s < 1e-9) 0.0 else d.y / s * r
        } else {
            val under = d.z + xi
            val a = d.x / under; val b = d.y / under
            val r2 = a * a + b * b
            val radial = 1 + r2 * (dist[0] + r2 * (dist[1] + r2 * dist[2]))
            x = (a * radial + 2 * dist[3] * a * b + dist[4] * (r2 + 2 * a * a)) * focal[0]
            y = (b * radial + dist[3] * (r2 + 2 * b * b) + 2 * dist[4] * a * b) * focal[1]
        }
        return doubleArrayOf((x + centre[0]) / (width - 1), (y + centre[1]) / (height - 1))
    }

    companion object {
        /** Roughly right for any of these cameras, for a file with no calibration this app can read. */
        fun guess() = (0..1).map { i ->
            Lens(i, rigToLens(0.0, 0.0, 90.0, i), doubleArrayOf(1476.98 / Math.toRadians(91.5), 0.0, 0.0, 0.0), 0.0, DoubleArray(5),
                DoubleArray(2), doubleArrayOf(1520.0, 1520.0), 3040.0, 3040.0)
        }

        private fun rad(d: Double) = Math.toRadians(d)

        private fun vendor(yaw: Double, pitch: Double, roll: Double, index: Int): Rot {
            val r = Rot.y(rad(pitch) + PI / 2) * Rot.z(rad(yaw)) * Rot.x(rad(roll))
            return if (index == 0) r * Rot.z(PI) else r
        }

        private fun rigToLens(yaw: Double, pitch: Double, roll: Double, index: Int) =
            (vendor(0.0, 0.0, 90.0, 0) * vendor(yaw, pitch, roll, index).inverse).inverse.unit()

        /** Reads a calibration string. Null if it isn't one this understands, or isn't for two lenses. */
        fun parse(text: String, crop: Message?): List<Lens>? {
            val t = text.split('_').map { it.trim().toDoubleOrNull()?.takeIf { n -> n.isFinite() } ?: return null }
            if (t.size < 16 || t[0] != 2.0) return null
            val version = t.last().toLong() shr 16
            val each = when (version) { 0L -> 6; 2L -> 16; 3L -> 19; else -> return null }
            if (t.size != 2 * each + if (version == 0L) 4 else 2) return null
            return (0..1).map { i ->
                val b = 1 + i * each
                val full: Double; val high: Double
                var poly: DoubleArray? = null
                var focal = DoubleArray(2); var xi = 0.0; var dist = DoubleArray(5)
                val c: DoubleArray; val ypr: Int
                if (version == 3L) {
                    xi = t[b]; focal = doubleArrayOf(t[b + 1], t[b + 2]); c = doubleArrayOf(t[b + 3], t[b + 4]); ypr = b + 5
                    dist = DoubleArray(5) { k -> t[b + 11 + k] }
                    full = t[b + 16]; high = t[b + 17]
                    if (focal[0] <= 0 || focal[1] <= 0) return null
                } else {
                    val radius = t[b]
                    c = doubleArrayOf(t[b + 1], t[b + 2]); ypr = b + 3
                    if (radius <= 0) return null
                    if (version == 2L) {
                        val k = DoubleArray(4) { n -> t[b + 9 + n] }
                        val edge = rad(halfField(t[b + 15].toInt()))
                        val at = edge * (k[0] + edge * (k[1] + edge * (k[2] + edge * k[3])))
                        if (at <= 0) return null
                        poly = DoubleArray(4) { n -> k[n] * radius / at }
                        full = t[b + 13]; high = t[b + 14]
                    } else {
                        poly = doubleArrayOf(radius / rad(91.5), 0.0, 0.0, 0.0)
                        full = t[13]; high = t[14]
                    }
                }
                var wide = full / 2; var tall = high
                if (wide < 2 || tall < 2) return null
                c[0] -= wide * i
                // The camera may record only the middle of what was calibrated
                if (crop != null) {
                    val sw = crop.number(1).toDouble(); val sh = crop.number(2).toDouble()
                    val dw = crop.number(3).toDouble(); val dh = crop.number(4).toDouble()
                    if (sw > 1 && sh > 1 && dw > 1 && dh > 1 && abs(wide * sh - tall * sw) < 1) {
                        val s = sw / wide
                        c[0] = s * (c[0] + 0.5) - 0.5 - (sw - dw) / 2 - crop.number(5)
                        c[1] = s * (c[1] + 0.5) - 0.5 - (sh - dh) / 2 - crop.number(6)
                        focal = DoubleArray(2) { focal[it] * s }
                        poly = poly?.map { it * s }?.toDoubleArray()
                        wide = dw; tall = dh
                    }
                }
                Lens(i, rigToLens(t[ypr], t[ypr + 1], t[ypr + 2], i), poly, xi, dist, focal, c, wide, tall)
            }
        }

        private fun halfField(type: Int) = when (type) {
            19, 33, 38, 40, 41, 44, 70, 71, 85, 113, 131, 142, 149, 150, 193 -> 100.0
            140, 141, 156 -> 97.5
            else -> 95.0
        }
    }
}
