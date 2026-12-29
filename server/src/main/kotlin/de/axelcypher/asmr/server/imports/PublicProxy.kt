package de.axelcypher.asmr.server.imports

import de.axelcypher.asmr.server.mcp.isPublic
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * HTTP-Proxy für yt-dlp, der nur ins öffentliche Internet verbindet. Er prüft jede einzelne Verbindung,
 * auch nach Weiterleitungen, und verwendet genau die geprüfte Adresse.
 */
class PublicProxy(private val allowed: (InetAddress) -> Boolean = ::isPublicIpv4) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val threads = Executors.newCachedThreadPool { task -> Thread(task, "import-proxy").apply { isDaemon = true } }

    val url = "http://127.0.0.1:${server.localPort}"

    init {
        threads.execute {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    continue
                }
                threads.execute { client.use { runCatching { serve(it) } } }
            }
        }
    }

    override fun close() {
        server.close()
        threads.shutdownNow()
    }

    private fun serve(client: Socket) {
        client.soTimeout = HEAD_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val head = readHead(input) ?: return
        val (method, target) = head.first().split(' ').takeIf { it.size == 3 } ?: return client.refuse("400 Ungueltige Anfrage")
        val connect = method == "CONNECT"
        val absolute = ABSOLUTE.matchEntire(target)
        val authority = if (connect) target else absolute?.groupValues?.get(1)?.substringAfterLast('@')
        val (host, port) = authority?.let(::hostAndPort) ?: return client.refuse("400 Ungueltige Anfrage")

        // Alle Adressen müssen erlaubt sein; ob es den Namen intern gibt, verrät die Antwort nicht.
        val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
        val address = addresses.firstOrNull(allowed)
        if (address == null || addresses.any { it is Inet4Address && !allowed(it) }) return client.refuse("403 Adresse nicht erlaubt")

        Socket().use { upstream ->
            try {
                upstream.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            } catch (_: IOException) {
                return client.refuse("502 Ziel nicht erreichbar")
            }
            client.soTimeout = 0
            upstream.soTimeout = IDLE_TIMEOUT_MS
            if (connect) {
                client.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
            } else {
                val path = absolute!!.groupValues[2].let { if (it.startsWith("/")) it else "/$it" }
                // Eine Anfrage je Verbindung: Die nächste könnte einem anderen Rechner gelten.
                val headers = head.drop(1).filterNot { it.substringBefore(':').trim().lowercase() in HOP_HEADERS } + "Connection: close"
                upstream.getOutputStream().write(
                    (listOf("$method $path HTTP/1.1") + headers).joinToString("\r\n", postfix = "\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                )
            }
            threads.execute {
                runCatching {
                    input.copyTo(upstream.getOutputStream())
                    upstream.shutdownOutput()
                }.onFailure { runCatching { upstream.close() } }
            }
            upstream.getInputStream().copyTo(client.getOutputStream())
        }
    }

    private fun Socket.refuse(status: String) =
        getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())

    /** Anfragezeile und Kopfzeilen; null, wenn die Verbindung vorher endet oder der Kopf zu groß ist. */
    private fun readHead(input: InputStream): List<String>? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || head.length >= MAX_HEAD) return null
            head.append(byte.toChar())
        }
        return head.removeSuffix("\r\n\r\n").split("\r\n")
    }

    private fun hostAndPort(authority: String): Pair<String, Int>? {
        val match = AUTHORITY.matchEntire(authority) ?: return null
        val port = match.groupValues[2].ifEmpty { "80" }.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return match.groupValues[1] to port
    }

    private companion object {
        val ABSOLUTE = Regex("http://([^/?#]+)(.*)", RegexOption.IGNORE_CASE)
        val AUTHORITY = Regex("""([^:\[\]]+|\[[0-9A-Fa-f:.]+])(?::(\d{1,5}))?""")
        val HOP_HEADERS = setOf("connection", "keep-alive", "proxy-connection", "proxy-authorization")
        const val MAX_HEAD = 64 * 1024
        const val HEAD_TIMEOUT_MS = 30_000
        const val CONNECT_TIMEOUT_MS = 15_000
        const val IDLE_TIMEOUT_MS = 120_000
    }
}

/** Ohne IPv6: Dort sagt die Adresse nicht, ob das Gerät öffentlich ist. */
internal fun isPublicIpv4(address: InetAddress) = address is Inet4Address && isPublic(address)
