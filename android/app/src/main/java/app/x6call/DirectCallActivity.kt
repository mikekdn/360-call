package app.x6call

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoTrack
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A call straight between two phones: sound, pictures and chat travel directly from one to the
 * other, encrypted, and through no server.
 *
 * One phone hosts and makes an offer (what WebRTC needs to link up); the other fetches the offer
 * and sends back its answer. There are two ways for the offer and answer to cross:
 *
 *  - On the same Wi-Fi, with no server at all: the host shows a QR code holding its address, a
 *    port and a one-off key; the other phone scans it and the two exchange over that connection.
 *  - From anywhere, with the server in the settings making the introduction: the host leaves its
 *    offer there under a six-digit code (see handleDirect in server/serve-viewer.js); the other
 *    phone, in the same room, types the code. Only the introduction passes through the server.
 *    Some mobile networks do not let phones reach each other at all; the rooms are for those.
 *
 * A host offers both at once when it can; whichever answer comes first is the call. Two people
 * only, each with their phone's own camera; like every call here it starts muted, camera off.
 */
class DirectCallActivity : AppCompatActivity() {

    private val egl: EglBase = EglBase.create()
    private lateinit var factory: PeerConnectionFactory
    private var peer: PeerConnection? = null
    private var soundSender: org.webrtc.RtpSender? = null
    private var pictureSender: org.webrtc.RtpSender? = null
    private var capturer: CameraVideoCapturer? = null
    private var cameraHelper: SurfaceTextureHelper? = null
    private var videoSource: org.webrtc.VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: org.webrtc.AudioSource? = null
    private var audioTrack: org.webrtc.AudioTrack? = null
    private var listening: ServerSocket? = null
    private var chatChannel: DataChannel? = null
    private val gathered = CompletableDeferred<Unit>()
    private val answered = AtomicBoolean()

    private lateinit var remoteFeed: FeedView
    private lateinit var selfFeed: FeedView
    private lateinit var status: TextView
    private lateinit var code: ImageView
    private lateinit var shareCode: Button
    private lateinit var micButton: ImageButton
    private lateinit var cameraButton: ImageButton
    private lateinit var chatButton: ImageButton
    private lateinit var chatPanel: View
    private lateinit var chatScroll: ScrollView
    private lateinit var chatLines: LinearLayout
    private lateinit var chatInput: EditText

    private var muted = true
    private var cameraOff = true
    private var capturing = false
    private var connected = false

    private val prefs by lazy { getSharedPreferences("call", Context.MODE_PRIVATE) }
    private val server by lazy { prefs.getString("server", null)?.trim().orEmpty().ifEmpty { DEFAULT_SERVER } }
    private val room by lazy { prefs.getString("room", null)?.trim().orEmpty() }
    private val myName by lazy { prefs.getString("name", null)?.trim().orEmpty().ifEmpty { "Me" } }

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { begin() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildScreen()
        WhipPublisher.ensureInitialized(applicationContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        remoteFeed.start(egl.eglBaseContext)
        selfFeed.start(egl.eglBaseContext)
        selfFeed.mirror(true)

        // The microphone and camera are asked for up front (Android asks the user), so that the
        // buttons work at once later; the call goes ahead whatever the answer.
        val wanted = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) begin() else permissions.launch(wanted.toTypedArray())
    }

    // region screen

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun roundButton(icon: Int, label: String, onPress: () -> Unit) = ImageButton(this).apply {
        setBackgroundResource(R.drawable.round_button)
        setImageResource(icon)
        contentDescription = label
        backgroundTintList = ColorStateList.valueOf(Color.argb(0x66, 0xFF, 0xFF, 0xFF))
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        setOnClickListener { onPress() }
    }

    private fun buildScreen() {
        val fill = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val root = FrameLayout(this).apply { setBackgroundResource(R.drawable.waiting_background) }
        remoteFeed = FeedView(this).apply { visibility = View.INVISIBLE }
        selfFeed = FeedView(this).apply { visibility = View.INVISIBLE }
        root.addView(remoteFeed, FrameLayout.LayoutParams(fill, fill))
        root.addView(selfFeed, FrameLayout.LayoutParams(dp(108), dp(144), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(16)
            marginEnd = dp(16)
        })

        // While waiting: what is happening, and on the hosting phone the codes to pass on.
        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        code = ImageView(this).apply { visibility = View.GONE }
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        shareCode = Button(this).apply {
            setBackgroundResource(R.drawable.pill_input)
            text = getString(R.string.direct_share_code)
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(dp(20), 0, dp(20), 0)
            visibility = View.GONE
        }
        middle.addView(code, LinearLayout.LayoutParams(dp(220), dp(220)))
        middle.addView(status, LinearLayout.LayoutParams(wrap, wrap))
        middle.addView(shareCode, LinearLayout.LayoutParams(wrap, dp(44)))
        root.addView(middle, FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER))

