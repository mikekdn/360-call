package app.x6call.pano

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import java.io.File

/** A still of the largest moving picture on the screen, as a JPEG. */
internal object Snapshot {
    fun take(activity: Activity, path: String, tell: (Boolean) -> Unit) = activity.runOnUiThread {
        val pictures = mutableListOf<View>()
        fun look(view: View) {
            if (!view.isShown) return
            if (view is TextureView || view is SurfaceView) pictures += view
            if (view is ViewGroup) for (n in 0 until view.childCount) look(view.getChildAt(n))
        }
        look(activity.window.decorView)
        val keep = { made: Bitmap -> runCatching { File(path).outputStream().use { made.compress(Bitmap.CompressFormat.JPEG, 92, it) } }.getOrDefault(false) }
        when (val largest = pictures.maxByOrNull { it.width * it.height }) {
            is TextureView -> tell(largest.bitmap?.let { made -> keep(made).also { made.recycle() } } ?: false)
            is SurfaceView -> {
                val made = Bitmap.createBitmap(largest.width.coerceAtLeast(1), largest.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                runCatching { PixelCopy.request(largest, made, { answer -> tell(answer == PixelCopy.SUCCESS && keep(made)) }, Handler(Looper.getMainLooper())) }.onFailure { tell(false) }
            }
            else -> tell(false)
        }
    }
}
