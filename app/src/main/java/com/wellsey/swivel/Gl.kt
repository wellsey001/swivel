package com.wellsey.swivel

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import java.nio.ByteBuffer
import kotlin.math.pow

/** A drawing context for one thread, and the surface it draws on. */
class Egl {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: android.opengl.EGLContext
    private val spare: EGLSurface
    private var screen: EGLSurface? = null

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "This phone's graphics didn't start" }
        val found = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        val want = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(display, want, 0, found, 0, 1, n, 0) && n[0] > 0) { "This phone's graphics can't make video" }
        config = found[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        spare = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        use(spare)
    }

    private fun use(s: EGLSurface) = check(EGL14.eglMakeCurrent(display, s, s, context)) { "This phone's graphics stopped" }

    /** Draws on [surface] from now on, or on nothing. */
    fun drawOn(surface: android.view.Surface?) {
        use(spare)
        screen?.let { EGL14.eglDestroySurface(display, it) }
        screen = surface?.let { EGL14.eglCreateWindowSurface(display, config, it, intArrayOf(EGL14.EGL_NONE), 0) }?.takeIf { it != EGL14.EGL_NO_SURFACE }
        screen?.let { use(it) }
    }

    val ready get() = screen != null

    fun show(atNanos: Long? = null): Boolean {
        val s = screen ?: return false
        if (atNanos != null) EGLExt.eglPresentationTimeANDROID(display, s, atNanos)
        return EGL14.eglSwapBuffers(display, s)
    }

    fun close() {
        drawOn(null)
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, spare)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }
}

/** Draws finished pictures from the two lenses' pictures. Belongs to the thread that made it. */
class Stitcher(private val lenses: List<Lens>) {
    val pictures = IntArray(2)
    private val program = glCreateProgram()
    private val places = HashMap<String, Int>()
    private val nothing = IntArray(1)
    private val join = IntArray(2)
    private val pixels = ByteBuffer.allocateDirect(RING * 2 * 4)
    private val match = floatArrayOf(1f, 1f, 1f)
    private var settled = false
    private var count = 0

    init {
        for ((kind, text) in listOf(GL_VERTEX_SHADER to Shader.VERTEX, GL_FRAGMENT_SHADER to Shader.fragment())) {
            val s = glCreateShader(kind)
            glShaderSource(s, text); glCompileShader(s)
            val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Stitching isn't supported here: ${glGetShaderInfoLog(s)}" }
            glAttachShader(program, s); glDeleteShader(s)
        }
        glLinkProgram(program)
        val ok = IntArray(1); glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Stitching isn't supported here: ${glGetProgramInfoLog(program)}" }
        glUseProgram(program)
        glGenVertexArrays(1, nothing, 0); glBindVertexArray(nothing[0])
        glGenTextures(2, pictures, 0)
        for (p in pictures) {
            glBindTexture(OES, p)
            glTexParameteri(OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        }
        // A tiny picture of the join, read back to see how the lenses' colours differ
        glGenTextures(1, join, 0); glBindTexture(GL_TEXTURE_2D, join[0])
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, RING, 2, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        glGenFramebuffers(1, join, 1); glBindFramebuffer(GL_FRAMEBUFFER, join[1])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, join[0], 0)
        glBindFramebuffer(GL_FRAMEBUFFER, 0); glBindTexture(GL_TEXTURE_2D, 0)
        glUniform1i(at("pic0"), 0); glUniform1i(at("pic1"), 1)
        for ((i, l) in lenses.withIndex()) {
            glUniformMatrix3fv(at("toLens[$i]"), 1, false, l.turn.matrix(), 0)
            val p = l.poly ?: DoubleArray(4)
            glUniform4f(at("poly[$i]"), p[0].toFloat(), p[1].toFloat(), p[2].toFloat(), p[3].toFloat())
            glUniform4f(at("sphere[$i]"), l.xi.toFloat(), l.focal[0].toFloat(), l.focal[1].toFloat(), 0f)
            glUniform3f(at("radial[$i]"), l.dist[0].toFloat(), l.dist[1].toFloat(), l.dist[2].toFloat())
            glUniform2f(at("tangent[$i]"), l.dist[3].toFloat(), l.dist[4].toFloat())
            glUniform4f(at("frame[$i]"), l.centre[0].toFloat(), l.centre[1].toFloat(), (1 / (l.width - 1)).toFloat(), (1 / (l.height - 1)).toFloat())
        }
        glUniform1f(at("feather"), Math.toRadians(2.0).toFloat())
    }

    private fun at(name: String) = places.getOrPut(name) { glGetUniformLocation(program, name) }

    /** Starts matching the lenses' colours afresh, after a jump in the video. */
    fun jumped() { settled = false; count = 0 }

    /** [shared]: both lenses are in the first picture. [toCamera]: from the steadied world. [fresh]: this is a new frame. */
    fun draw(w: Int, h: Int, view: View, toCamera: Rot, near: Double, shared: Boolean, fix0: FloatArray, fix1: FloatArray, fresh: Boolean) {
        glUseProgram(program); glBindVertexArray(nothing[0])
        glActiveTexture(GL_TEXTURE0); glBindTexture(OES, pictures[0])
        glActiveTexture(GL_TEXTURE1); glBindTexture(OES, pictures[if (shared) 0 else 1])
        glUniformMatrix4fv(at("fix0"), 1, false, fix0, 0); glUniformMatrix4fv(at("fix1"), 1, false, fix1, 0)
        glUniform1i(at("shared0"), if (shared) 1 else 0)
        if (fresh && (count++ % 5 == 0 || !settled)) matchColours()
        for (i in 0..1) { val p = if (i == 0) 0.5 else -0.5; glUniform3f(at("gain[$i]"), match[0].pow(p), match[1].pow(p), match[2].pow(p)) }
        val s = view.scale(w.toDouble() / h)
        glUniformMatrix3fv(at("toCamera"), 1, false, (toCamera * view.turn()).matrix(), 0)
        glUniform2f(at("scale"), s[0].toFloat(), s[1].toFloat())
        glUniform1f(at("back"), view.back.toFloat())
        glUniform1f(at("parallax"), if (near > 0) (HALF_GAP / near).toFloat() else 0f)
        glUniform1i(at("fine"), if (view.wide > 3.5) 2 else 1)
        glUniform2f(at("size"), w.toFloat(), h.toFloat()); glUniform1i(at("ring"), 0)
        glViewport(0, 0, w, h)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    private fun Float.pow(p: Double) = this.toDouble().pow(p).toFloat()

    private fun matchColours() {
        glBindFramebuffer(GL_FRAMEBUFFER, join[1]); glViewport(0, 0, RING, 2)
        for (i in 0..1) glUniform3f(at("gain[$i]"), 1f, 1f, 1f)
        glUniform1i(at("ring"), 1); glUniform2f(at("size"), RING.toFloat(), 2f)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        pixels.rewind(); glReadPixels(0, 0, RING, 2, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        for (c in 0..2) {
            var a = 1.0; var b = 1.0
            for (x in 0 until RING) {
                val p = pixels.get(x * 4 + c).toInt() and 0xff; val q = pixels.get((x + RING) * 4 + c).toInt() and 0xff
                if (p in 12..243 && q in 12..243) { a += p; b += q }       // blown-out and black patches say nothing
            }
            val want = (b / a).coerceIn(0.6, 1.6).toFloat()
            match[c] += (want - match[c]) * if (settled) 0.15f else 1f
        }
        settled = true
    }

    companion object {
        private const val OES = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        private const val RING = 128
        /** The X3's lenses are about 3 cm apart. */
        private const val HALF_GAP = 0.015
    }
}
