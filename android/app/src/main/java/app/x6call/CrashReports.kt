package app.x6call

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tells the server when the app has crashed, so that the cause can be found and put right (see
 * "Crash reports" in server/serve-viewer.js). Nothing can be sent while crashing, so it is done
 * on the next start: Android itself remembers how each run of the app ended, also for a crash
 * inside a native library (WebRTC, the camera's SDK) or a freeze, which the app cannot catch. With
 * each report goes the end of the app's own log from that run.
 */
object CrashReports {
    private const val LOG_NOW = "session-log.txt"
    private const val LOG_BEFORE = "session-log-before.txt"
    private const val JAVA_CRASH = "crash-java.txt"
    /** Up to when endings have been reported. (Renamed once, when native crashes began to be read properly.) */
    private const val SENT = "sent-2"
    private const val LOG_MAX = 60_000L
    private const val LOG_SENT = 12_000
    private const val TRACE_SENT = 40_000
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Volatile private var folder: File? = null
    @Volatile private var sending = false

    /** Call first thing when the app's process starts. */
    fun install(context: Context) {
        val files = context.filesDir
        folder = files
        // The log of the run before this one is set aside, to go with a report about how it ended.
        // (A run that logged nothing, such as one of the background listener alone, leaves it be.)
        runCatching {
            val now = File(files, LOG_NOW)
            if (now.length() > 200) {
                File(files, LOG_BEFORE).delete()
                now.renameTo(File(files, LOG_BEFORE))
            }
        }
        // An exception nothing caught: its stack is written down before the app ends as usual.
        val usual = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                File(files, JAVA_CRASH).writeText("${stamp.format(Date())}  thread ${thread.name}\n${android.util.Log.getStackTraceString(error)}")
            }
            usual?.uncaughtException(thread, error)
        }
        // (So that the log says which version it is of: a report is sent by a later run, which
        // may be a newer version than the one that crashed.)
        note("App ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) started")
    }

    /** Adds a line to this run's log; cheap enough to call for every line the app logs. */
    fun note(line: String) {
        val files = folder ?: return
        runCatching {
            val now = File(files, LOG_NOW)
            if (now.length() > LOG_MAX) now.writeText(now.readText().takeLast((LOG_MAX / 2).toInt()))
            now.appendText("${stamp.format(Date())}  $line\n")
        }
    }

    /**
     * Sends what has not been sent yet, to [site] (as CallAddress.site gives it) for [room].
     * Call off the main thread, once the app knows its server, room and password. What cannot be
     * sent now is tried again at the next start.
     */
    fun send(context: Context, site: String, room: String) {
        if (sending || Build.VERSION.SDK_INT < 30) return
        sending = true
        try {
            val prefs = context.getSharedPreferences("crash-reports", Context.MODE_PRIVATE)
            val since = prefs.getLong(SENT, 0L)
            val manager = context.getSystemService(ActivityManager::class.java)
            val ends = manager.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                .filter { it.timestamp > since && kindOf(it) != null }
                .sortedBy { it.timestamp }
            if (ends.isEmpty()) return
            val files = context.filesDir
            val javaStack = runCatching { File(files, JAVA_CRASH).readText() }.getOrDefault("")
            val logBefore = runCatching { File(files, LOG_BEFORE).readText().takeLast(LOG_SENT) }.getOrDefault("")
            for ((index, end) in ends.withIndex()) {
                val last = index == ends.lastIndex
                val trace = when {
                    end.reason == ApplicationExitInfo.REASON_CRASH -> if (last) javaStack else ""
                    else -> traceOf(end)
                }
                val report = JSONObject()
                    .put("kind", kindOf(end))
                    .put("version", "sent by ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                    .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("system", "Android ${Build.VERSION.RELEASE}, ${if (end.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) "on screen" else "in the background"}")
                    .put("when", stamp.format(Date(end.timestamp)))
                    .put("what", summary(end.description.orEmpty(), trace))
                    .put("trace", trace.take(TRACE_SENT))
                    // (The set-aside log is of the run that ended last; an older ending had another.)
                    .put("log", if (last) logBefore else "")
                if (!post(site, room, report)) return
                prefs.edit().putLong(SENT, end.timestamp).apply()
            }
            File(files, JAVA_CRASH).delete()
        } catch (error: Exception) {
            // Reporting must never be what breaks the app.
        } finally {
            sending = false
        }
    }

    /** One line for the list of reports: Android's own words, or (it often says only "crash") the telling lines of the trace. */
    private fun summary(said: String, trace: String): String {
        if (said.isNotBlank() && said.trim() != "crash") return said
        val telling = trace.lineSequence().filter { Regex("SIG[A-Z]+|Exception|Error|dereference|[Aa]bort").containsMatchIn(it) }.take(2).toList()
        return telling.joinToString("; ").ifEmpty { said }
    }

    private fun kindOf(end: ApplicationExitInfo): String? = when (end.reason) {
        ApplicationExitInfo.REASON_CRASH -> "app crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "app froze"
        else -> null
    }

    /**
     * What Android kept about the ending. For a freeze that is text. For a native crash it is a
     * packed record (a "tombstone"), from which the readable pieces are taken: the names of the
     * libraries and functions on the crashing thread come first in it, in order.
     */
    private fun traceOf(end: ApplicationExitInfo): String = runCatching {
        val bytes = end.traceInputStream?.use { it.readBytes() } ?: return ""
        if (end.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) return String(bytes).take(TRACE_SENT)
        // The record holds every thread of the app, in no useful order, so the crashing one is
        // looked up: the record names it (field 6) and keeps the threads by their number (field
        // 16), as Android's tombstone.proto lays out. The small fields before them say what
        // happened (the signal, the cause).
        val top = fields(bytes, 0, bytes.size)
        val crashed = top.firstOrNull { it.number == 6 && it.length < 0 }?.value
        val about = top.filter { it.length in 1..2000 && it.number != 16 }
            .joinToString("") { readable(bytes, it.start, it.start + it.length) }
        val thread = top.filter { it.number == 16 && it.length > 0 }.firstNotNullOfOrNull { entry ->
            val inside = fields(bytes, entry.start, entry.start + entry.length)
            val body = inside.firstOrNull { it.number == 2 && it.length > 0 }
            if (body != null && inside.any { it.number == 1 && it.length < 0 && it.value == crashed }) body else null
        }
        if (thread == null) return readable(bytes, 0, bytes.size) // laid out some other way: all of it
        about + "--- the thread that crashed ---\n" + readable(bytes, thread.start, thread.start + thread.length)
    }.getOrDefault("")

    /** One field of a packed (protobuf) record: a number ([length] is -1) or a run of bytes. */
    private class Field(val number: Int, val value: Long, val start: Int, val length: Int)

    /** The fields of the packed record in [bytes] from [from] to [to]; stops quietly at anything odd. */
    private fun fields(bytes: ByteArray, from: Int, to: Int): List<Field> {
        val found = ArrayList<Field>()
        var at = from
        fun varint(): Long {
            var value = 0L
            var shift = 0
            while (at < to) {
                val byte = bytes[at++].toInt()
                value = value or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return value
                shift += 7
                if (shift > 63) break
            }
            throw IllegalStateException()
        }
        try {
            while (at < to) {
                val key = varint()
                val number = (key ushr 3).toInt()
                when ((key and 7).toInt()) {
                    0 -> found += Field(number, varint(), at, -1)
                    1 -> at += 8
                    5 -> at += 4
                    2 -> {
                        val length = varint().toInt()
                        if (length < 0 || at + length > to) return found
                        found += Field(number, 0, at, length)
                        at += length
                    }
                    else -> return found
                }
            }
        } catch (error: IllegalStateException) {
            // what was read so far will do
        }
        return found
    }

    /** The readable pieces of [bytes]: names of libraries and functions, messages; one a line. */
    private fun readable(bytes: ByteArray, from: Int, to: Int): String {
        val found = StringBuilder()
        val run = StringBuilder()
        var before = ""
        for (index in from until to) {
            val letter = bytes[index].toInt()
            if (letter in 32..126) { run.append(letter.toChar()); continue }
            if (run.length >= 5) {
                val piece = run.toString()
                if (piece != before) found.append(piece).append('\n')
                before = piece
                if (found.length > TRACE_SENT) break
            }
            run.setLength(0)
        }
        return found.toString()
    }

    private fun post(site: String, room: String, report: JSONObject): Boolean = runCatching {
        val connection = URL("$site/chat/$room?crash=1").openConnection() as HttpURLConnection
        connection.connectTimeout = 6000
        connection.readTimeout = 10_000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        CallKey.sign(connection)
        try {
            connection.outputStream.use { it.write(report.toString().toByteArray()) }
            val status = connection.responseCode
            if (status != 200) android.util.Log.d("X6Call", "Crash report not taken by the server: $status")
            status == 200
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)
}
