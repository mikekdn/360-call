package app.x6call

import android.content.Context
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Sends video (and optionally the phone's microphone) to the media server over WebRTC.
 *
 * Video does not come from a phone camera: [createInputSurface] returns a Surface, and whatever is
 * drawn onto it becomes the outgoing video. The Insta360 SDK draws the stitched 360 picture there.
 *
 * Signalling uses WHIP: one HTTP POST carries the offer and returns the answer.
 */
class WhipPublisher(context: Context, private val log: (String) -> Unit) {

    enum class State { CONNECTED, DISCONNECTED, FAILED }

    /** Called on a WebRTC thread whenever the connection to the server changes. */
    var onStateChange: ((State) -> Unit)? = null

    /** Frames drawn onto the input surface so far; shows whether the camera side is feeding it. */
    val framesReceived: Int get() = frameCount.get()

    /** While true, viewers hear silence from this phone. Can be set before or during a call. */
    var microphoneMuted = false
        set(value) {
            field = value
            audioTrack?.setEnabled(!value)
        }

    /** While true, viewers get a black picture; the camera keeps running. */
    var videoPaused = false
        set(value) {
            field = value
            videoTrack?.setEnabled(!value)
        }

    /** Lets on-screen views draw this sender's frames without copying them. */
    val eglContext: EglBase.Context get() = eglBase.eglBaseContext

    private var localSink: VideoSink? = null

    /** One incoming link to another person in the call; see [listen]. */
    private class Listener(val onVideo: (Boolean) -> Unit) {
        var peer: PeerConnection? = null
        var sessionUrl: String? = null

        @Volatile
        var videoShown = false
    }

    private val listeners = mutableSetOf<Listener>()

    private val eglBase: EglBase = EglBase.create()
    internal val factory: PeerConnectionFactory

    /** Sees every full-size frame before it is sent; called on a WebRTC thread. Used by [SharpView]. */
    @Volatile
    internal var frameTap: ((org.webrtc.VideoFrame) -> Unit)? = null

    /** Run when the call's links are closed, before anything they depend on goes. */
    internal val onStop = mutableListOf<() -> Unit>()

    private var videoSender: org.webrtc.RtpSender? = null
    private val frameCount = AtomicInteger()

    private var textureHelper: SurfaceTextureHelper? = null
    private var inputSurface: Surface? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var peer: PeerConnection? = null
    private var sessionUrl: String? = null

    init {
        ensureInitialized(context.applicationContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
    }

    /** Creates the Surface the outgoing video is read from. Call once, before [start]. */
    fun createInputSurface(width: Int, height: Int): Surface {
        check(textureHelper == null) { "input surface already created" }
        val source = factory.createVideoSource(false)
        val helper = SurfaceTextureHelper.create("StitchedVideo", eglBase.eglBaseContext)
        helper.setTextureSize(width, height)
        helper.startListening { frame ->
            frameCount.incrementAndGet()
            frameTap?.invoke(frame)
            source.capturerObserver.onFrameCaptured(frame)
        }
        source.capturerObserver.onCapturerStarted(true)

        textureHelper = helper
        videoSource = source
        videoTrack = factory.createVideoTrack("video", source).also { it.setEnabled(!videoPaused) }
        return Surface(helper.surfaceTexture).also { inputSurface = it }
    }

    /** Also shows the outgoing picture on [sink]. Call after [createInputSurface]. */
    fun showLocalVideoOn(sink: VideoSink) {
        localSink?.let { videoTrack?.removeSink(it) }
        localSink = sink
        videoTrack?.addSink(sink)
    }

    /** Connects to the server and starts sending. [whipUrl] looks like http://host:8889/room/whip. */
    suspend fun start(whipUrl: String, maxBitrateBps: Int, withAudio: Boolean): Result<Unit> = runCatching {
        check(peer == null) { "already started" }
        val track = checkNotNull(videoTrack) { "createInputSurface was not called" }

        val gatheringDone = CompletableDeferred<Unit>()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gatheringDone.complete(Unit)
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                log("WebRTC connection: $state")
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> onStateChange?.invoke(State.CONNECTED)
                    PeerConnection.IceConnectionState.DISCONNECTED -> onStateChange?.invoke(State.DISCONNECTED)
                    PeerConnection.IceConnectionState.FAILED -> onStateChange?.invoke(State.FAILED)
                    else -> Unit
                }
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
        val videoTransceiver = pc.addTransceiver(track, sendOnly)
        preferH264(videoTransceiver)

        if (withAudio) {
            val source = factory.createAudioSource(MediaConstraints())
            audioSource = source
            audioTrack = factory.createAudioTrack("mic", source).also {
                it.setEnabled(!microphoneMuted)
                pc.addTransceiver(it, sendOnly)
            }
        }

        val offer = pc.createOfferAwait()
        pc.setLocalAwait(offer)
        // WHIP sends one complete offer, so wait for the network candidates to be collected first.
        withTimeoutOrNull(ICE_GATHERING_TIMEOUT_MS) { gatheringDone.await() }

        val (session, answer) = postOffer(whipUrl, pc.localDescription.description)
        sessionUrl = session
        pc.setRemoteAwait(SessionDescription(SessionDescription.Type.ANSWER, answer))

        // A 360 picture is unusable when shrunk, so under pressure drop frame rate, not resolution.
        val sender = videoTransceiver.sender
        videoSender = sender
        val parameters = sender.parameters
        parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        parameters.encodings.forEach { it.maxBitrateBps = maxBitrateBps }
        sender.parameters = parameters
    }.onFailure { stop() }

    /**
     * Plays and shows one other person in the call. Each person publishes their microphone, and
     * their camera if they share it, to a place of their own on the media server ([whepUrl], like
     * http://host:8889/room-p1/whep). Nobody may be there yet and people come and go, so this
     * keeps asking until it is cancelled. Sound is played by WebRTC itself; the picture goes to
     * [sink], and [onVideo] is called on a WebRTC thread when a picture starts or stops.
     * Run one of these per place, each in its own coroutine on the main thread.
     */
    suspend fun listen(
        whepUrl: String,
        sink: VideoSink,
        /** Called on the main thread when someone takes this place or leaves it, camera or not. */
        onPresent: (Boolean) -> Unit = {},
        onVideo: (Boolean) -> Unit,
    ) {
        val listener = Listener(onVideo)
        listeners += listener
        try {
            while (true) {
                val gatheringDone = CompletableDeferred<Unit>()
                val ended = CompletableDeferred<Unit>()
                val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
                val config = PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                }
                val pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                        if (state == PeerConnection.IceGatheringState.COMPLETE) gatheringDone.complete(Unit)
                    }

                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                        when (state) {
                            // A short gap is not the end: see the wait below.
                            PeerConnection.IceConnectionState.DISCONNECTED -> interrupted.set(true)
                            PeerConnection.IceConnectionState.CONNECTED,
                            PeerConnection.IceConnectionState.COMPLETED -> interrupted.set(false)
                            PeerConnection.IceConnectionState.FAILED,
                            PeerConnection.IceConnectionState.CLOSED -> ended.complete(Unit)
                            else -> Unit
                        }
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
                listener.peer = pc

                // A picture arrives only if the person shares their camera.
                val receiveOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
                pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, receiveOnly)
                val videoIn = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, receiveOnly)
                (videoIn.receiver.track() as? VideoTrack)?.addSink { frame ->
                    // A last frame can still arrive while this link is being closed; it must not
                    // announce a picture that is already gone.
                    if (listener.peer !== pc) return@addSink
                    if (!listener.videoShown) {
                        listener.videoShown = true
                        onVideo(true)
                    }
                    sink.onFrame(frame)
                }
                pc.setLocalAwait(pc.createOfferAwait())
                withTimeoutOrNull(ICE_GATHERING_TIMEOUT_MS) { gatheringDone.await() }

                // A refusal here normally just means that nobody is in this place at the moment.
                val reply = runCatching { postOffer(whepUrl, pc.localDescription.description) }.getOrNull()
                if (reply != null && listener.peer === pc) {
                    listener.sessionUrl = reply.first
                    pc.setRemoteAwait(SessionDescription(SessionDescription.Type.ANSWER, reply.second))
                    log("Someone joined the call")
                    onPresent(true)
                    try {
                        // Stay with this person through a short gap in the connection (a weak
                        // signal, a hop between Wi-Fi and mobile data); only a gap that lasts, or
                        // a link that is plainly over, counts as them having left.
                        var gapMs = 0L
                        while (!ended.isCompleted && gapMs < LISTEN_GAP_ALLOWED_MS) {
                            delay(LISTEN_GAP_CHECK_MS)
                            gapMs = if (interrupted.get()) gapMs + LISTEN_GAP_CHECK_MS else 0L
                        }
                    } finally {
                        onPresent(false)
                    }
                    log("Someone left the call")
                }
                close(listener)
                delay(LISTEN_RETRY_MS)
            }
        } finally {
            close(listener)
            listeners -= listener
        }
    }

    /** Safe to call more than once. */
    private fun close(listener: Listener) {
        listener.sessionUrl?.let { url -> Thread { runCatching { delete(url) } }.start() }
        listener.sessionUrl = null
        listener.peer?.dispose()
        listener.peer = null
        if (listener.videoShown) {
            listener.videoShown = false
            listener.onVideo(false)
        }
    }

    /** Ends the call. The input surface stays usable for another [start]. */
    // Viewers who connect straight to this phone, with no media server between (see DirectCam):
    // each brings its own offer, and is sent the same picture and microphone.
    private val directViewers = java.util.concurrent.ConcurrentHashMap<Int, PeerConnection>()
    private val nextViewer = AtomicInteger(1)

    /** How many direct viewers are connected or connecting. */
    val directViewerCount: Int get() = directViewers.size

    /**
     * Answers a direct viewer's [offer] (it asks to receive a picture and sound). Returns the
     * viewer's number, for [dropViewer], and the answer to send back.
     */
    suspend fun answerViewer(offer: String, maxBitrateBps: Int, withAudio: Boolean): Pair<Int, String> {
        val track = checkNotNull(videoTrack) { "createInputSurface was not called" }
        val id = nextViewer.getAndIncrement()
        val gatheringDone = CompletableDeferred<Unit>()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gatheringDone.complete(Unit)
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                log("Direct viewer $id: $state")
                if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.CLOSED) {
                    // Not on this (WebRTC's own) thread: a link cannot be torn down from inside its own call.
                    Thread { dropViewer(id) }.start()
                }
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
        directViewers[id] = pc
        try {
            pc.setRemoteAwait(SessionDescription(SessionDescription.Type.OFFER, offer))
            if (withAudio && audioTrack == null) {
                val source = factory.createAudioSource(MediaConstraints())
                audioSource = source
                audioTrack = factory.createAudioTrack("mic", source).also { it.setEnabled(!microphoneMuted) }
            }
            // The offer has a line for the picture and one for the sound; each is answered by sending.
            for (transceiver in pc.transceivers) {
                val sending = when (transceiver.mediaType) {
                    MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO -> track
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO -> audioTrack
                    else -> null
                } ?: continue
                transceiver.direction = RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
                transceiver.sender.setTrack(sending, false)
            }
            pc.setLocalAwait(pc.createAnswerAwait())
            withTimeoutOrNull(ICE_GATHERING_TIMEOUT_MS) { gatheringDone.await() }
            pc.senders.firstOrNull { it.track()?.kind() == "video" }?.let { sender ->
                val parameters = sender.parameters
                parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                parameters.encodings.forEach { it.maxBitrateBps = maxBitrateBps }
                sender.parameters = parameters
            }
            return id to pc.localDescription.description
        } catch (problem: Throwable) {
            dropViewer(id)
            throw problem
        }
    }

    fun dropViewer(id: Int) {
        directViewers.remove(id)?.let { pc -> runCatching { pc.dispose() } }
    }

    fun stop() {
        directViewers.keys.toList().forEach { dropViewer(it) }
        // Listening coroutines wind down a moment after they are cancelled; their links must be
        // gone before anything they depend on is.
        listeners.toList().forEach { close(it) }
        onStop.toList().forEach { it() }
        videoSender = null
        sessionUrl?.let { url ->
            // Tell the server the session is over; if this fails the server times it out itself.
            Thread { runCatching { delete(url) } }.start()
        }
        sessionUrl = null
        peer?.dispose()
        peer = null
        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null
    }

    /**
     * Sends the 360 picture no larger than this, however large it is drawn. Used to fit the
     * picture to what the connection can carry. Can be changed during a call.
     */
    fun limitVideoSize(width: Int, height: Int) {
        videoSource?.adaptOutputFormat(width, height, MAX_FRAME_RATE)
    }

    /** Caps the data rate of the 360 picture. Can be changed during a call. */
    fun limitVideoBitrate(maxBitrateBps: Int) {
        val sender = videoSender ?: return
        runCatching {
            val parameters = sender.parameters
            parameters.encodings.forEach { it.maxBitrateBps = maxBitrateBps }
            sender.parameters = parameters
        }
    }

    /** What the connection can carry just now, in bits a second, as WebRTC measures it; null if unknown. */
    suspend fun availableBitrate(): Double? = suspendCancellableCoroutine { continuation ->
        val pc = peer
        if (pc == null) {
            continuation.resume(null)
        } else {
            pc.getStats { report ->
                val measured = report.statsMap.values
                    .filter { it.type == "candidate-pair" }
                    .mapNotNull { (it.members["availableOutgoingBitrate"] as? Number)?.toDouble() }
                    .maxOrNull()
                if (continuation.isActive) continuation.resume(measured)
            }
        }
    }

    /** Frees everything. The object cannot be used afterwards. */
    fun release() {
        stop()
        textureHelper?.stopListening()
        localSink?.let { videoTrack?.removeSink(it) }
        localSink = null
        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null
        inputSurface?.release()
        inputSurface = null
        textureHelper?.dispose()
        textureHelper = null
        factory.dispose()
        eglBase.release()
    }

    /** H.264 is hardware-encoded on phones and plays in every browser, including Safari. */
    internal fun preferH264(transceiver: RtpTransceiver) {
        runCatching {
            val codecs = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            val (h264, others) = codecs.partition { it.name.equals("H264", ignoreCase = true) }
            if (h264.isNotEmpty()) transceiver.setCodecPreferences(h264 + others)
        }.onFailure { log("Could not prefer H.264: ${it.message}") }
    }

    /** Sends an offer; returns the server's address for this session (if given) and its answer. */
    internal suspend fun postOffer(whipUrl: String, offerSdp: String): Pair<String?, String> = withContext(Dispatchers.IO) {
        val connection = URL(whipUrl).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/sdp")
            CallKey.sign(connection)
            connection.outputStream.use { it.write(offerSdp.toByteArray()) }

            val status = connection.responseCode
            if (status !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().take(200)
                error("media server answered $status $detail".trim())
            }
            val session = connection.getHeaderField("Location")?.let { URL(URL(whipUrl), it).toString() }
            session to connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    internal fun delete(url: String) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "DELETE"
            CallKey.sign(connection)
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    internal companion object {
        const val MAX_FRAME_RATE = 30
        const val ICE_GATHERING_TIMEOUT_MS = 3000L
        const val HTTP_TIMEOUT_MS = 5000
        const val LISTEN_RETRY_MS = 2000L
        /** How long another person's link may be interrupted before they count as gone. */
        const val LISTEN_GAP_ALLOWED_MS = 6000L
        const val LISTEN_GAP_CHECK_MS = 500L

        @Volatile
        private var initialized = false

        fun ensureInitialized(context: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
                )
                initialized = true
            }
        }
    }
}

