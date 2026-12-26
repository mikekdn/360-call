package app.x6call.pano

import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.GlShader
import org.webrtc.GlTextureFrameBuffer
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import org.webrtc.VideoSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.tan

/**
 * Draws the 360 picture as seen in one direction, with the sharp picture of that part laid on top:
 * the same sums as the web page's shader ("Look-around renderer" in viewer/index.html). All of the
 * drawing is done on a thread of its own.
 */
class PanoDrawer(shared: EglBase.Context?, private val tell: (Map<String, Any>) -> Unit) {

    /** Takes in a video. Each frame is copied and let go at once, because a phone's decoder waits for it to come back. */
    inner class Slot : VideoSink {
        internal val copy by lazy { GlTextureFrameBuffer(GLES20.GL_RGBA) }
        internal var frames = 0
        internal var at = 0L
        internal val hasPicture get() = at > 0
        private var waiting: VideoFrame? = null

        override fun onFrame(frame: VideoFrame) {
            frame.retain()
            val overtaken = synchronized(this) { waiting.also { waiting = frame } }
            overtaken?.release()
            if (overtaken == null) onThread { takeIn() }
        }

        private fun takeIn() {
            val frame = synchronized(this) { waiting.also { waiting = null } } ?: return
            copy.setSize(frame.rotatedWidth, frame.rotatedHeight)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, copy.frameBufferId)
            frameDrawer.drawFrame(frame, plain, null, 0, 0, copy.width, copy.height)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            frame.release()
            frames++
            at = SystemClock.elapsedRealtime()
            if (this === sharp) readMarker()
            schedule()
        }

