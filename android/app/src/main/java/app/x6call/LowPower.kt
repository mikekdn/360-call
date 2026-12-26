package app.x6call

import android.app.Activity
import android.graphics.Color
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Low-power mode for a phone left sending a call for hours, such as a baby monitor: the screen
 * goes black at its dimmest (on these phones' screens black pixels are switched off, so this is
 * close to having the screen off, while the call keeps running as it would not with the screen
 * really off), touches do nothing, and [onChange] lets the screen stop drawing its pictures.
 * A double tap brings everything back.
 */
class LowPower(
    private val activity: Activity,
    /** Presses the call's own microphone button; [showMic] is then told the new state. */
    private val toggleMic: () -> Unit,
    private val onChange: (on: Boolean) -> Unit,
) {

    var on = false
        private set

    // The one control left in the dark: the microphone, for whether the call carries sound.
    private val mic = android.widget.ImageButton(activity).apply {
        setBackgroundResource(R.drawable.round_button)
        setOnClickListener {
            // While faded out it is not a button: the touch only brings the screen's few things back.
            if (alpha > 0.5f) toggleMic()
            showHint()
        }
    }

    /** Shows whether the microphone is on, on the dark screen's button. */
    fun showMic(muted: Boolean) {
        mic.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        mic.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.argb(0xFF, 0x33, 0x33, 0x33))
        mic.imageTintList = android.content.res.ColorStateList.valueOf(Color.argb(0xCC, 0xFF, 0xFF, 0xFF))
        mic.contentDescription = activity.getString(if (muted) R.string.unmute else R.string.mute)
    }

    private val hint = TextView(activity).apply {
        text = activity.getString(R.string.low_power_hint)
        setTextColor(Color.argb(0x99, 0xFF, 0xFF, 0xFF))
        textSize = 16f
        gravity = Gravity.CENTER
    }
    private val fadeHint = Runnable {
        hint.animate().alpha(0f).setDuration(800)
        mic.animate().alpha(0f).setDuration(800)
    }

    private val taps = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onDoubleTap(event: MotionEvent): Boolean {
            leave()
            return true
        }
        // A single touch only says how to get out, then goes dark again.
        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            showHint()
            return true
        }
    })

    private val cover = FrameLayout(activity).apply {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        elevation = 100f
        addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val size = (56 * activity.resources.displayMetrics.density).toInt()
        addView(mic, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = size })
        @Suppress("ClickableViewAccessibility")
        setOnTouchListener { _, event -> taps.onTouchEvent(event); true }
    }

    private fun showHint() {
        hint.removeCallbacks(fadeHint)
        hint.animate().cancel()
        mic.animate().cancel()
        hint.alpha = 1f
        mic.alpha = 1f
        hint.postDelayed(fadeHint, 4000)
    }

    private fun brightness(value: Float) {
        activity.window.attributes = activity.window.attributes.apply { screenBrightness = value }
    }

    fun enter() {
        if (on) return
        on = true
        activity.findViewById<ViewGroup>(android.R.id.content)
            .addView(cover, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        brightness(0.01f)
        showHint()
        onChange(true)
    }

    fun leave() {
        if (!on) return
        on = false
        hint.removeCallbacks(fadeHint)
        (cover.parent as? ViewGroup)?.removeView(cover)
        brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        onChange(false)
    }
}
