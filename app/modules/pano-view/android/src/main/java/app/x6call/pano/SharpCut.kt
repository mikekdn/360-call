package app.x6call.pano

import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.oney.WebRTCModule.AbstractVideoCaptureController
import com.oney.WebRTCModule.EglUtils
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.GlShader
import org.webrtc.RendererCommon
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    private inner class Cutter : VideoCapturer, VideoSink {
        private val thread = HandlerThread("SharpCut").apply { start() }
        private val handler = Handler(thread.looper)
        private val drawing = AtomicBoolean()
        @Volatile private var over = false
        private var started = false
        private lateinit var frames: SurfaceTextureHelper
        private lateinit var out: CapturerObserver

        // Used on the drawing thread only.
        private var surface: Surface? = null
        private var egl: EglBase? = null
        private var shader: GlShader? = null
        private var width = 0
        private var height = 0
        private var complained = false

        override fun initialize(helper: SurfaceTextureHelper, context: Context, observer: CapturerObserver) { frames = helper; out = observer }

        override fun startCapture(width: Int, height: Int, framerate: Int) {
            if (started) return
            started = true
            // What is drawn onto this surface comes out as video frames.
            frames.startListening { drawn -> out.onFrameCaptured(drawn) }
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
            frames.stopListening()
            val released = CountDownLatch(1)
            if (handler.post { release(); released.countDown() }) released.await(2, TimeUnit.SECONDS)
            thread.quitSafely()
        }

        override fun onFrame(frame: VideoFrame) {
            if (over || plan == null) return
            // The frame is held until it has been drawn; one that arrives meanwhile is skipped.
            if (!drawing.compareAndSet(false, true)) return
            frame.retain()
            val posted = handler.post {
                try {
                    if (!over) draw(frame)
                } catch (problem: Throwable) {
                    if (!complained) Log.w("SharpCut", "drawing failed", problem)
                    complained = true
                } finally {
                    frame.release()
                    drawing.set(false)
                }
            }
            if (!posted) { frame.release(); drawing.set(false) }
        }

        private fun draw(frame: VideoFrame) {
            val plan = plan ?: return
            val buffer = frame.buffer as? VideoFrame.TextureBuffer ?: return
            if (buffer.type != VideoFrame.TextureBuffer.Type.OES) return
            val egl = readyFor(plan[0].toInt(), plan[1].toInt())
            val shader = shader ?: return
            GLES20.glViewport(0, 0, width, height)
            shader.useProgram()
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, buffer.textureId)
            GLES20.glUniform1i(shader.getUniformLocation("tex"), 0)
            GLES20.glUniformMatrix4fv(shader.getUniformLocation("texMatrix"), 1, false, RendererCommon.convertMatrixFromAndroidGraphicsMatrix(buffer.transformMatrix), 0)
            GLES20.glUniform2f(shader.getUniformLocation("size"), plan[0], plan[1])
            GLES20.glUniform1f(shader.getUniformLocation("strip"), plan[2])
            GLES20.glUniform1f(shader.getUniformLocation("yaw"), plan[3])
            GLES20.glUniform1f(shader.getUniformLocation("pitch"), plan[4])
            GLES20.glUniform2f(shader.getUniformLocation("reach"), plan[5], plan[6])
            GLES20.glUniform1f(shader.getUniformLocation("first"), plan[7])
            GLES20.glUniform1f(shader.getUniformLocation("second"), plan[8])
            shader.setVertexAttribArray("pos", 2, CORNERS)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            egl.swapBuffers(frame.timestampNs)
        }

        /** The surface that is drawn onto, made again whenever its shape changes. */
        private fun readyFor(w: Int, h: Int): EglBase {
            val made = egl ?: EglBase.create(EglUtils.getRootEglBaseContext(), EglBase.CONFIG_RECORDABLE).also { egl = it }
            if (surface == null || w != width || h != height) {
                made.releaseSurface()
                surface?.release()
                frames.setTextureSize(w, h)
                surface = Surface(frames.surfaceTexture).also { made.createSurface(it) }
                width = w
                height = h
            }
            made.makeCurrent()
            if (shader == null) shader = GlShader(VERTEX, FRAGMENT)
            return made
        }

        private fun release() {
            runCatching { egl?.makeCurrent(); shader?.release() }
            runCatching { egl?.release() }
            surface?.release()
            shader = null
            egl = null
            surface = null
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
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES tex;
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
