package app.x6call.pano

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import com.facebook.react.bridge.ReactContext
import com.oney.WebRTCModule.EglUtils
import com.oney.WebRTCModule.WebRTCModule
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.Promise
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.webrtc.VideoTrack
import java.util.concurrent.Executors
import kotlin.math.max

/** The look-around view on the screen. The drawing itself is PanoDrawer's. */
class PanoView(context: Context, appContext: AppContext) : ExpoView(context, appContext), TextureView.SurfaceTextureListener {

    private val onNumbers by EventDispatcher()
    private val main = Handler(Looper.getMainLooper())
    private val drawer = PanoDrawer(EglUtils.getRootEglBaseContext()) { numbers -> main.post { onNumbers(numbers) } }
    private val surface = TextureView(context)

    /** One of the two pictures: which track was asked for, and the one being drawn. */
    private class Shown(val slot: PanoDrawer.Slot) {
        var wanted: TrackRef? = null
        var track: VideoTrack? = null
    }
    private val around = Shown(drawer.around)
    private val sharp = Shown(drawer.sharp)

    init {
        surface.surfaceTextureListener = this
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun show(track: TrackRef?, sharp: Boolean) {
        val shown = if (sharp) this.sharp else around
        if (shown.wanted?.link == track?.link && shown.wanted?.id == track?.id) return
        shown.track?.let { old -> runCatching { old.removeSink(shown.slot) } } // (it may be gone with its connection)
        shown.track = null
        shown.wanted = track
        shown.slot.clear()
        if (track != null) attach(shown, track, triesLeft = 20)
    }

    private fun attach(shown: Shown, track: TrackRef, triesLeft: Int) {
        if (shown.wanted !== track) return
        val calls = (appContext.reactContext as? ReactContext)?.getNativeModule(WebRTCModule::class.java)
        val found = runCatching { calls?.getTrack(track.link, track.id) as? VideoTrack }.getOrNull()
        if (found != null) {
            found.addSink(shown.slot)
            shown.track = found
        } else if (triesLeft > 0) {
            main.postDelayed({ attach(shown, track, triesLeft - 1) }, 100)
        }
    }

    private var aim = Triple(0.0, 0.0, 1.0)

    fun look(yaw: Double, pitch: Double, tanV: Double) {
        aim = Triple(yaw, pitch, tanV)
        drawer.look(yaw.toFloat(), pitch.toFloat(), tanV.toFloat())
    }

    private var finder: PeopleFinder? = null
    private val looking = Executors.newSingleThreadExecutor()

    /** The people in the view as it is drawn now. The looking is done elsewhere, one look at a time. */
    fun people(promise: Promise) {
        val (yaw, pitch, tanV) = aim
        val picture = runCatching { if (width > 0) surface.getBitmap(480, max(2, 480 * height / width)) else null }.getOrNull()
        if (picture == null) return promise.resolve(emptyList<Map<String, Double>>())
        runCatching {
            looking.execute {
                val found = runCatching { (finder ?: PeopleFinder(context).also { finder = it }).find(picture, yaw, pitch, tanV) }.getOrDefault(emptyList())
                picture.recycle()
                promise.resolve(found)
            }
        }.onFailure { promise.resolve(emptyList<Map<String, Double>>()) } // (the view is gone)
    }

    fun smallPicture(across: Int, down: Int): ByteArray = drawer.smallPicture(across, down)

    fun release() {
        show(null, sharp = false)
        show(null, sharp = true)
        drawer.release()
        looking.execute { finder?.close() }
        looking.shutdown()
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = drawer.setSurface(texture, width, height)
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = drawer.setSize(width, height)
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        drawer.dropSurface()
        return true
    }
}
