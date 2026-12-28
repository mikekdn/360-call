package app.x6call.pano

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.ReactContext
import com.facebook.react.bridge.UiThreadUtil
import com.facebook.react.jstasks.HeadlessJsTaskConfig
import com.facebook.react.jstasks.HeadlessJsTaskContext
import com.facebook.react.uimanager.UIManagerHelper
import com.facebook.react.uimanager.common.UIManagerType
import com.oney.WebRTCModule.OwnPicture
import com.oney.WebRTCModule.WebRTCModule
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record
import org.webrtc.VideoTrack
import java.lang.ref.WeakReference

/** Which picture to draw: the connection it came in on (react-native-webrtc's number) and the track's id. */
class TrackRef : Record {
    @Field val link: Int = -1
    @Field val id: String = ""
}

/** The parts of the call that have to be Android's own: the 360 drawing, where the sound comes out, and how the phone is held. */
class PanoViewModule : Module() {

    @Volatile private var sharp: SharpCut? = null
    private fun stopSharp() { sharp = null } // (it ends when its track is let go of)

    override fun definition() = ModuleDefinition {
        Name("PanoView")
        Events("onMotion", "onOpened", "onWifiAnswer", "onSmallWindow")

        Function("startSound") { startSound() }
        Function("stopSound") { stopSound() }
        Function("startMotion") { startMotion() }
        Function("stopMotion") { stopMotion() }
        Function("soundRoutes") { soundRoutes() }
        Function("setSoundRoute") { id: String -> setSoundRoute(id) }
        Function("keepCall") { title: String? -> CallService.setCall(context, title); keepTimersGoing() }
        Function("listen") { on: Boolean -> CallService.setListening(context, on); keepTimersGoing() }
        Function("ring") { room: String, title: String, text: String -> CallService.ring(context, room, title, text); overLockScreen(true) }
        Function("stopRinging") { CallService.stopRinging(context) }
        Function("overLockScreen") { on: Boolean -> overLockScreen(on) }
        Function("opened") { readOpened(activity?.intent) }
        OnNewIntent { intent -> readOpened(intent)?.let { sendEvent("onOpened", it) } }
        Function("lastEnds") { lastEnds() }
        AsyncFunction("hostWifi") { offer: String -> wifi.host(offer) { sendEvent("onWifiAnswer", mapOf("answer" to it)) } }
        AsyncFunction("openWifi") { address: String, port: Int, key: String -> wifi.open(address, port, key) }
        AsyncFunction("answerWifi") { answer: String -> wifi.answer(answer) }
        Function("stopWifi") { wifi.stop() }
        AsyncFunction("startSharp") { of: String, promise: Promise ->
            val calls = (appContext.reactContext as? ReactContext)?.getNativeModule(WebRTCModule::class.java) ?: throw CodedException("The call is not ready.")
            val whole = calls.getTrack(-1, of) as? VideoTrack ?: throw CodedException("There is no 360 picture to cut from.")
            val cut = SharpCut(whole)
            sharp = cut
            OwnPicture.give(calls, cut) { made -> if (made != null) promise.resolve(made) else promise.reject(CodedException("The sharp picture could not be made.")) }
        }
        Function("lookSharp") { plan: List<Double> -> sharp?.plan = if (plan.size == 9) FloatArray(9) { plan[it].toFloat() } else null }
        Function("stopSharp") { stopSharp() }
        AsyncFunction("snapshot") { path: String, promise: Promise -> activity?.let { Snapshot.take(it, path) { taken -> promise.resolve(taken) } } ?: promise.resolve(false) }
        Function("smallWindow") { on: Boolean -> smallWindow(on) }
        OnUserLeavesActivity { if (floats && Build.VERSION.SDK_INT < 31) runCatching { activity?.enterPictureInPictureMode(windowShape(false)) } }
        OnActivityEntersBackground { keepDrawing() }
        OnDestroy {
            watched?.get()?.removeOnPictureInPictureModeChangedListener(windowChanged)
            stopMotion()
            appContext.reactContext?.let { CallService.setListening(it, false); CallService.setCall(it, null) }
        }

        View(PanoView::class) {
            Events("onNumbers")
            Prop("around") { view: PanoView, track: TrackRef? -> view.show(track, sharp = false) }
            Prop("sharp") { view: PanoView, track: TrackRef? -> view.show(track, sharp = true) }
            AsyncFunction("look") { view: PanoView, yaw: Double, pitch: Double, tanV: Double -> view.look(yaw, pitch, tanV) }
            AsyncFunction("smallPicture") { view: PanoView, across: Int, down: Int -> view.smallPicture(across, down) }
            AsyncFunction("people") { view: PanoView, _: Double, _: Double, promise: Promise -> view.people(promise) }
            OnViewDestroys { view: PanoView -> view.release() }
        }
    }

