package com.wellsey.swivel

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import kotlin.random.Random

class CoreTest {
    private val v3 = "2_1.05_1480.0_1480.0_1440.5_1438.2_0.2_-0.3_90.4_0.0_0.0_0.015_-0.02_0.003_0.0_0.0001_0.0002_5760_2880_113" +
        "_1.05_1482.0_1482.0_4322.0_1441.0_-0.1_0.2_89.7_0.0_0.0_-0.015_-0.02_0.003_0.0_0.0_0.0_5760_2880_113_${(3 shl 16) or (4 shl 8)}"

    /** How the pretend camera is turned at a time in seconds: walking, turning round and wobbling. */
    private fun pose(t: Double): Rot {
        val face = 0.9 * sin(t * 0.5) + 0.4 * t
        val wobble = Rot.by(V3(0.12 * sin(t * 11), 0.1 * sin(t * 13 + 1), 0.2 * sin(t * 3)))
        return Rot.z(face) * Motion.upright(V3(-1.0, 0.1, 0.05)) * wobble
    }

    private fun telemetry(seconds: Double, noise: Double = 0.0): Telemetry {
        val n = (seconds * 1000).toInt(); val r = Random(4)
        val times = LongArray(n) { 5_000_000L + it * 1000 }
        val g = FloatArray(n * 3); val a = FloatArray(n * 3)
        for (i in 0 until n) {
            val t = i / 1000.0
            val turn = pose(t - 0.001).inverse * pose(t)
            val s = if (turn.w < 0) -1 else 1
            val rate = V3(turn.x, turn.y, turn.z) * (2.0 * s / 0.001)
            val up = pose(t).inverse * V3(0.0, 0.0, 1.0)
            fun put(o: FloatArray, v: V3, e: Double) {        // back from the camera's frame to the sensor's
                o[i * 3] = (v.y + r.nextDouble(-1.0, 1.0) * e).toFloat()
                o[i * 3 + 1] = (-v.z + r.nextDouble(-1.0, 1.0) * e).toFloat()
                o[i * 3 + 2] = (-v.x + r.nextDouble(-1.0, 1.0) * e).toFloat()
            }
            put(g, rate + V3(0.004, -0.003, 0.002) * (noise * 10), noise); put(a, up, noise * 3)
        }
        return Telemetry("Insta360 X3", null, 5_200_000, times, g, a, false)
    }

    private fun degreesApart(a: V3, b: V3) = Math.toDegrees(acos((a.unit() dot b.unit()).coerceIn(-1.0, 1.0)))

    @Test fun lockedViewStaysStill() {
        val m = Motion(telemetry(20.0))
        assertTrue(m.works)
        // What the camera sees in one direction must be the same thing in the world all the way through
        val look = V3(0.7, 0.5, 0.2)
        val seen = (0..190).map { i -> pose(0.2 + i / 10.0) * (m.toCamera(i * 100_000L, Steady.LOCK) * look) }
        seen.forEach { assertTrue("drifted ${degreesApart(it, seen[0])}", degreesApart(it, seen[0]) < 0.6) }
    }

    @Test fun horizonStaysLevelEvenWithABadSensor() {
        val m = Motion(telemetry(60.0, 0.05))
        for (steady in listOf(Steady.LOCK, Steady.FOLLOW)) for (i in 0..590) {
            val up = pose(0.2 + i / 10.0) * (m.toCamera(i * 100_000L, steady) * V3(0.0, 0.0, 1.0))
            assertTrue("$steady at $i: ${degreesApart(up, V3(0.0, 0.0, 1.0))}", degreesApart(up, V3(0.0, 0.0, 1.0)) < 1.5)
        }
    }

    @Test fun followKeepsFacingAheadWithoutShake() {
        val m = Motion(telemetry(20.0))
        var last: V3? = null; var lastStep = 0.0
        for (i in 10..180) {
            val w = pose(0.2 + i / 10.0)
            val ahead = w * (m.toCamera(i * 100_000L, Steady.FOLLOW) * V3(1.0, 0.0, 0.0))
            val f = w * V3(0.0, 0.0, 1.0)
            assertTrue(degreesApart(ahead, V3(f.x, f.y, 0.0)) < 30)
            last?.let { val s = degreesApart(ahead, it); if (i > 11) assertTrue("jerk ${s - lastStep}", abs(s - lastStep) < 1.5); lastStep = s }
            last = ahead
        }
    }

    @Test fun survivesNoMotionData() {
        val m = Motion(Telemetry("", null, 0, LongArray(0), FloatArray(0), FloatArray(0), false))
        assertFalse(m.works)
        val up = m.toCamera(1000, Steady.FOLLOW) * V3(0.0, 0.0, 1.0)
        assertEquals(-1.0, up.y, 1e-6)
    }

