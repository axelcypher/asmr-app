package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.CATEGORY_ICONS
import de.axelcypher.asmr.api.CatalogDto
import de.axelcypher.asmr.api.TriggerGroupDto
import de.axelcypher.asmr.api.CategoryDetailDto
import de.axelcypher.asmr.api.CategoryDto
import de.axelcypher.asmr.api.CategoryRequest
import de.axelcypher.asmr.api.HomeDto
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.PlaylistAccessDto
import de.axelcypher.asmr.api.PlaylistDetailDto
import de.axelcypher.asmr.api.PlaylistDto
import de.axelcypher.asmr.api.PlaylistRequest
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.currentUser
import de.axelcypher.asmr.server.db.ItemQuery
import de.axelcypher.asmr.server.db.PlaylistRecord
import de.axelcypher.asmr.server.db.UserRecord
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.longParameter
import de.axelcypher.asmr.server.requireAdmin
import de.axelcypher.asmr.server.viewer
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val HOME_ROW = 12

/** Startseite, Kategorien, Ambiente und Playlists. */
fun Route.homeRoutes(services: Services) {
    get("/home") {
        val viewer = call.viewer(services)
        val ambientFolders = services.ambientFolders.list()
        // Leere Kategorien (z.B. alles darin gesperrt) bleiben für normale Benutzer unsichtbar.
        val (ambientCategories, categories) = categories(services, viewer)
            .filter { it.itemCount > 0 || call.currentUser().isAdmin }
            .partition { it.isAmbient }
        call.respond(
            HomeDto(
                creators = services.items.creators(viewer, onlyMarked = true),
                favorites = services.items.list(viewer, ItemQuery(favoritesOnly = true, pageSize = HOME_ROW)).items
                    .withAmbient(ambientFolders),
                playlists = playlists(services, call.currentUser(), viewer),
                ambient = services.items.list(viewer, ItemQuery(ambientFolders = ambientFolders, pageSize = HOME_ROW)).items
                    .withAmbient(ambientFolders),
                categories = categories,
                ambientCategories = ambientCategories,
                imageVersion = services.scanner.imageVersion,
            ),
        )
    }

    get("/creators") { call.respond(services.items.creators(call.viewer(services))) }

    // Trigger-Katalog (gruppiert) und Auswahl für Kategorien, damit die Weboberfläche nichts doppelt pflegt.
    get("/catalog") {
        call.respond(
            CatalogDto(
                triggers = services.triggers.catalog(),
                categoryIcons = CATEGORY_ICONS,
                categoryColors = de.axelcypher.asmr.api.CATEGORY_COLORS,
            ),
        )
    }

    route("/categories") {
        get { call.respond(categories(services, call.viewer(services))) }

        post {
            call.requireAdmin()
            call.respond(HttpStatusCode.Created, services.categories.create(call.receive<CategoryRequest>().validated()))
        }

        // Reihenfolge, wie sie in der App erscheint (Weboberfläche: ▲/▼).
        put("/order") {
            call.requireAdmin()
            services.categories.reorder(call.receive<de.axelcypher.asmr.api.OrderRequest>().ids)
            call.respond(HttpStatusCode.NoContent)
        }

        route("/{id}") {
            get {
                call.requireAdmin()
                val id = call.longParameter("id")
                val category = services.categories.get(id) ?: notFound()
                val members = services.categories.members(id)
                call.respond(CategoryDetailDto(category, members.folders, members.itemIds.toList()))
            }

            patch {
                call.requireAdmin()
                val id = call.longParameter("id")
                services.categories.get(id) ?: notFound()
                services.categories.update(id, call.receive<CategoryRequest>().validated())
                call.respond(HttpStatusCode.NoContent)
            }

            delete {
                call.requireAdmin()
                val id = call.longParameter("id")
                services.categories.imagePath(id)?.let { deleteStored(services, it) }
                services.categories.delete(id)
                call.respond(HttpStatusCode.NoContent)
            }

            // Eigenes Bild (vor allem für Ambiente-Kacheln); ohne Bild nimmt die App das Cover des ersten Tracks.
            get("/image") {
                val path = services.categories.imagePath(call.longParameter("id")) ?: notFound()
                call.respondFile(services.storedFile(path))
            }

            put("/image") {
                call.requireAdmin()
                val id = call.longParameter("id")
                services.categories.get(id) ?: notFound()
                val old = services.categories.imagePath(id)
                val stored = saveImage(services, "category-$id-${System.currentTimeMillis()}.jpg", call.receive<ByteArray>())
                services.categories.setImage(id, stored)
                old?.let { deleteStored(services, it) }
                call.respond(HttpStatusCode.NoContent)
            }

            delete("/image") {
                call.requireAdmin()
                val id = call.longParameter("id")
                services.categories.imagePath(id)?.let { deleteStored(services, it) }
                services.categories.setImage(id, null)
                call.respond(HttpStatusCode.NoContent)
            }

            put("/items/{itemId}") { setCategoryItem(services, member = true) }
            delete("/items/{itemId}") { setCategoryItem(services, member = false) }
            put("/folders") { setCategoryFolder(services, member = true) }
            delete("/folders") { setCategoryFolder(services, member = false) }
        }
    }

    // Ambiente markieren: einzelne Tracks (landet in der Metadaten-Datei) oder ganze Ordner.
    put("/items/{id}/ambient") { setItemAmbient(services, ambient = true) }
    delete("/items/{id}/ambient") { setItemAmbient(services, ambient = false) }
    put("/folders/ambient") { setFolderAmbient(services, ambient = true) }
    delete("/folders/ambient") { setFolderAmbient(services, ambient = false) }

    route("/playlists") {
        get { call.respond(playlists(services, call.currentUser(), call.viewer(services))) }

        post {
            val user = call.currentUser()
            val request = call.receive<PlaylistRequest>()
            val name = request.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw ApiException(HttpStatusCode.BadRequest, "Name fehlt")
            val id = services.playlists.create(user.id, name, shared = request.shared ?: user.isCurator)
            call.respond(HttpStatusCode.Created, playlistDetail(services, user, call.viewer(services), services.playlists.get(id)!!).playlist)
        }

        route("/{id}") {
            get {
                val record = call.visiblePlaylist(services)
                val detail = playlistDetail(services, call.currentUser(), call.viewer(services), record)
                if (!detail.playlist.isListedFor(call.currentUser())) notFound()
                call.respond(detail)
            }

            patch {
                val record = call.ownPlaylist(services)
                val request = call.receive<PlaylistRequest>()
                services.playlists.update(record.id, request.name?.trim()?.takeIf { it.isNotEmpty() }, request.shared)
                call.respond(HttpStatusCode.NoContent)
            }

            delete {
                services.playlists.delete(call.ownPlaylist(services).id)
                call.respond(HttpStatusCode.NoContent)
            }

            // Sichtbarkeit geteilter (vor allem kuratierter) Playlists, nach demselben Muster wie bei Ordnern.
            put("/access") {
                call.requireAdmin()
                val record = call.visiblePlaylist(services)
                if (!record.shared) throw ApiException(HttpStatusCode.BadRequest, "Die Playlist ist privat und nicht geteilt")
                val unknown = services.playlists.restrict(record.id, call.receive<PlaylistAccessDto>())
                if (unknown.isNotEmpty()) {
                    throw ApiException(HttpStatusCode.BadRequest, "Benutzer nicht gefunden: ${unknown.joinToString()}")
                }
                call.respond(HttpStatusCode.NoContent)
            }

            delete("/access") {
                call.requireAdmin()
                services.playlists.removeAccess(call.visiblePlaylist(services).id)
                call.respond(HttpStatusCode.NoContent)
            }

            put("/items/{itemId}") {
                val record = call.ownPlaylist(services)
                val itemId = call.longParameter("itemId")
                services.items.get(itemId, call.viewer(services)) ?: notFound()
                services.playlists.add(record.id, itemId)
                call.respond(HttpStatusCode.NoContent)
            }

            delete("/items/{itemId}") {
                services.playlists.remove(call.ownPlaylist(services).id, call.longParameter("itemId"))
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** Ambient-Flag aus markierten Ordnern ergänzen (das Flag am Track selbst kommt aus der DB). */
fun List<ItemDto>.withAmbient(folders: List<String>): List<ItemDto> = map { item ->
    if (item.isAmbient || folders.none { item.folder == it || item.folder.startsWith("$it/") }) item
    else item.copy(isAmbient = true)
}

private suspend fun categories(services: Services, viewer: Viewer): List<CategoryDto> =
    services.categories.list().map { category ->
        val members = services.categories.members(category.id)
        // Ambiente-Kacheln sind Bilder: ohne eigenes Bild das erste Track-Cover als Ersatz.
        val page = services.items.list(viewer, ItemQuery(category = members, pageSize = if (category.isAmbient) HOME_ROW else 1))
        category.copy(
            itemCount = page.total,
            coverItemId = if (category.isAmbient) page.items.firstOrNull { it.hasCover }?.id else null,
        )
    }

private suspend fun deleteStored(services: Services, path: String) = withContext(Dispatchers.IO) {
    runCatching { services.storedFile(path).delete() }
}

private suspend fun playlists(services: Services, user: UserRecord, viewer: Viewer): List<PlaylistDto> =
    services.playlists.visibleTo(user)
        .map { playlistDetail(services, user, viewer, it).playlist }
        .filter { it.isListedFor(user) }

/** Ohne einen sichtbaren Track (leer oder alles darin gesperrt) bekommen sie nur Besitzer und Admins. */
private fun PlaylistDto.isListedFor(user: UserRecord) = itemCount > 0 || isMine || user.isAdmin

private suspend fun playlistDetail(services: Services, user: UserRecord, viewer: Viewer, record: PlaylistRecord): PlaylistDetailDto {
    val items = services.items.byIds(viewer, services.playlists.itemIds(record.id))
        .withAmbient(services.ambientFolders.list())
    val cover = items.firstOrNull { it.hasCover }?.id
    return PlaylistDetailDto(services.playlists.toDto(record, user, items.map { it.id }, cover), items)
}

private suspend fun ApplicationCall.visiblePlaylist(services: Services): PlaylistRecord {
    val record = services.playlists.get(longParameter("id")) ?: notFound()
    if (!record.isVisibleTo(currentUser())) notFound()
    return record
}

private suspend fun ApplicationCall.ownPlaylist(services: Services): PlaylistRecord {
    val record = visiblePlaylist(services)
    if (record.ownerId != currentUser().id) throw ApiException(HttpStatusCode.Forbidden, "Nur der Besitzer kann die Playlist ändern")
    return record
}

private suspend fun io.ktor.server.routing.RoutingContext.setCategoryItem(services: Services, member: Boolean) {
    call.requireAdmin()
    val id = call.longParameter("id")
    services.categories.get(id) ?: throw ApiException(HttpStatusCode.NotFound, "Kategorie $id nicht gefunden")
    val itemId = call.longParameter("itemId")
    if (member) services.items.record(itemId) ?: notFound()
    services.categories.setItem(id, itemId, member)
    call.respond(HttpStatusCode.NoContent)
}

private suspend fun io.ktor.server.routing.RoutingContext.setCategoryFolder(services: Services, member: Boolean) {
    call.requireAdmin()
    val id = call.longParameter("id")
    services.categories.get(id) ?: notFound()
    val path = call.request.queryParameters["path"]?.let(::cleanFolder)?.takeIf { it.isNotEmpty() }
        ?: throw ApiException(HttpStatusCode.BadRequest, "Ordner fehlt")
    services.categories.setFolder(id, if (member) existingFolder(services, path) else path, member)
    call.respond(HttpStatusCode.NoContent)
}

private suspend fun io.ktor.server.routing.RoutingContext.setItemAmbient(services: Services, ambient: Boolean) {
    call.requireAdmin()
    val id = call.longParameter("id")
    services.items.record(id) ?: notFound()
    services.scanner.saveMetadata(id) { services.items.setAmbient(id, ambient) }
    call.respond(HttpStatusCode.NoContent)
}

private suspend fun io.ktor.server.routing.RoutingContext.setFolderAmbient(services: Services, ambient: Boolean) {
    call.requireAdmin()
    val path = call.request.queryParameters["path"]?.let(::cleanFolder)?.takeIf { it.isNotEmpty() }
        ?: throw ApiException(HttpStatusCode.BadRequest, "Ordner fehlt")
    services.ambientFolders.set(if (ambient) existingFolder(services, path) else path, ambient)
    call.respond(HttpStatusCode.NoContent)
}

private fun CategoryRequest.validated(): CategoryRequest {
    if (name.isBlank()) throw ApiException(HttpStatusCode.BadRequest, "Name fehlt")
    if (icon !in CATEGORY_ICONS) throw ApiException(HttpStatusCode.BadRequest, "Unbekanntes Icon")
    if (!Regex("#[0-9A-Fa-f]{6}").matches(color)) throw ApiException(HttpStatusCode.BadRequest, "Ungültige Farbe")
    return this
}
