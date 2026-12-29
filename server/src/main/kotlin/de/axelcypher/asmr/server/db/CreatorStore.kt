package de.axelcypher.asmr.server.db

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.CreatorDto
import de.axelcypher.asmr.api.CreatorLinkDto
import de.axelcypher.asmr.server.library.LibraryException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.net.URI

/** Profil-Links und Profilbild pro Creator; der Name entspricht dem Creator der Items. */
class CreatorStore(private val db: Database) {

    suspend fun get(name: String): CreatorDto = db.tx {
        queryOne("SELECT * FROM creators WHERE name = ?", name) {
            CreatorDto(
                name = name,
                links = ApiJson.decodeFromString(STRINGS, it.getString("links")).map(::link),
                hasAvatar = it.getString("avatar_path") != null,
                isCreator = it.getInt("is_creator") == 1,
            )
        } ?: CreatorDto(name, emptyList(), hasAvatar = false)
    }

    suspend fun avatarPath(name: String): String? =
        db.tx { queryOne("SELECT avatar_path FROM creators WHERE name = ?", name) { it.getString(1) } }

    suspend fun setLinks(name: String, links: List<String>) = db.tx {
        ensure(name)
        val clean = links.map(String::trim).filter(String::isNotEmpty).map(::checkedLink).distinct()
        update("UPDATE creators SET links = ? WHERE name = ?", ApiJson.encodeToString(STRINGS, clean), name)
    }

    suspend fun setCreator(name: String, isCreator: Boolean) = db.tx {
        ensure(name)
        update("UPDATE creators SET is_creator = ? WHERE name = ?", isCreator, name)
    }

    suspend fun setAvatar(name: String, avatarPath: String?) = db.tx {
        ensure(name)
        update("UPDATE creators SET avatar_path = ? WHERE name = ?", avatarPath, name)
    }

    private fun java.sql.Connection.ensure(name: String) =
        update("INSERT OR IGNORE INTO creators (name) VALUES (?)", name)

    companion object {
        private val STRINGS = ListSerializer(String.serializer())

        private val KNOWN = listOf(
            "youtube.com" to "YouTube", "youtu.be" to "YouTube", "patreon.com" to "Patreon",
            "fansly.com" to "Fansly", "onlyfans.com" to "OnlyFans", "twitch.tv" to "Twitch",
            "tiktok.com" to "TikTok", "instagram.com" to "Instagram", "x.com" to "X", "twitter.com" to "X",
            "ko-fi.com" to "Ko-fi", "soundcloud.com" to "SoundCloud", "spotify.com" to "Spotify",
            "linktr.ee" to "Linktree", "reddit.com" to "Reddit",
        )

        private val LINK = Regex("^https?://[^/?#\\s@]+\\.[^/?#\\s@]+([/?#]\\S*)?$", RegexOption.IGNORE_CASE)
        private val OTHER_SCHEME = Regex("^[a-z][a-z0-9+.-]*:(?!\\d)", RegexOption.IGNORE_CASE)

        /** Ergänzt fehlendes `https://`; App und Weboberfläche öffnen den Link, deshalb gilt nur http(s). */
        fun checkedLink(link: String): String {
            val url = if (OTHER_SCHEME.containsMatchIn(link)) link else "https://$link"
            if (!LINK.matches(url)) throw LibraryException("Kein gültiger Link: ${link.take(200)}")
            return url
        }

        /** Bezeichnung aus der Domain, z.B. "Patreon"; unbekannte Seiten zeigen den Hostnamen. */
        fun link(saved: String): CreatorLinkDto {
            // Früher gespeicherte Links können noch ohne https:// dastehen.
            val url = runCatching { checkedLink(saved) }.getOrDefault(saved)
            val host = runCatching { URI(url).host }.getOrNull()?.lowercase()?.removePrefix("www.") ?: url
            val label = KNOWN.firstOrNull { (domain, _) -> host == domain || host.endsWith(".$domain") }?.second ?: host
            return CreatorLinkDto(url, label)
        }
    }
}
