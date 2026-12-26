package de.axelcypher.asmr.server.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.Inet6Address
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.time.Duration.Companion.minutes

fun interface ChatFiles {
    /** Lädt eine Datei, die ein Chat-Client als Adresse übergibt. */
    suspend fun fetch(address: String, maxBytes: Long): ByteArray
}

/**
 * Nur https zu öffentlichen Adressen und ohne Weiterleitungen: sonst könnte ein untergeschobener
 * Link den Server dazu bringen, Geräte im Heimnetz abzufragen.
 */
class HttpChatFiles : ChatFiles {
    /** Der Inhalt liegt im Speicher. */
    private val slots = Semaphore(2)
    private val http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build()

    /** Das Zeitlimit umfasst auch einen absichtlich langsam gesendeten Inhalt. */
    override suspend fun fetch(address: String, maxBytes: Long): ByteArray =
        withTimeoutOrNull(5.minutes) { slots.withPermit { download(address, maxBytes) } } ?: throw ToolException("Datei nicht abrufbar: Zeitüberschreitung")

    private suspend fun download(address: String, maxBytes: Long): ByteArray = runInterruptible(Dispatchers.IO) {
        val uri = runCatching { URI(address) }.getOrNull()
        if (uri?.scheme?.lowercase() != "https" || uri.host == null || uri.port !in listOf(-1, 443)) {
            throw ToolException("download_url muss eine https-Adresse ohne besonderen Port sein")
        }
        try {
            if (InetAddress.getAllByName(uri.host.removeSurrounding("[", "]")).any { !isPublic(it) }) {
                throw ToolException("download_url zeigt nicht ins öffentliche Internet")
            }
            val request = HttpRequest.newBuilder(uri).build()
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
    // Nur 2000::/3 ist öffentlich vergeben; 2002::/16 (6to4) und 2001:0::/32 (Teredo) verpacken IPv4-Adressen.
    if (address is Inet6Address) {
        return bytes[0] and 0xe0 == 0x20 && !(bytes[0] == 0x20 && bytes[1] == 0x02) &&
            !(bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0 && bytes[3] == 0)
    }
    // 100.64.0.0/10: Provider-NAT, Tailscale; 198.18.0.0/15: Messnetze; ab 240: reserviert.
    return !(bytes[0] == 0 || bytes[0] == 100 && bytes[1] in 64..127 || bytes[0] == 198 && bytes[1] in 18..19 || bytes[0] >= 240)
}
