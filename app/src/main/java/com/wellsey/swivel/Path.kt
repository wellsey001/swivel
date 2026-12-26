package com.wellsey.swivel

import kotlin.math.*

/** Where the picture looks. Pan is to the right and tilt is up, in degrees; [wide] runs from 0 (zoomed in) to 5 (tiny planet). */
data class View(val pan: Double = 0.0, val tilt: Double = 0.0, val roll: Double = 0.0, val wide: Double = 1.6) {
    /** Degrees across the longer side of the picture. */
    val field get() = along(FIELD)
    /** 0 is an ordinary lens; 1 sees nearly everything at once. */
    val back get() = along(BACK)

    private fun along(a: DoubleArray): Double {
        val w = wide.coerceIn(0.0, 5.0)
        val i = min(w.toInt(), 4)
        return a[i] + (a[i + 1] - a[i]) * (w - i)
    }

    fun held() = View(pan, tilt.coerceIn(-90.0, 90.0), roll.coerceIn(-180.0, 180.0), wide.coerceIn(0.0, 5.0))

    /** Takes a direction in the picture's own frame (x ahead, y left, z up) to where it looks. */
    fun turn() = Rot.z(-Math.toRadians(pan)) * Rot.y(-Math.toRadians(tilt)) * Rot.x(Math.toRadians(roll))

    /** Half the width and height of the picture, one step in front of the eye. */
    fun scale(aspect: Double): DoubleArray {
        val long = tan(Math.toRadians(field) / 2)
        return if (aspect >= 1) doubleArrayOf(long, long / aspect) else doubleArrayOf(long * aspect, long)
    }

    /** Where a point in the picture (0 to 1 from the top left) looks, in the steadied world. */
    fun look(u: Double, v: Double, aspect: Double): V3 {
        val s = scale(aspect)
        val ray = V3(1.0, -(2 * u - 1) * s[0], (1 - 2 * v) * s[1]).unit()
        val a = back * ray.x
        val r = a + sqrt(a * a - back * back + 1)
        return turn() * V3(r * ray.x - back, r * ray.y, r * ray.z)
    }

    /** The view after a finger drags across by this much of the picture's width and height. */
    fun dragged(dx: Double, dy: Double, aspect: Double): View {
        val s = scale(aspect)
        val right = -dx * 2 * s[0] * (1 + back); val up = dy * 2 * s[1] * (1 + back)
        val r = Math.toRadians(roll)
        val across = right * cos(r) + up * sin(r); val rise = up * cos(r) - right * sin(r)
        return copy(pan = pan + Math.toDegrees(across) / max(cos(Math.toRadians(tilt)), 0.35),
            tilt = tilt + Math.toDegrees(rise)).held()
    }

    companion object {
        private val FIELD = doubleArrayOf(35.0, 80.0, 100.0, 115.0, 130.0, 125.0)
        private val BACK = doubleArrayOf(0.0, 0.0, 0.25, 0.55, 0.8, 1.0)
    }
}

/** A moment in the video, in microseconds, and where the picture looks then. */
data class Key(val at: Long, val view: View)

