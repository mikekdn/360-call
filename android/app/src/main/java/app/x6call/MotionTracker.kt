package app.x6call

import android.os.SystemClock
import org.webrtc.VideoFrame
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Finds where something is moving in a 360 picture, so that the view can turn there by itself
 * ("Follow movement"). The same method, with the same numbers, as whereItMoves in
 * viewer/index.html: the whole picture, made small, is compared with a moment ago. Nothing is
 * found when hardly anything changed (flicker) or when nearly all of it did (the camera was
 * moved, a light went on).
 */
class MotionTracker {
    private var last: ByteArray? = null
    private var lookedAt = 0L

    /** A place in the 360 picture (radians, right and up) and how much moves there. */
    data class Place(val yaw: Double, val pitch: Double, val weight: Double)

    /** A person seen in the 360 picture: their middle, and how far they reach to each side and up and down. */
    data class Person(val yaw: Double, val pitch: Double, val wide: Double, val tall: Double)

    /**
     * What moves: where the movement is in the scene the view shows now ([near]), where the most
     * of it is anywhere else ([away]), and how much of a person moves in the scene shown ([here]).
     */
    data class Found(val near: Place?, val away: Place?, val here: Double)

    /** The people lately seen in the view (see PeopleFinder), and when: the clock since the phone started. */
    @Volatile var people: List<Person> = emptyList()
    @Volatile var peopleAt = 0L

    /** Forgets the picture kept for comparing, so that a pause does not read as movement. */
    fun forget() {
        last = null
    }

    /**
     * Looks at [frame], a whole 360 picture, at most once every [EVERY_MS]; other frames cost
     * nothing. [lookingYaw] and [lookingPitch] are where the view points now. Returns what was
     * found, or null.
     */
    fun find(frame: VideoFrame, lookingYaw: Double, lookingPitch: Double): Found? {
        val time = SystemClock.elapsedRealtime()
        if (time - lookedAt < EVERY_MS) return null
        lookedAt = time
        val now = small(frame) ?: return null
        val before = last
        last = now
        return if (before == null) null else compare(now, before, lookingYaw, lookingPitch)
    }

    /** The picture's brightness, [ACROSS] by [DOWN]. */
    private fun small(frame: VideoFrame): ByteArray? {
        val whole = frame.buffer
        val scaled = whole.cropAndScale(0, 0, whole.width, whole.height, ACROSS, DOWN) ?: return null
        try {
            val picture = scaled.toI420() ?: return null
            try {
                val light = picture.dataY
                val out = ByteArray(ACROSS * DOWN)
                for (y in 0 until DOWN) for (x in 0 until ACROSS) out[y * ACROSS + x] = light.get(y * picture.strideY + x)
                return out
            } finally {
                picture.release()
            }
        } finally {
            scaled.release()
        }
    }

    /** True where the 360 picture shows a person lately seen there. */
    private fun byAPerson(yaw: Double, pitch: Double, seen: List<Person>): Boolean = seen.any { person ->
        abs(shortWay(yaw - person.yaw)) < person.wide + 0.1 && abs(pitch - person.pitch) < person.tall + 0.1
    }

