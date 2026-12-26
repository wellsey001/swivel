package com.wellsey.swivel

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.view.Surface
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.math.abs

class Trouble(message: String) : Exception(message)

/** One lens's (or both lenses') video inside a file. */
class Track(val file: Uri, val index: Int, val format: MediaFormat) {
    val width get() = format.getInteger(MediaFormat.KEY_WIDTH)
    val height get() = format.getInteger(MediaFormat.KEY_HEIGHT)
}

/** The videos to decode for a whole 360 picture: one with both lenses side by side, or one for each lens. */
class Source(val tracks: List<Track>, val audio: Track?) { val shared get() = tracks.size == 1 }

/** A recording, opened and ready to edit. */
class Clip(val id: String, val full: Source, val quick: Source, val lenses: List<Lens>, val motion: Motion,
           val duration: Long, val fps: Float, val calibrated: Boolean, val model: String) {
    companion object {
        fun open(ctx: Context, r: Recording<Uri>): Clip {
            val t = telemetry(ctx, r.main, false)
            val full = source(ctx, r.main, r.second, t.tracksReversed)
                ?: throw Trouble(if (r.second == null) "The other half of this recording is missing. It's the file with _10_ in its name."
                    else "This recording's video can't be read.")
            val small = r.small?.let { runCatching { source(ctx, it, null, false) }.getOrNull() }
            val f = full.tracks[0].format
            val length = full.tracks.minOf { it.format.getLong(MediaFormat.KEY_DURATION) }
            val fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() else 30f
            return Clip(r.id, full, small ?: full, t.lenses ?: Lens.guess(), Motion(t), length, fps, t.lenses != null, t.model)
        }

        fun telemetry(ctx: Context, file: Uri, brief: Boolean) = Files.open(ctx, file).use { fd ->
            FileInputStream(fd.fileDescriptor).channel.use { ch ->
                Insv.read(object : Bytes {
                    override val size = ch.size()
                    override fun read(at: Long, count: Int): ByteArray {
                        val b = ByteBuffer.allocate(count)
                        while (b.hasRemaining()) if (ch.read(b, at + b.position()) < 0) throw NotInsta360()
                        return b.array()
                    }
                }, brief)
            }
        }

        private fun source(ctx: Context, main: Uri, second: Uri?, reversed: Boolean): Source? {
            val (video, audio) = tracks(ctx, main)
            val first = video.firstOrNull() ?: return null
            val aspect = first.width.toDouble() / first.height
            return when {
                abs(aspect - 2) < 0.1 -> Source(listOf(first), audio)
                abs(aspect - 1) > 0.1 -> throw Trouble("This is an ordinary video, not a 360 one.")
                video.size >= 2 -> Source(if (reversed) listOf(video[1], first) else video.take(2), audio)
                second != null -> tracks(ctx, second).first.firstOrNull()?.let { Source(listOf(first, it), audio) }
                else -> null
            }
        }

        private fun tracks(ctx: Context, file: Uri): Pair<List<Track>, Track?> {
            val ex = MediaExtractor()
            try {
                Files.open(ctx, file).use { ex.setDataSource(it.fileDescriptor) }
                val all = (0 until ex.trackCount).map { Track(file, it, ex.getTrackFormat(it)) }
                fun kind(t: Track, k: String) = t.format.getString(MediaFormat.KEY_MIME)?.startsWith(k) == true
                return all.filter { kind(it, "video/") } to all.firstOrNull { kind(it, "audio/") }
            } finally { ex.release() }
        }
    }
}

object Files {
    fun open(ctx: Context, file: Uri): ParcelFileDescriptor =
        ctx.contentResolver.openFileDescriptor(file, "r") ?: throw Trouble("That file has gone. If it's on the camera or a card, plug it back in.")
}

