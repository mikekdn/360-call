package app.x6call

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Files and pictures attached to chat messages. They are sent to, and fetched from, the room's
 * chat address on the relay (see takeChatFile and sendChatFile in server/serve-viewer.js).
 */
object ChatFiles {
    /** The same limit as FILE_MAX in server/serve-viewer.js. */
    const val MAX_BYTES = 100L * 1024 * 1024

    /** The longest video the chat's camera button records. */
    const val VIDEO_SECONDS = 30

    enum class Sent { OK, TOO_BIG, FAILED }

    fun isPicture(type: String) = type in setOf("image/png", "image/jpeg", "image/gif", "image/webp")

    /** A fresh place for the phone's camera app to write a quick photo (or [video]) for the chat. */
    fun newPhoto(context: Context, video: Boolean = false): Uri = uriOf(context, newPhotoFile(context, video))

    /** The address other parts of the phone (and this app's own sending) read [file] by. */
    fun uriOf(context: Context, file: java.io.File): Uri =
        androidx.core.content.FileProvider.getUriForFile(context, "app.x6call.photos", file)

    /** A new, empty place in this app's cache for a photo or video taken for the chat. */
    fun newPhotoFile(context: Context, video: Boolean = false): java.io.File {
        val folder = java.io.File(context.cacheDir, "photos").apply { mkdirs() }
        // Earlier ones have been sent by now.
        val old = System.currentTimeMillis() - 15 * 60_000
        folder.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val name = if (video) "video-$stamp.mp4" else "photo-$stamp.jpg"
        return java.io.File(folder, name)
    }

    /** [key], when given, is another room's own key, for a request to that room rather than the one being used. */
    private fun open(url: String, key: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 60_000
            if (key == null) CallKey.sign(this)
            else if (key.isNotEmpty() && this.url.protocol == "https") setRequestProperty("X-Call-Key", key)
        }

    // Profile pictures: one per device, kept on the server under the device's mark (see Device).
    private val avatars = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Bitmap>>()

    /** The picture of the device marked [by], or null if it has none. Asked of the server once. */
    suspend fun avatar(roomUrl: String, by: String): Bitmap? = withContext(Dispatchers.IO) {
        avatars[by]?.let { return@withContext it.orElse(null) }
        val found = runCatching {
            val connection = open("$roomUrl?avatar=$by")
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) null
                else connection.inputStream.use { BitmapFactory.decodeStream(it) }
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
        avatars[by] = java.util.Optional.ofNullable(found)
        found
    }

