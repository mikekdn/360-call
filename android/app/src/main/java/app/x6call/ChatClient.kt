package app.x6call

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Text chat for a room. The media server only carries sound and pictures, so chat goes through
 * the small relay in server/serve-viewer.js: one address per room, read by asking for whatever
 * is newer than the last message seen.
 *
 * [roomUrl] gives the room's chat address, or null while there is none to use. It is asked again
 * before every request, so changing the server or room in the settings is picked up by itself.
 */
class ChatClient(private val roomUrl: () -> String?) {

    /** [info] marks a line the app wrote itself, such as a change of name. */
    data class Message(
        val id: Long, val name: String, val text: String, val info: Boolean, val size: Float,
        /** Set when the message carries a file or picture (see ChatFiles); empty otherwise. */
        val fileId: String = "", val fileName: String = "", val fileType: String = "",
        /** When it was sent, in milliseconds since 1970; 0 if not known. */
        val time: Long = 0,
        /** Its writer deleted it: nothing of it is left but who wrote it. */
        val deleted: Boolean = false,
        /** The reactions given to it: who gave one, and which (one of the likes). */
        val reactions: Map<String, String> = emptyMap(),
        /** For a reply: who wrote the message it answers, and a short copy of that message. Empty otherwise. */
        val replyName: String = "", val replyText: String = "", val replyId: Long = 0,
        /** The mark of the device that wrote it (see Device); empty on a message from before there were marks. */
        val by: String = "",
        /** Its writer changed its words after sending it. */
        val edited: Boolean = false,
        /** For a voice message: how many seconds it runs; 0 otherwise. */
        val voice: Int = 0,
        val fileSize: Long = 0,
        /** Someone calling the room: the others' phones ring for it. (It is drawn like an [info] line.) */
        val ring: Boolean = false,
    )

    /** This phone's secret (see Device); sent with everything posted. Set once by whoever owns the client. */
    var deviceKey = ""

    /** Who is writing just now, and the newest message each person has had on screen. */
    class State(
        val typing: List<String>,
        val seen: Map<String, Long>,
        /** Who has a hand raised in the call. */
        val hands: List<String> = emptyList(),
        /** Quick reactions sent over the video in the last seconds. */
        val bursts: List<Burst> = emptyList(),
        /** True when [typing] and [seen] already leave out this phone itself (the server said which device each is). */
        val typingByDevice: Boolean = false,
        /** A phone sharing its screen from the app, if one is. */
        val screen: Screen? = null,
    )

    /** A shared screen: who shares it ([by] is their device's mark), from which place, who asks to control it and who may. */
    class Screen(val name: String, val place: Int, val by: String, val asking: String?, val controller: String?)

