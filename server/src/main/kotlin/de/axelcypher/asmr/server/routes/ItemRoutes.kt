package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.ItemSort
import de.axelcypher.asmr.api.SkipDto
import de.axelcypher.asmr.api.SkipsDto
import de.axelcypher.asmr.api.UpdateItemRequest
import de.axelcypher.asmr.api.playedParts
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.currentUser
import de.axelcypher.asmr.server.db.ItemQuery
import de.axelcypher.asmr.server.longParameter
import de.axelcypher.asmr.server.requireAdmin
import de.axelcypher.asmr.server.viewer
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.launch

private const val MAX_PAGE_SIZE = 200
private const val COVER_SIZE = 1280
private const val MAX_SKIPS = 100

fun Route.itemRoutes(services: Services) {
    get("/tags") { call.respond(services.items.tags(call.viewer(services))) }

    // Läuft im Hintergrund; das Ergebnis steht im Log, die App lädt danach neu.
    post("/library/scan") {
        call.requireAdmin()
        call.application.launch { services.scanner.scan() }
        call.respond(HttpStatusCode.Accepted)
    }

    route("/items") {
        get {
            val params = call.request.queryParameters
            val query = ItemQuery(
                search = params["q"],
                tags = params.getAll("tag").orEmpty(),
                creator = params["creator"],
                untaggedOnly = params["untagged"] == "true",
                unratedOnly = params["unrated"] == "true",
                favoritesOnly = params["favorites"] == "true",
                category = params["category"]?.toLongOrNull()?.let { services.categories.members(it) },
                ambientFolders = if (params["ambient"] == "true") services.ambientFolders.list() else null,
                minDuration = params["minDuration"]?.toDoubleOrNull(),
                maxDuration = params["maxDuration"]?.toDoubleOrNull(),
                sort = params["sort"]?.let { runCatching { ItemSort.valueOf(it.uppercase()) }.getOrNull() }
                    ?: ItemSort.TITLE,
                page = params["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                pageSize = params["pageSize"]?.toIntOrNull()?.coerceIn(1, MAX_PAGE_SIZE) ?: 60,
            )
            val page = services.items.list(call.viewer(services), query)
            call.respond(page.copy(items = page.items.withAmbient(services.ambientFolders.list())))
        }

        // Aktuelle Marker für die Wiedergabe und für Downloads: ?ids=1,2,3
        get("/skips") {
            val ids = call.request.queryParameters["ids"].orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }.distinct()
            // Mehr Platzhalter nimmt SQLite in einer Abfrage nicht unbegrenzt an.
            val viewer = call.viewer(services)
            call.respond(SkipsDto(ids.chunked(500).map { services.items.skips(viewer, it) }.fold(emptyMap()) { all, part -> all + part }))
        }

        route("/{id}") {
            get {
                val item = services.items.get(call.longParameter("id"), call.viewer(services)) ?: notFound()
                call.respond(listOf(item).withAmbient(services.ambientFolders.list()).single())
            }

            // Metadaten ändern bzw. verschieben; landet in der Metadaten-Datei neben dem Track.
            patch {
                call.requireAdmin()
                val request = call.receive<UpdateItemRequest>()
                val id = call.longParameter("id")
                val record = services.items.record(id) ?: notFound()
                request.skips?.let { checkSkips(it, record.durationSeconds) }
                // Zuerst verschieben: das kann scheitern, dann bleibt alles unverändert.
                request.folder?.let { services.scanner.move(id, it) }
                val title = request.title?.trim()?.ifEmpty { null }
                val changes = listOf(title, request.creator, request.levels, request.levelChanges, request.description, request.skips)
                if (changes.any { it != null }) {
                    services.scanner.saveMetadata(id) {
                        services.items.updateMetadata(id, title, request.creator?.trim(), request.levels, request.description?.trim())
                        request.skips?.let { services.items.setSkips(id, it) }
                        request.levelChanges?.let { services.items.changeLevels(id, it) }
                        if (request.levels != null || request.levelChanges != null) services.items.setRated(id, true)
                    }
                }
                call.respond(services.items.get(id, call.viewer(services))!!)
            }

            delete {
                call.requireAdmin()
                val id = call.longParameter("id")
                services.items.record(id) ?: notFound()
                services.scanner.delete(id)
                call.respond(HttpStatusCode.NoContent)
            }

            put("/favorite") {
                val id = call.longParameter("id")
                services.items.get(id, call.viewer(services)) ?: notFound()
                services.items.setFavorite(call.currentUser().id, id, favorite = true)
                call.respond(HttpStatusCode.NoContent)
            }

            delete("/favorite") {
                services.items.setFavorite(call.currentUser().id, call.longParameter("id"), favorite = false)
                call.respond(HttpStatusCode.NoContent)
            }

            // Range-Requests übernimmt das PartialContent-Plugin, damit Media3 spulen kann.
            get("/audio") {
                val files = services.items.files(call.longParameter("id"), call.viewer(services)) ?: notFound()
                val file = services.storedFile(files.audioPath)
                // ?seekable=true: für den Editor, der auf genaues Spulen im Browser angewiesen ist.
                if (call.request.queryParameters["seekable"] == "true") {
                    call.requireAdmin()
                    return@get call.respondFile(services.seekableAudio.of(file.toPath()).toFile())
                }
                call.respondFile(file)
            }

            get("/cover") {
                val files = services.items.files(call.longParameter("id"), call.viewer(services)) ?: notFound()
                call.respondFile(services.storedFile(files.coverPath ?: notFound()))
            }

            // Eigenes Bild direkt im Body; liegt danach unter dem Namen des Tracks auf dem NAS.
            put("/cover") {
                call.requireAdmin()
                val id = call.longParameter("id")
                services.items.record(id) ?: notFound()
                services.scanner.setOwnCover(id, toJpeg(services, call.receive<ByteArray>(), COVER_SIZE))
                call.respond(services.items.get(id, call.viewer(services))!!)
            }

            delete("/cover") {
                call.requireAdmin()
                val id = call.longParameter("id")
                services.items.record(id) ?: notFound()
                services.scanner.setOwnCover(id, null)
                call.respond(services.items.get(id, call.viewer(services))!!)
            }
        }
    }
}

private fun checkSkips(skips: List<SkipDto>, durationSeconds: Double?) {
    fun invalid(message: String): Nothing = throw ApiException(HttpStatusCode.BadRequest, message)
    if (skips.size > MAX_SKIPS) invalid("Höchstens $MAX_SKIPS übersprungene Teile je Track")
    skips.forEach { (start, end) ->
        if (start < 0) invalid("Übersprungener Teil ungültig: der Anfang $start liegt vor dem Beginn des Tracks")
        if (!start.isFinite() || !end.isFinite() || end <= start) {
            invalid("Übersprungener Teil ungültig: $start bis $end Sekunden, das Ende muss nach dem Anfang liegen")
        }
        if (durationSeconds != null && start >= durationSeconds) {
            invalid("Übersprungener Teil beginnt bei $start Sekunden, der Track ist nur $durationSeconds Sekunden lang")
        }
    }
    if (playedParts(skips, durationSeconds).isEmpty()) invalid("Vom Track bliebe nichts übrig")
}

fun notFound(): Nothing = throw ApiException(HttpStatusCode.NotFound, "Nicht gefunden")
