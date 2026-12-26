package app.x6call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Tells the user, with a notification, when someone joins the room or writes in its chat while
 * the app is running but not on screen. It follows the room's chat on the server (joining is
 * written there as a line too), which needs no outside push service.
 *
 * Android only lets an app that is off screen keep a connection open if it says so with a
 * standing notification; that is the quiet "listening" notice this service shows. The service
 * stops when the app is swiped away, and when the room is muted.
 */
class RoomWatchService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs by lazy { getSharedPreferences("call", Context.MODE_PRIVATE) }
    private var watching = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_MUTE) {
            intent.getStringExtra(EXTRA_ROOM)?.let { setMuted(this, it, true) }
            getSystemService(NotificationManager::class.java).cancelAll()
        }
        if (intent?.action == ACTION_DECLINE) getSystemService(NotificationManager::class.java).cancel(CALL_ID)
        val room = prefs.getString("room", "x6").orEmpty()
        if (isMuted(this, room)) {
            // Android expects the standing notice from every started service, even one about to stop.
            showListening(room)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!showListening(room)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            // If Android restarted this service by itself, the app has not set the password yet.
            if (CallKey.value.isEmpty()) {
                CallKey.value = prefs.getString("password", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.CALL_PASSWORD
            }
            scope.launch { watch() }
        }
        return START_STICKY
    }

    /** Swiping the app away closes it: nothing is left running to notify. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun watch() {
        val chat = ChatClient {
            // Read afresh each time, so a change of server or room in the settings is followed.
            val server = prefs.getString("server", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER
            val room = prefs.getString("room", "x6").orEmpty()
            if (room.isEmpty() || isMuted(this, room)) null else "${CallAddress.site(server)}/chat/$room"
        }
        chat.follow { messages, fresh ->
            val room = prefs.getString("room", "x6").orEmpty()
            if (isMuted(this, room)) {
                stopSelf()
                return@follow
            }
            // Nothing for what was already there, and nothing while the app is on screen.
            if (fresh || CallApplication.onScreen) return@follow
            val myName = prefs.getString("name", "").orEmpty()
            for (message in messages) {
                if (message.by.isNotEmpty() && message.by == Device.by(this)) continue
                if (message.ring) { notifyCall(room, message); continue }
                if (message.name == myName) continue
                if (message.info && !message.text.endsWith(JOINED)) continue // name changes and the like
                notify(room, message)
            }
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** The room's display name, as the app last learned it (see MainActivity.roomTitleOf). */
    private fun titleOf(room: String): String = prefs.getString("title_$room", null)?.takeIf { it.isNotBlank() } ?: room

    private fun notify(room: String, message: ChatClient.Message) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ROOM, getString(R.string.notify_channel_room), NotificationManager.IMPORTANCE_HIGH),
        )
        val mute = PendingIntent.getService(
            this, 1,
            Intent(this, RoomWatchService::class.java).setAction(ACTION_MUTE).putExtra(EXTRA_ROOM, room),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ROOM)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle(titleOf(room))
            .setContentText(if (message.info) message.text else "${message.name}: ${message.text}")
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .addAction(0, getString(R.string.notify_mute), mute)
            .build()
        // One notification per line; the oldest fall away by themselves when the app is opened.
        manager.notify((message.id % 1_000_000).toInt() + 10, notification)
    }

    /**
     * Someone is calling the room: the phone rings (its own ringtone, on its own notification
     * channel, so it can be made silent in the phone's settings) for half a minute. Answer opens
     * the app and joins the call with voice; Decline just stops the ringing here.
     */
    private fun notifyCall(room: String, message: ChatClient.Message) {
        val manager = getSystemService(NotificationManager::class.java)
        val tone = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_CALL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(tone, android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 600, 800, 600, 800)
            },
        )
        val answer = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).setAction(ACTION_ANSWER).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val decline = PendingIntent.getService(
            this, 3,
            Intent(this, RoomWatchService::class.java).setAction(ACTION_DECLINE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(message.text)
            .setContentText(titleOf(room))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(answer)
            .setFullScreenIntent(answer, true)
            .setOngoing(true)
            .setAutoCancel(true)
            .setTimeoutAfter(RING_MS)
            .addAction(0, "Decline", decline)
            .addAction(0, "Answer", answer)
            .build()
            // (Keeps ringing until answered, declined or timed out, rather than sounding once.)
            .apply { flags = flags or Notification.FLAG_INSISTENT }
        manager.notify(CALL_ID, notification)
    }

    /**
     * False if Android refused the standing notice: it does when it restarts this service by
     * itself while the app is in the background (after an update, say), and the refusal would
     * otherwise end the whole app. Listening starts again when the app is next opened.
     */
    private fun showListening(room: String): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_LISTENING, getString(R.string.notify_channel_listening), NotificationManager.IMPORTANCE_MIN),
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_LISTENING)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle(getString(R.string.notify_listening, titleOf(room)))
            .setContentIntent(openApp())
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        return runCatching { ServiceCompat.startForeground(this, LISTENING_ID, notification, type) }.isSuccess
    }

    companion object {
        /** How a line in the chat that says someone came in ends; the page writes the same. */
        const val JOINED = "joined the room"
        private const val ACTION_MUTE = "app.x6call.MUTE_ROOM"
        private const val EXTRA_ROOM = "room"
        private const val CHANNEL_ROOM = "room"
        private const val CHANNEL_LISTENING = "listening"
        private const val LISTENING_ID = 1
        private const val CHANNEL_CALL = "call"
        private const val ACTION_DECLINE = "app.x6call.DECLINE_CALL"
        /** The action of the intent that opens the app from a ringing notification to answer the call. */
        const val ACTION_ANSWER = "app.x6call.ANSWER_CALL"
        const val CALL_ID = 2
        const val RING_MS = 30_000L

        fun isMuted(context: Context, room: String): Boolean =
            context.getSharedPreferences("call", Context.MODE_PRIVATE)
                .getStringSet("muted_rooms", emptySet()).orEmpty().contains(room)

        fun setMuted(context: Context, room: String, muted: Boolean) {
            val prefs = context.getSharedPreferences("call", Context.MODE_PRIVATE)
            val rooms = prefs.getStringSet("muted_rooms", emptySet()).orEmpty().toMutableSet()
            if (muted) rooms.add(room) else rooms.remove(room)
            prefs.edit().putStringSet("muted_rooms", rooms).apply()
        }

        /** Starts listening for the saved room, unless it is muted. Call while the app is on screen. */
        fun start(context: Context) {
            val room = context.getSharedPreferences("call", Context.MODE_PRIVATE).getString("room", "x6").orEmpty()
            if (isMuted(context, room)) {
                context.stopService(Intent(context, RoomWatchService::class.java))
            } else {
                runCatching { context.startForegroundService(Intent(context, RoomWatchService::class.java)) }
            }
        }
    }
}
