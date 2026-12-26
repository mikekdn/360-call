package app.x6call.pano

import android.content.Context
import android.graphics.Matrix
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.oney.WebRTCModule.AbstractVideoCaptureController
import com.oney.WebRTCModule.EglUtils
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.GlShader
import org.webrtc.GlTextureFrameBuffer
import org.webrtc.GlUtil
import org.webrtc.RendererCommon
import org.webrtc.SurfaceTextureHelper
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.YuvConverter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The sharp picture that a phone with a 360 camera sends beside the whole one: the part the room is
 * looking at, drawn as an ordinary flat view. What to draw is worked out in src/core/sharp.ts.
 * (The drawing comes from the Android app, android/.../SharpView.kt.)
 */
class SharpCut(private val of: VideoTrack) : AbstractVideoCaptureController(1040, 1040, 30) {
    /** Width, height, strip, yaw, pitch, reach sideways and up, and the strip's 32 blocks in two halves. */
    @Volatile var plan: FloatArray? = null

    override fun getDeviceId() = "sharp"
    override fun createVideoCapturer(): VideoCapturer = Cutter()

    /** One picture of the few that are drawn in turn; the call holds on to it until it is packed. */
    private class Sheet { val picture = GlTextureFrameBuffer(GLES20.GL_RGBA); var isOut = false }

