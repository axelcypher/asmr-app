package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.ImportRequest
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.currentUser
import de.axelcypher.asmr.server.imports.isPublicIpv4
import de.axelcypher.asmr.server.longParameter
import de.axelcypher.asmr.server.sources.SubscriptionPost
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.net.InetAddress

/** Ktors [Url] setzt bei fehlendem Rechnernamen `localhost` ein. */
private val HTTP_ADDRESS = Regex("^https?://[^/?#\\s]+", RegexOption.IGNORE_CASE)

private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

private fun isLocal(host: String): Boolean = when {
    host.equals("localhost", ignoreCase = true) || host.contains(':') -> true
    IPV4.matches(host) -> runCatching { !isPublicIpv4(InetAddress.getByName(host)) }.getOrDefault(true)
    else -> false
}

fun Route.importRoutes(services: Services) = route("/imports") {
    // Was andere laden, geht nur Admins etwas an.
    get {
        val user = call.currentUser()
        call.respond(if (user.isAdmin) services.imports.recent() else services.imports.recentOwn(user.id))
    }

    get("/{id}") {
        val user = call.currentUser()
        val id = call.longParameter("id")
        call.respond(
            (if (user.isAdmin) services.imports.get(id) else services.imports.getOwn(id, user.id))
                ?: throw ApiException(HttpStatusCode.NotFound, "Nicht gefunden"),
        )
    }

    post {
        val url = call.receive<ImportRequest>().url.trim()
        // Nur http(s): yt-dlp würde sonst auch lokale Dateipfade annehmen.
        val parsed = runCatching { Url(url) }.getOrNull()
        if (parsed == null || parsed.protocol !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS) || !HTTP_ADDRESS.containsMatchIn(url)) {
            throw ApiException(HttpStatusCode.BadRequest, "Bitte eine http(s)-URL angeben")
        }
        // Sofortige Antwort in eindeutigen Fällen; alles Weitere hält der PublicProxy beim Laden auf.
        if (isLocal(parsed.host)) throw ApiException(HttpStatusCode.BadRequest, "Die Adresse zeigt nicht ins öffentliche Internet")
        services.sources.refusal(url, call.currentUser().isAdmin)?.let { throw ApiException(HttpStatusCode.Forbidden, it) }
        // Einheitliche Adresse, damit die Übersicht der Abos den Auftrag zu ihrem Beitrag findet.
        val job = services.imports.create(SubscriptionPost.parse(url)?.url ?: url, call.currentUser().id)
        services.worker.enqueue(job.id)
        call.respond(HttpStatusCode.Accepted, job)
    }
}