    /** Makes the picture at [uri] this phone's profile picture: cut square, made small, sent as a JPEG. */
    suspend fun setAvatar(context: Context, roomUrl: String, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val whole = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) } ?: error("not a picture")
            val side = minOf(whole.width, whole.height)
            val square = Bitmap.createBitmap(whole, (whole.width - side) / 2, (whole.height - side) / 2, side, side)
            val small = Bitmap.createScaledBitmap(square, 160, 160, true)
            val bytes = java.io.ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
            val connection = open("$roomUrl?avatar=1")
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "image/jpeg")
                connection.setRequestProperty("X-Device-Key", Device.key(context))
                connection.outputStream.use { it.write(bytes) }
                (connection.responseCode == HttpURLConnection.HTTP_OK).also { if (it) avatars.remove(Device.by(context)) }
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(false)
    }

    /** A room's newest message and how many unread ones it has, for the list of rooms. */
    class Peek(val last: String, val unread: Int, val title: String = "")

    suspend fun peek(roomUrl: String, key: String, since: Long, by: String): Peek? = withContext(Dispatchers.IO) {
        runCatching {
            val connection = open("$roomUrl?peek=$since&by=$by", key)
            try {
                val answer = org.json.JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                // (An empty room still has a display name to tell; "last" is then empty.)
                val last = answer.optJSONObject("last") ?: return@runCatching Peek("", 0, answer.optString("title"))
                Peek("${last.optString("name")}: ${last.optString("text")}", answer.optInt("unread"), answer.optString("title"))
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    /** Saves the whole chat of the room as a text file in the phone's Downloads folder. */
    suspend fun saveChat(context: Context, roomUrl: String, room: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val entry = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "chat-$room.txt")
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val connection = open("$roomUrl?export=1")
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) error("refused")
                val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, entry) ?: error("no place to save")
                connection.inputStream.use { input -> resolver.openOutputStream(target)!!.use { input.copyTo(it) } }
            } finally {
                connection.disconnect()
            }
            true
        }.getOrDefault(false)
    }

    /** Sends a recorded voice message ([file], [seconds] long) to the room's chat, and removes the recording. */
    suspend fun sendVoice(context: Context, roomUrl: String, from: String, file: java.io.File, seconds: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val connection = open("$roomUrl?file=voice.m4a&from=${URLEncoder.encode(from.ifBlank { "Someone" }, "UTF-8")}&voice=$seconds")
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "audio/mp4")
                connection.setRequestProperty("X-Device-Key", Device.key(context))
                connection.setFixedLengthStreamingMode(file.length())
                file.inputStream().use { input -> connection.outputStream.use { input.copyTo(it) } }
                connection.responseCode == HttpURLConnection.HTTP_OK
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(false).also { file.delete() }
    }

    /** Fetches a file from the chat into the app's cache (once), for playing; null if it could not be had. */
    suspend fun cached(context: Context, roomUrl: String, fileId: String): java.io.File? = withContext(Dispatchers.IO) {
        val file = java.io.File(context.cacheDir, "chat-$fileId")
        if (file.length() > 0) return@withContext file
        runCatching {
            val connection = open("$roomUrl?get=$fileId")
            try { connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } } } finally { connection.disconnect() }
            file
        }.getOrElse { file.delete(); null }
    }

    /**
     * Sends a file from this room's chat on to another room ([toUrl], with its key [toKey]): it
     * is fetched into the app's cache, sent from there, and the copy is removed again.
     */
    suspend fun forward(
        context: Context, roomUrl: String, fileId: String, name: String, type: String,
        toUrl: String, toKey: String, from: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val copy = java.io.File(context.cacheDir, "forward-$fileId")
        runCatching {
            open("$roomUrl?get=$fileId").let { get ->
                try { get.inputStream.use { input -> copy.outputStream().use { input.copyTo(it) } } } finally { get.disconnect() }
            }
            val query = "file=${URLEncoder.encode(name.ifBlank { "file" }, "UTF-8")}&from=${URLEncoder.encode(from.ifBlank { "Someone" }, "UTF-8")}"
            val put = open("$toUrl?$query", toKey)
            try {
                put.requestMethod = "POST"
                put.doOutput = true
                put.setRequestProperty("Content-Type", type.ifBlank { "application/octet-stream" })
                put.setRequestProperty("X-Device-Key", Device.key(context))
                put.setFixedLengthStreamingMode(copy.length())
                copy.inputStream().use { input -> put.outputStream.use { input.copyTo(it) } }
                put.responseCode == HttpURLConnection.HTTP_OK
            } finally {
                put.disconnect()
            }
        }.getOrDefault(false).also { copy.delete() }
    }

    /** Sends the file the user picked ([uri]) to the room's chat as coming from [from]. */
    suspend fun send(context: Context, roomUrl: String, from: String, uri: Uri): Sent = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            var name = "file"
            var size = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
                if (row.moveToFirst()) {
                    row.getString(0)?.let { name = it }
                    if (!row.isNull(1)) size = row.getLong(1)
                }
            }
            if (size > MAX_BYTES) return@runCatching Sent.TOO_BIG
            val query = "file=${URLEncoder.encode(name, "UTF-8")}&from=${URLEncoder.encode(from.ifBlank { "Someone" }, "UTF-8")}"
            val connection = open("$roomUrl?$query")
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", resolver.getType(uri) ?: "application/octet-stream")
                connection.setRequestProperty("X-Device-Key", Device.key(context)) // so the message is this phone's own
                // Sent as it is read, not held in memory first.
                if (size >= 0) connection.setFixedLengthStreamingMode(size) else connection.setChunkedStreamingMode(64 * 1024)
                resolver.openInputStream(uri)!!.use { input -> connection.outputStream.use { input.copyTo(it) } }
                when (connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> Sent.OK
                    HttpURLConnection.HTTP_ENTITY_TOO_LARGE -> Sent.TOO_BIG
                    else -> Sent.FAILED
                }
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(Sent.FAILED)
    }

    /** Fetches a picture from the chat, scaled down to about [edge] pixels along its longer side. */
    suspend fun picture(roomUrl: String, fileId: String, edge: Int = 720): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val connection = open("$roomUrl?get=$fileId")
            val bytes = try {
                connection.inputStream.use { it.readBytes() }
            } finally {
                connection.disconnect()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            // A camera stores a photo as its sensor lies and notes beside it which way is up.
            val noted = runCatching {
                android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
                    .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
            }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
            val turn = android.graphics.Matrix()
            when (noted) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> turn.postRotate(90f)
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> turn.postRotate(180f)
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> turn.postRotate(270f)
                android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.postScale(-1f, 1f)
                android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.postScale(1f, -1f)
                android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { turn.postRotate(90f); turn.postScale(-1f, 1f) }
                android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { turn.postRotate(270f); turn.postScale(-1f, 1f) }
            }
            if (decoded == null || turn.isIdentity) decoded
            else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, turn, true)
        }.getOrNull()
    }

    /** A still from the start of a video [file], for showing in the chat; null if it has none to give. */
    suspend fun videoFrame(file: java.io.File, edge: Int = 720): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val reader = android.media.MediaMetadataRetriever()
            try {
                reader.setDataSource(file.absolutePath)
                val frame = reader.getFrameAtTime(0) ?: return@runCatching null // (already the right way up)
                val longest = maxOf(frame.width, frame.height)
                if (longest <= edge) frame
                else Bitmap.createScaledBitmap(frame, frame.width * edge / longest, frame.height * edge / longest, true)
            } finally {
                reader.release()
            }
        }.getOrNull()
    }

    /** Saves a file from the chat into the phone's Downloads folder. */
    suspend fun saveToDownloads(context: Context, roomUrl: String, fileId: String, name: String, type: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                val entry = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name.ifBlank { "file" })
                    put(MediaStore.Downloads.MIME_TYPE, type.ifBlank { "application/octet-stream" })
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, entry) ?: error("no place to save")
                try {
                    val connection = open("$roomUrl?get=$fileId")
                    try {
                        connection.inputStream.use { input -> resolver.openOutputStream(target)!!.use { input.copyTo(it) } }
                    } finally {
                        connection.disconnect()
                    }
                    resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                } catch (error: Exception) {
                    resolver.delete(target, null, null)
                    throw error
                }
                true
            }.getOrDefault(false)
        }
}
