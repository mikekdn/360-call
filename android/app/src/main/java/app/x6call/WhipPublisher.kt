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
import org.webrtc.RtpSender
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

    /** While true, the other people in the call are not played on this phone. */
    var soundOff = false
        set(value) {
            field = value
            listeners.toList().forEach { listener -> runCatching { hush(listener.peer) } }
        }

    /** Turns the sound that arrives over [pc] on or off, as [soundOff] says. */
    private fun hush(pc: PeerConnection?) {
        pc?.transceivers?.forEach { link ->
            if (link.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) link.receiver?.track()?.setEnabled(!soundOff)
        }
    }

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

        var soundSender: RtpSender? = null
        if (withAudio) {
            val source = factory.createAudioSource(MediaConstraints())
            audioSource = source
            audioTrack = factory.createAudioTrack("mic", source).also {
                it.setEnabled(!microphoneMuted)
                soundSender = pc.addTransceiver(it, sendOnly).sender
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
        // Sound first: when the connection is short, the picture gives way and the talking goes on.
        rankSender(sender, sound = false)
        soundSender?.let { rankSender(it, sound = true) }
        Unit
    }.onFailure { stop() }

    // -----------------------------------------------------------------------------------------
    // Sound only on a poor connection. While a tenth or more of what arrives from the other
    // people is being lost, their video is no longer asked for: each link is made again for
    // sound alone. Video is tried again once the sound has been clean and a wait has passed; the
    // wait doubles, up to a few minutes, each time video has to be given up again soon after.
    // -----------------------------------------------------------------------------------------
    /** True while only the other people's sound is being taken. */
    @Volatile
    var soundOnly = false
        private set
    private var soundOnlySince = 0L
    private var videoBackAt = 0L
    private var videoWaitMs = VIDEO_WAIT_FIRST_MS

    private fun setSoundOnly(on: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (on) {
            // Given up again soon after video came back: wait longer before the next try.
            videoWaitMs = if (videoBackAt != 0L && now - videoBackAt < 60_000) minOf(videoWaitMs * 2, VIDEO_WAIT_MAX_MS) else VIDEO_WAIT_FIRST_MS
            soundOnlySince = now
        } else videoBackAt = now
        soundOnly = on // every listener sees this within a moment and makes its link again
        log(if (on) "Poor connection: taking sound only" else "Asking for video again")
    }

    /** The person asked for video back now, whatever the connection was like. */
    fun tryVideoAgain() {
        if (!soundOnly) return
        setSoundOnly(false)
        videoBackAt = 0L
        videoWaitMs = VIDEO_WAIT_FIRST_MS
    }

    /**
     * Watches what arrives from the other people for as long as it runs, and switches [soundOnly]
     * on and off. [onChange] is told on the calling thread each time it changes, also when
     * [tryVideoAgain] changed it. Run next to the [listen] calls, on the main thread.
     */
    suspend fun watchQuality(onChange: (Boolean) -> Unit) {
        var before = mapOf<String, Pair<Long, Long>>() // link and stream -> lost, arrived
        var poor = 0
        var fine = 0
        var told = soundOnly
        try {
            while (true) {
                delay(QUALITY_EVERY_MS)
                if (told != soundOnly) { told = soundOnly; poor = 0; fine = 0; before = emptyMap(); onChange(told) }
                val links = listeners.filter { it.sessionUrl != null }
                val now = mutableMapOf<String, Pair<Long, Long>>()
                var soundLost = 0L; var soundGot = 0L; var videoLost = 0L; var videoGot = 0L
                for (link in links) {
                    // Asked for afresh each time round: the wait for one link's answer lets the
                    // others be closed meanwhile, and asking a closed link crashes the app.
                    val pc = link.peer?.takeIf { link.sessionUrl != null } ?: continue
                    for ((id, kind, counts) in arriving(pc)) {
                        val key = "${System.identityHashCode(pc)} $id"
                        now[key] = counts
                        val was = before[key] ?: continue
                        val lost = (counts.first - was.first).coerceAtLeast(0)
                        val got = (counts.second - was.second).coerceAtLeast(0)
                        if (kind == "audio") { soundLost += lost; soundGot += got } else { videoLost += lost; videoGot += got }
                    }
                }
                before = now
                val share = { lost: Long, got: Long -> if (lost + got >= 20) lost.toDouble() / (lost + got) else null }
                val sinceGivenUp = android.os.SystemClock.elapsedRealtime() - soundOnlySince
                if (!soundOnly) {
                    val all = share(soundLost + videoLost, soundGot + videoGot)
                    // (Only worth doing while video is arriving at all.)
                    poor = if (all != null && all >= LOSS_TOO_MUCH && videoLost + videoGot > 0) poor + 1 else 0
                    if (poor >= TICKS_TO_DECIDE) setSoundOnly(true)
                } else {
                    val sound = share(soundLost, soundGot)
                    fine = if (sound == null) fine else if (sound <= LOSS_FINE) fine + 1 else 0
                    // (With nobody left to listen to there is nothing to judge by, so video is asked for again.)
                    if ((fine >= TICKS_TO_DECIDE || links.isEmpty()) && sinceGivenUp >= videoWaitMs) setSoundOnly(false)
                }
            }
        } finally {
            soundOnly = false
            if (told) onChange(false)
        }
    }

    /** What has arrived on [pc] so far and what was lost on the way: stream, kind, (lost, arrived). */
    private suspend fun arriving(pc: PeerConnection): List<Triple<String, String, Pair<Long, Long>>> =
        withTimeoutOrNull(1000) {
            suspendCancellableCoroutine { continuation ->
                // (A link closed in the meantime may never answer: hence the time limit.)
                runCatching {
                    pc.getStats { report ->
                        val found = report.statsMap.values.filter { it.type == "inbound-rtp" }.mapNotNull { stat ->
                            val kind = stat.members["kind"] as? String ?: return@mapNotNull null
                            val lost = (stat.members["packetsLost"] as? Number)?.toLong() ?: 0L
                            val got = (stat.members["packetsReceived"] as? Number)?.toLong() ?: 0L
                            Triple(stat.id, kind, lost to got)
                        }
                        if (continuation.isActive) continuation.resume(found)
                    }
                }.onFailure { if (continuation.isActive) continuation.resume(emptyList()) }
            }
        } ?: emptyList()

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
        var present = false
        try {
            while (true) {
                val onlySound = soundOnly // this link is made for sound alone, or with their picture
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
                hush(pc)
                val videoIn = if (onlySound) null else pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, receiveOnly)
                (videoIn?.receiver?.track() as? VideoTrack)?.addSink { frame ->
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
                    if (!present) {
                        present = true
                        log("Someone joined the call")
                        onPresent(true)
                    }
                    // Stay with this person through a short gap in the connection (a weak
                    // signal, a hop between Wi-Fi and mobile data); only a gap that lasts, or
                    // a link that is plainly over, counts as them having left. A change between
                    // sound only and sound with picture ends this link too, to make it again.
                    var gapMs = 0L
                    while (!ended.isCompleted && gapMs < LISTEN_GAP_ALLOWED_MS && soundOnly == onlySound) {
                        delay(LISTEN_GAP_CHECK_MS)
                        gapMs = if (interrupted.get()) gapMs + LISTEN_GAP_CHECK_MS else 0L
                    }
                }
                val remaking = present && soundOnly != onlySound // the same person, linked again at once
                if (present && !remaking) {
                    present = false
                    onPresent(false)
                    log("Someone left the call")
                }
                close(listener)
                if (!remaking) delay(LISTEN_RETRY_MS)
            }
        } finally {
            if (present) onPresent(false)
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
                rankSender(sender, sound = false)
            }
            pc.senders.firstOrNull { it.track()?.kind() == "audio" }?.let { rankSender(it, sound = true) }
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
        // Sound only on a poor connection (must match the page: viewer/index.html).
        const val QUALITY_EVERY_MS = 2000L
        const val LOSS_TOO_MUCH = 0.10
        const val LOSS_FINE = 0.03
        const val TICKS_TO_DECIDE = 3
        const val VIDEO_WAIT_FIRST_MS = 20_000L
        const val VIDEO_WAIT_MAX_MS = 160_000L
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

/**
 * Sound first: marks what [sender] sends as the part to keep going ([sound]) or the part that
 * gives way when the connection is short (the picture).
 */
internal fun rankSender(sender: RtpSender, sound: Boolean) {
    runCatching {
        val parameters = sender.parameters
        parameters.encodings.forEach {
            it.networkPriority = if (sound) 3 else 1 // org.webrtc.Priority: HIGH, LOW
            it.bitratePriority = if (sound) 4.0 else 1.0
        }
        sender.parameters = parameters
    }
}

/**
 * Asks for the sound on [transceiver] to carry a second copy of each packet ("RED"), which covers
 * lost packets without waiting for a resend. Used where both ends decide for themselves (a
 * phone-to-phone call); a room's media server does not take it. Call before the offer or answer.
 */
internal fun preferRedundantSound(factory: PeerConnectionFactory, transceiver: RtpTransceiver) {
    runCatching {
        val codecs = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs
        val (doubled, rest) = codecs.partition { it.name.equals("red", ignoreCase = true) }
        if (doubled.isNotEmpty()) transceiver.setCodecPreferences(doubled + rest)
    }
}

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
