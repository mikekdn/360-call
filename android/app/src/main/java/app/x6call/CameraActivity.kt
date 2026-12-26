package app.x6call

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import java.io.File

/**
 * The chat's own camera. A tap on the round button takes a photo; holding it records a video
 * for as long as it is held, up to [ChatFiles.VIDEO_SECONDS], while a blue bar runs round the
 * button to show how much of that time is used. Either one is handed back to be sent at once
 * (the result's data is the file's address).
 */
class CameraActivity : AppCompatActivity() {

    /** The round button: a white rim, a disc inside it, and the blue bar while recording. */
    private class Shutter(context: Context) : View(context) {
        /** How much of the longest video has been recorded, 0 to 1. */
        var part = 0f
            set(value) { field = value; invalidate() }
        var recording = false
            set(value) { field = value; invalidate() }
        var pressedDown = false
            set(value) { field = value; invalidate() }

        private val density = resources.displayMetrics.density
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5 * density
            color = Color.WHITE
        }
        private val bar = Paint(rim).apply {
            strokeWidth = 8 * density
            strokeCap = Paint.Cap.ROUND
            color = Color.rgb(0x00, 0x84, 0xFF)
        }
        private val disc = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val x = width / 2f
            val y = height / 2f
            val edge = minOf(x, y) - 5 * density
            canvas.drawCircle(x, y, edge, rim)
            if (recording) canvas.drawArc(x - edge, y - edge, x + edge, y + edge, -90f, 360f * part, false, bar) // from the top, clockwise
            disc.color = if (recording) Color.rgb(0xF0, 0x28, 0x49) else if (pressedDown) Color.LTGRAY else Color.WHITE
            canvas.drawCircle(x, y, if (recording) edge * 0.45f else edge - 8 * density, disc)
        }
    }

    private lateinit var preview: PreviewView
    private lateinit var shutter: Shutter
    private lateinit var hint: TextView
    private var provider: ProcessCameraProvider? = null
    private var photos: ImageCapture? = null
    private var videos: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var recordingSince = 0L
    private var front = false
    private var done = false

    /** The picture is kept upright however the phone is held, though this screen itself does not turn. */
    private val turned by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN || recording != null) return
                val rotation = when (degrees) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                photos?.targetRotation = rotation
                videos?.targetRotation = rotation
            }
        }
    }

    /** Becomes a video once the button has been held this long. */
    private val startVideo = Runnable { beginVideo() }

    /** Moves the bar on while recording, and stops at the longest video. */
    private val tick = object : Runnable {
        override fun run() {
            if (recording == null) return
            val passed = SystemClock.elapsedRealtime() - recordingSince
            val whole = ChatFiles.VIDEO_SECONDS * 1000L
            shutter.part = (passed.toFloat() / whole).coerceIn(0f, 1f)
            hint.text = "0:%02d / 0:%02d".format(passed / 1000, ChatFiles.VIDEO_SECONDS)
            if (passed >= whole) endVideo() else shutter.postOnAnimation(this)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        shutter = Shutter(this).apply { contentDescription = "Take a photo; hold to record a video" }
        hint = TextView(this).apply {
            text = "Tap for a photo, hold for a video"
            setTextColor(Color.WHITE)
            textSize = 14f
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            gravity = Gravity.CENTER
        }
        fun roundButton(icon: Int, label: String, onPress: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            setBackgroundResource(R.drawable.round_button)
            backgroundTintList = ColorStateList.valueOf(Color.argb(0x99, 0x20, 0x24, 0x34))
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = label
            setOnClickListener { onPress() }
        }
        val close = roundButton(R.drawable.ic_close, "Close the camera") { finish() }
        val flip = roundButton(R.drawable.ic_flip_camera, "Switch between the front and back camera") {
            if (recording == null) { front = !front; bind() }
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(close, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply { setMargins(dp(16), dp(48), 0, 0) })
        root.addView(shutter, FrameLayout.LayoutParams(dp(104), dp(104), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(56) })
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(176) })
        root.addView(flip, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(40), dp(82)) })
        setContentView(root)

        shutter.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    shutter.pressedDown = true
                    shutter.postDelayed(startVideo, HOLD_FOR_VIDEO_MS)
                }
                MotionEvent.ACTION_UP -> {
                    shutter.pressedDown = false
                    shutter.removeCallbacks(startVideo)
                    if (recording != null) endVideo() else takePhoto()
                }
                MotionEvent.ACTION_CANCEL -> {
                    shutter.pressedDown = false
                    shutter.removeCallbacks(startVideo)
                    if (recording != null) endVideo()
                }
            }
            true
        }

        ProcessCameraProvider.getInstance(this).also { waiting ->
            waiting.addListener({ provider = runCatching { waiting.get() }.getOrNull(); bind() }, mainExecutor)
        }
    }

    override fun onResume() { super.onResume(); if (::preview.isInitialized) turned.enable() }

    override fun onPause() {
        if (::preview.isInitialized) turned.disable()
        // Leaving the screen while recording keeps what was recorded so far.
        if (recording != null) endVideo()
        super.onPause()
    }

    private fun bind() {
        val cameras = provider ?: return fail()
        val which = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val view = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
        val photo = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
        val video = VideoCapture.withOutput(
            Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
                .setTargetVideoEncodingBitRate(4_000_000)
                .build()
        )
        cameras.unbindAll()
        // (A few older cameras cannot do photo and video together: those take photos only.)
        runCatching { cameras.bindToLifecycle(this, which, view, photo, video); videos = video }
            .recoverCatching { cameras.unbindAll(); cameras.bindToLifecycle(this, which, view, photo); videos = null }
            .onSuccess { photos = photo }
            .onFailure { if (front) { front = false; bind() } else fail() }
    }

    private fun fail() {
        android.widget.Toast.makeText(this, "The camera could not be opened.", android.widget.Toast.LENGTH_LONG).show()
        finish()
    }

    private fun takePhoto() {
        val capture = photos ?: return
        if (done) return
        done = true
        val file = ChatFiles.newPhotoFile(this, video = false)
        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(), mainExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(saved: ImageCapture.OutputFileResults) = finishWith(file)
                override fun onError(error: ImageCaptureException) {
                    done = false
                    hint.text = "The photo could not be taken. Try again."
                }
            },
        )
    }

    @SuppressLint("MissingPermission") // sound is recorded only where the microphone is allowed
    private fun beginVideo() {
        val capture = videos
        if (capture == null) { hint.text = "This camera takes photos only."; return }
        if (done || recording != null) return
        val file = ChatFiles.newPhotoFile(this, video = true)
        val heard = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        recording = capture.output.prepareRecording(this, FileOutputOptions.Builder(file).build())
            .apply { if (heard) withAudioEnabled() }
            .start(mainExecutor) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    recording = null
                    shutter.recording = false
                    // (Stopped at once, a recording can hold nothing at all.)
                    if (file.length() > 0 && !isFinishing && event.error != VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) finishWith(file)
                    else { file.delete(); shutter.part = 0f; hint.text = "Hold a little longer for a video." }
                }
            }
        recordingSince = SystemClock.elapsedRealtime()
        shutter.part = 0f
        shutter.recording = true
        shutter.postOnAnimation(tick)
    }

    private fun endVideo() {
        recording?.stop()
        shutter.removeCallbacks(tick)
    }

    private fun finishWith(file: File) {
        setResult(RESULT_OK, Intent().setData(ChatFiles.uriOf(this, file)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        finish()
    }

    companion object {
        private const val HOLD_FOR_VIDEO_MS = 350L
    }
}