    @Test fun lensesPointOppositeWays() {
        for (lenses in listOf(Lens.parse(v3, null)!!, Lens.guess())) {
            val ahead = V3(0.0, 0.0, 1.0)
            assertTrue(degreesApart(lenses[0].turn * ahead, ahead) < 1.5)
            assertTrue(degreesApart(lenses[1].turn * (ahead * -1.0), ahead) < 1.5)
            val c = lenses[0].land(lenses[0].turn * ahead)
            assertEquals(0.5, c[0], 0.03); assertEquals(0.5, c[1], 0.03)
            // The join shows up at the same distance from the middle of both pictures, and inside them
            for (k in 0 until 12) {
                val d = V3(cos(k * PI / 6), sin(k * PI / 6), 0.0)
                val r = lenses.map { l -> l.land(l.turn * d).let { hypot(it[0] - l.centre[0] / l.width, it[1] - l.centre[1] / l.height) } }
                assertTrue("$r", r.all { it in 0.35..0.5 }); assertEquals(r[0], r[1], 0.02)
            }
        }
    }

    @Test fun readsEveryCalibrationStyle() {
        assertNull(Lens.parse("", null)); assertNull(Lens.parse("2_nan_1", null)); assertNull(Lens.parse("hello", null))
        val v1 = "2_1476.98_1514.07_1523.14_0.1_0.2_90.6_1477.1_4557.13_1521.0_0.1_0.1_89.5_6080_3040_113"
        assertEquals(3040.0, Lens.parse(v1, null)!![0].width, 0.0)
        val one = { cx: Int, r: Double -> "1400.0_${cx}_1440_0_0_${r}_0_0_0.015_1.0_0.01_-0.02_0.001_5760_2880_113" }
        val l = Lens.parse("2_${one(1440, 90.0)}_${one(4320, 90.0)}_${(2 shl 16) or (4 shl 8)}", null)!!
        // The stated radius is reached at the edge of a 200 degree lens
        val edge = l[0].land(V3(sin(Math.toRadians(100.0)), 0.0, cos(Math.toRadians(100.0))))
        assertEquals((1440 + 1400) / 2879.0, edge[0], 1e-6)
    }

    // ---------- the file ----------

    private class Out : ByteArrayOutputStream() {
        fun varint(v: Long) { var n = v; while (n and 0x7f.inv() != 0L) { write(((n and 0x7f) or 0x80).toInt()); n = n ushr 7 }; write(n.toInt()) }
        fun num(f: Int, v: Long) { varint((f shl 3).toLong()); varint(v) }
        fun block(f: Int, b: ByteArray) { varint(((f shl 3) or 2).toLong()); varint(b.size.toLong()); write(b) }
        fun little(v: Long, n: Int) { for (i in 0 until n) write((v shr (8 * i)).toInt() and 0xff) }
    }

    private fun file(indexed: Boolean): ByteArray {
        val info = Out().apply {
            block(2, "Insta360 X3".toByteArray()); num(24, 7_000_000); num(62, 1); block(54, v3.toByteArray())
            varint(((25 shl 3) or 1).toLong()); little(java.lang.Double.doubleToLongBits(20.0), 8)
            block(65, Out().apply { num(1, 16); num(2, 1000) }.toByteArray())
        }.toByteArray()
        val gyro = Out().apply { for (i in 0 until 200) { little(6_900_000L + i * 1000, 8); for (k in listOf(0, 2048, 0, 0, 0, -16384)) little((32768 + k).toLong(), 2) } }.toByteArray()
        val body = Out()
        val at = IntArray(2)
        body.write(info); body.write(1); body.write(1); body.little(info.size.toLong(), 4)
        at[1] = body.size(); body.write(gyro); body.write(1); body.write(3); body.little(gyro.size.toLong(), 4)
        if (indexed) {
            val index = Out().apply {
                write(1); write(1); little(info.size.toLong(), 4); little(at[0].toLong(), 4)
                write(3); write(1); little(gyro.size.toLong(), 4); little(at[1].toLong(), 4); little(0, 10)
            }.toByteArray()
            body.write(index); body.write(1); body.write(0); body.little(index.size.toLong(), 4)
        }
        val out = Out()
        out.write(ByteArray(5000) { it.toByte() }); out.write(body.toByteArray())
        out.write(ByteArray(32)); out.little(body.size() + 72L, 4); out.little(3, 4); out.write("8db42d694ccc418790edff439fe026bf".toByteArray())
        return out.toByteArray()
    }

    private fun bytes(b: ByteArray) = object : Bytes {
        override val size = b.size.toLong()
        override fun read(at: Long, count: Int) = b.copyOfRange(at.toInt(), at.toInt() + count).also { check(at >= 0 && at + count <= b.size) }
    }

