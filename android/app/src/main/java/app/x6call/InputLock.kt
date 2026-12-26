package app.x6call

import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

/**
 * Child lock for a call screen: while locked, touches, the back gesture and other keys do nothing.
 * Holding volume up and volume down together unlocks, which small hands are unlikely to manage.
 *
 * The screen that owns this passes its touch and key events through [swallowTouch] and
 * [swallowKey] first. Android does not let an app block the home gesture; that still leaves the app.
 */
class InputLock(
    activity: ComponentActivity,
    private val hint: TextView,
    private val onChange: (locked: Boolean) -> Unit,
) {
    var locked = false
        private set

    private var volumeUpHeld = false
    private var volumeDownHeld = false
    private val hideHint = Runnable { hint.visibility = View.GONE }
    private val blockBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showHint()
    }

    init {
        activity.onBackPressedDispatcher.addCallback(activity, blockBack)
    }

    fun lock() {
        locked = true
        volumeUpHeld = false
        volumeDownHeld = false
        blockBack.isEnabled = true
        showHint()
        onChange(true)
    }

    private fun unlock() {
        locked = false
        blockBack.isEnabled = false
        hint.removeCallbacks(hideHint)
        hint.visibility = View.GONE
        onChange(false)
    }

    /** True if the touch must go no further. */
    fun swallowTouch(): Boolean {
        if (locked) showHint()
        return locked
    }

    /** True if the key press must go no further. */
    fun swallowKey(event: KeyEvent): Boolean {
        if (!locked) return false
        val held = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> volumeUpHeld = held
            KeyEvent.KEYCODE_VOLUME_DOWN -> volumeDownHeld = held
        }
        if (volumeUpHeld && volumeDownHeld) unlock() else if (held) showHint()
        return true
    }

    private fun showHint() {
        hint.removeCallbacks(hideHint)
        hint.visibility = View.VISIBLE
        hint.postDelayed(hideHint, HINT_VISIBLE_MS)
    }

    private companion object {
        const val HINT_VISIBLE_MS = 2500L
    }
}