    /** This phone's public mark: what the server makes of [deviceKey] (the start of its SHA-256). */
    private fun ownMark(): String = if (deviceKey.length !in 16..200) "" else
        java.security.MessageDigest.getInstance("SHA-256").digest(deviceKey.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

    class Burst(val id: Long, val name: String, val emoji: String)

    private class Fetched(val messages: List<Message>, val edits: List<Message>, val rev: Long, val more: Boolean, val state: State)

    /** Rings everyone else in the room as [name]. */
    suspend fun ring(name: String): Boolean = post("", JSONObject().put("name", name).put("text", "$name is calling").put("kind", "ring"))

    /** Says that [name] is writing; sent every few seconds while they are. */
    suspend fun typing(name: String): Boolean = post("?typing=1", JSONObject().put("name", name))

    /** Says that [name] has had the message numbered [id] on screen. */
    suspend fun seen(id: Long, name: String): Boolean = post("?seen=$id", JSONObject().put("name", name))

    /** Puts new words in place of those of a message this phone wrote. */
    suspend fun edit(id: Long, name: String, text: String): Boolean = post("?edit=$id", JSONObject().put("name", name).put("text", text))

    /** The newest messages that contain [words], newest first; null if they could not be fetched. */
    suspend fun search(words: String): List<Message>? {
        val url = roomUrl() ?: return null
        return runCatching {
            withContext(Dispatchers.IO) { read("$url?search=${java.net.URLEncoder.encode(words, "UTF-8")}") }.messages
        }.getOrNull()
    }

    /** A batch of older messages, oldest first, and whether the server has more before them. */
    class Older(val messages: List<Message>, val more: Boolean)

    /** The messages just before the one numbered [before], for scrolling back; null if they could not be fetched. */
    suspend fun older(before: Long): Older? {
        val url = roomUrl() ?: return null
        return runCatching {
            withContext(Dispatchers.IO) { read("$url?before=$before") }.let { Older(it.messages, it.more) }
        }.getOrNull()
    }

    /**
     * Runs until cancelled. Hands over messages as they arrive, oldest first; [onMessages] gets
     * `fresh = true` with the first batch from a room, which replaces anything shown before.
     */
    suspend fun follow(
        /** Messages already shown that have changed since: a reaction given or taken back, a deletion. */
        onEdits: suspend (edits: List<Message>) -> Unit = {},
        /** Told with a room's first batch: whether the server has older messages than those. */
        onMore: suspend (more: Boolean) -> Unit = {},
        /** Told with every answer: who is writing and how far each person has read. */
        onState: suspend (state: State) -> Unit = {},
        onMessages: suspend (messages: List<Message>, fresh: Boolean) -> Unit,
    ) {
        var following: String? = null
        var lastId = NOT_LOADED
        var lastRev = 0L
        while (true) {
            val url = roomUrl()
            if (url != following) {
                following = url
                lastId = NOT_LOADED
            }
            val fresh = lastId == NOT_LOADED
            val fetched = url?.let {
                runCatching {
                    withContext(Dispatchers.IO) { read(if (fresh) it else "$it?after=$lastId&rev=$lastRev") }
                }.getOrNull()
            }
            if (fetched == null) {
                delay(RETRY_MS)
                continue
            }
            if (fresh) lastId = 0
            if (fetched.rev > 0) lastRev = fetched.rev
            fetched.messages.lastOrNull()?.let { lastId = it.id }
            if (fetched.edits.isNotEmpty()) onEdits(fetched.edits)
            if (fresh) onMore(fetched.more)
            if (fresh || fetched.messages.isNotEmpty()) onMessages(fetched.messages, fresh)
            onState(fetched.state)
        }
    }

    /** Gives [emoji] (one of the likes) to a message as [name]'s reaction; the same one again takes it back. */
    suspend fun react(id: Long, name: String, emoji: String): Boolean =
        post("?react=$id", JSONObject().put("name", name).put("emoji", emoji))

    /** Deletes a message that [name] wrote: it stays in its place, emptied, for everyone. */
    suspend fun delete(id: Long, name: String): Boolean = post("?delete=$id", JSONObject().put("name", name))

    /**
     * Sends one line. [size] is for a like sent larger than usual (1 is normal, 3 the largest).
     * Returns false if the server could not be reached or refused it.
     */
    suspend fun send(name: String, text: String, info: Boolean = false, size: Float = 1f, replyTo: Long = 0): Boolean {
        val json = JSONObject().put("name", name).put("text", text).put("kind", if (info) "info" else "chat").put("size", size.toDouble())
        // (A reply names the message it answers; the server keeps a short copy of it with the reply.)
        if (replyTo > 0) json.put("reply", replyTo)
        return post("", json)
    }

    /**
     * The title of the page at [link] and the site it is on, asked of the server (which fetches
     * the page itself); null if there is no title to show.
     */
    suspend fun preview(link: String): Pair<String, String>? {
        val url = roomUrl() ?: return null
        return runCatching {
            withContext(Dispatchers.IO) {
                val connection = URL("$url?preview=${java.net.URLEncoder.encode(link, "UTF-8")}").openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = CONNECT_TIMEOUT_MS
                    connection.readTimeout = 10_000
                    CallKey.sign(connection)
                    val answer = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    answer.optString("title").takeIf { it.isNotEmpty() }?.let { it to answer.optString("site") }
                } finally {
                    connection.disconnect()
                }
            }
        }.getOrNull()
    }

    /** Sends one line to another room ([url], with that room's own [key]): forwarding. */
    suspend fun sendTo(url: String, key: String, name: String, text: String, size: Float): Boolean =
        post("", JSONObject().put("name", name).put("text", text).put("size", size.toDouble()), url, key)

