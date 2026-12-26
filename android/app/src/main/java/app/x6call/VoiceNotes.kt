package app.x6call

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.io.File

/**
 * Voice messages: recording one while the chat's microphone button is held, and playing one
 * that arrived. A recording is an .m4a file in the app's cache, sent like any other file but
 * marked as a voice message with how long it runs (see takeChatFile in server/serve-viewer.js).
 */
object VoiceNotes {
    private var recorder: MediaRecorder? = null
    private var target: File? = null
    private var started = 0L

    val recording get() = recorder != null

    /** Starts recording; false if the microphone could not be had (in a call, say). */
    fun start(context: Context): Boolean {
        cancel()
        val file = File(context.cacheDir, "voice.m4a")
        @Suppress("DEPRECATION")
        val made = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        return runCatching {
            made.setAudioSource(MediaRecorder.AudioSource.MIC)
            made.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            made.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            made.setAudioEncodingBitRate(48_000)
            made.setAudioSamplingRate(44_100)
            made.setOutputFile(file.absolutePath)
            made.prepare()
            made.start()
            recorder = made
            target = file
            started = SystemClock.elapsedRealtime()
            true
        }.getOrElse { runCatching { made.release() }; false }
    }

    /** Stops recording and gives the file and its length in seconds; null if nothing usable was recorded. */
    fun stop(): Pair<File, Int>? {
        val made = recorder ?: return null
        val file = target
        recorder = null
        target = null
        val millis = SystemClock.elapsedRealtime() - started
        val fine = runCatching { made.stop() }.isSuccess
        runCatching { made.release() }
        if (!fine || file == null || millis < 700) { file?.delete(); return null }
        return file to maxOf(1, (millis / 1000).toInt())
    }

    /** Stops recording and throws the recording away. */
    fun cancel() {
        val made = recorder ?: return
        recorder = null
        runCatching { made.stop() }
        runCatching { made.release() }
        target?.delete()
        target = null
    }

    private var player: MediaPlayer? = null
    private var playing = 0L
    private var whenDone: (() -> Unit)? = null

    /** The number of the message being played, or 0. */
    val playingId get() = playing

    /** Plays [file] as message [id]; [done] is called when it ends or is stopped. */
    fun play(id: Long, file: File, done: () -> Unit) {
        stopPlaying()
        runCatching {
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stopPlaying() }
                prepare()
                start()
            }
            playing = id
            whenDone = done
        }.onFailure { stopPlaying(); done() }
    }

    fun stopPlaying() {
        runCatching { player?.release() }
        player = null
        playing = 0
        whenDone?.also { whenDone = null }?.invoke()
    }

    fun length(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)
}
