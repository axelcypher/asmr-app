package de.axelcypher.asmr.server.imports

import de.axelcypher.asmr.server.mcp.isPublic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.IDN
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Bewusst streng: Zugangsdaten, Backslash oder Leerraum vor dem Pfad liest yt-dlp womöglich anders als
 * dieser Server, und dann wäre ein anderer Rechner geprüft als abgerufen.
 */
private val HTTP_ADDRESS = Regex("^https?://([^/?#\\\\\\s@:\\[\\]]+|\\[[0-9A-Fa-f:.]+])(?::\\d*)?(?=[/?#]|$)", RegexOption.IGNORE_CASE)

/** Der Rechnername einer http(s)-Adresse, sonst null. */
internal fun httpHost(url: String): String? = HTTP_ADDRESS.find(url)?.groupValues?.get(1)

/**
 * Grund, warum [url] nicht geladen werden darf: jedes Konto kann importieren, der Server erreicht aber auch
 * das Heimnetz und andere Container. Weiterleitungen folgt yt-dlp selbst, sie prüft das hier nicht.
 */
internal suspend fun privateAddressRefusal(url: String): String? = withContext(Dispatchers.IO) {
    val host = httpHost(url) ?: return@withContext "Bitte eine http(s)-URL angeben"
    val addresses = try {
        InetAddress.getAllByName(runCatching { IDN.toASCII(host) }.getOrDefault(host).removeSurrounding("[", "]"))
    } catch (_: UnknownHostException) {
        return@withContext "Die Seite $host ist nicht zu finden"
    }
    if (addresses.all(::isPublic)) null else "Die Adresse zeigt nicht ins öffentliche Internet"
}
