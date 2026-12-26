package com.wellsey.swivel

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import java.nio.ByteBuffer

class Stopped : Exception()

/** Makes the finished video from the full-quality originals, as fast as the phone's video chip will go. */
class Exporter(private val ctx: Context, private val clip: Clip, private val edit: Edit, private val short: Int) {
    @Volatile var stop = false
    private val info = MediaCodec.BufferInfo()

    fun run(out: ParcelFileDescriptor, progress: (Float) -> Unit) {
        val (w, h) = edit.shape.size(short)
        val waiter = HandlerThread("export frames").apply { start() }
        var egl: Egl? = null; var encoder: MediaCodec? = null; var surface: android.view.Surface? = null
        val reels = ArrayList<Reel>()
        val muxer = MediaMuxer(out.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var film: Film? = null
        try {
            val enc = encoder(w, h); encoder = enc
            val s = enc.createInputSurface(); surface = s
            enc.start()
            val g = Egl(); egl = g
            g.drawOn(s)
            check(g.ready) { "The video encoder didn't start" }
            val stitch = Stitcher(clip.lenses)
            clip.full.tracks.forEachIndexed { i, t -> reels += Reel(ctx, t, stitch.pictures[i], waiter, true) }
            val f = Film(muxer, clip.full.audio, edit); film = f
            reels.forEach { it.jump(edit.start) }
            var from = (edit.start - 2000).coerceAtLeast(0)
            var first = -1L
            while (true) {
                if (stop) throw Stopped()
                reels.forEach { it.feed() }                 // both decoders work at once
                if (!reels.all { it.next(from) }) break
                val at = reels[0].at
                if (at >= edit.end) break
                // Keep the two lenses on the same frame if one file skipped one
                if (reels.size == 2) {
                    if (reels[1].at < at - 8000 && !reels[1].next(at - 8000)) break
                    if (reels[1].at > at + 8000 && !reels[0].next(reels[1].at - 8000)) break
                }
                if (first < 0) first = reels[0].at
                val t = reels[0].at
                stitch.draw(w, h, edit.viewAt(t), clip.motion.toCamera(t, edit.steady), edit.near, clip.full.shared, reels[0].fix, reels.last().fix, true)
                drain(enc, f, false)
                g.show((t - first) * 1000)
                progress(((t - edit.start).toFloat() / (edit.end - edit.start)).coerceIn(0f, 1f))
                from = t + 1
            }
            if (first < 0) throw Trouble("There's no video between the start and end you picked.")
            enc.signalEndOfInputStream()
            drain(enc, f, true)
            f.finish()
        } finally {
            film?.close()
            reels.forEach { runCatching { it.close() } }
            runCatching { egl?.close() }
            surface?.release()
            encoder?.let { runCatching { it.stop() }; it.release() }
            runCatching { muxer.release() }
            waiter.quitSafely()
        }
    }

    private fun encoder(w: Int, h: Int): MediaCodec {
        // H.264 plays everywhere; bigger pictures need H.265 to keep their detail
        val order = listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC).let { if (short > 1080) it.reversed() else it }
        val rate = when { short <= 1080 -> 24; short <= 1440 -> 32; else -> 60 } * 1_000_000L
        for (mime in order.sortedBy { if (Reel.canEncode(it, w, h)) 0 else 1 }) {
            val format = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (rate * (clip.fps / 30).coerceIn(1f, 2f)).toInt())
                setFloat(MediaFormat.KEY_FRAME_RATE, clip.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_PRIORITY, 1)
            }
            for (hint in listOf(true, false)) {
                if (hint) format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt()) else format.removeKey(MediaFormat.KEY_OPERATING_RATE)
                val c = runCatching { MediaCodec.createEncoderByType(mime) }.getOrNull() ?: break
                try { c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); return c } catch (e: Exception) { c.release() }
            }
        }
        throw Trouble("This phone can't make a video that size. Try a smaller one.")
    }

    private fun drain(enc: MediaCodec, f: Film, all: Boolean) {
        while (true) {
            if (stop) throw Stopped()
            val i = enc.dequeueOutputBuffer(info, if (all) 10_000 else 0)
            when {
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> f.start(enc.outputFormat)
                i < 0 -> if (!all) return
                else -> {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) f.picture(enc.getOutputBuffer(i)!!, info)
                    enc.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** The file being written. The sound is copied across untouched. */
    private inner class Film(private val muxer: MediaMuxer, audio: Track?, private val edit: Edit) {
        private var video = -1; private var voice = -1
        private var going = false
        private val ex = audio?.let { a ->
            MediaExtractor().also { ex -> Files.open(ctx, a.file).use { ex.setDataSource(it.fileDescriptor) }; ex.selectTrack(a.index); ex.seekTo(edit.start, MediaExtractor.SEEK_TO_CLOSEST_SYNC) }
        }
        private val format = audio?.format
        private val buffer = ByteBuffer.allocateDirect(256 * 1024)
        private val piece = MediaCodec.BufferInfo()

        fun start(f: MediaFormat) {
            video = muxer.addTrack(f)
            // Leave the sound out rather than fail if it's a kind an MP4 can't hold
            format?.let { voice = runCatching { muxer.addTrack(it) }.getOrDefault(-1) }
            muxer.start(); going = true
        }

        fun picture(b: ByteBuffer, i: MediaCodec.BufferInfo) {
            check(going)
            b.position(i.offset); b.limit(i.offset + i.size)
            muxer.writeSampleData(video, b, i)
            sound(i.presentationTimeUs)
        }

        private fun sound(upTo: Long) {
            val e = ex ?: return
            if (voice < 0) return
            while (true) {
                val t = e.sampleTime
                if (t < 0 || t >= edit.end || t - edit.start > upTo) return
                if (t >= edit.start) {
                    val n = e.readSampleData(buffer, 0)
                    if (n < 0) return
                    piece.set(0, n, t - edit.start, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(voice, buffer, piece)
                }
                e.advance()
            }
        }

        fun finish() { sound(Long.MAX_VALUE); muxer.stop() }
        fun close() { ex?.release() }
    }
}
