package app.x6call

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.GlShader
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * The sharp picture of the part of the 360 view that is being looked at.
 *
 * A whole 360 picture is mostly never looked at, so it is sent small, which is enough for turning
 * the view without waiting. This adds a second, ordinary flat video of just the part on screen,
 * cut from the full-size 360 picture on this phone, which viewers lay over the small one. Everyone
 * in a room looks the same way (the relay in server/serve-viewer.js keeps the direction), so one
 * sharp picture serves every viewer.
 *
 * Each frame carries where it was taken as a row of light and dark blocks along its top edge, so
 * that a viewer can place it exactly even while the view is turning: 12 blocks for the direction
 * left-right, 11 for up-down, 7 for how wide it reaches, and two check blocks. The page reads them
 * back (viewer/index.html, readSharp); the two must agree.
 *
 * Make one per call, on the main thread, after the sender has started; then [run] it.
 */
class SharpView(private val publisher: WhipPublisher, private val log: (String) -> Unit) {

    /** Where the room is looking and how much every viewer's screen sees of it. */
    private class Look(val yaw: Double, val pitch: Double, val tanH: Double, val tanV: Double)

    @Volatile
    private var look: Look? = null // null while nobody is watching

    @Volatile
    private var aimedAt = 0L

    /**
     * This phone has turned the view itself (by hand, or following movement): the sharp picture
     * goes there at once, without waiting for the direction to come back from the server, whose
     * older word on it is passed over for a moment.
     */
    fun aim(yaw: Double, pitch: Double) {
        aimedAt = android.os.SystemClock.elapsedRealtime()
        look = look?.let { Look(yaw, pitch, it.tanH, it.tanV) }
    }

    @Volatile
    private var closed = false

    @Volatile
    private var peer: PeerConnection? = null
    private var sessionUrl: String? = null

    private val drawing = AtomicBoolean(false)
    private val thread = HandlerThread("SharpView").apply { start() }
    private val handler = Handler(thread.looper)
    private val source = publisher.factory.createVideoSource(false)
    private val track = publisher.factory.createVideoTrack("sharp", source)

    // Used on the drawing thread only.
    private var helper: SurfaceTextureHelper? = null
    private var surface: Surface? = null
    private var egl: EglBase? = null
    private var shader: GlShader? = null
    private var width = 0
    private var height = 0
    private var complained = false

    private val closer: () -> Unit = { close() }

    init {
        source.capturerObserver.onCapturerStarted(true)
        publisher.onStop += closer
        publisher.frameTap = ::onFrame
    }

    /**
     * Follows where the room is looking ([looksUrl], the room's chat address) and sends the sharp
     * picture to [whipUrl] while anyone is watching. Runs until cancelled. [onSending] is told,
     * on the main thread, when the sharp picture starts and stops going out.
     */
    suspend fun run(looksUrl: String, whipUrl: String, onSending: (Boolean) -> Unit) = coroutineScope {
        launch { keepSending(whipUrl, onSending) }
        var version = 0L
        while (true) {
            val state = runCatching { withContext(Dispatchers.IO) { readLooks("$looksUrl?looks=$version") } }.getOrNull()
            if (closed) return@coroutineScope
            if (state == null) {
                delay(RETRY_MS)
                continue
            }
            version = state.optLong("version", version)
            look = if (state.optInt("viewers") > 0) {
                val mine = look?.takeIf { android.os.SystemClock.elapsedRealtime() - aimedAt < AIM_HOLDS_MS }
                Look(
                    mine?.yaw ?: state.optDouble("yaw", 0.0), mine?.pitch ?: state.optDouble("pitch", 0.0),
                    state.optDouble("tanH", 1.0), state.optDouble("tanV", 1.0),
                )
            } else {
                null
            }
        }
    }

    private suspend fun keepSending(whipUrl: String, onSending: (Boolean) -> Unit) {
        try {
            while (!closed) {
                if (look == null) {
                    delay(IDLE_CHECK_MS)
                    continue
                }
                val failed = CompletableDeferred<Unit>()
                val opened = runCatching { open(whipUrl) { failed.complete(Unit) } }
                if (closed) return
                if (opened.isSuccess) {
                    log("Sharp view: sending the part being looked at")
                    onSending(true)
                    // Until the link fails, or nobody has been watching for a little while.
                    var idleChecks = 0
                    while (!failed.isCompleted && idleChecks < IDLE_CHECKS_BEFORE_STOP) {
                        delay(IDLE_CHECK_MS)
                        idleChecks = if (look == null) idleChecks + 1 else 0
                    }
                    log("Sharp view: stopped" + if (failed.isCompleted) " (its link dropped)" else " (nobody is watching)")
                } else {
                    log("Sharp view: could not start (${opened.exceptionOrNull()?.message})")
                }
                onSending(false)
                closePeer()
                delay(RETRY_MS)
            }
        } finally {
            if (!closed) {
                onSending(false)
                closePeer()
            }
        }
    }

