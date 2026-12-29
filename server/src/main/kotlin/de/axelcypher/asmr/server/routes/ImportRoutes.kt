package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportRequest
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.currentUser
import de.axelcypher.asmr.server.db.UserRecord
import de.axelcypher.asmr.server.imports.httpHost
import de.axelcypher.asmr.server.longParameter
import de.axelcypher.asmr.server.sources.SubscriptionPost
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/** So viele Importe eines normalen Kontos dürfen zugleich warten. */
private const val MAX_OPEN_IMPORTS = 20
private const val MAX_ERROR_LENGTH = 200

fun Route.importRoutes(services: Services) = route("/imports") {
    // Adressen und Fehler der anderen Konten sehen nur Admins.
    get {
        val user = call.currentUser()
        call.respond(services.imports.recent(requestedBy = user.id.takeUnless { user.isAdmin }).map { it.visibleTo(user) })
    }

    get("/{id}") { call.respond(call.ownImport(services).visibleTo(call.currentUser())) }

    // Abbrechen; der Eintrag bleibt als gescheitert stehen.
    delete("/{id}") {
        if (!services.worker.cancel(call.ownImport(services).id)) {
            throw ApiException(HttpStatusCode.Conflict, "Der Import ist schon zu Ende")
        }
        call.respond(HttpStatusCode.NoContent)
    }

    post {
        val user = call.currentUser()
        val url = call.receive<ImportRequest>().url.trim()
        // Nur http(s): yt-dlp würde sonst auch lokale Dateipfade annehmen.
        if (httpHost(url) == null || runCatching { Url(url) }.isFailure) {
            throw ApiException(HttpStatusCode.BadRequest, "Bitte eine http(s)-URL angeben")
        }
        services.checkAddress(url)?.let { throw ApiException(HttpStatusCode.BadRequest, it) }
        services.sources.refusal(url, user.isAdmin)?.let { throw ApiException(HttpStatusCode.Forbidden, it) }
        if (!user.isAdmin && services.imports.openCount(user.id) >= MAX_OPEN_IMPORTS) {
            throw ApiException(HttpStatusCode.TooManyRequests, "Es warten schon $MAX_OPEN_IMPORTS Importe, bitte erst abwarten")
        }
        // Einheitliche Adresse, damit die Übersicht der Abos den Auftrag zu ihrem Beitrag findet.
        val job = services.imports.create(SubscriptionPost.parse(url)?.url ?: url, user.id)
        services.worker.enqueue(job.id)
        call.respond(HttpStatusCode.Accepted, job)
    }
}

private suspend fun ApplicationCall.ownImport(services: Services): ImportJobDto {
    val id = longParameter("id")
    val user = currentUser()
    return services.imports.get(id)?.takeIf { user.isAdmin || services.imports.isRequestedBy(id, user.id) }
        ?: throw ApiException(HttpStatusCode.NotFound, "Nicht gefunden")
}

/** Rohe Ausgaben von yt-dlp nennen Pfade und Einzelheiten des Servers: normale Konten sehen nur die erste Zeile. */
private fun ImportJobDto.visibleTo(user: UserRecord) =
    if (user.isAdmin || status != ImportStatus.FAILED) this else copy(error = error?.lineSequence()?.firstOrNull()?.take(MAX_ERROR_LENGTH))