/** Plays one track into a texture, one frame at a time. Belongs to the thread that made it. */
class Reel(ctx: Context, track: Track, texture: Int, waiter: HandlerThread, hurry: Boolean) {
    private val ex = MediaExtractor()
    private val codec: MediaCodec
    private val picture = android.graphics.SurfaceTexture(texture)
    private val surface = Surface(picture)
    private val info = MediaCodec.BufferInfo()
    private val lock = Object()
    private var arrived = false
    private var fed = false
    private var fresh = true
    private val length = track.format.getLong(MediaFormat.KEY_DURATION)
    /** How this frame is laid out in the texture. */
    val fix = FloatArray(16)
    /** The time of the frame in the texture, or -1. */
    var at = -1L; private set
    /** The last frame that came out of the decoder, shown or not. */
    var passed = -1L; private set
    var ended = false; private set

    init {
        android.opengl.Matrix.setIdentityM(fix, 0)
        picture.setOnFrameAvailableListener({ synchronized(lock) { arrived = true; lock.notifyAll() } }, Handler(waiter.looper))
        var made: MediaCodec? = null
        try {
            Files.open(ctx, track.file).use { ex.setDataSource(it.fileDescriptor) }
            ex.selectTrack(track.index)
            val format = MediaFormat(track.format)
            if (hurry) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 1)
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            } else format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            made = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            try { made.configure(format, surface, null, 0) } catch (e: Exception) {
                // Some phones won't take the speed hints
                made.release()
                format.removeKey(MediaFormat.KEY_PRIORITY); format.removeKey(MediaFormat.KEY_OPERATING_RATE)
                made = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                made.configure(format, surface, null, 0)
            }
            made.start()
        } catch (e: Exception) {
            made?.release(); ex.release(); surface.release(); picture.release()
            throw e
        }
        codec = made
    }

    /** Goes to the last whole picture stored before [t]. */
    fun jump(t: Long) {
        ex.seekTo(t.coerceIn(0, length), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        if (!fresh) codec.flush()
        fresh = false; fed = false; ended = false; at = -1; passed = -1
    }

    /** Gives the decoder as much as it will take, so it works ahead. */
    fun feed() {
        while (!fed) {
            val i = codec.dequeueInputBuffer(0)
            if (i < 0) return
            fresh = false
            val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
            if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
            else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
        }
    }

    /**
     * Puts the first frame at or after [from] in the texture, passing over any before it. False when the video ends
     * first, or when [stop] says to give up.
     */
    fun next(from: Long, stop: () -> Boolean = { false }): Boolean {
        var idle = 0
        while (!ended) {
            if (stop()) return false
            feed()
            val i = codec.dequeueOutputBuffer(info, 10_000)
            if (i < 0) {
                if (i == MediaCodec.INFO_TRY_AGAIN_LATER && ++idle > 500) throw Trouble("This phone's video decoder stopped responding.")
                continue
            }
            idle = 0
            val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val show = info.size > 0 && info.presentationTimeUs >= from
            if (info.size > 0) passed = info.presentationTimeUs
            if (show) synchronized(lock) { arrived = false }
            codec.releaseOutputBuffer(i, show)
            if (last) ended = true
            if (show) {
                synchronized(lock) {
                    val until = System.nanoTime() + 3_000_000_000
                    while (!arrived) {
                        val left = (until - System.nanoTime()) / 1_000_000
                        if (left <= 0) throw Trouble("This phone's video decoder stopped responding.")
                        lock.wait(left)
                    }
                }
                picture.updateTexImage(); picture.getTransformMatrix(fix)
                at = info.presentationTimeUs
                return true
            }
        }
        return false
    }

    fun close() {
        runCatching { codec.stop() }
        codec.release(); ex.release(); surface.release(); picture.release()
    }

    companion object {
        fun canEncode(mime: String, w: Int, h: Int) = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
            it.isEncoder && mime in it.supportedTypes && it.isHardwareAccelerated &&
                it.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(w, h) == true
        }
    }
}
