/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.ctwo.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * GPU preview: draws the camera texture on screen with the look and the exposure
 * and focus aids, measures the histogram and hands out upright frames on demand.
 */
class Preview(view: TextureView, private val onReady: () -> Unit) : TextureView.SurfaceTextureListener {
    private val thread = HandlerThread("preview-gl").apply { start() }
    private val gl = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    @Volatile private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    @Volatile private var input: SurfaceTexture? = null
    private var viewW = 0
    private var viewH = 0
    private val matrix = FloatArray(16)
    private var frames = 0

    private var smallFbo = 0
    private var smallTex = 0
    private val small = ByteBuffer.allocateDirect(HW * HH * 4).order(ByteOrder.nativeOrder())
    private var grabFbo = 0
    private var grabTex = 0
    private var grabSize = Size(0, 0)

    @Volatile var look = Look.NONE.v
    /** Brightness of what will be recorded, over what the camera sends now. */
    @Volatile var light = 1f
    @Volatile var peaking = false
    @Volatile var zebra = false
    @Volatile var falseColor = false
    /** Mirrors only the screen, not the grabbed frames. */
    @Volatile var mirror = false
    /** Part of the texture height shown, for a square preview over a 4:3 stream. */
    @Volatile var crop = 1f
    /** 64 bins of luma, 0..1, called on the GL thread. */
    @Volatile var onHistogram: ((FloatArray) -> Unit)? = null

    /** An upright RGBA frame. The buffer is only valid during the call. */
    class Grab(val size: Size, val everyMs: Long, val callback: (ByteBuffer, Long) -> Unit) {
        internal var last = 0L
        internal val buffer: ByteBuffer =
            ByteBuffer.allocateDirect(size.width * size.height * 4).order(ByteOrder.nativeOrder())
    }
    @Volatile var grab: Grab? = null

    init {
        view.surfaceTextureListener = this
    }

    /** The camera output surface, ready for the given sensor-oriented size. */
    fun surface(size: Size): Surface? {
        val st = input ?: return null
        st.setDefaultBufferSize(size.width, size.height)
        return Surface(st)
    }

    val ready get() = input != null && window != EGL14.EGL_NO_SURFACE

    fun release() {
        gl.post { teardown() }
        thread.quitSafely()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        gl.post {
            try {
                viewW = w
                viewH = h
                if (display == EGL14.EGL_NO_DISPLAY) setup()
                window = EGL14.eglCreateWindowSurface(display, config, st, intArrayOf(EGL14.EGL_NONE), 0)
                EGL14.eglMakeCurrent(display, window, window, context)
                if (program == 0) resources() else draw()
                onReady()
            } catch (e: Exception) {
                Log.e(TAG, "gl setup", e)
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
        gl.post { viewW = w; viewH = h }
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        gl.post {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            window = EGL14.EGL_NO_SURFACE
            st.release()
        }
        return false
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE,
        ), 0, configs, 0, 1, n, 0)
        config = checkNotNull(configs[0]) { "no EGL config" }
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
    }