    private suspend fun open(whipUrl: String, onFailed: () -> Unit) {
        val gatheringDone = CompletableDeferred<Unit>()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = publisher.factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gatheringDone.complete(Unit)
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED) onFailed()
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceCandidate(candidate: IceCandidate) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
        }) ?: error("could not create the WebRTC connection")
        peer = pc

        val sendOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
        val transceiver = pc.addTransceiver(track, sendOnly)
        publisher.preferH264(transceiver)

        pc.setLocalAwait(pc.createOfferAwait())
        withTimeoutOrNull(WhipPublisher.ICE_GATHERING_TIMEOUT_MS) { gatheringDone.await() }
        val (session, answer) = publisher.postOffer(whipUrl, pc.localDescription.description)
        if (closed || peer !== pc) error("closed meanwhile")
        sessionUrl = session
        pc.setRemoteAwait(SessionDescription(SessionDescription.Type.ANSWER, answer))

        // Unlike the 360 picture, this one may shrink on a weak connection: WebRTC does that itself.
        val sender = transceiver.sender
        val parameters = sender.parameters
        parameters.encodings.forEach { it.maxBitrateBps = MAX_BITRATE_BPS }
        sender.parameters = parameters
    }

    private fun closePeer() {
        sessionUrl?.let { url -> Thread { runCatching { publisher.delete(url) } }.start() }
        sessionUrl = null
        peer?.dispose()
        peer = null
    }

    /** Called on the sender's WebRTC thread with each full-size frame. */
    private fun onFrame(frame: VideoFrame) {
        if (closed || look == null || peer == null) return
        // The frame is held until it has been drawn, which also holds the camera back to the
        // speed this can keep up with; a frame that arrives while one is being drawn is skipped.
        if (!drawing.compareAndSet(false, true)) return
        frame.retain()
        val posted = handler.post {
            try {
                if (!closed) draw(frame)
            } catch (problem: Throwable) {
                if (!complained) {
                    complained = true
                    log("Sharp view: drawing failed (${problem.message})")
                }
            } finally {
                frame.release()
                drawing.set(false)
            }
        }
        if (!posted) {
            frame.release()
            drawing.set(false)
        }
    }

    private fun draw(frame: VideoFrame) {
        val look = look ?: return
        val buffer = frame.buffer as? VideoFrame.TextureBuffer ?: return
        if (buffer.type != VideoFrame.TextureBuffer.Type.OES) return

        // Shaped like the screens watching: wide, tall, or square when there are both kinds.
        val shape = look.tanH / look.tanV.coerceAtLeast(0.01)
        val (w, h) = when {
            shape > 1.3 -> LONG_SIDE to SHORT_SIDE
            shape < 0.77 -> SHORT_SIDE to LONG_SIDE
            else -> SQUARE_SIDE to SQUARE_SIDE
        }
        ensureDrawingSurface(w, h)
        val egl = egl ?: return
        val shader = shader ?: return
        egl.makeCurrent()

        // Everything is rounded to what the marker can carry, and drawn with the rounded values,
        // so that the viewer places the picture exactly where it was taken.
        val strip = h / STRIP_DIVISOR
        val pictureHeight = h - strip
        val wanted = MARGIN * max(look.tanH, look.tanV * w / pictureHeight)
        val fovSteps = (ceil(Math.toDegrees(2 * atan(wanted))).toInt() - FOV_FIRST).coerceIn(0, 127)
        val tanX = tan(Math.toRadians((fovSteps + FOV_FIRST) / 2.0))
        val tanY = tanX * pictureHeight / w
        val turn = (look.yaw + PI) / (2 * PI)
        val yawSteps = (((turn - floor(turn)) * 4096).roundToInt()) % 4096
        val yaw = yawSteps / 4096.0 * 2 * PI - PI
        val pitchSteps = ((look.pitch + PI / 2) / PI * 2047).roundToInt().coerceIn(0, 2047)
        val pitch = pitchSteps / 2047.0 * PI - PI / 2

        // The 32 blocks, first block in the top bit: direction, height, width, two check blocks.
        var blocks = (yawSteps.toLong() shl 20) or (pitchSteps.toLong() shl 9) or (fovSteps.toLong() shl 2)
        val yawCheck = 1 xor (java.lang.Long.bitCount((blocks shr 20) and 0xFFF) and 1)
        val restCheck = 1 xor (java.lang.Long.bitCount((blocks shr 2) and 0x3FFFF) and 1)
        blocks = blocks or (yawCheck.toLong() shl 1) or restCheck.toLong()

        GLES20.glViewport(0, 0, w, h)
        shader.useProgram()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, buffer.textureId)
        GLES20.glUniform1i(shader.getUniformLocation("tex"), 0)
        GLES20.glUniformMatrix4fv(
            shader.getUniformLocation("texMatrix"), 1, false,
            RendererCommon.convertMatrixFromAndroidGraphicsMatrix(buffer.transformMatrix), 0,
        )
        GLES20.glUniform2f(shader.getUniformLocation("size"), w.toFloat(), h.toFloat())
        GLES20.glUniform1f(shader.getUniformLocation("strip"), strip.toFloat())
        GLES20.glUniform1f(shader.getUniformLocation("yaw"), yaw.toFloat())
        GLES20.glUniform1f(shader.getUniformLocation("pitch"), pitch.toFloat())
        GLES20.glUniform2f(shader.getUniformLocation("reach"), tanX.toFloat(), tanY.toFloat())
        GLES20.glUniform1f(shader.getUniformLocation("blocksA"), ((blocks shr 16) and 0xFFFF).toFloat())
        GLES20.glUniform1f(shader.getUniformLocation("blocksB"), (blocks and 0xFFFF).toFloat())
        shader.setVertexAttribArray("pos", 2, CORNERS)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        egl.swapBuffers(frame.timestampNs)
    }

    /** Makes the surface the sharp picture is drawn onto, again whenever its shape changes. */
    private fun ensureDrawingSurface(w: Int, h: Int) {
        if (egl != null && w == width && h == height) return
        releaseDrawingSurface()
        width = w
        height = h
        // What is drawn onto this surface comes out as video frames, the same way the 360 picture does.
        val made = SurfaceTextureHelper.create("SharpViewFrames", publisher.eglContext)
        made.setTextureSize(w, h)
        made.startListening { drawn -> source.capturerObserver.onFrameCaptured(drawn) }
        helper = made
        val target = Surface(made.surfaceTexture)
        surface = target
        val context = EglBase.create(publisher.eglContext, EglBase.CONFIG_RECORDABLE)
        context.createSurface(target)
        context.makeCurrent()
        egl = context
        shader = GlShader(VERTEX, FRAGMENT)
    }

    private fun releaseDrawingSurface() {
        egl?.let { context ->
            runCatching {
                context.makeCurrent()
                shader?.release()
            }
            runCatching { context.release() }
        }
        shader = null
        egl = null
        helper?.let {
            it.stopListening()
            it.dispose()
        }
        helper = null
        surface?.release()
        surface = null
    }

    /** Stops and frees everything; called when the call's links are closed. Main thread. */
    private fun close() {
        if (closed) return
        closed = true
        look = null
        publisher.frameTap = null
        publisher.onStop -= closer
        // The drawing surface goes on its own thread, and has to be gone before what it feeds.
        val released = CountDownLatch(1)
        val posted = handler.post {
            runCatching { releaseDrawingSurface() }
            released.countDown()
        }
        if (posted) released.await(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS)
        thread.quitSafely()
        closePeer()
        track.dispose()
        source.dispose()
    }

    private fun readLooks(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = LOOKS_TIMEOUT_MS
            CallKey.sign(connection)
            if (connection.responseCode != HttpURLConnection.HTTP_OK) error("relay answered ${connection.responseCode}")
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val AIM_HOLDS_MS = 1500L // after this phone turned the view, the server's direction waits this long
        // 16:9 one way or the other, or square. Heights divide by STRIP_DIVISOR.
        const val LONG_SIDE = 1280
        const val SHORT_SIDE = 720
        const val SQUARE_SIDE = 1040
        /** The marker strip is this share of the frame's height; the page uses the same (MARK_STRIP). */
        const val STRIP_DIVISOR = 40
        /** The picture reaches this much past the edge of the screens, so a turn is not met by blur at once. */
        const val MARGIN = 1.2
        const val FOV_FIRST = 20 // degrees; the marker's 7 blocks count up from here
        const val MAX_BITRATE_BPS = 3_000_000
        const val RETRY_MS = 2000L
        const val IDLE_CHECK_MS = 500L
        const val IDLE_CHECKS_BEFORE_STOP = 10
        const val CLOSE_WAIT_MS = 2000L
        const val CONNECT_TIMEOUT_MS = 5000
        const val LOOKS_TIMEOUT_MS = 20_000 // the relay holds the request for up to 10 s

        val CORNERS: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

        const val VERTEX = """
            attribute vec2 pos;
            void main() { gl_Position = vec4(pos, 0.0, 1.0); }
        """

        // For each pixel: which way it looks from the middle of the 360 picture, then the matching
        // spot in that picture (360 degrees wide, 180 tall). The turning is the same as in the page.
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
            uniform float blocksA;
            uniform float blocksB;
            const float PI = 3.141592653589793;
            float block(float word, float index) { return mod(floor(word / pow(2.0, 15.0 - index) + 0.0001), 2.0); }
            void main() {
              if (size.y - gl_FragCoord.y < strip) {
                float index = floor(gl_FragCoord.x / size.x * 32.0);
                float lit = index < 16.0 ? block(blocksA, index) : block(blocksB, index - 16.0);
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
