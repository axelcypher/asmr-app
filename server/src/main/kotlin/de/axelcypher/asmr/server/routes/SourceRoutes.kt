package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.ConnectSourceRequest
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.requireAdmin
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route

/** Anmeldungen bei Patreon und Fansly. Gespeicherte Sitzungen gibt keine Route heraus. */
fun Route.sourceRoutes(services: Services) = route("/sources") {
    get {
        call.requireAdmin()
        call.respond(services.sources.list())
    }

    /** Beiträge der abonnierten Creator mit Audio oder Video, bei jedem Aufruf frisch von der Seite. */
    get("/{provider}/posts") {
        call.requireAdmin()
        val query = call.request.queryParameters
        call.respond(services.feed.page(call.provider(), query["creator"]?.ifBlank { null }, query["cursor"]?.ifBlank { null }))
    }

    put("/{provider}") {
        call.requireAdmin()
        call.respond(services.sources.connect(call.provider(), call.receive<ConnectSourceRequest>().session))
    }

    delete("/{provider}") {
        call.requireAdmin()
        services.sources.disconnect(call.provider())
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun ApplicationCall.provider(): SourceProvider =
    SourceProvider.entries.firstOrNull { it.name.equals(parameters["provider"], ignoreCase = true) }
        ?: throw ApiException(HttpStatusCode.NotFound, "Unbekannte Seite")