    private val context: Context get() = requireNotNull(appContext.reactContext)
    private val audio get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** A call's sound comes out of the loudspeaker, unless a headset is connected. */
    private fun startSound() {
        val audio = audio
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val headsets = setOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            )
            val devices = audio.availableCommunicationDevices
            (devices.firstOrNull { it.type in headsets } ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER })
                ?.let { audio.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = true
        }
    }

    private fun stopSound() {
        val audio = audio
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
    }

    /** Where the sound can come out now, and where it does. (Before Android 12 there is only speaker or not.) */
    private fun soundRoutes(): List<Map<String, Any>> {
        val audio = audio
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION") val loud = audio.isSpeakerphoneOn
            return listOf(mapOf("id" to "speaker", "name" to "Speaker", "on" to loud), mapOf("id" to "phone", "name" to "Phone or headset", "on" to !loud))
        }
        val now = audio.communicationDevice?.id
        return audio.availableCommunicationDevices.map { mapOf("id" to it.id.toString(), "name" to nameOf(it), "on" to (it.id == now)) }.distinctBy { it["name"] }
    }

    private fun nameOf(device: AudioDeviceInfo) = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> "Headphones"
        else -> device.productName?.toString()?.ifBlank { null } ?: "Bluetooth"
    }

    private fun setSoundRoute(id: String) {
        val audio = audio
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.availableCommunicationDevices.firstOrNull { it.id.toString() == id }?.let { audio.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = id == "speaker"
        }
    }

    /**
     * How the app's last runs ended, where that was a crash or a freeze: Android remembers it, also
     * for a crash in a native library, which nothing in the app can catch.
     */
    private fun lastEnds(): List<Map<String, Any>> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val manager = context.getSystemService(android.app.ActivityManager::class.java)
        return manager.getHistoricalProcessExitReasons(context.packageName, 0, 8).mapNotNull { end ->
            val kind = when (end.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "app crash"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                android.app.ApplicationExitInfo.REASON_ANR -> "app froze"
                else -> return@mapNotNull null
            }
            // A freeze is told in words. A native crash is a packed record: its readable pieces are the names of what was running.
            val trace = runCatching {
                val bytes = end.traceInputStream?.use { it.readBytes() } ?: return@runCatching ""
                if (kind == "app froze") String(bytes).take(30_000)
                else Regex("[ -~]{5,}").findAll(String(bytes, Charsets.ISO_8859_1)).map { it.value }.distinct().take(600).joinToString("\n")
            }.getOrDefault("")
            mapOf("at" to end.timestamp.toDouble(), "kind" to kind, "what" to end.description.orEmpty(), "trace" to trace)
        }
    }

    private val wifi = SameWifi()
    private val activity get() = appContext.currentActivity

    /**
     * React Native stops the shared code's clocks while the app is not on screen, unless a task runs.
     * So one runs for as long as there is a call or a room to listen to. (index.ts has its other half.)
     */
    private var task: Int? = null
    private fun keepTimersGoing() {
        val react = appContext.reactContext as? ReactContext ?: return
        UiThreadUtil.runOnUiThread {
            val tasks = HeadlessJsTaskContext.getInstance(react)
            val wanted = CallService.call != null || CallService.listening
            val running = task?.let { tasks.isTaskRunning(it) } == true
            if (wanted && !running) task = runCatching { tasks.startTask(HeadlessJsTaskConfig("KeepGoing", Arguments.createMap(), 0, true)) }.getOrNull()
            else if (!wanted && running) { runCatching { tasks.finishTask(task!!) }; task = null }
        }
    }

    /** A ringing call may show over the lock screen; nothing else may. */
    private fun overLockScreen(on: Boolean) {
        val shown = activity ?: return
        shown.runOnUiThread { if (Build.VERSION.SDK_INT >= 27) { shown.setShowWhenLocked(on); shown.setTurnScreenOn(on) } }
    }

    /** Which room's ringing notice opened the app, and whether with "Answer". Told once. */
    private fun readOpened(intent: Intent?): Map<String, Any>? {
        val room = intent?.getStringExtra(CallService.ROOM) ?: return null
        val answer = intent.getBooleanExtra(CallService.ANSWER, false)
        intent.removeExtra(CallService.ROOM)
        CallService.stopRinging(context)
        return mapOf("room" to room, "answer" to answer)
    }
    private var floats = false

    private fun windowShape(byItself: Boolean) = PictureInPictureParams.Builder().setAspectRatio(Rational(3, 4))
        .apply { if (Build.VERSION.SDK_INT >= 31) { setAutoEnterEnabled(byItself); setSeamlessResizeEnabled(false) } }.build()

    /** While [on], leaving the app keeps its picture in a small window over the other apps. */
    private fun smallWindow(on: Boolean) {
        floats = on
        activity?.let { shown -> shown.runOnUiThread {
            if (shown is ComponentActivity && watched?.get() !== shown) {
                watched?.get()?.removeOnPictureInPictureModeChangedListener(windowChanged)
                shown.addOnPictureInPictureModeChangedListener(windowChanged)
                watched = WeakReference(shown)
            }
            runCatching { shown.setPictureInPictureParams(windowShape(on)) }
        } }
    }

    private var watched: WeakReference<ComponentActivity>? = null
    private val windowChanged = Consumer<PictureInPictureModeChangedInfo> { now ->
        keepDrawing()
        sendEvent("onSmallWindow", mapOf("on" to now.isInPictureInPictureMode))
    }

    /**
     * In the small window Android counts the app as paused, and React Native then puts nothing new on
     * the screen, though it can be seen. So its drawing is told to go on, for as long as the window is
     * there. (Looked at a moment later: React Native hears of the pause at the same time as this does.)
     */
    private fun keepDrawing() {
        Handler(Looper.getMainLooper()).post {
            val shown = activity as? ComponentActivity ?: return@post
            if (shown.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@post // (it draws by itself)
            val react = appContext.reactContext as? ReactContext ?: return@post
            val drawing = UIManagerHelper.getUIManager(react, UIManagerType.FABRIC) as? LifecycleEventListener ?: return@post
            if (shown.isInPictureInPictureMode) drawing.onHostResume() else drawing.onHostPause()
        }
    }

    private var listener: SensorEventListener? = null

    /** Tells which way the phone's back points, in a frame of east, north and up. */
    private fun startMotion() {
        stopMotion()
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        val turned = FloatArray(9)
        val made = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                // The third column is where the front of the phone points, so the back is its opposite.
                SensorManager.getRotationMatrixFromVector(turned, event.values)
                sendEvent("onMotion", mapOf("x" to -turned[2].toDouble(), "y" to -turned[5].toDouble(), "z" to -turned[8].toDouble()))
            }
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
        }
        listener = made
        sensors.registerListener(made, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun stopMotion() {
        val made = listener ?: return
        listener = null
        (context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(made)
    }
}
