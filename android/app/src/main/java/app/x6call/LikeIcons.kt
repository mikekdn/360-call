package app.x6call

/**
 * The app's own drawings of the likes (thumbs up, heart, thumbs down, broken heart), used in
 * place of the device's emoji so they look the same everywhere and fit the app. The like still
 * travels through the chat as its emoji; these only decide how it is shown.
 */
object LikeIcons {

    /** The drawing for a like's emoji; null for an emoji the app has no drawing of. */
    fun drawn(like: String): Int? = when (like) {
        "\uD83D\uDC4D" -> R.drawable.ic_like_up
        "\u2764\uFE0F" -> R.drawable.ic_like_heart
        "\uD83D\uDC4E" -> R.drawable.ic_like_down
        "\uD83D\uDC94" -> R.drawable.ic_like_broken
        else -> null
    }

    /** The drawing for a like's emoji; the thumbs up for anything else. */
    fun resource(like: String): Int = drawn(like) ?: R.drawable.ic_like_up
}
