package app.x6call

import android.app.Activity
import android.content.Intent
import java.io.File

/** Plays a video from the chat over the whole screen; see [VideoActivity]. */
object VideoPlayer {

    fun show(activity: Activity, file: File) {
        activity.startActivity(Intent(activity, VideoActivity::class.java).putExtra(VideoActivity.PATH, file.absolutePath))
    }
}
