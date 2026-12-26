package de.axelcypher.asmr.server.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.net.InetAddress
import java.net.Inet6Address
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

fun interface ChatFiles {
    /** Lädt eine Datei, die ein Chat-Client als Adresse übergibt. */
    suspend fun fetch(address: String, maxBytes: Long): ByteArray
}

/**
 * Nur https zu öffentlichen Adressen und ohne Weiterleitungen: sonst könnte ein untergeschobener
 * Link den Server dazu bringen, Geräte im Heimnetz abzufragen.
 */
class HttpChatFiles : ChatFiles {
    private val http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build()

    override suspend fun fetch(address: String, maxBytes: Long): ByteArray = runInterruptible(Dispatchers.IO) {
        val uri = runCatching { URI(address) }.getOrNull()
        if (uri?.scheme?.lowercase() != "https" || uri.host == null) throw ToolException("download_url muss eine https-Adresse sein")
        try {
            if (InetAddress.getAllByName(uri.host.removeSurrounding("[", "]")).any { !isPublic(it) }) {
                throw ToolException("download_url zeigt nicht ins öffentliche Internet")
            }
            val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
            response.body().use { body ->
                if (response.statusCode() != 200) throw ToolException("Datei nicht abrufbar (HTTP ${response.statusCode()})")
                body.readNBytes((maxBytes + 1).toInt()).also {
                    if (it.size > maxBytes) throw ToolException("Datei zu groß, bitte create_upload_link nutzen")
                }
            }
        } catch (e: IOException) {
            throw ToolException("Datei nicht abrufbar: ${e.message ?: "Verbindung fehlgeschlagen"}")
        }
    }
}

internal fun isPublic(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress
    ) {
        return false
    }
    val bytes = address.address.map { it.toInt() and 0xff }
    // fc00::/7 (lokales IPv6) bzw. 100.64.0.0/10 (Provider-NAT, Tailscale).
    return if (address is Inet6Address) bytes[0] and 0xfe != 0xfc else !(bytes[0] == 100 && bytes[1] in 64..127)
}
