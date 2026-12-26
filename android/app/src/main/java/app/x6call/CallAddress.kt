package app.x6call

/**
 * Turns the server typed into the settings into the addresses the app talks to.
 *
 * On the home network the server is a number such as 192.168.1.50 (or a bare computer name), and
 * its two programs are reached directly: the media server on port 8889, the page and chat on 8080.
 *
 * From anywhere else the server is a proper name such as call.example.org. That is one https
 * address, with call setup under /media and chat under /chat (see server/serve-viewer.js).
 */
object CallAddress {
    private const val MEDIA_PORT = 8889
    private const val SITE_PORT = 8080

    /** True for a public name; false for a home-network number or computer name. */
    fun isPublic(server: String): Boolean =
        server.contains('.') && !server.matches(Regex("[0-9.]+")) && !server.endsWith(".local", ignoreCase = true)

    /** Where the page and the chat are, without a trailing slash. */
    fun site(server: String): String = if (isPublic(server)) "https://$server" else "http://$server:$SITE_PORT"

    /**
     * The link friends open in a browser to join [room]. The public page lives under /call, and
     * the link carries [linkKey] after the #, so whoever has the link gets straight in. That is
     * the room's link key, which the server hands out (see [linkKey]); never the password itself.
     */
    fun link(server: String, room: String, linkKey: String = ""): String = when {
        !isPublic(server) -> "${site(server)}/?room=$room"
        linkKey.isEmpty() -> "https://$server/call/?room=$room"
        // The key holds the room's id, so the link names no room and survives the room being renamed.
        else -> "https://$server/call/#k=${java.net.URLEncoder.encode(linkKey, "UTF-8")}"
    }

    /**
     * Asks the server for [room]'s link key: long, random, and replaceable from the admin page.
     * Empty if the server does not answer or the call password is wrong. Not for the main thread.
     */
    fun linkKey(server: String, room: String): String = runCatching {
        val connection = java.net.URL("${site(server)}/chat/$room?link=1").openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        CallKey.sign(connection)
        try {
            if (connection.responseCode != 200) "" else
                org.json.JSONObject(connection.inputStream.bufferedReader().readText()).optString("key")
        } finally {
            connection.disconnect()
        }
    }.getOrDefault("")

    /** Where calls are set up, without a trailing slash; add "/room/whip" or "/room/whep". */
    // (Always through the page server, which asks for the room's password or a sign-in; the
    // media server itself answers only the PC it runs on.)
    fun media(server: String): String = "${site(server)}/media"

    /** The port to try when checking that the server answers at all. */
    fun port(server: String): Int = if (isPublic(server)) 443 else SITE_PORT
}

/**
 * The call password, which the public address asks for with every request (see
 * server/serve-viewer.js). Set from the settings panel; the home network does not ask for one.
 */
/**
 * The server used until someone changes it in the settings panel: the home PC's public name.
 * Read from server/caddy/Caddyfile when the app is built (see build.gradle.kts), so the name is
 * written in one place only; empty if that file is not there.
 */
const val DEFAULT_SERVER = BuildConfig.DEFAULT_SERVER

object CallKey {
    @Volatile
    var value: String = ""

    /**
     * Adds the password to a request. Over the public address that is https; a server reached by
     * its home-network address has no https, and the password goes over that network as it is.
     */
    fun sign(connection: java.net.HttpURLConnection) {
        if (value.isNotEmpty()) connection.setRequestProperty("X-Call-Key", value)
    }
}
