package app.x6call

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
 * Finds the people in a picture of the 360 view, for "Follow movement": the view is held on a
 * scene only while a person is moving in it. Google's MediaPipe object detector does the looking,
 * told to report people only, with the model the web page uses too (viewer/vendor/detector,
 * packed into the app with the page; server/get-person-detector.ps1 fetches it). The web page
 * does the same (peopleIn in viewer/index.html). Where the detector cannot be started, or the
 * app was built without the model, nobody is ever found, and the tracker works on without
 * holding the view for anyone.
 */
class PeopleFinder(context: Context) : AutoCloseable {
    private val detector: ObjectDetector? = runCatching {
        ObjectDetector.createFromOptions(
            context.applicationContext,
            ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("vendor/detector/efficientdet_lite0.tflite").build())
                .setRunningMode(RunningMode.IMAGE)
                .setCategoryAllowlist(listOf("person"))
                .setScoreThreshold(0.4f)
                .setMaxResults(6)
                .build(),
        )
    }.onFailure { Log.w("PeopleFinder", "The person detector could not be started", it) }.getOrNull()

    val working get() = detector != null

    /**
     * The people in [view], a picture of the view when it pointed to [yaw] and [pitch] (radians)
     * and was [tanHalfTall] tall (the tangent of half its height: 1 for 90 degrees). Not for the
     * main thread: a look takes a moment.
     */
    fun find(view: Bitmap, yaw: Double, pitch: Double, tanHalfTall: Double): List<MotionTracker.Person> {
        val found = detector?.detect(BitmapImageBuilder(view).build())?.detections() ?: return emptyList()
        val aspect = view.width.toDouble() / view.height
        // Which way a point of the picture lies: across and down are 0 to 1 from its top left corner.
        fun direction(across: Double, down: Double): Pair<Double, Double> {
            val x = (across * 2 - 1) * tanHalfTall * aspect
            val y = (1 - down * 2) * tanHalfTall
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
            MotionTracker.Person(middle.first, middle.second, abs(side.first - middle.first), abs(head.second - middle.second))
        }
    }

    override fun close() {
        detector?.close()
    }
}
