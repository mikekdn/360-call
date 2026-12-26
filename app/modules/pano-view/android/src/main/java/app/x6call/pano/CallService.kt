package app.x6call.pano

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps the app going while another app is on screen or the screen is off: during a call, and to
 * hear of messages and calls in its rooms (the server has no push). Android asks for a standing
 * notice for that. It ends when the app is swiped away. The listening itself is shared code
 * (src/app/listener.ts); this only lets it run.
 */
class CallService : Service() {
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == DECLINE) { stopRinging(this); return START_NOT_STICKY }
        val title = call
        if (!show(title) || (title == null && !listening)) { stopSelf(); return START_NOT_STICKY }
        if (awake == null) awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "360Call:call").apply { setReferenceCounted(false) }
        if (title != null) awake?.acquire(12 * 60 * 60 * 1000L) else awake?.release()
        return START_NOT_STICKY
    }

    private fun show(title: String?): Boolean {
        val (channel, name, weight) = if (title != null) Triple("call-now", "Call in progress", NotificationManager.IMPORTANCE_LOW) else Triple("listening", "Listening for messages and calls", NotificationManager.IMPORTANCE_MIN)
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(channel, name, weight))
        val notice = Notification.Builder(this, channel)
            .setContentTitle(title ?: "Listening for messages and calls")
            .apply { if (title != null) setContentText("Call in progress. Tap to go back to it.") }
            .setSmallIcon(if (title != null) android.R.drawable.stat_sys_phone_call else android.R.drawable.stat_notify_chat)
            .setContentIntent(open(this, null, null)).setOngoing(true).setShowWhen(false).build()
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                // (Android refuses a kind of use that the person has not allowed yet, so only those they have.)
                var uses = if (Build.VERSION.SDK_INT >= 34 && title == null) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                if (title != null && allowed(Manifest.permission.RECORD_AUDIO)) uses = uses or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (title != null && allowed(Manifest.permission.CAMERA)) uses = uses or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                startForeground(NOTICE, notice, uses)
            } else startForeground(NOTICE, notice)
            true
        } catch (problem: Exception) {
            // Everything goes on as long as the app is on screen.
            android.util.Log.w("360Call", "Nothing can go on in the background", problem)
            false
        }
    }

    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** The app was swiped away: nobody is left to run the call or to listen. */
    override fun onTaskRemoved(rootIntent: Intent?) { call = null; listening = false; stopSelf() }

    override fun onDestroy() {
        awake?.takeIf { it.isHeld }?.release()
        awake = null
        super.onDestroy()
    }

    companion object {
        private const val NOTICE = 360
        private const val RINGING = 361
        private const val DECLINE = "app.x6call.pano.DECLINE"
        const val ROOM = "app.x6call.pano.room"
        const val ANSWER = "app.x6call.pano.answer"

        /** The room of the call that is going on. */
        @Volatile var call: String? = null
            private set
        @Volatile var listening = false
            private set

        /** Also called when the microphone or camera has just been allowed, so that the notice covers them too. */
        fun setCall(context: Context, title: String?) { call = title; follow(context) }
        fun setListening(context: Context, on: Boolean) { listening = on; follow(context) }

        private fun follow(context: Context) {
            val intent = Intent(context, CallService::class.java)
            try {
                if (call == null && !listening) context.stopService(intent) else context.startForegroundService(intent)
            } catch (problem: Exception) { android.util.Log.w("360Call", "Nothing can go on in the background", problem) }
        }

        private fun open(context: Context, room: String?, answer: Boolean?): PendingIntent? {
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            if (room != null) intent.putExtra(ROOM, room).putExtra(ANSWER, answer == true)
            return PendingIntent.getActivity(context, if (room == null) 0 else if (answer == true) 2 else 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        /** Someone calls the room: the phone rings for half a minute with its own ringtone, over the lock screen too. */
        fun ring(context: Context, room: String, title: String, text: String) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("ringing", "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 600, 800, 600, 800)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
            val decline = PendingIntent.getService(context, 3, Intent(context, CallService::class.java).setAction(DECLINE), PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(context, "ringing")
                .setSmallIcon(android.R.drawable.stat_sys_phone_call).setContentTitle(text).setContentText(title)
                .setCategory(Notification.CATEGORY_CALL).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open(context, room, false)).setFullScreenIntent(open(context, room, false), true)
                .setOngoing(true).setAutoCancel(true).setTimeoutAfter(30_000)
                .addAction(Notification.Action.Builder(null, "Decline", decline).build())
                .addAction(Notification.Action.Builder(null, "Answer", open(context, room, true)).build())
                .build().apply { flags = flags or Notification.FLAG_INSISTENT }
            manager.notify(RINGING, notice)
        }
        fun stopRinging(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(RINGING)
    }
}
