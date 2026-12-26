package app.x6call

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.LookDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shows one video feed, cropped to fill the view.
 *
 * WebRTC's own on-screen view is a SurfaceView, which cannot be layered freely; the call screen
 * stacks two feeds and swaps them, so this draws onto an ordinary TextureView instead.
 */
class FeedView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TextureView(context, attrs), VideoSink, TextureView.SurfaceTextureListener {

    private val renderer = EglRenderer("FeedView")
    private var started = false
    private val drawer = LookDrawer()

    /**
     * Set for a feed that is a whole 360 picture: it is then shown as someone looking around in
     * it sees it, in the direction last given to [look], and not as the flat picture it is.
     */
    var around = false
        set(value) {
            field = value
            drawer.around = value
            updateAspect(width, height)
        }

    /** Points the view of a 360 picture ([around]): radians, right and up. It glides there unless [atOnce]. */
    fun look(yaw: Double, pitch: Double, atOnce: Boolean) = drawer.look(yaw.toFloat(), pitch.toFloat(), atOnce)

    init {
        surfaceTextureListener = this
        isOpaque = true
    }

    /** Call before frames arrive; [sharedContext] is the sender's, so frames need no copying. */
    fun start(sharedContext: EglBase.Context) {
        if (started) return
        renderer.init(sharedContext, EglBase.CONFIG_PLAIN, drawer)
        started = true
        surfaceTexture?.let {
            renderer.createEglSurface(it)
            updateAspect(width, height)
        }
    }

    /** Call before the sender that owns the shared context is released. */
    fun stop() {
        if (!started) return
        started = false
        renderer.release()
    }

    fun mirror(on: Boolean) = renderer.setMirror(on)

    /** While true nothing is drawn (low-power mode: the screen is dark anyway). */
    @Volatile
    var paused = false

    /** Handed every frame as it arrives, drawn or not, on the thread that brings it. */
    @Volatile
    var watcher: ((VideoFrame) -> Unit)? = null

    override fun onFrame(frame: VideoFrame) {
        watcher?.invoke(frame)
        if (started && !paused) renderer.onFrame(frame)
    }

    private fun updateAspect(width: Int, height: Int) {
        // (A 360 picture is handed over whole, uncropped: the drawer picks the part to show.)
        if (!started) return
        if (around) renderer.setLayoutAspectRatio(0f)
        else if (width > 0 && height > 0) renderer.setLayoutAspectRatio(width.toFloat() / height)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (!started) return
        renderer.createEglSurface(surface)
        updateAspect(width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) =
        updateAspect(width, height)

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (started) {
            // The renderer must let go of the surface before Android frees it.
            val released = CountDownLatch(1)
            renderer.releaseEglSurface { released.countDown() }
            released.await(1, TimeUnit.SECONDS)
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
}
