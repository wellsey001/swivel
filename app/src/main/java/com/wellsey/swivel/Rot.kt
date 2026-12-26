package com.wellsey.swivel

import kotlin.math.*

/** A direction or point. */
data class V3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: V3) = V3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: V3) = V3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = V3(x * s, y * s, z * s)
    infix fun dot(o: V3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: V3) = V3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val length get() = sqrt(this dot this)
    fun unit(): V3 { val l = length; return if (l < 1e-12) this else this * (1 / l) }
}

/** A rotation as a unit quaternion. a * b turns by b first, then a. */
data class Rot(val w: Double, val x: Double, val y: Double, val z: Double) {
    operator fun times(b: Rot) = Rot(
        w * b.w - x * b.x - y * b.y - z * b.z,
        w * b.x + x * b.w + y * b.z - z * b.y,
        w * b.y - x * b.z + y * b.w + z * b.x,
        w * b.z + x * b.y - y * b.x + z * b.w)

    operator fun times(v: V3): V3 {
        val q = V3(x, y, z)
        val t = (q cross v) * 2.0
        return v + t * w + (q cross t)
    }

    val inverse get() = Rot(w, -x, -y, -z)

    fun unit(): Rot {
        val l = sqrt(w * w + x * x + y * y + z * z)
        return if (l < 1e-12) ONE else Rot(w / l, x / l, y / l, z / l)
    }

    /** Column-major 3x3, as OpenGL wants it. */
    fun matrix(): FloatArray {
        val a = this * V3(1.0, 0.0, 0.0); val b = this * V3(0.0, 1.0, 0.0); val c = this * V3(0.0, 0.0, 1.0)
        return doubleArrayOf(a.x, a.y, a.z, b.x, b.y, b.z, c.x, c.y, c.z).map { it.toFloat() }.toFloatArray()
    }

    companion object {
        val ONE = Rot(1.0, 0.0, 0.0, 0.0)

        /** The turn along [v], by its length in radians. */
        fun by(v: V3): Rot {
            val a = v.length
            if (a < 1e-12) return ONE
            val s = sin(a / 2) / a
            return Rot(cos(a / 2), v.x * s, v.y * s, v.z * s)
        }
        fun x(a: Double) = by(V3(a, 0.0, 0.0))
        fun y(a: Double) = by(V3(0.0, a, 0.0))
        fun z(a: Double) = by(V3(0.0, 0.0, a))

        /** The smallest turn that takes [a] onto [b]. */
        fun between(a: V3, b: V3): Rot {
            val u = a.unit(); val v = b.unit()
            val axis = u cross v
            val s = axis.length; val c = u dot v
            if (s < 1e-9) {
                if (c > 0) return ONE
                val side = if (abs(u.x) < 0.9) V3(1.0, 0.0, 0.0) else V3(0.0, 1.0, 0.0)
                return by((u cross side).unit() * PI)
            }
            return by(axis * (atan2(s, c) / s))
        }

        /** The rotation whose columns are the images of x, y and z. */
        fun columns(a: V3, b: V3, c: V3): Rot {
            val t = a.x + b.y + c.z
            return when {
                t > 0 -> { val s = sqrt(t + 1) * 2; Rot(s / 4, (b.z - c.y) / s, (c.x - a.z) / s, (a.y - b.x) / s) }
                a.x > b.y && a.x > c.z -> { val s = sqrt(1 + a.x - b.y - c.z) * 2; Rot((b.z - c.y) / s, s / 4, (b.x + a.y) / s, (c.x + a.z) / s) }
                b.y > c.z -> { val s = sqrt(1 + b.y - a.x - c.z) * 2; Rot((c.x - a.z) / s, (b.x + a.y) / s, s / 4, (c.y + b.z) / s) }
                else -> { val s = sqrt(1 + c.z - a.x - b.y) * 2; Rot((a.y - b.x) / s, (c.x + a.z) / s, (c.y + b.z) / s, s / 4) }
            }.unit()
        }

        fun mix(a: Rot, b: Rot, t: Double): Rot {
            val s = if (a.w * b.w + a.x * b.x + a.y * b.y + a.z * b.z < 0) -1 else 1
            return Rot(a.w + (s * b.w - a.w) * t, a.x + (s * b.x - a.x) * t, a.y + (s * b.y - a.y) * t, a.z + (s * b.z - a.z) * t).unit()
        }
    }
}