/** Every choice made for one clip. It never changes: an edit makes a new one, which is what makes undo simple. */
data class Edit(
    val start: Long, val end: Long,
    val shape: Shape = Shape.TALL,
    val steady: Steady = Steady.FOLLOW,
    /** How far away things on the join are, in metres. 0 is far away. */
    val near: Double = 0.0,
    /** Where it looks when there are no keys. */
    val view: View = View(),
    val keys: List<Key> = emptyList(),
) {
    enum class Shape(val label: String, val w: Int, val h: Int) {
        TALL("9:16", 9, 16), WIDE("16:9", 16, 9), SQUARE("1:1", 1, 1), POST("4:5", 4, 5);
        val aspect get() = w.toDouble() / h
        /** Pixels for a picture whose shorter side is [short]. */
        fun size(short: Int): Pair<Int, Int> {
            val k = short.toDouble() / min(w, h)
            fun even(v: Double) = (v / 2).roundToInt() * 2
            return even(w * k) to even(h * k)
        }
    }

    fun viewAt(t: Long): View {
        if (keys.isEmpty()) return view
        val i = keys.indexOfLast { it.at <= t }
        if (i < 0) return keys.first().view
        if (i == keys.size - 1) return keys.last().view
        val f = (t - keys[i].at).toDouble() / (keys[i + 1].at - keys[i].at)
        fun part(get: (View) -> Double) = glide(i, f) { get(keys[it].view) }
        return View(part { it.pan }, part { it.tilt }, part { it.roll }, part { it.wide }).held()
    }

    /** A smooth line through the keys that never swings past them. */
    private fun glide(i: Int, f: Double, y: (Int) -> Double): Double {
        fun gap(k: Int) = (keys[k + 1].at - keys[k].at) / 1e6
        fun slope(k: Int) = (y(k + 1) - y(k)) / gap(k)
        fun tangent(k: Int): Double {
            if (k == 0 || k == keys.size - 1) return 0.0          // eases in and out at the ends
            val a = slope(k - 1); val b = slope(k)
            if (a * b <= 0) return 0.0
            val h0 = gap(k - 1); val h1 = gap(k)
            val w1 = 2 * h1 + h0; val w2 = h1 + 2 * h0
            return (w1 + w2) / (w1 / a + w2 / b)
        }
        val h = gap(i); val f2 = f * f; val f3 = f2 * f
        return (2 * f3 - 3 * f2 + 1) * y(i) + (f3 - 2 * f2 + f) * h * tangent(i) +
            (3 * f2 - 2 * f3) * y(i + 1) + (f3 - f2) * h * tangent(i + 1)
    }

    /** The key close enough to [t] that changing the picture there means changing that key. */
    fun keyNear(t: Long, within: Long = SAME) = keys.minByOrNull { abs(it.at - t) }?.takeIf { abs(it.at - t) <= within }

    /** Points the picture at [v] at time [t]: moves everything if there are no keys, otherwise sets one there. */
    fun aim(t: Long, v: View) = if (keys.isEmpty()) copy(view = v.held()) else withKey(keyNear(t)?.at ?: t, v)

    fun withKey(t: Long, v: View): Edit {
        val rest = keys.filter { it.at != t }
        // Go the short way round from the key before
        val before = rest.lastOrNull { it.at < t } ?: rest.firstOrNull()
        val pan = if (before == null) v.pan else before.view.pan + Math.IEEEremainder(v.pan - before.view.pan, 360.0)
        val moved = pan - v.pan
        val all = (rest.filter { it.at < t } + Key(t, v.copy(pan = pan).held())).toMutableList()
        // and on to the ones after
        for (k in rest.filter { it.at > t }) {
            val last = all.last().view.pan
            all += if (moved == 0.0 && abs(k.view.pan - last) <= 180) k
                else k.copy(view = k.view.copy(pan = last + Math.IEEEremainder(k.view.pan - last, 360.0)))
        }
        return copy(keys = all)
    }

    fun withoutKey(k: Key): Edit {
        val left = keys - k
        return if (left.isEmpty()) copy(keys = left, view = k.view) else copy(keys = left)
    }

    /** Swaps everything between the first and last of [path] for it, leaving out points that add nothing. */
    fun recorded(path: List<Key>): Edit {
        if (path.size < 2) return this
        var pan = path[0].view.pan
        val smooth = path.map { k -> pan += Math.IEEEremainder(k.view.pan - pan, 360.0); k.copy(view = k.view.copy(pan = pan)) }
        val kept = thin(smooth)
        val before = keys.filter { it.at < path.first().at - SAME }; val after = keys.filter { it.at > path.last().at + SAME }
        var out = copy(keys = before)
        for (k in kept + after) out = out.withKey(k.at, k.view)
        return out
    }

    private fun thin(p: List<Key>): List<Key> {
        if (p.size < 3) return p
        val a = p.first(); val b = p.last()
        var worst = 0.0; var at = 0
        for (i in 1 until p.size - 1) {
            val f = (p[i].at - a.at).toDouble() / (b.at - a.at)
            fun off(get: (View) -> Double) = abs(get(p[i].view) - (get(a.view) + (get(b.view) - get(a.view)) * f))
            val d = max(max(off { it.pan }, off { it.tilt }), max(off { it.roll }, off { it.wide } * 20))
            if (d > worst) { worst = d; at = i }
        }
        if (worst < 1.5) return listOf(a, b)
        return thin(p.subList(0, at + 1)).dropLast(1) + thin(p.subList(at, p.size))
    }

    companion object { const val SAME = 120_000L }
}