        fun clear() {
            synchronized(this) { waiting.also { waiting = null } }?.release()
            onThread { at = 0; if (this === sharp) marker = null; schedule() }
        }
    }

    /** Where a sharp picture was taken from, and how far it reaches sideways (a tangent). */
    private class Marker(val yaw: Float, val pitch: Float, val tanX: Float)

    val around = Slot()
    val sharp = Slot()

    private val thread = HandlerThread("PanoDrawer").apply { start() }
    private val handler = Handler(thread.looper)
    private val scheduled = AtomicBoolean(false)
    @Volatile private var aim = floatArrayOf(0f, 0f, 1f) // yaw, pitch, tangent of half the view's height
    @Volatile private var released = false

    // Used on the drawing thread only.
    private val egl: EglBase by lazy { EglBase.create(shared, EglBase.CONFIG_PLAIN) }
    private val frameDrawer by lazy { VideoFrameDrawer() }
    private val plain by lazy { GlRectDrawer() }
    private val look by lazy { GlShader(CORNERS, LOOK) }
    private val shrink by lazy { GlShader(CORNERS, SHRINK) }
    private val small by lazy { GlTextureFrameBuffer(GLES20.GL_RGBA) }
    private var marker: Marker? = null
    private var width = 0
    private var height = 0
    private var drawn = 0
    private var countedAt = SystemClock.elapsedRealtime()
    private var framesBefore = 0

    init {
        onThread {
            egl.createDummyPbufferSurface()
            egl.makeCurrent()
        }
    }

    private fun onThread(work: () -> Unit) { if (!released) handler.post { if (!released) work() } }

    private fun andWait(work: () -> Unit) {
        val done = CountDownLatch(1)
        if (handler.post { try { work() } finally { done.countDown() } }) done.await(1, TimeUnit.SECONDS)
    }

    fun setSurface(texture: SurfaceTexture, width: Int, height: Int) = onThread {
        egl.releaseSurface()
        egl.createSurface(texture)
        egl.makeCurrent()
        this.width = width
        this.height = height
        schedule()
    }

    fun setSize(width: Int, height: Int) = onThread { this.width = width; this.height = height; schedule() }

    /** The surface must be let go of before Android frees it. */
    fun dropSurface() {
        if (released) return
        andWait {
            width = 0
            egl.releaseSurface()
            egl.createDummyPbufferSurface()
            egl.makeCurrent()
        }
    }

    fun look(yaw: Float, pitch: Float, tanV: Float) {
        aim = floatArrayOf(yaw, pitch, tanV)
        schedule()
    }

    private fun schedule() { if (scheduled.compareAndSet(false, true)) onThread { scheduled.set(false); draw() } }

    private fun draw() {
        val now = SystemClock.elapsedRealtime()
        if (width > 0 && height > 0) {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0.043f, 0.043f, 0.043f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (around.hasPicture) drawLook(now)
            egl.swapBuffers()
            drawn++
        }
        if (now - countedAt < 1000) return
        val seconds = (now - countedAt) / 1000.0
        tell(mapOf(
            "drawn" to drawn / seconds, "arrived" to (around.frames - framesBefore) / seconds,
            "width" to (if (around.hasPicture) around.copy.width else 0), "height" to (if (around.hasPicture) around.copy.height else 0),
            "sharp" to sharpIsFresh(now),
        ))
        drawn = 0
        framesBefore = around.frames
        countedAt = now
    }

    /** A sharp picture that stopped moving is no longer laid over the view. */
    private fun sharpIsFresh(now: Long) = marker != null && now - sharp.at < 800

    private fun drawLook(now: Long) {
        val (yaw, pitch, tanV) = aim
        bind(0, around.copy.textureId, wrap = canWrap)
        look.useProgram()
        GLES20.glUniform1i(look.getUniformLocation("around"), 0)
        GLES20.glUniform1i(look.getUniformLocation("sharp"), 1)
        GLES20.glUniform4f(look.getUniformLocation("aim"), yaw, pitch, tanV, width.toFloat() / height)
        val near = marker.takeIf { sharpIsFresh(now) }
        GLES20.glUniform1f(look.getUniformLocation("sharpOn"), if (near == null) 0f else 1f)
        if (near != null) {
            bind(1, sharp.copy.textureId, wrap = false)
            val tanY = near.tanX * sharp.copy.height * (1 - STRIP) / sharp.copy.width
            GLES20.glUniform4f(look.getUniformLocation("sharpAim"), near.yaw, near.pitch, near.tanX, tanY)
        }
        corners(look)
    }

    private val canWrap by lazy { GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty().contains("GL_OES_texture_npot") }

    private fun bind(unit: Int, texture: Int, wrap: Boolean) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        // Wrapping left to right hides the seam behind the camera.
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, if (wrap) GLES20.GL_REPEAT else GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun corners(shader: GlShader) {
        shader.setVertexAttribArray("at", 2, CORNER_POINTS)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /** Draws part of a picture (from [top], [share] of its height) very small, and reads its colours back, top row first. */
    private fun shrunk(slot: Slot, across: Int, down: Int, top: Float, share: Float): ByteArray {
        small.setSize(across, down)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, small.frameBufferId)
        GLES20.glViewport(0, 0, across, down)
        bind(0, slot.copy.textureId, wrap = false)
        shrink.useProgram()
        GLES20.glUniform1i(shrink.getUniformLocation("picture"), 0)
        GLES20.glUniform2f(shrink.getUniformLocation("part"), top, share)
        corners(shrink)
        val read = ByteBuffer.allocateDirect(across * down * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, across, down, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, read)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        // (The shader has put lightness in every colour, and drawn the picture upside down for this.)
        return ByteArray(across * down) { read.get(it * 4) }
    }

    /** How light the whole 360 picture is, made small, one byte a square. Empty while there is none. */
    fun smallPicture(across: Int, down: Int): ByteArray {
        var made = ByteArray(0)
        if (!released) andWait { if (!released && around.hasPicture) made = shrunk(around, across, down, 0f, 1f) }
        return made
    }

    /**
     * The strip along the sharp picture's top: 32 light and dark blocks (12 of direction, 11 up-down,
     * 7 of width, two check blocks). A frame whose marker cannot be read is drawn where the last one was.
     */
    private fun readMarker() {
        val lit = shrunk(sharp, 32, 1, 0f, STRIP).map { (it.toInt() and 0xFF) > 127 }
        fun number(from: Int, count: Int) = (from until from + count).fold(0) { sum, at -> sum * 2 + if (lit[at]) 1 else 0 }
        fun odd(from: Int, count: Int) = Integer.bitCount(number(from, count)) % 2 == 1
        if (lit[30] == odd(0, 12) || lit[31] == odd(12, 18)) return
        marker = Marker(
            yaw = (number(0, 12) / 4096.0 * 2 * PI - PI).toFloat(),
            pitch = (number(12, 11) / 2047.0 * PI - PI / 2).toFloat(),
            tanX = tan((number(23, 7) + 20) * PI / 360).toFloat(),
        )
    }

    fun release() {
        if (released) return
        andWait {
            released = true
            around.copy.release()
            sharp.copy.release()
            small.release()
            look.release()
            shrink.release()
            plain.release()
            frameDrawer.release()
            egl.release()
        }
        thread.quitSafely()
    }

    private companion object {
        /** The share of the sharp picture's height that its marker takes. */
        const val STRIP = 1f / 40
        val CORNER_POINTS = org.webrtc.GlUtil.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))!!

        const val CORNERS = """
            attribute vec2 at;
            varying vec2 ndc;
            void main() { ndc = at; gl_Position = vec4(at, 0.0, 1.0); }"""

        // The copies stand the usual way up for OpenGL: their first row is the bottom one.
        const val LOOK = """
            precision highp float;
            varying vec2 ndc;
            uniform sampler2D around;
            uniform sampler2D sharp;
            uniform vec4 aim;       // yaw, pitch, tangent of half the view's height, width over height
            uniform float sharpOn;
            uniform vec4 sharpAim;  // its yaw, pitch, and how far it reaches sideways and up
            const float PI = 3.141592653589793;
            void main() {
              vec3 d = normalize(vec3(ndc.x * aim.w * aim.z, ndc.y * aim.z, -1.0));
              float cp = cos(aim.y), sp = sin(aim.y);
              d = vec3(d.x, d.y * cp - d.z * sp, d.y * sp + d.z * cp);
              float cy = cos(aim.x), sy = sin(aim.x);
              d = vec3(d.x * cy - d.z * sy, d.y, d.x * sy + d.z * cy);
              vec4 seen = texture2D(around, vec2(atan(d.x, -d.z) / (2.0 * PI) + 0.5, 0.5 + asin(clamp(d.y, -1.0, 1.0)) / PI));
              if (sharpOn > 0.5) {
                float scy = cos(sharpAim.x), ssy = sin(sharpAim.x);
                vec3 e = vec3(d.x * scy + d.z * ssy, d.y, -d.x * ssy + d.z * scy);
                float scp = cos(sharpAim.y), ssp = sin(sharpAim.y);
                e = vec3(e.x, e.y * scp + e.z * ssp, -e.y * ssp + e.z * scp);
                if (e.z < -0.001) {
                  vec2 q = e.xy / -e.z / sharpAim.zw;
                  float edge = max(abs(q.x), abs(q.y));
                  if (edge < 1.0) {
                    vec2 spot = vec2(q.x * 0.5 + 0.5, (1.0 - $STRIP) * (0.5 + q.y * 0.5));
                    // Fades into the small picture near its edges, so the join does not show as a line.
                    seen = mix(seen, texture2D(sharp, spot), 1.0 - smoothstep(0.88, 1.0, edge));
                  }
                }
              }
              gl_FragColor = vec4(seen.rgb, 1.0);
            }"""

        const val SHRINK = """
            precision mediump float;
            varying vec2 ndc;
            uniform sampler2D picture;
            uniform vec2 part;      // where it starts, counted from the top, and how much of the height
            void main() {
              float down = part.x + part.y * (ndc.y * 0.5 + 0.5);
              vec3 c = texture2D(picture, vec2(ndc.x * 0.5 + 0.5, 1.0 - down)).rgb;
              gl_FragColor = vec4(vec3(dot(c, vec3(0.299, 0.587, 0.114))), 1.0);
            }"""
    }
}
