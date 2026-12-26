package app.x6call

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Joining a room without a 360 camera: talk, share this phone's camera, chat, and look around
 * any 360 stream that is live in the room.
 *
 * It runs the same viewer page the web version uses (viewer/index.html, bundled into the app's
 * assets at build time), so the look-around view has one implementation for app and browser.
 */
class WatchActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var inputLock: InputLock

    /** The page's request for the microphone or camera, held while Android asks the user. */
    private var pendingPageRequest: PermissionRequest? = null

    private val androidPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val request = pendingPageRequest ?: return@registerForActivityResult
            pendingPageRequest = null
            // The page asked for these together, so it gets them only if all were allowed.
            if (results.values.all { it }) request.grant(request.resources) else request.deny()
        }

    /** What the page asked to share the screen with, held while Android asks the user. */
    private var pendingScreen: Triple<String, String, Int>? = null // where to send it, the chat's address, the place

    private val askForScreen =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val (whipUrl, chatUrl, place) = pendingScreen ?: return@registerForActivityResult
            pendingScreen = null
            val grant = result.data
            if (result.resultCode != RESULT_OK || grant == null) {
                webView.evaluateJavascript("window.screenShareEnded && screenShareEnded()", null)
                return@registerForActivityResult
            }
            ScreenShareService.onStopped = { runOnUiThread { if (!isDestroyed) webView.evaluateJavascript("window.screenShareEnded && screenShareEnded()", null) } }
            val name = getSharedPreferences("call", MODE_PRIVATE).getString("name", "").orEmpty()
            ScreenShareService.start(this, result.resultCode, grant, whipUrl, chatUrl, name, place)
        }

    /** The page's wait for a file to attach to the chat, held while the user picks one. */
    private var pendingFileChoice: android.webkit.ValueCallback<Array<android.net.Uri>>? = null

    private val pickFile =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            pendingFileChoice?.onReceiveValue(if (uri == null) null else arrayOf(uri))
            pendingFileChoice = null
        }

    /** The app's own camera (CameraActivity): a tap there is a photo, a hold a short video. */
    private val useCamera =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val taken = result.data?.data
            pendingFileChoice?.onReceiveValue(if (result.resultCode == RESULT_OK && taken != null) arrayOf(taken) else null)
            pendingFileChoice = null
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val server = intent.getStringExtra(EXTRA_SERVER).orEmpty()
        val room = intent.getStringExtra(EXTRA_ROOM).orEmpty()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            // The stream should start playing without waiting for a tap.
            settings.mediaPlaybackRequiresUserGesture = false
            // Only the bundled page is ever shown; anything else is refused.
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
            }
            // The Talk button needs the microphone. Only the bundled page can ask, and only for that.
            webChromeClient = object : WebChromeClient() {
                // The chat's paperclip: the page asks for a file, the phone's own picker answers.
                override fun onShowFileChooser(
                    view: WebView,
                    chosen: android.webkit.ValueCallback<Array<android.net.Uri>>,
                    params: FileChooserParams,
                ): Boolean {
                    pendingFileChoice?.onReceiveValue(null)
                    pendingFileChoice = chosen
                    // The chat's camera button asks for a photo taken now, not a file.
                    val camera = params.isCaptureEnabled &&
                        ContextCompat.checkSelfPermission(this@WatchActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    if (camera) useCamera.launch(android.content.Intent(this@WatchActivity, CameraActivity::class.java))
                    else pickFile.launch(if (!params.isCaptureEnabled) "*/*" else "image/*")
                    return true
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread { handlePagePermission(request) }
                }
            }
        }
        // On top of the page: a lock button, and the hint shown while the screen is locked.
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val hint = TextView(this).apply {
            setText(R.string.lock_hint)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.panel_background)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = View.GONE
        }
        val lockButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_lock)
            setBackgroundResource(R.drawable.round_button)
            backgroundTintList = ColorStateList.valueOf(Color.argb(0x4D, 0xFF, 0xFF, 0xFF))
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            contentDescription = getString(R.string.lock_screen)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        // The page has its own lock button (see lock() below), so this one stays out of sight; it
        // is kept only so the page can do without it if an older copy is ever shown.
        lockButton.visibility = View.GONE
        inputLock = InputLock(this, hint) { }

        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        setContentView(
            FrameLayout(this).apply {
                // Keep clear of the screen's edges, and of the keyboard while a chat message is typed.
                androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                    val keepClear = insets.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                            androidx.core.view.WindowInsetsCompat.Type.displayCutout() or
                            androidx.core.view.WindowInsetsCompat.Type.ime(),
                    )
                    view.setPadding(keepClear.left, keepClear.top, keepClear.right, keepClear.bottom)
                    androidx.core.view.WindowInsetsCompat.CONSUMED
                }
                setBackgroundColor(Color.BLACK)
                addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(lockButton, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.START).apply {
                    topMargin = dp(12); marginStart = dp(12)
                })
                addView(hint, FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER))
            },
        )

        val page = Uri.parse("file:///android_asset/index.html").buildUpon()
            .appendQueryParameter("room", room)
            .apply {
                // A public name is one https address for everything; at home the page talks to
                // the media server directly.
                // One address for everything, the public name or the home-network one: the page
                // server, which asks for the room's password whichever way it is reached.
                appendQueryParameter("base", CallAddress.site(server))
                // The bundled page never leaves the phone, so the password can ride in its address.
                appendQueryParameter("key", CallKey.value)
            }
            // The name is set in the app's settings, so the page does not ask for one itself.
            .appendQueryParameter("name", intent.getStringExtra(EXTRA_NAME).orEmpty())
            .appendQueryParameter("share", intent.getStringExtra(EXTRA_SHARE).orEmpty())
            .build()
        // Lets the page's red button end the call, which here means leaving this screen.
        webView.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun endCall() = runOnUiThread { finish() }

            /**
             * The page's back arrow: to the room's chat, with the call carrying on. The call
             * shrinks to the floating window, and the chat screen under this one shows.
             */
            @android.webkit.JavascriptInterface
            fun toChat() = runOnUiThread { floatingCall.enter() }

            /** The page says whether the microphone and camera are on, for the floating window's buttons. */
            @android.webkit.JavascriptInterface
            fun sharing(talking: Boolean, camera: Boolean) = runOnUiThread { updateFloatingCall(talking, camera) }

            /** The page's share button: opens the phone's share sheet with the link to the room. */
            @android.webkit.JavascriptInterface
            fun share(link: String) = runOnUiThread {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                startActivity(Intent.createChooser(send, getString(R.string.share_link)))
            }

            /** A tap on a file or picture in the page's chat: saved to the phone's Downloads. */
            @android.webkit.JavascriptInterface
            fun saveFile(id: String, name: String, type: String) {
                if (!id.matches(Regex("[0-9a-f]{1,64}"))) return
                runOnUiThread {
                    lifecycleScope.launch {
                        val saved = ChatFiles.saveToDownloads(
                            this@WatchActivity, "${CallAddress.site(server)}/chat/$room", id, name, type,
                        )
                        android.widget.Toast.makeText(
                            this@WatchActivity,
                            if (saved) "Saved $name to Downloads" else "Could not get that file",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }

            /** The like chosen for this room in the app (empty: none), so the page in the call sends the same one. */
            /** This phone's secret for the chat, so that the page's messages count as the phone's own. */
            @android.webkit.JavascriptInterface
            fun deviceKey(): String = Device.key(this@WatchActivity)

            @android.webkit.JavascriptInterface
            fun like(): String = getSharedPreferences("call", MODE_PRIVATE).getString("like_$room", null).orEmpty()

            /** Where the call's sound can come out, for the page's "Sound output" card: [{id, label, current}]. */
            @android.webkit.JavascriptInterface
            fun soundOutputs(): String = org.json.JSONArray(
                SoundRoute.outputs(this@WatchActivity).map {
                    org.json.JSONObject().put("id", it.id).put("label", it.label).put("current", it.current)
                },
            ).toString()

            @android.webkit.JavascriptInterface
            fun setSoundOutput(id: Int): Boolean = SoundRoute.use(this@WatchActivity, id)

            /**
             * The page's "Share your screen": Android asks the user, then the screen goes out to
             * [whipUrl] (the place the page chose). Only this call's own server is sent to.
             */
            @android.webkit.JavascriptInterface
            fun shareScreen(whipUrl: String, place: Int) = runOnUiThread {
                val site = CallAddress.site(server)
                if (!whipUrl.startsWith("https://") && !whipUrl.startsWith("http://")) return@runOnUiThread
                if (java.net.URI(whipUrl).host != java.net.URI(site).host) return@runOnUiThread
                pendingScreen = Triple(whipUrl, "$site/chat/$room", place)
                askForScreen.launch(getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent())
            }

            @android.webkit.JavascriptInterface
            fun stopScreen() = ScreenShareService.stop(this@WatchActivity)

            /** Whether the owner has switched remote control on in the phone's Accessibility settings. */
            @android.webkit.JavascriptInterface
            fun canBeControlled(): Boolean = RemoteControlService.running != null

            /** Opens the phone's Accessibility settings, where its owner can switch remote control on or off. */
            @android.webkit.JavascriptInterface
            fun openAccessibility() = runOnUiThread {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }

            /** The page's moon button: low-power mode. */
            @android.webkit.JavascriptInterface
            fun lowPower() = runOnUiThread { this@WatchActivity.lowPower.enter() }

            /** The page draws the lock button itself, beside its chat and motion buttons. */
            @android.webkit.JavascriptInterface
            fun lock() = runOnUiThread { inputLock.lock() }
        }, "X6App")
        webView.loadUrl(page.toString())
        updateFloatingCall(talking = false, camera = false)
    }

    private fun handlePagePermission(request: PermissionRequest) {
        // Talking needs the microphone and sharing video needs the camera; nothing else is allowed.
        val needed = request.resources.map {
            when (it) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
                else -> null
            }
        }
        if (request.origin.scheme != "file" || needed.isEmpty() || needed.any { it == null }) {
            request.deny()
            return
        }
        val missing = needed.filterNotNull().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            request.grant(request.resources)
        } else {
            pendingPageRequest?.deny()
            pendingPageRequest = request
            androidPermissionRequest.launch(missing.toTypedArray())
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        inputLock.swallowTouch() || super.dispatchTouchEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        inputLock.swallowKey(event) || super.dispatchKeyEvent(event)

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        // As a floating window the call is still on screen, so the page must keep running.
        if (!isInPictureInPictureMode) webView.onPause()
        super.onPause()
    }

    // Leaving the app (Home, or another app) shrinks the call to a small floating window with a
    // hang-up button, showing only the large picture.
    private val floatingCall by lazy { FloatingCall(this) { true } }

    /** The floating window's buttons: microphone, camera, hang up. The first two press the page's own. */
    /**
     * Low-power mode (the page's moon button): dark screen, and the page stops drawing. The
     * microphone can still be switched from the dark screen.
     */
    private val lowPower by lazy {
        LowPower(this, toggleMic = { webView.evaluateJavascript("document.getElementById('talk').click()", null) }) { on ->
            webView.evaluateJavascript("document.body.classList.toggle('lowpower', $on)", null)
        }.also { it.showMic(muted = true) }
    }

    private fun updateFloatingCall(talking: Boolean, camera: Boolean) {
        if (isDestroyed) return
        lowPower.showMic(muted = !talking)
        val press = { id: String -> webView.evaluateJavascript("document.getElementById('$id').click()", null) }
        floatingCall.update(
            listOf(
                FloatingCall.Button(
                    if (talking) R.drawable.ic_mic else R.drawable.ic_mic_off,
                    getString(if (talking) R.string.mute else R.string.unmute),
                ) { press("talk") },
                FloatingCall.Button(
                    if (camera) R.drawable.ic_videocam else R.drawable.ic_videocam_off,
                    getString(if (camera) R.string.video_off else R.string.video_on),
                ) { press("camera") },
                FloatingCall.Button(R.drawable.ic_call_end, getString(R.string.stop_call)) { finish() },
            ),
        )
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        floatingCall.enter()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // Closing the floating window (its cross, or dragging it away) leaves the call; opening
        // it back up to the full screen does not. Closed is told apart by the screen being stopped.
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            finish()
            return
        }
        if (isInPictureInPictureMode) webView.onResume()
        webView.evaluateJavascript("document.body.classList.toggle('pip', $isInPictureInPictureMode)", null)
    }

    override fun onDestroy() {
        floatingCall.release()
        ScreenShareService.onStopped = null
        ScreenShareService.stop(this)
        SoundRoute.release(this)
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_SERVER = "server"
        private const val EXTRA_ROOM = "room"

        private const val EXTRA_NAME = "name"

        private const val EXTRA_SHARE = "share"

        /**
         * [share] is what to start sending straight away: "audio", "video", both joined by a
         * comma, or empty to only listen and watch until a button is pressed.
         */
        fun intent(context: Context, server: String, room: String, name: String, share: String = ""): Intent =
            Intent(context, WatchActivity::class.java)
                .putExtra(EXTRA_SHARE, share)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_SERVER, server)
                .putExtra(EXTRA_ROOM, room)
    }
}