    private fun compare(now: ByteArray, before: ByteArray, lookingYaw: Double, lookingPitch: Double): Found? {
        // Counted in cells of 8 by 8 squares (30 degrees), each square weighed by how much of the
        // real scene it covers: near the top and bottom of a 360 picture the squares are stretched thin.
        val cellsAcross = ACROSS / 8
        val cellsDown = DOWN / 8
        val cells = DoubleArray(cellsAcross * cellsDown)
        val movedX = IntArray(ACROSS * DOWN)
        val movedY = IntArray(ACROSS * DOWN)
        var changed = 0
        for (y in 0 until DOWN) {
            val lat = (0.5 - (y + 0.5) / DOWN) * PI
            if (abs(lat) > 1.2) continue // straight up and straight down: the tripod, the ceiling
            val weight = cos(lat)
            for (x in 0 until ACROSS) {
                val i = y * ACROSS + x
                if (abs((now[i].toInt() and 0xFF) - (before[i].toInt() and 0xFF)) <= CHANGED) continue
                movedX[changed] = x
                movedY[changed] = y
                changed++
                cells[(y shr 3) * cellsAcross + (x shr 3)] += weight
            }
        }
        val share = changed.toDouble() / (ACROSS * DOWN)
        if (share < LEAST || share > MOST) return null
        // The busiest cell in the scene the view shows now, and the busiest one anywhere else.
        var bestNear = -1
        var nearScore = 0.0
        var bestAway = -1
        var awayScore = 0.0
        for (cy in 0 until cellsDown) for (cx in 0 until cellsAcross) {
            val yaw = ((cx + 0.5) / cellsAcross - 0.5) * 2 * PI
            val score = cells[cy * cellsAcross + cx]
            if (abs(shortWay(yaw - lookingYaw)) < 0.8) {
                if (score > nearScore) {
                    nearScore = score
                    bestNear = cy * cellsAcross + cx
                }
            } else if (score > awayScore) {
                awayScore = score
                bestAway = cy * cellsAcross + cx
            }
        }
        // The middle of the movement in and around a cell (the picture joins up left to right).
        fun middle(best: Int): Place? {
            if (best < 0) return null
            val bx = (best % cellsAcross) * 8 + 4
            val by = (best / cellsAcross) * 8 + 4
            var sinSum = 0.0
            var cosSum = 0.0
            var down = 0.0
            var total = 0.0
            for (n in 0 until changed) {
                var dx = abs(movedX[n] - bx)
                dx = min(dx, ACROSS - dx)
                if (dx > 12 || abs(movedY[n] - by) > 12) continue
                val weight = cos((0.5 - (movedY[n] + 0.5) / DOWN) * PI)
                val lon = ((movedX[n] + 0.5) / ACROSS - 0.5) * 2 * PI
                sinSum += sin(lon) * weight
                cosSum += cos(lon) * weight
                down += movedY[n] * weight
                total += weight
            }
            if (total == 0.0) return null
            return Place(atan2(sinSum, cosSum), ((0.5 - (down / total + 0.5) / DOWN) * PI).coerceIn(-1.0, 1.0), total)
        }
        val near = middle(bestNear)
        val away = middle(bestAway)
        if (near == null && away == null) return null
        // How much a person is moving in the scene the view shows now. (Only people count: a
        // television or a fan in view does not keep the view.)
        val seen = if (SystemClock.elapsedRealtime() - peopleAt > PEOPLE_KEPT_MS) emptyList() else people
        var here = 0.0
        if (seen.isNotEmpty()) for (n in 0 until changed) {
            val lat = (0.5 - (movedY[n] + 0.5) / DOWN) * PI
            val lon = ((movedX[n] + 0.5) / ACROSS - 0.5) * 2 * PI
            if (abs(shortWay(lon - lookingYaw)) < 0.8 && abs(lat - lookingPitch) < 0.8 && byAPerson(lon, lat, seen)) here += cos(lat)
        }
        return Found(near, away, here)
    }

    companion object {
        private const val ACROSS = 96 // the small picture: 3.75 degrees a square
        private const val DOWN = 48
        private const val EVERY_MS = 400L
        private const val CHANGED = 26    // how much lighter or darker a square must get to count
        private const val LEAST = 0.0025  // less of the picture than this changing is flicker
        private const val MOST = 0.35     // more than this is the whole picture changing
        private const val PEOPLE_KEPT_MS = 2500L // a person not seen again for this long is forgotten

        /** [turn] in radians, taken the short way round: between minus pi and pi. */
        fun shortWay(turn: Double): Double {
            var short = turn % (2 * PI)
            if (short > PI) short -= 2 * PI
            if (short < -PI) short += 2 * PI
            return short
        }
    }
}