    @Test fun readsBothFileLayouts() {
        for (indexed in listOf(false, true)) {
            val t = Insv.read(bytes(file(indexed)))
            assertEquals("Insta360 X3", t.model); assertEquals(7_010_000L, t.firstFrame)
            assertEquals(200, t.times.size); assertEquals(6_901_000L, t.times[1])
            assertEquals(1f, t.accel[1], 1e-6f); assertEquals(Math.toRadians(-500.0).toFloat(), t.gyro[2], 1e-5f)
            assertNotNull(t.lenses)
        }
    }

    @Test fun refusesOtherFilesAndSurvivesDamage() {
        try { Insv.read(bytes(ByteArray(9000))); fail() } catch (e: NotInsta360) { }
        val good = file(false); val r = Random(1)
        repeat(3000) {
            val b = good.copyOf(); repeat(5) { b[r.nextInt(5000, b.size - 36)] = r.nextInt().toByte() }
            try { Insv.read(bytes(b)) } catch (e: NotInsta360) { }
        }
    }

    // ---------- the camera path ----------

    @Test fun dragKeepsTheSceneUnderTheFinger() {
        for (wide in listOf(0.5, 1.6, 4.0)) for (aspect in listOf(9 / 16.0, 16 / 9.0)) {
            val v = View(20.0, 10.0, 15.0, wide)
            val before = v.look(0.5, 0.5, aspect)
            val now = v.dragged(0.03, 0.02, aspect)
            degreesApart(before, now.look(0.53, 0.52, aspect)).let { assertTrue("$wide $aspect slipped $it", it < 0.6) }
        }
    }

    @Test fun pathIsSmoothAndNeverOvershoots() {
        var e = Edit(0, 10_000_000)
        e = e.withKey(1_000_000, View(170.0)).withKey(4_000_000, View(-170.0)).withKey(6_000_000, View(-170.0))
        assertEquals(190.0, e.keys[1].view.pan, 1e-9)           // over the back, not all the way round
        var last = 0.0
        for (t in 0L..10_000_000L step 50_000) {
            val p = e.viewAt(t).pan
            assertTrue("$t: $p after $last", p > 169.999 && p < 190.001 && (t == 0L || p >= last - 1e-6)); last = p
        }
        val early = e.withKey(500_000, View(-175.0))
        early.keys.zipWithNext { a, b -> assertTrue(abs(a.view.pan - b.view.pan) <= 180) }
        assertEquals(early.keys, early.keys.sortedBy { it.at })
    }

    @Test fun aimingAndRemoving() {
        val e = Edit(0, 5_000_000).aim(1_000_000, View(30.0))
        assertTrue(e.keys.isEmpty()); assertEquals(30.0, e.viewAt(0).pan, 0.0)
        val k = e.withKey(1_000_000, View(30.0)).aim(1_050_000, View(40.0))
        assertEquals(1, k.keys.size); assertEquals(2, k.aim(3_000_000, View(50.0)).keys.size)
        assertEquals(40.0, k.withoutKey(k.keys[0]).view.pan, 0.0)
    }

    @Test fun recordingIsThinnedButFollowed() {
        val path = (0..100).map { Key(it * 100_000L, View(60 * sin(it / 15.0), 5.0)) }
        val e = Edit(0, 10_000_000).recorded(path)
        assertTrue("${e.keys.size}", e.keys.size in 5..40)
        path.forEach { assertEquals(it.view.pan, e.viewAt(it.at).pan, 6.0) }
    }

    @Test fun sizesAreEven() {
        for (s in Edit.Shape.entries) for (n in listOf(1080, 1440, 2160)) s.size(n).let { (w, h) -> assertTrue(w % 2 == 0 && h % 2 == 0 && min(w, h) == n) }
        assertEquals(1080 to 1920, Edit.Shape.TALL.size(1080))
    }

    @Test fun groupsFiles() {
        val r = Names.group(listOf("VID_20260816_141502_00_007.insv", "VID_20260816_141502_10_007.insv", "LRV_20260816_141502_11_007.insv",
            "VID_20260817_090000_00_008.insv", "LRV_20260817_090000_01_008.lrv", "VID_20260818_090000_10_009.insv", "IMG_20260816_141502_00_001.insp").map { it to it })
        assertEquals(2, r.size)
        assertEquals("20260817_090000_008", r[0].id); assertNull(r[0].second)
        assertEquals("VID_20260816_141502_10_007.insv", r[1].second); assertEquals("LRV_20260816_141502_11_007.insv", r[1].small)
        assertEquals("16 Aug 2026, 14:15", Names.title(r[1].id))
    }
}