    /** A copy of the whole picture, upright. */
    private class Flat {
        val picture = GlTextureFrameBuffer(GLES20.GL_RGBA)
        private val drawer = VideoFrameDrawer()
        private val plain = GlRectDrawer()
        fun take(frame: VideoFrame) {
            picture.setSize(frame.rotatedWidth, frame.rotatedHeight)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, picture.frameBufferId)
            drawer.drawFrame(frame, plain, null, 0, 0, picture.width, picture.height)
        }
        fun release() { plain.release(); drawer.release(); picture.release() }
    }

    private inner class Cutter : VideoCapturer, VideoSink {
        private val thread = HandlerThread("SharpCut").apply { start() }
        private val handler = Handler(thread.looper)
        private val drawing = AtomicBoolean()
        @Volatile private var over = false
        private var started = false
        private lateinit var out: CapturerObserver

        // Used on the drawing thread only. (The drawing goes to textures of its own and not through the
        // helper's surface: swapping that waits for its reader, while holding the lock the reader needs.)
        private var egl: EglBase? = null
        private val shaders = arrayOfNulls<GlShader>(2)
        private val flat by lazy(LazyThreadSafetyMode.NONE) { Flat() }
        private var usedFlat = false
        private var packer: YuvConverter? = null
        private val sheets = List(3) { lazy(LazyThreadSafetyMode.NONE) { Sheet() } }
        private var drawn = 0
        private var ended = false
        private var said = ""

        override fun initialize(helper: SurfaceTextureHelper, context: Context, observer: CapturerObserver) { out = observer }

        override fun startCapture(width: Int, height: Int, framerate: Int) {
            if (started) return
            started = true
            out.onCapturerStarted(true)
            of.addSink(this)
        }

        /** (Asked also when the picture is only hidden; it is over when it is let go of.) */
        override fun stopCapture() {}
        override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {}
        override fun isScreencast() = false
        override fun isCapturing() = started && !over

        override fun dispose() {
            if (over) return
            over = true
            runCatching { of.removeSink(this) } // (the whole picture may have gone first)
            handler.post { endWhenBack() }
        }

        override fun onFrame(frame: VideoFrame) {
            if (over || plan == null) return
            // The frame is held until it has been drawn; one that arrives meanwhile is skipped.
            if (!drawing.compareAndSet(false, true)) return
            frame.retain()
            val posted = handler.post {
                val made = try {
                    if (over) null else draw(frame)
                } catch (problem: Throwable) {
                    say("drawing failed: $problem")
                    null
                } finally {
                    frame.release()
                    drawing.set(false)
                }
                made?.let { out.onFrameCaptured(it); it.release() }
            }
            if (!posted) { frame.release(); drawing.set(false) }
        }

        /** Says something once, until there is something else to say. */
        private fun say(words: String) { if (words != said) Log.i("SharpCut", words); said = words }

        private fun draw(frame: VideoFrame): VideoFrame? {
            val plan = plan ?: return null
            makeReady()
            val sheet = sheets.firstOrNull { !it.isInitialized() || !it.value.isOut }?.value ?: return null
            val width = plan[0].toInt()
            val height = plan[1].toInt()
            sheet.picture.setSize(width, height)
            // The camera's pictures are drawn from as they come. One that lies on its side, or that the call has already unpacked, is laid flat first.
            val buffer = (frame.buffer as? VideoFrame.TextureBuffer)?.takeIf { it.type == VideoFrame.TextureBuffer.Type.OES && frame.rotation == 0 }
            val kind = if (buffer != null) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D
            if (buffer == null) { usedFlat = true; flat.take(frame) }
            val shader = shaderFor(buffer != null)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sheet.picture.frameBufferId)
            GLES20.glViewport(0, 0, width, height)
            shader.useProgram()
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(kind, buffer?.textureId ?: flat.picture.textureId)
            GLES20.glUniform1i(shader.getUniformLocation("tex"), 0)
            GLES20.glUniformMatrix4fv(shader.getUniformLocation("texMatrix"), 1, false, RendererCommon.convertMatrixFromAndroidGraphicsMatrix(buffer?.transformMatrix ?: Matrix()), 0)
            GLES20.glUniform2f(shader.getUniformLocation("size"), plan[0], plan[1])
            GLES20.glUniform1f(shader.getUniformLocation("strip"), plan[2])
            GLES20.glUniform1f(shader.getUniformLocation("yaw"), plan[3])
            GLES20.glUniform1f(shader.getUniformLocation("pitch"), plan[4])
            GLES20.glUniform2f(shader.getUniformLocation("reach"), plan[5], plan[6])
            GLES20.glUniform1f(shader.getUniformLocation("first"), plan[7])
            GLES20.glUniform1f(shader.getUniformLocation("second"), plan[8])
            shader.setVertexAttribArray("pos", 2, CORNERS)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glBindTexture(kind, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GlUtil.checkNoGLES2Error("SharpCut")
            GLES20.glFinish() // (others read the picture from their own drawing threads)
            sheet.isOut = true
            if (++drawn == 1 || drawn % 150 == 0) say("$drawn drawn, $width x $height, from ${frame.buffer.javaClass.simpleName}")
            val made = TextureBufferImpl(width, height, VideoFrame.TextureBuffer.Type.RGB, sheet.picture.textureId, Matrix(), handler, packer) {
                handler.post { sheet.isOut = false; if (over) endWhenBack() }
            }
            return VideoFrame(made, 0, frame.timestampNs)
        }

        private fun makeReady() {
            val made = egl ?: EglBase.create(EglUtils.getRootEglBaseContext(), EglBase.CONFIG_PIXEL_BUFFER).also { it.createDummyPbufferSurface(); egl = it }
            made.makeCurrent()
            if (packer == null) packer = YuvConverter()
        }

        private fun shaderFor(asItComes: Boolean): GlShader {
            val at = if (asItComes) 0 else 1
            return shaders[at] ?: GlShader(VERTEX, if (asItComes) FROM_CAMERA + FRAGMENT else FROM_FLAT + FRAGMENT).also { shaders[at] = it }
        }

        /** Lets go of everything, once no picture is still being packed: that is done on this thread too. */
        private fun endWhenBack() {
            if (ended || sheets.any { it.isInitialized() && it.value.isOut }) return
            ended = true
            runCatching {
                egl?.makeCurrent()
                sheets.forEach { if (it.isInitialized()) it.value.picture.release() }
                packer?.release()
                shaders.forEach { it?.release() }
                if (usedFlat) flat.release()
            }
            runCatching { egl?.release() }
            thread.quitSafely()
        }
    }

    private companion object {
        val CORNERS = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

        const val VERTEX = """
            attribute vec2 pos;
            void main() { gl_Position = vec4(pos, 0.0, 1.0); }
        """

        // For each point: which way it looks from the middle of the 360 picture, then the matching
        // spot in that picture (360 degrees wide, 180 tall). The turning is the same as in PanoDrawer.
        const val FROM_CAMERA = "#extension GL_OES_EGL_image_external : require\nprecision highp float;\nuniform samplerExternalOES tex;\n"
        const val FROM_FLAT = "precision highp float;\nuniform sampler2D tex;\n"
        const val FRAGMENT = """
            uniform mat4 texMatrix;
            uniform vec2 size;
            uniform float strip;
            uniform float yaw;
            uniform float pitch;
            uniform vec2 reach;
            uniform float first;
            uniform float second;
            const float PI = 3.141592653589793;
            float block(float word, float index) { return mod(floor(word / pow(2.0, 15.0 - index) + 0.0001), 2.0); }
            void main() {
              if (size.y - gl_FragCoord.y < strip) {
                float index = floor(gl_FragCoord.x / size.x * 32.0);
                float lit = index < 16.0 ? block(first, index) : block(second, index - 16.0);
                gl_FragColor = vec4(vec3(lit), 1.0);
                return;
              }
              vec2 ndc = vec2(gl_FragCoord.x / size.x, gl_FragCoord.y / (size.y - strip)) * 2.0 - 1.0;
              vec3 d = normalize(vec3(ndc * reach, -1.0));
              float cp = cos(pitch), sp = sin(pitch);
              d = vec3(d.x, d.y * cp - d.z * sp, d.y * sp + d.z * cp);
              float cy = cos(yaw), sy = sin(yaw);
              d = vec3(d.x * cy - d.z * sy, d.y, d.x * sy + d.z * cy);
              float lon = atan(d.x, -d.z);
              float lat = asin(clamp(d.y, -1.0, 1.0));
              // A frame's own coordinates start at its bottom edge, so up in the picture is up here.
              vec2 spot = vec2(lon / (2.0 * PI) + 0.5, 0.5 + lat / PI);
              gl_FragColor = texture2D(tex, (texMatrix * vec4(spot, 0.0, 1.0)).xy);
            }
        """
    }
}
