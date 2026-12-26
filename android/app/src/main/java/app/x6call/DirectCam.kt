package app.x6call

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * A baby cam with no server and no internet: the phone with the 360 camera answers viewers
 * itself. It listens where the app expects a home server's page and chat to be (port 8080), so
 * the other phone watches with the ordinary call screen, pointed at this phone's address: it
 * looks around the 360 picture, hears the room, and has low-power mode and the monitor alerts.
 *
 * This is the little of a server that screen needs, and no more:
 *  - POST /media/<room>/whep    the viewer's offer; answered by [WhipPublisher.answerViewer]
 *  - /chat/<room>               an empty chat and a view nobody else is turning, answered slowly
 *    where the real server would wait for news
 * Everything else is "not found", which the call screen takes as "nobody there": so there is no
 * chat, and nobody can talk back or share a camera in this mode.
 *
 * Like the home network's own server it asks for no password: whoever is on the same Wi-Fi or
 * hotspot and has the address can watch.
 */
class DirectCam(
    private val publisher: WhipPublisher,
    private val room: String,
    private val maxBitrateBps: Int,
    private val withAudio: Boolean,
    private val log: (String) -> Unit,
) {
    private var listening: ServerSocket? = null
    private val open = AtomicInteger()

    /** Starts answering. False if the port is taken (another copy, or another app). */
    fun start(): Boolean = runCatching {
        val socket = ServerSocket(PORT)
        listening = socket
        Thread({
            while (!socket.isClosed) {
                val caller = runCatching { socket.accept() }.getOrNull() ?: break
                // Each request on a thread of its own: some are held for a while on purpose.
                if (open.get() >= 40) runCatching { caller.close() } else Thread({ serve(caller) }, "DirectCamRequest").start()
            }
        }, "DirectCam").start()
        true
    }.getOrElse {
        log("Baby cam could not listen on port $PORT: ${it.message}")
        false
    }

    fun stop() {
        runCatching { listening?.close() }
        listening = null
    }

    private fun serve(caller: Socket) {
        open.incrementAndGet()
        try {
            caller.soTimeout = 15_000
            val input = caller.getInputStream()
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val (method, target) = lines[0].split(' ').let { if (it.size < 2) return else it[0] to it[1] }
            val length = lines.drop(1).firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            if (length > 200_000) return
            val body = ByteArray(length)
            var got = 0
            while (got < length) {
                val read = input.read(body, got, length - got)
                if (read < 0) return
                got += read
            }
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
                .associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val answer = answer(method, path, query, String(body))
            val out = caller.getOutputStream()
            val bytes = answer.body.toByteArray()
            out.write(
                (
                    "HTTP/1.1 ${answer.status} ${if (answer.status < 400) "OK" else "Error"}\r\n" +
                        "Content-Type: ${answer.type}\r\nContent-Length: ${bytes.size}\r\n" +
                        (answer.location?.let { "Location: $it\r\n" } ?: "") +
                        // The call screen is a page from inside the app, so every answer must say it may be read.
                        "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, PATCH, DELETE, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: *\r\nAccess-Control-Expose-Headers: Location\r\n" +
                        "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
                    ).toByteArray(),
            )
            out.write(bytes)
            out.flush()
        } catch (problem: Exception) {
            // A viewer that went away mid-request; nothing to do.
        } finally {
            open.decrementAndGet()
            runCatching { caller.close() }
        }
    }

    /** The request line and headers, or null if they do not arrive whole. */
    private fun readHead(input: InputStream): String? {
        val head = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (head.size() < 16_000) {
            val next = input.read()
            if (next < 0) return null
            head.write(next)
            matched = if (next.toByte() == end[matched]) matched + 1 else if (next == 13) 1 else 0
            if (matched == 4) return head.toString("ISO-8859-1").dropLast(4)
        }
        return null
    }

    private class Answer(val status: Int, val body: String = "", val type: String = "application/json", val location: String? = null)

    private fun json(vararg pairs: Pair<String, Any?>) = Answer(200, JSONObject(pairs.toMap()).toString())

    private fun answer(method: String, path: String, query: Map<String, String>, body: String): Answer {
        if (method == "OPTIONS") return Answer(204)
        val whep = "/media/$room/whep"
        if (path == whep && method == "POST") {
            return runCatching {
                val (id, sdp) = runBlocking { publisher.answerViewer(body, maxBitrateBps, withAudio) }
                log("A viewer is connecting to the baby cam")
                Answer(201, sdp, "application/sdp", "$whep/$id")
            }.getOrElse {
                log("Baby cam could not answer a viewer: ${it.message}")
                Answer(500)
            }
        }
        if (path.startsWith("$whep/")) {
            if (method == "DELETE") path.substringAfterLast('/').toIntOrNull()?.let { publisher.dropViewer(it) }
            return Answer(if (method == "DELETE") 200 else 204)
        }
        if (path != "/chat/$room") return Answer(404, "{}")

        // The view: nobody else turns it, so each viewer simply keeps its own.
        val looks = { json("version" to 1, "yaw" to 0, "pitch" to 0, "tanH" to 1, "tanV" to 1, "viewers" to 1, "holder" to JSONObject.NULL) }
        if ("looks" in query) {
            if (query["looks"] == "1") Thread.sleep(HOLD_MS) // "no news": answered late, as the real server does
            return looks()
        }
        if ("look" in query) return looks()
        if ("who" in query) return json("names" to JSONObject())
        if ("whoami" in query) return json("by" to "")
        if ("spots" in query) return json("spots" to org.json.JSONArray())
        if (method == "GET" && query.keys.none { it != "after" && it != "rev" }) {
            if ("after" in query) Thread.sleep(HOLD_MS)
            return json(
                "messages" to org.json.JSONArray(), "edits" to org.json.JSONArray(), "rev" to 0, "more" to false,
                "typing" to org.json.JSONArray(), "seen" to JSONObject(), "hands" to org.json.JSONArray(),
                "bursts" to org.json.JSONArray(), "screen" to JSONObject.NULL,
            )
        }
        // Small things the call screen says in passing (that it is reading, that someone joined).
        if (method == "POST" && ("typing" in query || "seen" in query || query.isEmpty())) return json()
        return Answer(404, "{}")
    }

    companion object {
        /** Where the app looks for a home server's page and chat (CallAddress). */
        const val PORT = 8080
        private const val HOLD_MS = 20_000L

        /** What the QR code for a baby cam starts with, followed by address and room. */
        const val CODE_PREFIX = "x6call-cam:"
    }
}