    private suspend fun post(question: String, json: JSONObject, toUrl: String? = null, toKey: String? = null): Boolean {
        val url = toUrl ?: roomUrl() ?: return false
        return runCatching {
            withContext(Dispatchers.IO) {
                if (deviceKey.isNotEmpty()) json.put("key", deviceKey)
                val body = json.toString().toByteArray()
                val connection = URL(url + question).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = CONNECT_TIMEOUT_MS
                    connection.readTimeout = CONNECT_TIMEOUT_MS
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    if (toKey == null) CallKey.sign(connection)
                    else if (toKey.isNotEmpty()) connection.setRequestProperty("X-Call-Key", toKey)
                    connection.outputStream.use { it.write(body) }
                    connection.responseCode == HttpURLConnection.HTTP_OK
                } finally {
                    connection.disconnect()
                }
            }
        }.getOrDefault(false)
    }

    private fun read(url: String): Fetched {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            // The server holds the request open until there is something new, or about 25 seconds.
            connection.readTimeout = WAIT_TIMEOUT_MS
            CallKey.sign(connection)
            if (connection.responseCode != HttpURLConnection.HTTP_OK) error("chat server answered ${connection.responseCode}")
            val answer = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            fun parse(list: org.json.JSONArray?) = List(list?.length() ?: 0) { index ->
                val item = list!!.getJSONObject(index)
                val file = item.optJSONObject("file")
                val given = item.optJSONObject("reactions")
                Message(
                    replyName = item.optJSONObject("reply")?.optString("name").orEmpty(),
                    replyId = item.optJSONObject("reply")?.optLong("id") ?: 0L,
                    replyText = item.optJSONObject("reply")?.optString("text").orEmpty(),
                    by = item.optString("by"),
                    edited = item.optBoolean("edited"),
                    voice = file?.optInt("voice") ?: 0,
                    fileSize = file?.optLong("size") ?: 0L,
                    time = item.optLong("time"),
                    deleted = item.optBoolean("deleted"),
                    reactions = given?.keys()?.asSequence()?.associateWith { given.optString(it) }.orEmpty(),
                    fileId = file?.optString("id").orEmpty(),
                    fileName = file?.optString("name").orEmpty(),
                    fileType = file?.optString("type").orEmpty(),
                    id = item.getLong("id"),
                    name = item.optString("name"),
                    text = item.optString("text"),
                    info = item.optString("kind") == "info" || item.optString("kind") == "ring",
                    ring = item.optString("kind") == "ring",
                    size = item.optDouble("size", 1.0).toFloat(),
                )
            }
            val typing = answer.optJSONArray("typing")
            // Who writes, by device: this phone's own writing is left out, the same person's
            // other phone or page is kept. (An older server sends names only.)
            val typers = answer.optJSONArray("typers")
            val mine = ownMark()
            val writing = if (typers == null || mine.isEmpty()) null else
                (0 until typers.length()).map { typers.getJSONObject(it) }.filter { it.optString("by") != mine }.map { it.optString("name") }.distinct()
            val seen = answer.optJSONObject("seen")
            // How far each of the others has read, by device in the same way: the furthest any
            // other device of that name has read.
            val seers = answer.optJSONArray("seers")
            val read = if (seers == null || mine.isEmpty()) null else
                (0 until seers.length()).map { seers.getJSONObject(it) }.filter { it.optString("by") != mine }
                    .groupBy({ it.optString("name") }, { it.optLong("id") }).mapValues { it.value.max() }
            return Fetched(
                parse(answer.getJSONArray("messages")), parse(answer.optJSONArray("edits")),
                answer.optLong("rev"), answer.optBoolean("more"),
                State(
                    writing ?: List(typing?.length() ?: 0) { typing!!.optString(it) },
                    read ?: seen?.keys()?.asSequence()?.associateWith { seen.optLong(it) }.orEmpty(),
                    answer.optJSONArray("hands").let { hands -> List(hands?.length() ?: 0) { hands!!.optString(it) } },
                    answer.optJSONArray("bursts").let { bursts ->
                        List(bursts?.length() ?: 0) { bursts!!.getJSONObject(it).let { b -> Burst(b.optLong("id"), b.optString("name"), b.optString("emoji")) } }
                    },
                    writing != null && read != null,
                    answer.optJSONObject("screen")?.let { s ->
                        Screen(
                            s.optString("name"), s.optInt("place"), s.optString("by"),
                            if (s.isNull("asking")) null else s.optString("asking"),
                            if (s.isNull("controller")) null else s.optString("controller"),
                        )
                    },
                ),
            )
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val NOT_LOADED = -1L
        const val RETRY_MS = 4000L
        const val CONNECT_TIMEOUT_MS = 5000
        const val WAIT_TIMEOUT_MS = 40_000
    }
}