// The WebRTC library reports results through callbacks; these wrap them as suspending calls.

private open class SdpResult(private val done: (Result<SessionDescription?>) -> Unit) : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = done(Result.success(description))
    override fun onSetSuccess() = done(Result.success(null))
    override fun onCreateFailure(error: String?) = done(Result.failure(IllegalStateException(error ?: "createOffer failed")))
    override fun onSetFailure(error: String?) = done(Result.failure(IllegalStateException(error ?: "setDescription failed")))
}

internal suspend fun PeerConnection.createAnswerAwait(): SessionDescription =
    suspendCancellableCoroutine<Result<SessionDescription?>> { continuation ->
        createAnswer(SdpResult { continuation.resume(it) }, MediaConstraints())
    }.getOrThrow() ?: error("createAnswer returned nothing")

internal suspend fun PeerConnection.createOfferAwait(): SessionDescription =
    suspendCancellableCoroutine<Result<SessionDescription?>> { continuation ->
        createOffer(SdpResult { continuation.resume(it) }, MediaConstraints())
    }.getOrThrow() ?: error("createOffer returned nothing")

internal suspend fun PeerConnection.setLocalAwait(description: SessionDescription) {
    suspendCancellableCoroutine<Result<SessionDescription?>> { continuation ->
        setLocalDescription(SdpResult { continuation.resume(it) }, description)
    }.getOrThrow()
}

internal suspend fun PeerConnection.setRemoteAwait(description: SessionDescription) {
    suspendCancellableCoroutine<Result<SessionDescription?>> { continuation ->
        setRemoteDescription(SdpResult { continuation.resume(it) }, description)
    }.getOrThrow()
}
