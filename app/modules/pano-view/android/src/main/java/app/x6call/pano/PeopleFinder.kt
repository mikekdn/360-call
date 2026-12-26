package app.x6call.pano

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Finds the people in a picture of the 360 view, for "Follow movement": the view is held on a scene
 * only while a person is moving in it. The same detector and sums as in the Android app
 * (PeopleFinder.kt there). Where it cannot be started nobody is ever found, and the view is held for no one.
 */
internal class PeopleFinder(context: Context) : AutoCloseable {
    private val detector: ObjectDetector? = runCatching {
        ObjectDetector.createFromOptions(
            context.applicationContext,
            ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").build())
                .setRunningMode(RunningMode.IMAGE)
                .setCategoryAllowlist(listOf("person"))
                .setScoreThreshold(0.4f)
                .setMaxResults(6)
                .build(),
        )
    }.onFailure { Log.w("360Call", "The person detector could not be started", it) }.getOrNull()

    /** The people in [view], drawn when it pointed to [yaw] and [pitch] and was [tanV] tall (the tangent of half its height). Takes a moment. */
    fun find(view: Bitmap, yaw: Double, pitch: Double, tanV: Double): List<Map<String, Double>> {
        val found = detector?.detect(BitmapImageBuilder(view).build())?.detections() ?: return emptyList()
        val aspect = view.width.toDouble() / view.height
        // Which way a point of the picture lies: across and down are 0 to 1 from its top left corner.
        fun direction(across: Double, down: Double): Pair<Double, Double> {
            val x = (across * 2 - 1) * tanV * aspect
            val y = (1 - down * 2) * tanV
            // Tipped up by the view's pitch, then turned by its yaw.
            val up = y * cos(pitch) + sin(pitch)
            val ahead = cos(pitch) - y * sin(pitch)
            return (yaw + atan2(x, ahead)) to atan2(up, hypot(x, ahead))
        }
        return found.map { one ->
            val box = one.boundingBox()
            val left = (box.left / view.width).toDouble()
            val right = (box.right / view.width).toDouble()
            val top = (box.top / view.height).toDouble()
            val bottom = (box.bottom / view.height).toDouble()
            val middle = direction((left + right) / 2, (top + bottom) / 2)
            val side = direction(right, (top + bottom) / 2)
            val head = direction((left + right) / 2, top)
            mapOf("yaw" to middle.first, "pitch" to middle.second, "wide" to abs(side.first - middle.first), "tall" to abs(head.second - middle.second))
        }
    }

    override fun close() { detector?.close() }
}
