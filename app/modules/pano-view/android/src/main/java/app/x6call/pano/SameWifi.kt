package app.x6call.pano

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * Two phones on one Wi-Fi swapping what a call needs to begin, with no server. Each text goes with
 * its length in front (writeUTF), as the other apps send it.
 */
internal class SameWifi {
    private var listening: ServerSocket? = null
    private var line: Socket? = null

    /** Hosting: waits for whoever has the code, gives them the offer and tells their answer. Null when this phone is on no Wi-Fi. */
    fun host(offer: String, answered: (String) -> Unit): Map<String, Any>? {
        stop()
        val address = address() ?: return null
        val key = UUID.randomUUID().toString().replace("-", "").take(16)
        val socket = ServerSocket(0)
        listening = socket
        Thread({
            while (!socket.isClosed) {
                val caller = runCatching { socket.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        caller.use {
                            it.soTimeout = 25_000
                            val input = DataInputStream(it.getInputStream())
                            // Anyone on the network can reach this; only who scanned the code has the key.
                            if (input.readUTF() != key) return@use
                            DataOutputStream(it.getOutputStream()).apply { writeUTF(offer); flush() }
                            val answer = input.readUTF()
                            if (answer.isNotEmpty()) answered(answer)
                        }
                    }
                }.start()
            }
        }, "SameWifi").start()
        return mapOf("address" to address, "port" to socket.localPort, "key" to key)
    }

    /** Joining: gives the host's offer, and holds the line until the answer is made. */
    fun open(address: String, port: Int, key: String): String {
        val socket = Socket()
        line = socket
        socket.connect(InetSocketAddress(address, port), 8_000)
        socket.soTimeout = 25_000
        DataOutputStream(socket.getOutputStream()).apply { writeUTF(key); flush() }
        return DataInputStream(socket.getInputStream()).readUTF()
    }

    fun answer(text: String) {
        val socket = checkNotNull(line)
        line = null
        socket.use { DataOutputStream(it.getOutputStream()).apply { writeUTF(text); flush() } }
    }

    fun stop() {
        runCatching { listening?.close() }
        runCatching { line?.close() }
        listening = null
        line = null
    }

    private companion object {
        /** This phone's address on the Wi-Fi it has joined, or on its own hotspot. */
        fun address(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && Regex("^(wlan|ap|swlan|softap)").containsMatchIn(it.name) }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()
    }
}