    private fun resources() {
        program = GLES30.glCreateProgram()
        for ((type, src) in listOf(GLES30.GL_VERTEX_SHADER to VERTEX, GLES30.GL_FRAGMENT_SHADER to FRAGMENT)) {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == 1) { "shader: " + GLES30.glGetShaderInfoLog(s) }
            GLES30.glAttachShader(program, s)
        }
        GLES30.glLinkProgram(program)
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        texture = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        for (k in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) {
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, GLES30.GL_LINEAR)
        }
        target(HW, HH).let { smallFbo = it.first; smallTex = it.second }
        input = SurfaceTexture(texture).apply { setOnFrameAvailableListener({ draw() }, gl) }
    }

    private fun target(w: Int, h: Int): Pair<Int, Int> {
        val t = IntArray(1)
        val f = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, w, h)
        GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, t[0], 0)
        return f[0] to t[0]
    }

    private fun u(name: String) = GLES30.glGetUniformLocation(program, name)

    private fun pass(fbo: Int, w: Int, h: Int, plain: Boolean, screen: Boolean) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES30.glUniform1i(u("tex"), 0)
        GLES30.glUniformMatrix4fv(u("st"), 1, false, matrix, 0)
        val l = if (plain) Look.NONE.v else look
        GLES30.glUniform1fv(u("look"), 6, l, 0)
        GLES30.glUniform1f(u("light"), if (screen) light else 1f)
        GLES30.glUniform2f(u("texel"), 1f / w, 1f / h)
        GLES30.glUniform1i(u("peaking"), if (!plain && peaking) 1 else 0)
        GLES30.glUniform1i(u("zebra"), if (!plain && zebra) 1 else 0)
        GLES30.glUniform1i(u("falseColor"), if (!plain && falseColor) 1 else 0)
        // glReadPixels starts at the bottom row, so grabbed frames are drawn upside down.
        GLES30.glUniform2f(u("flip"), if (screen && mirror) -1f else 1f, if (screen) 1f else -1f)
        GLES30.glUniform1f(u("crop"), if (screen) crop else 1f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun draw() {
        val st = input ?: return
        try {
            if (window == EGL14.EGL_NO_SURFACE) return
            st.updateTexImage()
            st.getTransformMatrix(matrix)
            pass(0, viewW, viewH, plain = false, screen = true)
            EGL14.eglSwapBuffers(display, window)
            val h = onHistogram
            if (h != null && frames % 6 == 0) {
                pass(smallFbo, HW, HH, plain = true, screen = false)
                small.rewind()
                GLES30.glReadPixels(0, 0, HW, HH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, small)
                h(histogram(small))
            }
            grab?.let { g ->
                val now = st.timestamp
                if (now - g.last < g.everyMs * 1_000_000 && g.last != 0L) return@let
                g.last = now
                if (g.size != grabSize) {
                    if (grabFbo != 0) {
                        GLES30.glDeleteFramebuffers(1, intArrayOf(grabFbo), 0)
                        GLES30.glDeleteTextures(1, intArrayOf(grabTex), 0)
                    }
                    target(g.size.width, g.size.height).let { grabFbo = it.first; grabTex = it.second }
                    grabSize = g.size
                }
                pass(grabFbo, g.size.width, g.size.height, plain = true, screen = false)
                g.buffer.rewind()
                GLES30.glReadPixels(0, 0, g.size.width, g.size.height, GLES30.GL_RGBA,
                    GLES30.GL_UNSIGNED_BYTE, g.buffer)
                g.callback(g.buffer, now)
            }
            frames++
        } catch (e: Exception) {
            Log.e(TAG, "draw", e)
        }
    }

    private fun histogram(b: ByteBuffer): FloatArray {
        val bins = FloatArray(64)
        for (i in 0 until HW * HH) {
            val r = b.get(4 * i).toInt() and 255
            val g = b.get(4 * i + 1).toInt() and 255
            val bl = b.get(4 * i + 2).toInt() and 255
            bins[(r * 54 + g * 183 + bl * 19 shr 8).coerceAtMost(255) / 4]++
        }
        val top = bins.max().coerceAtLeast(1f)
        for (i in bins.indices) bins[i] /= top
        return bins
    }

    private fun teardown() {
        grab = null
        input?.release()
        input = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        window = EGL14.EGL_NO_SURFACE
        display = EGL14.EGL_NO_DISPLAY
    }

    companion object {
        private const val TAG = "CtwoCamera"
        private const val HW = 96
        private const val HH = 128

        private const val VERTEX = """#version 300 es
uniform mat4 st;
uniform vec2 flip;
uniform float crop;
out vec2 uv;
out vec2 pos;
void main() {
    vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
    vec2 q = (p - 0.5) * flip * vec2(1.0, crop) + 0.5;
    pos = p;
    uv = (st * vec4(q, 0.0, 1.0)).xy;
}"""

        // The look must match applyLook() in jni/image.cpp.
        private const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES tex;
uniform float look[6];
uniform float light;
uniform vec2 texel;
uniform int peaking;
uniform int zebra;
uniform int falseColor;
in vec2 uv;
in vec2 pos;
out vec4 color;
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
void main() {
    vec3 c = texture(tex, uv).rgb * light;
    float y = dot(c, LUMA);
    vec3 v = c * vec3(1.0 + 0.12 * look[2], 1.0, 1.0 - 0.12 * look[2]);
    float l = dot(v, LUMA);
    v = mix(vec3(l), v, look[0] * (1.0 - look[5]));
    v = (v - 0.5) * look[1] + 0.5;
    vec2 d = pos - 0.5;
    v = (v * (1.0 - look[3]) + look[3] * 0.5 * (0.3 + v)) * (1.0 - look[4] * clamp(dot(d, d) * 2.0, 0.0, 1.0));
    if (falseColor == 1) {
        v = y < 0.03 ? vec3(0.35, 0.0, 0.6) : y < 0.12 ? vec3(0.0, 0.2, 0.9)
          : y > 0.98 ? vec3(1.0, 0.0, 0.0) : y > 0.9 ? vec3(1.0, 0.85, 0.0)
          : (y > 0.38 && y < 0.46) ? vec3(0.1, 0.75, 0.2) : (y > 0.52 && y < 0.6) ? vec3(1.0, 0.6, 0.7) : vec3(y);
    }
    if (peaking == 1) {
        float gx = dot(texture(tex, uv + dFdx(uv)).rgb - texture(tex, uv - dFdx(uv)).rgb, LUMA);
        float gy = dot(texture(tex, uv + dFdy(uv)).rgb - texture(tex, uv - dFdy(uv)).rgb, LUMA);
        if (abs(gx) + abs(gy) > 0.16) v = vec3(1.0, 0.25, 0.15);
    }
    if (zebra == 1 && y > 0.95 && mod(gl_FragCoord.x + gl_FragCoord.y, 24.0) < 12.0) v = vec3(0.05);
    color = vec4(v, 1.0);
}"""
    }
}
