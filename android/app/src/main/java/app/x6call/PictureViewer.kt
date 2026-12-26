package app.x6call

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * A picture from the chat, large: over the whole screen, with two fingers (or a double tap) to
 * look closer, a drag to move about while close, a swipe sideways to the room's other pictures,
 * and buttons to save it and to close.
 */
object PictureViewer {

    /** An image that can be pinched larger and dragged about; [onSwipe] is told of a sideways flick while not enlarged. */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    private class ZoomView(context: Context, private val onSwipe: (step: Int) -> Unit, private val onTap: () -> Unit) : ImageView(context) {
        private var scale = 1f
        private var moveX = 0f
        private var moveY = 0f

        private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scale = (scale * detector.scaleFactor).coerceIn(1f, 6f)
                place()
                return true
            }
        })
        private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                scale = if (scale > 1f) 1f else 2.5f
                place()
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap(); return true }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scale <= 1f) return false
                moveX -= dx
                moveY -= dy
                place()
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (scale > 1f || abs(vx) < abs(vy) * 1.5f || abs(vx) < 800f) return false
                onSwipe(if (vx < 0) 1 else -1)
                return true
            }
        })

        init {
            scaleType = ScaleType.MATRIX
            setOnTouchListener { _, event ->
                pinch.onTouchEvent(event)
                gestures.onTouchEvent(event)
                true
            }
        }

        fun reset() {
            scale = 1f
            place()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            place()
        }

        /** Fits the picture to the view, then enlarges it about the middle and moves it, never past its edges. */
        private fun place() {
            val picture = drawable ?: return
            if (width == 0 || height == 0) return
            val fit = minOf(width.toFloat() / picture.intrinsicWidth, height.toFloat() / picture.intrinsicHeight)
            val shownW = picture.intrinsicWidth * fit * scale
            val shownH = picture.intrinsicHeight * fit * scale
            val spareX = maxOf(0f, (shownW - width) / 2)
            val spareY = maxOf(0f, (shownH - height) / 2)
            if (scale <= 1f) { moveX = 0f; moveY = 0f }
            moveX = moveX.coerceIn(-spareX, spareX)
            moveY = moveY.coerceIn(-spareY, spareY)
            imageMatrix = Matrix().apply {
                setScale(fit * scale, fit * scale)
                postTranslate((width - shownW) / 2 + moveX, (height - shownH) / 2 + moveY)
            }
        }

        override fun setImageBitmap(bitmap: android.graphics.Bitmap?) {
            super.setImageBitmap(bitmap)
            reset()
        }
    }

    /**
     * Shows [pictures] (the room's picture messages, oldest first) starting at [start].
     * [save] is what the Save button does with the one on show.
     */
    fun show(
        activity: Activity, scope: CoroutineScope, roomUrl: String,
        pictures: List<ChatClient.Message>, start: Int, save: (ChatClient.Message) -> Unit,
    ) {
        if (pictures.isEmpty()) return
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar)
        var at = start.coerceIn(0, pictures.lastIndex)
        var loading: Job? = null
        val name = TextView(activity).apply {
            setTextColor(Color.argb(0xBF, 0xFF, 0xFF, 0xFF))
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
        }
        lateinit var view: ZoomView
        fun load() {
            val message = pictures[at]
            name.text = if (pictures.size > 1) "${message.fileName}   ${at + 1} of ${pictures.size}" else message.fileName
            view.setImageDrawable(null)
            loading?.cancel()
            loading = scope.launch { ChatFiles.picture(roomUrl, message.fileId, edge = 2400)?.let { view.setImageBitmap(it) } }
        }
        view = ZoomView(activity, onSwipe = { step ->
            val next = at + step
            if (next in pictures.indices) { at = next; load() }
        }, onTap = {})
        fun pill(label: String, act: () -> Unit) = TextView(activity).apply {
            text = label
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.pill_input)
            setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener { act() }
        }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(24))
            addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(pill("Save") { save(pictures[at]) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(8) })
            addView(pill("✕") { dialog.dismiss() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(8) })
        }
        dialog.setContentView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        })
        dialog.setOnDismissListener { loading?.cancel() }
        dialog.window?.setLayout(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        dialog.show()
        load()
    }
}
