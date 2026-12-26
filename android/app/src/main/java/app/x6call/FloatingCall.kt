package app.x6call

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import androidx.core.content.ContextCompat

/**
 * Keeps a call on screen as a small floating window when the app is left (Home, or switching to
 * another app): Android's picture-in-picture. The window shows the call's picture and a few
 * buttons, given as [Button]s; tapping it brings the call screen back.
 *
 * The call screen owns one of these: call [update] whenever the buttons or [inCall] change,
 * [enter] from onUserLeaveHint, and [release] from onDestroy.
 */
class FloatingCall(private val activity: Activity, private val inCall: () -> Boolean) {

    /** One button on the floating window. */
    class Button(val icon: Int, val label: String, val onPress: () -> Unit)

    private var buttons: List<Button> = emptyList()
    private val action = "${activity.packageName}.FLOATING_CALL.${System.identityHashCode(activity)}"

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            buttons.getOrNull(intent.getIntExtra(EXTRA_BUTTON, -1))?.onPress?.invoke()
        }
    }

    init {
        ContextCompat.registerReceiver(activity, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Sets the buttons and whether leaving the app now would float the call. */
    fun update(buttons: List<Button>) {
        this.buttons = buttons
        runCatching { activity.setPictureInPictureParams(params()) }
    }

    /** Shrinks the call to its floating window, if a call is on. */
    fun enter() {
        if (!inCall() || activity.isInPictureInPictureMode) return
        runCatching { activity.enterPictureInPictureMode(params()) }
    }

    fun release() {
        runCatching { activity.unregisterReceiver(receiver) }
    }

    private fun params(): PictureInPictureParams {
        val upright = activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(if (upright) Rational(9, 16) else Rational(16, 9))
            .setActions(
                buttons.mapIndexed { index, button ->
                    val press = PendingIntent.getBroadcast(
                        activity, index,
                        Intent(action).setPackage(activity.packageName).putExtra(EXTRA_BUTTON, index),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    RemoteAction(Icon.createWithResource(activity, button.icon), button.label, button.label, press)
                },
            )
        // Newer Android floats the call by itself on the swipe home, which looks smoother.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(inCall())
        return builder.build()
    }

    private companion object {
        const val EXTRA_BUTTON = "button"
    }
}
