package app.x6call

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable

/**
 * A small red count in the top right corner of a round button, such as unread chat messages.
 * Set it as the button's foreground; it draws nothing while the count is zero. It matches the
 * count on the chat button of the web page (viewer/index.html).
 */
class CountBadge(private val density: Float) : Drawable() {

    var count: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidateSelf()
        }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xFF, 0x3B, 0x30) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        textSize = 12f * density
    }
    private val pill = RectF()

    override fun draw(canvas: Canvas) {
        if (count <= 0) return
        val label = if (count > 99) "99+" else count.toString()
        val height = 18f * density
        // A circle for one digit; it widens into a pill for more.
        val width = maxOf(height, text.measureText(label) + 10f * density)
        val right = bounds.right.toFloat()
        val top = bounds.top.toFloat()
        pill.set(right - width, top, right, top + height)
        canvas.drawRoundRect(pill, height / 2, height / 2, fill)
        val baseline = pill.centerY() - (text.descent() + text.ascent()) / 2
        canvas.drawText(label, pill.centerX(), baseline, text)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        text.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
