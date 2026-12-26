package com.wellsey.swivel

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface

/**
 * The picture being edited. Everything here is asked for from the screen and done on its own thread, and a newer
 * request always beats an older one, so dragging never queues up.
 */
class Preview(private val ctx: Context, private val clip: Clip, private val told: Listener) {
    interface Listener {
        fun moved(at: Long)
        fun stopped()
        fun failed(why: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("preview").apply { start() }
    private val waiter = HandlerThread("frames").apply { start() }
    private val h = Handler(thread.looper)
    private var egl: Egl? = null
    private var stitch: Stitcher? = null
    private var reels = emptyList<Reel>()
    private var width = 1; private var height = 1

    @Volatile private var edit: Edit? = null
    @Volatile private var wanted = -1L
    @Volatile private var playing = false
    @Volatile private var closed = false
    private var startAt = 0L; private var startClock = 0L
    private var sound: MediaPlayer? = null
    private var run = 0                       // counts plays, so a late sound can't start an old one

    init {
        safely {
            egl = Egl()
            stitch = Stitcher(clip.lenses).also { s ->
                val made = ArrayList<Reel>(); reels = made
                clip.quick.tracks.forEachIndexed { i, t -> made += Reel(ctx, t, s.pictures[i], waiter, false) }
            }
        }
        clip.quick.audio?.let { a ->
            runCatching {
                sound = MediaPlayer().apply {
                    Files.open(ctx, a.file).use { setDataSource(it.fileDescriptor) }
                    setOnErrorListener { _, _, _ -> true }
                    prepareAsync()
                    setOnPreparedListener { soundReady = true }
                }
            }
        }
    }
    private var soundReady = false
    private val length = clip.quick.tracks.minOf { it.format.getLong(android.media.MediaFormat.KEY_DURATION) }

    private fun safely(work: () -> Unit) {
        h.post {
            if (closed) return@post
            try { work() } catch (e: Exception) {
                playing = false
                main.post { if (!closed) told.failed(if (e is Trouble) e.message!! else "The preview stopped: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    fun screen(s: Surface?, w: Int, ht: Int) {
        if (s == null) {
            // The system takes the surface away as soon as this returns, so wait for the thread to let go
            val done = java.util.concurrent.CountDownLatch(1)
            h.post { runCatching { egl?.drawOn(null) }; done.countDown() }
            done.await(1, java.util.concurrent.TimeUnit.SECONDS)
        } else safely { egl?.drawOn(s); width = w; height = ht; draw(false) }
    }

    /** Shows the same frame with new choices. */
    fun show(e: Edit) {
        edit = e
        if (!playing) { h.removeCallbacks(redraw); h.post(redraw) }
    }
    private val redraw = Runnable { runCatching { draw(false) } }

    /** Goes to [t]. Shows the nearest stored picture at once, then the exact one as soon as the finger lets it. */
    fun seek(to: Long) {
        if (playing) pause()
        val t = to.coerceIn(0, (length - 5 * HALF_FRAME).coerceAtLeast(0))
        wanted = t
        safely {
            if (wanted != t || reels.isEmpty()) return@safely
            val target = (t - HALF_FRAME).coerceAtLeast(0)
            val now = reels[0].at; val passed = reels.maxOf { it.passed }
            if (now >= target && now - target < 2 * HALF_FRAME) { draw(false); return@safely }
            if (now < 0 || target < passed || t - passed > 600_000) {
                stitch?.jumped()
                reels.forEach { it.jump(t) }
                if (reels.all { it.next(0) }) draw(true)
            }
            if (reels.all { r -> r.at >= target || r.next(target) { wanted != t } }) draw(true)
        }
    }

    private fun say(t: Long) { if (t >= 0) main.post { if (!closed && playing) told.moved(t) } }

    fun play(from: Long) {
        pause()
        val me = ++run
        playing = true; wanted = -1
        val go = { clock: Long -> safely { if (me == run && playing) begin(from, clock) } }
        val s = sound
        if (s != null && soundReady) {
            s.setOnSeekCompleteListener {
                it.setOnSeekCompleteListener(null)
                if (me == run && playing) { it.start(); go(System.nanoTime() + 60_000_000) }
            }
            s.seekTo(from / 1000, MediaPlayer.SEEK_CLOSEST)
        } else go(System.nanoTime())
    }

    fun pause() {
        playing = false; run++
        sound?.let { runCatching { if (soundReady && it.isPlaying) it.pause() } }
    }

    private fun begin(from: Long, clock: Long) {
        val passed = reels.maxOf { it.passed }
        if (passed < 0 || from < passed || from - passed > 600_000) { stitch?.jumped(); reels.forEach { it.jump(from) } }
        startAt = from; startClock = clock
        frame()
    }

    private fun frame() {
        if (!playing || closed) return
        val due = startAt + (System.nanoTime() - startClock) / 1000
        // When behind, pass over frames rather than slowing down
        val from = if (due - reels.first().at > 3 * HALF_FRAME) due - HALF_FRAME else (reels.first().at + 1).coerceAtLeast(startAt - HALF_FRAME)
        val ok = reels.all { it.next(from) }
        val end = edit?.end ?: clip.duration
        val at = reels.first().at
        if (!ok || at >= end) {
            playing = false
            main.post { if (!closed) { pause(); told.stopped() } }
            return
        }
        val early = at - (startAt + (System.nanoTime() - startClock) / 1000)
        if (early > 1000) Thread.sleep((early / 1000).coerceAtMost(100))
        draw(true); say(at)
        safely { frame() }
    }

    private fun draw(fresh: Boolean) {
        val s = stitch ?: return; val e = edit ?: return; val g = egl ?: return
        if (!g.ready || reels.isEmpty() || reels.any { it.at < 0 }) return
        val at = reels[0].at
        s.draw(width, height, e.viewAt(at), clip.motion.toCamera(at, e.steady), e.near, clip.quick.shared, reels[0].fix, reels.last().fix, fresh)
        g.show()
    }

    fun close() {
        pause(); closed = true
        sound?.release(); sound = null
        h.post {
            reels.forEach { runCatching { it.close() } }
            runCatching { egl?.close() }
            thread.quitSafely(); waiter.quitSafely()
        }
    }

    private companion object { const val HALF_FRAME = 17_000L }
}
