package de.axelcypher.asmr.server.sources

import de.axelcypher.asmr.api.SourceProvider
import io.ktor.http.Url

/** Ein einzelner Beitrag bei Patreon oder Fansly. */
data class SubscriptionPost(val provider: SourceProvider, val id: String) {

    val url: String
        get() = when (provider) {
            SourceProvider.PATREON -> "https://www.patreon.com/posts/$id"
            SourceProvider.FANSLY -> "https://fansly.com/post/$id"
        }

    companion object {
        private val PATREON_POST = Regex("^/(?:cw?/)?(?:[^/]+/)?posts/(?:[^/]*-)?(\\d+)/?$")
        private val FANSLY_POST = Regex("^/post/(\\d+)/?$")

        /** Von Hand getippte Adressen kommen oft ohne https. */
        private fun absolute(url: String) = url.trim().let { if ("://" in it) it else "https://$it" }

        fun providerOf(url: String): SourceProvider? {
            val host = runCatching { Url(absolute(url)).host.lowercase().removePrefix("www.").removePrefix("m.") }.getOrNull()
            return when (host) {
                "patreon.com" -> SourceProvider.PATREON
                "fansly.com" -> SourceProvider.FANSLY
                else -> null
            }
        }

        /** Null, wenn [url] kein einzelner Beitrag ist, sondern etwa eine Profilseite. */
        fun parse(url: String): SubscriptionPost? {
            val provider = providerOf(url) ?: return null
            val pattern = if (provider == SourceProvider.PATREON) PATREON_POST else FANSLY_POST
            return pattern.find(Url(absolute(url)).encodedPath)?.let { SubscriptionPost(provider, it.groupValues[1]) }
        }
    }
}
