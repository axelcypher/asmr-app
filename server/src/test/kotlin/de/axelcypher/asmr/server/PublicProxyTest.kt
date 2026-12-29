package de.axelcypher.asmr.server

import com.sun.net.httpserver.HttpServer
import de.axelcypher.asmr.server.imports.PublicProxy
import de.axelcypher.asmr.server.imports.isPublicIpv4
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PublicProxyTest {
    private val requests = CopyOnWriteArrayList<String>()
    private val target = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            requests += "${exchange.requestURI} ${exchange.requestHeaders.getFirst("X-Test")} ${exchange.requestHeaders.getFirst("Proxy-Connection")}"
            val body = "hallo".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }
    private val port = target.address.port

    @AfterTest
    fun stop() = target.stop(0)

    private fun PublicProxy.send(request: String): String = use {
        Socket("127.0.0.1", URI(url).port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write(request.replace("\n", "\r\n").toByteArray())
            socket.getInputStream().readAllBytes().decodeToString()
        }
    }

    @Test
    fun `interne ziele werden abgewiesen`() {
        for (host in listOf("127.0.0.1", "localhost", "[::1]", "2130706433", "gibt-es-nicht.invalid")) {
            val connect = PublicProxy().send("CONNECT $host:$port HTTP/1.1\n\n")
            assertTrue(connect.startsWith("HTTP/1.1 403 "), "$host: $connect")
            val plain = PublicProxy().send("GET http://$host:$port/x HTTP/1.1\nHost: www.example.org\n\n")
            assertTrue(plain.startsWith("HTTP/1.1 403 "), "$host: $plain")
        }
        assertEquals(emptyList(), requests.toList())
    }

    @Test
    fun `erlaubte ziele kommen an`() {
        val plain = PublicProxy { true }.send(
            "GET http://www.example.org@127.0.0.1:$port/a?b=c|d HTTP/1.1\nHost: x\nX-Test: ja\nProxy-Connection: keep-alive\n\n".replace("|", "%7C"),
        )
        assertTrue(plain.startsWith("HTTP/1.1 200 ") && plain.endsWith("hallo"), plain)
        val tunnel = PublicProxy { true }.send("CONNECT 127.0.0.1:$port HTTP/1.1\n\nGET /t HTTP/1.1\nHost: x\nConnection: close\n\n")
        assertTrue(tunnel.startsWith("HTTP/1.1 200 OK\r\n\r\nHTTP/1.1 200 ") && tunnel.endsWith("hallo"), tunnel)
        assertEquals(listOf("/a?b=c%7Cd ja null", "/t null null"), requests.toList())
    }

    @Test
    fun `kaputte anfragen`() {
        for (line in listOf("GET /ohne-ziel HTTP/1.1", "CONNECT 127.0.0.1:99999 HTTP/1.1", "GET ftp://127.0.0.1/ HTTP/1.1", "quatsch")) {
            assertTrue(PublicProxy { true }.send("$line\n\n").startsWith("HTTP/1.1 400 "), line)
        }
    }

    @Test
    fun `nur oeffentliche ipv4 adressen`() {
        assertTrue(isPublicIpv4(InetAddress.getByName("8.8.8.8")))
        for (address in listOf("10.2.0.5", "192.168.1.1", "100.64.0.1", "2606:4700::1111")) assertFalse(isPublicIpv4(InetAddress.getByName(address)), address)
    }
}
