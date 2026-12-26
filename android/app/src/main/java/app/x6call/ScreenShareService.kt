package app.x6call

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Shares this phone's screen into the call. Android shows its own "start recording or casting?"
 * question first (the user answers it); what it then records is drawn straight into a
 * [WhipPublisher], which sends it to one of the call's places like a camera would.
 *
 * While sharing, the phone tells the chat's server so (see handleControl in
 * server/serve-viewer.js). If its owner has switched on [RemoteControlService] in the phone's
 * Accessibility settings and has allowed one named person in the call, that person's taps and
 * swipes are fetched here and played on the screen.
 *
 * A standing notification with a Stop button shows for as long as the screen is shared.
 */
class ScreenShareService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var publisher: WhipPublisher? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        showNotice()
        val granted: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_GRANT, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_GRANT)
        val whipUrl = intent.getStringExtra(EXTRA_WHIP)
        val chatUrl = intent.getStringExtra(EXTRA_CHAT)
        if (granted == null || whipUrl == null || chatUrl == null || projection != null) return START_NOT_STICKY
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val place = intent.getIntExtra(EXTRA_PLACE, 0)
        runCatching {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val taken = manager.getMediaProjection(intent.getIntExtra(EXTRA_CODE, 0), granted) ?: error("no screen")
            projection = taken
            // (Android 14 wants this before the screen is mirrored; it also ends things when the
            // user stops the sharing from the phone's own status bar.)
            taken.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = stopSelf()
            }, Handler(Looper.getMainLooper()))

            // The screen's own shape, made smaller so that its long side is 1280.
            val metrics = resources.displayMetrics
            val scale = 1280f / maxOf(metrics.widthPixels, metrics.heightPixels)
            val width = (metrics.widthPixels * scale).toInt() / 2 * 2
            val height = (metrics.heightPixels * scale).toInt() / 2 * 2
            val sender = WhipPublisher(this) { Log.i(TAG, it) }
            publisher = sender
            val surface = sender.createInputSurface(width, height)
            display = taken.createVirtualDisplay(
                "360 Call screen", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            )
            sender.onStateChange = { state -> if (state == WhipPublisher.State.FAILED) stopSelf() }
            scope.launch {
                if (sender.start(whipUrl, 2_500_000, withAudio = false).isFailure) return@launch stopSelf()
                running = true
                tellServer(chatUrl, "share", JSONObject().put("name", name).put("place", place))
                followTaps(chatUrl)
            }
        }.onFailure {
            Log.w(TAG, "Could not share the screen", it)
            stopSelf()
        }
        this.chatUrl = chatUrl
        return START_NOT_STICKY
    }

    private var chatUrl: String? = null

    /** Collects the allowed person's taps for as long as the screen is shared, and plays them. */
    private suspend fun followTaps(chatUrl: String) {
        while (scope.isActive) {
            val answer = tellServer(chatUrl, "taps", JSONObject(), wait = true)
            if (answer == null) {
                // Out of reach, or the server forgot this share: say again that it is on.
                delay(3000)
                tellServer(chatUrl, "share", JSONObject())
                continue
            }
            val taps = answer.optJSONArray("taps") ?: continue
            val control = RemoteControlService.running ?: continue // not switched on: taps are dropped
            for (i in 0 until taps.length()) {
                val tap = taps.getJSONObject(i)
                control.play(
                    tap.optDouble("x").toFloat(), tap.optDouble("y").toFloat(),
                    if (tap.has("x2")) tap.optDouble("x2").toFloat() else null,
                    if (tap.has("y2")) tap.optDouble("y2").toFloat() else null,
                )
                delay(120)
            }
        }
    }

    private suspend fun tellServer(chatUrl: String, what: String, body: JSONObject, wait: Boolean = false): JSONObject? =
        withContext(Dispatchers.IO) {
            runCatching {
                val connection = URL("$chatUrl?control=$what").openConnection() as HttpURLConnection
                connection.connectTimeout = 6000
                connection.readTimeout = if (wait) 30_000 else 8000
                connection.requestMethod = "POST"
                connection.doOutput = true
                CallKey.sign(connection)
                connection.setRequestProperty("Content-Type", "application/json")
                try {
                    connection.outputStream.use { it.write(body.put("key", Device.key(this@ScreenShareService)).toString().toByteArray()) }
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) null
                    else JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

    private fun showNotice() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 4, Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentTitle("Sharing your screen with the call")
            .setOngoing(true)
            .addAction(0, "Stop sharing", stop)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTICE_ID, notification, type)
    }

    override fun onDestroy() {
        running = false
        val url = chatUrl
        // Told on a thread of its own, since this service's own work is being cancelled.
        if (url != null) {
            val key = Device.key(this)
            Thread {
                runCatching {
                    val connection = URL("$url?control=stop").openConnection() as HttpURLConnection
                    connection.connectTimeout = 4000
                    connection.readTimeout = 4000
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    CallKey.sign(connection)
                    connection.outputStream.use { it.write(JSONObject().put("key", key).toString().toByteArray()) }
                    connection.responseCode
                    connection.disconnect()
                }
            }.start()
        }
        scope.cancel()
        runCatching { display?.release() }
        runCatching { publisher?.stop(); publisher?.release() }
        runCatching { projection?.stop() }
        onStopped?.invoke()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ScreenShare"
        private const val CHANNEL = "screen"
        private const val NOTICE_ID = 3
        private const val ACTION_STOP = "app.x6call.STOP_SCREEN"
        private const val EXTRA_GRANT = "grant"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_WHIP = "whip"
        private const val EXTRA_CHAT = "chat"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PLACE = "place"

        /** True while the screen is going out. */
        @Volatile var running = false
            private set

        /** Told (on the main thread) when the sharing has ended, however it ended. */
        var onStopped: (() -> Unit)? = null

        /** Starts sharing with what Android's own question returned ([code], [grant]). */
        fun start(context: Context, code: Int, grant: Intent, whipUrl: String, chatUrl: String, name: String, place: Int) {
            context.startForegroundService(
                Intent(context, ScreenShareService::class.java)
                    .putExtra(EXTRA_CODE, code).putExtra(EXTRA_GRANT, grant)
                    .putExtra(EXTRA_WHIP, whipUrl).putExtra(EXTRA_CHAT, chatUrl)
                    .putExtra(EXTRA_NAME, name).putExtra(EXTRA_PLACE, place),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenShareService::class.java))
        }
    }
}

/**
 * Lets a person in the call work this phone while its screen is shared. It does nothing unless
 * the phone's owner switches it on in the phone's Accessibility settings, shares the screen, and
 * allows one named person; it reads nothing from the screen, and only plays taps and swipes.
 */
class RemoteControlService : AccessibilityService() {

    override fun onServiceConnected() {
        running = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        running = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    /** A tap at ([x], [y]), or a swipe from there to ([x2], [y2]); each 0..1 across the screen. */
    fun play(x: Float, y: Float, x2: Float?, y2: Float?) {
        if (!ScreenShareService.running) return
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(x * metrics.widthPixels, y * metrics.heightPixels)
            if (x2 != null && y2 != null) lineTo(x2 * metrics.widthPixels, y2 * metrics.heightPixels)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, if (x2 != null) 300L else 60L)
        runCatching { dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null) }
    }

    companion object {
        /** The service, while the owner has it switched on. */
        @Volatile var running: RemoteControlService? = null
            private set
    }
}