        // Everything at the bottom: the chat (when open), then the round buttons.
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatLines = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatScroll = ScrollView(this).apply { addView(chatLines, ViewGroup.LayoutParams(fill, wrap)) }
        chatInput = EditText(this).apply {
            setBackgroundResource(R.drawable.pill_input)
            hint = getString(R.string.direct_chat_hint)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(0x99, 0xFF, 0xFF, 0xFF))
            textSize = 16f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(18), 0, dp(18), 0)
            setOnEditorActionListener { _, _, _ -> sendChat(); true }
        }
        val send = roundButton(R.drawable.ic_send, getString(R.string.direct_chat_send)) { sendChat() }.apply {
            backgroundTintList = ColorStateList.valueOf(Color.rgb(0x00, 0x84, 0xFF))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val inputRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        inputRow.addView(chatInput, LinearLayout.LayoutParams(0, dp(44), 1f))
        inputRow.addView(send, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
        chatPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(12))
            visibility = View.GONE
            addView(chatScroll, LinearLayout.LayoutParams(fill, dp(200)))
            addView(inputRow, LinearLayout.LayoutParams(fill, wrap).apply { topMargin = dp(8) })
        }
        bottom.addView(chatPanel, LinearLayout.LayoutParams(fill, wrap))

        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER }
        cameraButton = roundButton(R.drawable.ic_videocam_off, getString(R.string.video_on)) { toggleCamera() }
        micButton = roundButton(R.drawable.ic_mic_off, getString(R.string.unmute)) { toggleMic() }
        chatButton = roundButton(R.drawable.ic_chat, getString(R.string.direct_chat)) { showChat(chatPanel.visibility != View.VISIBLE) }
        val end = roundButton(R.drawable.ic_call_end, getString(R.string.stop_call)) { finish() }.apply {
            backgroundTintList = ColorStateList.valueOf(Color.rgb(0xF0, 0x28, 0x49))
        }
        // Baby cam: a dark screen that keeps the call going, and alerts on sound or movement.
        val moon = roundButton(R.drawable.ic_low_power, "Low-power mode: dark screen, the call keeps going") { lowPower.enter() }
        alertButton = roundButton(R.drawable.ic_bell, "Alert me when the other side gets loud or something moves") { toggleAlerts() }
        for (button in listOf(micButton, cameraButton, chatButton, alertButton, moon, end)) {
            bar.addView(button, LinearLayout.LayoutParams(dp(50), dp(50)).apply { marginStart = dp(5); marginEnd = dp(5) })
        }
        bottom.addView(bar, LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(28) })
        root.addView(bottom, FrameLayout.LayoutParams(fill, wrap, Gravity.BOTTOM))

        // Keeps the bottom clear of the phone's own bars, and of the keyboard while typing.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }
        setContentView(root)
        showToggles()
    }

    /** A switched-off control is solid white with a dark, struck-through icon, as on the call screen. */
    private fun showToggles() {
        fun style(button: ImageButton, off: Boolean, icon: Int, offIcon: Int, label: Int, offLabel: Int) {
            button.setImageResource(if (off) offIcon else icon)
            button.backgroundTintList = ColorStateList.valueOf(if (off) Color.WHITE else Color.argb(0x66, 0xFF, 0xFF, 0xFF))
            button.imageTintList = ColorStateList.valueOf(if (off) Color.BLACK else Color.WHITE)
            button.contentDescription = getString(if (off) offLabel else label)
        }
        style(micButton, muted, R.drawable.ic_mic, R.drawable.ic_mic_off, R.string.mute, R.string.unmute)
        style(cameraButton, cameraOff, R.drawable.ic_videocam, R.drawable.ic_videocam_off, R.string.video_off, R.string.video_on)
        selfFeed.visibility = if (cameraOff) View.INVISIBLE else View.VISIBLE
    }

    private fun say(message: String) = runOnUiThread { status.text = message }

    // endregion

    // region chat
    //
    // The chat rides on the same direct link as the sound and pictures (a WebRTC data channel),
    // so it too passes through no server and is kept nowhere: it is gone when the call ends.

    private fun showChat(show: Boolean) {
        chatPanel.visibility = if (show) View.VISIBLE else View.GONE
        chatButton.backgroundTintList = ColorStateList.valueOf(Color.argb(0x66, 0xFF, 0xFF, 0xFF))
        if (show) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        else (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(chatInput.windowToken, 0)
    }

    private fun addChatLine(name: String, text: String, mine: Boolean) {
        val line = TextView(this).apply {
            this.text = if (mine) text else "$name: $text"
            setTextColor(Color.WHITE)
            textSize = 16f
            setBackgroundResource(if (mine) R.drawable.bubble_mine else R.drawable.bubble_other)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        chatLines.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            topMargin = dp(4)
        })
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        // A message arriving while the chat is closed colours its button, as a badge would.
        if (!mine && chatPanel.visibility != View.VISIBLE) {
            chatButton.backgroundTintList = ColorStateList.valueOf(Color.rgb(0x00, 0x84, 0xFF))
        }
    }

    private fun sendChat() {
        val text = chatInput.text.toString().trim()
        if (text.isEmpty()) return
        val channel = chatChannel
        if (channel == null || channel.state() != DataChannel.State.OPEN) return say("Chat works once the call is connected.")
        val bytes = JSONObject().put("name", myName).put("text", text).toString().toByteArray()
        if (channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))) {
            chatInput.setText("")
            addChatLine(myName, text, mine = true)
        }
    }

    private fun useChatChannel(channel: DataChannel) {
        chatChannel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary || buffer.data.remaining() > 16_000) return
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                val message = runCatching { JSONObject(String(bytes)) }.getOrNull() ?: return
                val name = message.optString("name").take(40).ifEmpty { "Them" }
                val text = message.optString("text").take(2000)
                if (text.isNotEmpty()) runOnUiThread { if (!isDestroyed) addChatLine(name, text, mine = false) }
            }
        })
    }

    // endregion

    // region microphone and camera

    private fun toggleMic() {
        if (muted && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return say("The microphone is not allowed for this app.")
        }
        muted = !muted
        audioTrack?.setEnabled(!muted)
        showToggles()
        lowPower.showMic(muted)
    }

    // endregion

    // region baby cam
    //
    // Either phone can go dark to save its battery (the call, its sound and its camera keep
    // going), and the phone that watches can be told when the other side gets loud or something
    // moves there: it plays the phone's notification sound, vibrates, and says so in the chat.
    // Sound is judged from how loud the arriving sound is; movement by comparing a coarse copy
    // of the arriving picture with the one a second before. At most one alert a minute.

    private lateinit var alertButton: ImageButton
    private val lowPower by lazy {
        LowPower(this, toggleMic = { toggleMic() }) { dark ->
            // Dark: nothing is drawn, which is most of what a call costs the watching phone.
            remoteFeed.visibility = if (dark || !connected) View.INVISIBLE else View.VISIBLE
        }.also { it.showMic(muted) }
    }
    private var alertsOn = false
    private var alertJob: kotlinx.coroutines.Job? = null
    private var lastAlert = 0L
    @Volatile private var lastLook = 0L
    @Volatile private var lastPicture: ByteArray? = null
    @Volatile private var movementSeen = false

    /** Looks at about one arriving picture a second, on the thread that decodes them. */
    private val motionWatch = org.webrtc.VideoSink { frame ->
        val now = android.os.SystemClock.elapsedRealtime()
        if (!alertsOn || now - lastLook < 1000) return@VideoSink
        lastLook = now
        val picture = frame.buffer.toI420() ?: return@VideoSink
        try {
            val across = 32
            val down = 18
            val coarse = ByteArray(across * down)
            val light = picture.dataY
            for (row in 0 until down) for (column in 0 until across) {
                coarse[row * across + column] = light.get((row * picture.height / down) * picture.strideY + column * picture.width / across)
            }
            val before = lastPicture
            lastPicture = coarse
            if (before != null && before.size == coarse.size) {
                val changed = coarse.indices.count { kotlin.math.abs((coarse[it].toInt() and 0xFF) - (before[it].toInt() and 0xFF)) > 28 }
                if (changed > coarse.size * 0.02) movementSeen = true
            }
        } finally {
            picture.release()
        }
    }

    private fun toggleAlerts() {
        alertsOn = !alertsOn
        alertButton.backgroundTintList = ColorStateList.valueOf(if (alertsOn) Color.rgb(0x00, 0x84, 0xFF) else Color.argb(0x66, 0xFF, 0xFF, 0xFF))
        android.widget.Toast.makeText(
            this, if (alertsOn) "Alerts on: sound or movement on the other side" else "Alerts off", android.widget.Toast.LENGTH_SHORT,
        ).show()
        alertJob?.cancel()
        lastPicture = null
        movementSeen = false
        if (!alertsOn) return
        alertJob = lifecycleScope.launch {
            var loud = 0
            while (true) {
                kotlinx.coroutines.delay(500)
                val level = arrivingSoundLevel()
                // Loud on two checks running, so that a single click or bump does not count.
                loud = if (level != null && level > 0.12) loud + 1 else 0
                if (loud >= 2) { loud = 0; alert("Sound heard") }
                if (movementSeen) { movementSeen = false; alert("Movement seen") }
            }
        }
    }

    /** How loud the other side is just now, 0..1, or null if nothing is arriving. */
    private suspend fun arrivingSoundLevel(): Double? = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        val pc = peer
        if (pc == null) continuation.resume(null) else pc.getStats { report ->
            val level = report.statsMap.values
                .firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
                ?.members?.get("audioLevel") as? Double
            if (continuation.isActive) continuation.resume(level)
        }
    }

    private fun alert(what: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastAlert != 0L && now - lastAlert < 60_000) return
        lastAlert = now
        runCatching {
            android.media.RingtoneManager.getRingtone(this, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION))?.play()
        }
        runCatching {
            getSystemService(android.os.Vibrator::class.java)?.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400, 200, 400), -1))
        }
        addChatLine("Baby cam", "🔔 $what", mine = false)
    }

    private fun toggleCamera() {
        if (cameraOff && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return say("The camera is not allowed for this app.")
        }
        cameraOff = !cameraOff
        if (!cameraOff && !capturing) {
            capturing = runCatching { capturer?.startCapture(1280, 720, 30) }.isSuccess && capturer != null
        } else if (cameraOff && capturing) {
            runCatching { capturer?.stopCapture() }
            capturing = false
        }
        videoTrack?.setEnabled(!cameraOff)
        showToggles()
    }

    // endregion

    // region the call

    private fun begin() {
        val hosting = intent.getBooleanExtra(EXTRA_HOST, false)
        val typedCode = intent.getStringExtra(EXTRA_CODE)
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = true

        // A scanned code is a call inside one Wi-Fi network: no outside help at all. Otherwise the
        // phones may be anywhere, and each needs to learn the address the internet sees it at; a
        // public address-finder (STUN) tells it. That is the one thing asked of a third party.
        val finders = if (!hosting && typedCode == null) emptyList() else
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        val pc = factory.createPeerConnection(
            PeerConnection.RTCConfiguration(finders).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN },
            object : PeerConnection.Observer {
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = runOnUiThread {
                    when (state) {
                        PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                            connected = true
                            code.visibility = View.GONE
                            shareCode.visibility = View.GONE
                            status.text = ""
                            remoteFeed.visibility = if (lowPower.on) View.INVISIBLE else View.VISIBLE
                            runCatching { listening?.close() }
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> status.text = "Connection lost. Waiting for it to come back…"
                        PeerConnection.IceConnectionState.FAILED ->
                            status.text = if (connected) "The call has ended." else
                                "The two phones could not reach each other directly. Some mobile networks do not allow it; use a room instead."
                        PeerConnection.IceConnectionState.CLOSED -> if (!isFinishing) status.text = "The call has ended."
                        else -> Unit
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver) {
                    (transceiver.receiver.track() as? VideoTrack)?.let { it.addSink(remoteFeed); it.addSink(motionWatch) }
                }

                override fun onDataChannel(channel: DataChannel) = useChatChannel(channel)
                override fun onSignalingChange(state: PeerConnection.SignalingState) {}
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceCandidate(candidate: IceCandidate) {}
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
                override fun onAddStream(stream: MediaStream) {}
                override fun onRemoveStream(stream: MediaStream) {}
                override fun onRenegotiationNeeded() {}
            },
        )
        if (pc == null) return say("This phone could not start a call.")
        peer = pc

        // Both are part of the call from the start, switched off; the buttons switch them on.
        audioSource = factory.createAudioSource(MediaConstraints())
        audioTrack = factory.createAudioTrack("direct-audio", audioSource).apply { setEnabled(false) }
        soundSender = pc.addTrack(audioTrack)
        val source = factory.createVideoSource(false)
        videoSource = source
        videoTrack = factory.createVideoTrack("direct-video", source).apply {
            setEnabled(false)
            addSink(selfFeed)
        }
        pictureSender = pc.addTrack(videoTrack)
        runCatching {
            val cameras = Camera2Enumerator(this)
            val name = cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) } ?: cameras.deviceNames.first()
            val helper = SurfaceTextureHelper.create("DirectCamera", egl.eglBaseContext)
            cameraHelper = helper
            capturer = cameras.createCapturer(name, null).also { it.initialize(helper, applicationContext, source.capturerObserver) }
        }
        // The host makes the offer, so the chat's channel is the host's to open.
        if (hosting) useChatChannel(pc.createDataChannel("chat", DataChannel.Init()))

        lifecycleScope.launch {
            runCatching {
                when {
                    hosting -> host(pc)
                    typedCode != null -> joinByCode(pc, typedCode)
                    else -> joinByScan(pc)
                }
            }.onFailure { if (!connected && !isFinishing) say("Could not connect: ${it.message ?: "no answer"}") }
        }
    }

    /** The answer to this phone's offer has arrived, by either way; only the first one counts. */
    private suspend fun takeAnswer(pc: PeerConnection, answer: String) {
        if (!answered.compareAndSet(false, true)) return
        say("Connecting…")
        pc.setRemoteAwait(SessionDescription(SessionDescription.Type.ANSWER, answer))
        soundFirst()
    }

    /** Sound first: when the connection is short, the picture gives way and the talking goes on. */
    private fun soundFirst() {
        soundSender?.let { rankSender(it, sound = true) }
        pictureSender?.let { rankSender(it, sound = false) }
    }

    /** Asks for the sound to carry a second copy of each packet, where the other end can too. */
    private fun doubleTheSound(pc: PeerConnection) {
        runCatching {
            pc.transceivers.filter { it.mediaType == org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }
                .forEach { preferRedundantSound(factory, it) }
        }
    }

    /** Answers the host's [offer], and returns the answer to send back. */
    private suspend fun answerTo(pc: PeerConnection, offer: String): String {
        pc.setRemoteAwait(SessionDescription(SessionDescription.Type.OFFER, offer))
        doubleTheSound(pc)
        pc.setLocalAwait(pc.createAnswerAwait())
        soundFirst()
        withTimeoutOrNull(GATHER_MS) { gathered.await() }
        return pc.localDescription.description
    }

    /** Hosting: makes the offer, then hands it out over Wi-Fi (QR code) and through the server (typed code). */
    private suspend fun host(pc: PeerConnection) {
        say("Getting ready…")
        doubleTheSound(pc)
        pc.setLocalAwait(pc.createOfferAwait())
        withTimeoutOrNull(GATHER_MS) { gathered.await() }
        val offer = pc.localDescription.description

        // Same Wi-Fi, no server: whoever scans the QR code connects here for the offer.
        val address = localAddress()
        if (address != null) {
            val key = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
            val socketServer = withContext(Dispatchers.IO) { ServerSocket(0) }
            listening = socketServer
            code.setImageBitmap(qr("$CODE_PREFIX$address:${socketServer.localPort}:$key"))
            code.visibility = View.VISIBLE
            lifecycleScope.launch(Dispatchers.IO) {
                while (!answered.get()) {
                    val socket = runCatching { socketServer.accept() }.getOrNull() ?: break // closed
                    runCatching {
                        socket.use {
                            it.soTimeout = 20_000
                            val input = DataInputStream(it.getInputStream())
                            // Anyone on the network can reach the port; only who scanned the code has the key.
                            if (input.readUTF() != key) return@use
                            DataOutputStream(it.getOutputStream()).apply { writeUTF(offer); flush() }
                            takeAnswer(pc, input.readUTF())
                        }
                    }
                }
            }
        }

        // From anywhere: the offer waits on the server under a code made up here.
        var typed: String? = null
        if (room.isNotEmpty()) {
            for (attempt in 1..3) {
                val candidate = (100_000 + java.security.SecureRandom().nextInt(900_000)).toString()
                val status = ask("POST", candidate, "offer", offer)?.first
                if (status == 200) { typed = candidate; break }
                if (status != 409) break // 409: that code is taken, try another; anything else: no server
            }
        }
        val spaced = typed?.let { "${it.take(3)} ${it.drop(3)}" }
        say(
            when {
                spaced != null -> "Code: $spaced"
                address != null -> "" // the QR code alone: the server gave no code to type
                else -> "This phone is not on Wi-Fi and the server did not answer, so there is no way to be found. Check the connection and host again."
            },
        )
        if (typed == null) return
        shareCode.visibility = View.VISIBLE
        shareCode.setOnClickListener {
            val words = "Join my 360 Call: open the app, go to Rooms → Join a host, and type code $spaced (room \"$room\")."
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, words), null))
        }
        // The server holds each request until the answer is there or its wait runs out.
        while (!answered.get()) {
            val reply = ask("GET", typed, "answer")
            when {
                reply == null -> delay(3000) // not reachable just now
                reply.first == 404 -> { // the code has run out
                    shareCode.visibility = View.GONE
                    if (!answered.get()) say(if (address != null) "The typed code has run out. The QR code still works on this Wi-Fi." else "The code has run out. Host again for a new one.")
                    return
                }
                reply.first == 200 && reply.second.isNotEmpty() -> takeAnswer(pc, reply.second)
                reply.first != 200 -> delay(3000)
            }
        }
    }

    /** Joining over Wi-Fi: fetches the offer from the host the scanned code names, and answers it. */
    private suspend fun joinByScan(pc: PeerConnection) {
        val address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
        val port = intent.getIntExtra(EXTRA_PORT, 0)
        val key = intent.getStringExtra(EXTRA_KEY).orEmpty()
        if (!onWifi(this)) return say("Connect this phone to the same Wi-Fi as the hosting phone, then scan again.")
        say("Connecting…")
        val socket = withContext(Dispatchers.IO) {
            Socket().apply {
                connect(InetSocketAddress(address, port), 6000)
                soTimeout = 15_000
            }
        }
        try {
            val offer = withContext(Dispatchers.IO) {
                DataOutputStream(socket.getOutputStream()).apply { writeUTF(key); flush() }
                DataInputStream(socket.getInputStream()).readUTF()
            }
            val answer = answerTo(pc, offer)
            withContext(Dispatchers.IO) { DataOutputStream(socket.getOutputStream()).apply { writeUTF(answer); flush() } }
        } finally {
            withContext(Dispatchers.IO) { runCatching { socket.close() } }
        }
    }

    /** Joining from anywhere: fetches the offer the server holds under [typedCode], and leaves the answer. */
    private suspend fun joinByCode(pc: PeerConnection, typedCode: String) {
        say("Connecting…")
        val offer = ask("GET", typedCode, "offer")
        when {
            offer == null -> return say("Could not reach the server.")
            offer.first == 401 -> return say("The server refused this phone's room password.")
            offer.first != 200 -> return say("No host is waiting with that code in room \"$room\". Codes last 10 minutes and work once.")
        }
        val answer = answerTo(pc, offer!!.second)
        if (ask("POST", typedCode, "answer", answer)?.first != 200) say("The host is no longer waiting. Ask them to host again.")
    }

    /**
     * One request to the server's introductions (handleDirect in server/serve-viewer.js), in this
     * phone's room and with its password. Returns the status and the text held there, or null if
     * the server could not be reached.
     */
    private suspend fun ask(method: String, code: String, part: String, body: String? = null): Pair<Int, String>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val connection = URL("${CallAddress.site(server)}/chat/$room?direct=$code&part=$part").openConnection() as HttpURLConnection
                connection.connectTimeout = 6000
                connection.readTimeout = 40_000 // the server holds a request for an answer up to 25 s
                connection.requestMethod = method
                CallKey.sign(connection)
                try {
                    if (body != null) {
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "text/plain")
                        connection.outputStream.use { it.write(body.toByteArray()) }
                    }
                    val status = connection.responseCode
                    val text = if (status != 200) "" else
                        JSONObject(connection.inputStream.bufferedReader().readText()).optString("text")
                    status to text
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

    private suspend fun PeerConnection.createAnswerAwait(): SessionDescription =
        suspendCancellableCoroutine { continuation ->
            createAnswer(object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) = continuation.resume(description)
                override fun onSetSuccess() {}
                override fun onCreateFailure(error: String?) =
                    continuation.resumeWithException(IllegalStateException(error ?: "no answer could be made"))
                override fun onSetFailure(error: String?) {}
            }, MediaConstraints())
        }

    /** This phone's address on the Wi-Fi it is joined to; null when it is not on Wi-Fi. */
    private fun localAddress(): String? = runCatching {
        val networks = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        networks.allNetworks
            .filter { networks.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
            .flatMap { networks.getLinkProperties(it)?.linkAddresses.orEmpty() }
            .map { it.address }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
            ?: hotspotAddress()
    }.getOrNull()

    private fun qr(text: String): Bitmap = qrCode(text)

    // endregion

    override fun onDestroy() {
        answered.set(true)
        runCatching { listening?.close() }
        runCatching { if (capturing) capturer?.stopCapture() }
        runCatching { chatChannel?.unregisterObserver() }
        runCatching { peer?.close() }
        runCatching { peer?.dispose() }
        runCatching { capturer?.dispose() }
        runCatching { cameraHelper?.dispose() }
        runCatching { videoSource?.dispose() }
        runCatching { audioSource?.dispose() }
        remoteFeed.stop()
        selfFeed.stop()
        runCatching { factory.dispose() }
        runCatching { egl.release() }
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = false
        audio.mode = AudioManager.MODE_NORMAL
        super.onDestroy()
    }

    companion object {
        /** What a host's QR code starts with, followed by address:port:key. */
        const val CODE_PREFIX = "x6call-direct:"
        private const val GATHER_MS = 4000L
        private const val EXTRA_HOST = "host"
        private const val EXTRA_ADDRESS = "address"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_KEY = "key"
        private const val EXTRA_CODE = "code"

        /** Whether this phone is joined to a Wi-Fi network: scanning a host's code is for Wi-Fi only. */
        fun onWifi(context: Context): Boolean {
            val networks = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            return networks.allNetworks.any {
                networks.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            } || hotspotAddress() != null
        }

        /**
         * This phone's address on its own hotspot, if it is running one. With no Wi-Fi around,
         * one phone's hotspot is the network: the other phone joins it, and either can host.
         * (Android does not list a hotspot among its networks, so the Wi-Fi interfaces are looked
         * at directly; the mobile-data interface is never one of them.)
         */
        fun qrCode(text: String): Bitmap {
            val size = 720
            val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
            val pixels = IntArray(size * size) { if (bits[it % size, it / size]) Color.BLACK else Color.WHITE }
            return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
        }

        /** This phone's address on the Wi-Fi it has joined, or on its own hotspot; null with neither. */
        fun localAddress(context: Context): String? = runCatching {
            val networks = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            networks.allNetworks
                .filter { networks.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
                .flatMap { networks.getLinkProperties(it)?.linkAddresses.orEmpty() }
                .map { it.address }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull() ?: hotspotAddress()

        fun hotspotAddress(): String? = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && Regex("^(wlan|swlan|ap|softap|wifi)").containsMatchIn(it.name) }
                .flatMap { it.inetAddresses.asSequence() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()

        fun host(context: Context): Intent = Intent(context, DirectCallActivity::class.java).putExtra(EXTRA_HOST, true)

        /** The call a scanned code leads to, or null if [scanned] is not a host's code. */
        fun join(context: Context, scanned: String): Intent? {
            if (!scanned.startsWith(CODE_PREFIX)) return null
            val parts = scanned.removePrefix(CODE_PREFIX).split(':')
            val port = parts.getOrNull(1)?.toIntOrNull() ?: return null
            if (parts.size != 3 || !parts[0].matches(Regex("[0-9.]{7,15}")) || port !in 1..65535) return null
            return Intent(context, DirectCallActivity::class.java)
                .putExtra(EXTRA_ADDRESS, parts[0])
                .putExtra(EXTRA_PORT, port)
                .putExtra(EXTRA_KEY, parts[2])
        }

        /** The call a typed code leads to (introduced by the server), or null if it is not six digits. */
        fun joinByCode(context: Context, typed: String): Intent? {
            val digits = typed.filter { it.isDigit() }
            if (digits.length != 6) return null
            return Intent(context, DirectCallActivity::class.java).putExtra(EXTRA_CODE, digits)
        }
    }
}
