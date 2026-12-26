package app.x6call

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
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

    init {
        surfaceTextureListener = this
        isOpaque = true
    }

    /** Call before frames arrive; [sharedContext] is the sender's, so frames need no copying. */
    fun start(sharedContext: EglBase.Context) {
        if (started) return
        renderer.init(sharedContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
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

    override fun onFrame(frame: VideoFrame) {
        if (started && !paused) renderer.onFrame(frame)
    }

    private fun updateAspect(width: Int, height: Int) {
        if (width > 0 && height > 0) renderer.setLayoutAspectRatio(width.toFloat() / height)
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
