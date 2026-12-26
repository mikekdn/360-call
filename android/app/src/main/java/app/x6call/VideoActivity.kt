package app.x6call

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView

/**
 * A video from the chat, played over the whole screen. It starts by itself. A tap on the picture
 * pauses or goes on; the bar along the bottom moves about in it. Back or the cross closes it.
 *
 * It is a screen of its own with its own few controls, rather than a dialog with the phone's
 * MediaController: that one shows in a window of its own which takes the Back key and only hides
 * itself, so Back did not close the video.
 */
class VideoActivity : Activity() {

    private lateinit var video: VideoView
    private lateinit var bar: SeekBar
    private lateinit var clock: TextView
    private lateinit var playPause: TextView
    private val ticker = Handler(Looper.getMainLooper())
    private var dragging = false
    private val tick = object : Runnable {
        override fun run() {
            if (!dragging && video.duration > 0) {
                bar.max = video.duration
                bar.progress = video.currentPosition
                clock.text = "${stamp(video.currentPosition)} / ${stamp(video.duration)}"
            }
            playPause.text = if (video.isPlaying) "⏸" else "▶"
            ticker.postDelayed(this, 250)
        }
    }

    private fun stamp(ms: Int) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(PATH) ?: return finish()
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

        video = VideoView(this)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(video, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        // (Over the picture, because a VideoView does not report taps on itself reliably.)
        root.addView(
            View(this).apply { setOnClickListener { toggle() } },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        root.addView(
            ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                setBackgroundResource(R.drawable.round_button)
                backgroundTintList = ColorStateList.valueOf(Color.argb(0x99, 0x20, 0x24, 0x34))
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                contentDescription = "Close the video"
                setOnClickListener { finish() }
            },
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply { setMargins(dp(16), dp(48), 0, 0) },
        )

        playPause = TextView(this).apply {
            text = "⏸"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            contentDescription = "Pause or play"
            setOnClickListener { toggle() }
        }
        bar = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(Color.rgb(0x0A, 0x84, 0xFF))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) clock.text = "${stamp(progress)} / ${stamp(video.duration)}"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(seekBar: SeekBar) { dragging = false; video.seekTo(seekBar.progress) }
            })
        }
        clock = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; text = "0:00" }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(0x99, 0, 0, 0))
            setPadding(dp(12), dp(8), dp(16), dp(8))
            addView(playPause, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(clock)
        }
        root.addView(
            controls,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
                .apply { setMargins(0, 0, 0, dp(40)) },
        )
        setContentView(root)

        video.setVideoPath(path)
        video.setOnPreparedListener { video.start() }
        video.setOnCompletionListener { video.seekTo(0) } // ready to be played again
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "This phone could not play that video.", Toast.LENGTH_LONG).show()
            finish()
            true
        }
    }

    private fun toggle() {
        if (video.isPlaying) video.pause() else video.start()
    }

    override fun onResume() {
        super.onResume()
        ticker.post(tick)
    }

    override fun onPause() {
        ticker.removeCallbacks(tick)
        if (::video.isInitialized && video.isPlaying) video.pause()
        super.onPause()
    }

    override fun onDestroy() {
        if (::video.isInitialized) video.stopPlayback()
        super.onDestroy()
    }

    companion object {
        const val PATH = "path"
    }
}
