package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.LinkDto
import de.axelcypher.asmr.api.MediaLinkRequest
import de.axelcypher.asmr.api.UploadProgressDto
import de.axelcypher.asmr.api.UploadRequest
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.auth.randomToken
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.longParameter
import de.axelcypher.asmr.server.requireAdmin
import de.axelcypher.asmr.server.viewer
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.fileSize

/** Mehr als 20 Minuten Ton je Aufnahme nehmen Audio-Modelle nicht an. */
const val MAX_CLIP_SECONDS = 1200.0
private const val DEFAULT_CLIP_SECONDS = 180.0

/**
 * Links ohne Anmeldung für Programme, die keinen Header setzen können: nur im Speicher, nach kurzer
 * Zeit (oder einem Neustart) ungültig. Der Token ist das einzige Geheimnis, also nie ins Log schreiben.
 */
class LinkStore(private val uploadDir: Path, private val now: () -> Long = System::currentTimeMillis) {

    class Media(val itemId: Long, val viewer: Viewer, val clip: MediaLinkRequest?, val expiresAt: Long)

    class Upload(val request: UploadRequest, val file: Path, val expiresAt: Long) {
        /** Teile eines Uploads kommen nacheinander; ein zweiter gleichzeitiger wird abgelehnt. */
        val busy = Mutex()
    }

    private val media = ConcurrentHashMap<String, Media>()
    private val uploads = ConcurrentHashMap<String, Upload>()

    fun addMedia(itemId: Long, viewer: Viewer, clip: MediaLinkRequest?): Pair<String, Long> {
        purge()
        val token = randomToken()
        val expiresAt = now() + MEDIA_TTL_MS
        media[token] = Media(itemId, viewer, clip, expiresAt)
        return token to expiresAt
    }

    fun addUpload(request: UploadRequest): Pair<String, Long> {
        purge()
        val token = randomToken()
        val expiresAt = now() + UPLOAD_TTL_MS
        uploads[token] = Upload(request, newUploadFile(), expiresAt)
        return token to expiresAt
    }

    fun media(token: String): Media? = media[token]?.takeIf { it.expiresAt > now() }

    fun upload(token: String): Upload? = uploads[token]?.takeIf { it.expiresAt > now() }

    fun finishUpload(token: String) {
        uploads.remove(token)?.let { Files.deleteIfExists(it.file) }
    }

    fun newUploadFile(): Path = uploadDir.createDirectories().resolve("${randomToken(12)}.part")

    /** Reste abgebrochener Uploads vom letzten Lauf. */
    fun clearLeftovers() {
        if (!uploadDir.exists()) return
        Files.newDirectoryStream(uploadDir, "*.part").use { files -> files.forEach(Files::deleteIfExists) }
    }

    private fun purge() {
        media.values.removeIf { it.expiresAt <= now() }
        uploads.entries.filter { it.value.expiresAt <= now() && !it.value.busy.isLocked }.forEach { finishUpload(it.key) }
    }

    companion object {
        const val MEDIA_TTL_MS = 60 * 60 * 1000L
        const val UPLOAD_TTL_MS = 6 * 60 * 60 * 1000L
    }
}

/** Mit Anmeldung: Ausschnitte, Uploads und das Ausstellen von Links. */
fun Route.agentMediaRoutes(services: Services) {
    // MP3-Ausschnitt zum Anhören: ?start=Sekunden&duration=Sekunden
    get("/items/{id}/clip") {
        val clip = MediaLinkRequest(call.secondsParameter("start"), call.secondsParameter("duration"))
        call.respondClip(services, call.longParameter("id"), call.viewer(services), clip)
    }

    // Einzelbild eines Videos: ?at=Sekunden
    get("/items/{id}/frame") {
        val id = call.longParameter("id")
        val files = services.items.files(id, call.viewer(services)) ?: notFound()
        val image = services.extractor.frame(services.storedFile(files.audioPath).toPath(), call.secondsParameter("at") ?: 0.0)
            ?: throw ApiException(HttpStatusCode.UnprocessableEntity, "Kein Bild an dieser Stelle (reine Audiodatei oder hinter dem Ende)")
        call.respondBytes(image, ContentType.Image.JPEG)
    }

    post("/items/{id}/link") {
        val id = call.longParameter("id")
        val viewer = call.viewer(services)
        services.items.files(id, viewer) ?: notFound()
        val request = call.receive<MediaLinkRequest>().also(::checkClip)
        val clip = request.takeIf { it.startSeconds != null || it.durationSeconds != null }
        val (token, expiresAt) = services.links.addMedia(id, viewer, clip)
        call.respond(LinkDto(call.publicUrl(services, "/api/links/$token"), expiresAt))
    }

    route("/uploads") {
        // Datei direkt im Body, Angaben in der Query: ?fileName=…&title=…&creator=…&folder=…
        post {
            call.requireAdmin()
            val query = call.request.queryParameters
            val request = UploadRequest(
                fileName = query["fileName"] ?: throw ApiException(HttpStatusCode.BadRequest, "fileName fehlt"),
                title = query["title"], creator = query["creator"], folder = query["folder"],
                description = query["description"], sourceUrl = query["sourceUrl"],
            )
            val file = services.links.newUploadFile()
            try {
                call.receiveInto(file, services.maxUploadBytes)
                val id = services.scanner.addUpload(file, request)
                call.respond(HttpStatusCode.Created, services.items.get(id, call.viewer(services))!!)
            } finally {
                withContext(Dispatchers.IO) { Files.deleteIfExists(file) }
            }
        }

        post("/link") {
            call.requireAdmin()
            val (token, expiresAt) = services.links.addUpload(call.receive<UploadRequest>())
            call.respond(LinkDto(call.publicUrl(services, "/api/uploads/$token"), expiresAt))
        }
    }
}

/** Ohne Anmeldung: der Token im Pfad ist die Berechtigung. */
fun Route.linkRoutes(services: Services) {
    get("/links/{token}") {
        val link = services.links.media(call.parameters["token"]!!) ?: linkGone()
        if (link.clip != null) return@get call.respondClip(services, link.itemId, link.viewer, link.clip)
        val files = services.items.files(link.itemId, link.viewer) ?: notFound()
        val file = services.storedFile(files.audioPath)
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Inline.withParameter(ContentDisposition.Parameters.FileNameAsterisk, file.name).toString(),
        )
        call.respondFile(file)
    }

    /*
     * Datei im Body. Große Dateien in Teilen (Proxys begrenzen einen Request oft auf 100 MB):
     * ?offset=<bisher gesendete Bytes>&complete=false, der letzte Teil ohne complete.
     */
    put("/uploads/{token}") {
        val token = call.parameters["token"]!!
        val upload = services.links.upload(token) ?: linkGone()
        if (!upload.busy.tryLock()) throw ApiException(HttpStatusCode.Conflict, "Für diesen Link läuft schon ein Upload")
        try {
            // Zwischen Nachschlagen und Sperre könnte ein anderer Request den Upload abgeschlossen haben.
            if (services.links.upload(token) !== upload) linkGone()
            val offset = call.request.queryParameters["offset"]?.let {
                it.toLongOrNull() ?: throw ApiException(HttpStatusCode.BadRequest, "Ungültiger offset")
            } ?: 0L
            val received = withContext(Dispatchers.IO) { if (upload.file.exists()) upload.file.fileSize() else 0L }
            if (offset != 0L && offset != received) {
                throw ApiException(HttpStatusCode.Conflict, "Falscher offset, angekommen sind $received Bytes")
            }
            call.receiveInto(upload.file, services.maxUploadBytes, offset)
            if (call.request.queryParameters["complete"] == "false") {
                return@put call.respond(UploadProgressDto(withContext(Dispatchers.IO) { upload.file.fileSize() }))
            }
            val id = services.scanner.addUpload(upload.file, upload.request)
            services.links.finishUpload(token)
            call.respond(HttpStatusCode.Created, services.items.get(id, Viewer(userId = 0))!!)
        } finally {
            upload.busy.unlock()
        }
    }
}

private fun linkGone(): Nothing = throw ApiException(HttpStatusCode.NotFound, "Link ungültig oder abgelaufen")

private fun ApplicationCall.secondsParameter(name: String): Double? = request.queryParameters[name]?.let {
    it.toDoubleOrNull()?.takeIf { value -> value.isFinite() && value >= 0 }
        ?: throw ApiException(HttpStatusCode.BadRequest, "Ungültiger Wert für $name")
}

private fun checkClip(clip: MediaLinkRequest) {
    val start = clip.startSeconds ?: 0.0
    val duration = clip.durationSeconds ?: DEFAULT_CLIP_SECONDS
    if (!start.isFinite() || start < 0 || !duration.isFinite() || duration <= 0 || duration > MAX_CLIP_SECONDS) {
        throw ApiException(HttpStatusCode.BadRequest, "Ausschnitt ungültig: Start ab 0, Länge bis ${MAX_CLIP_SECONDS.toInt()} Sekunden")
    }
}

private suspend fun ApplicationCall.respondClip(services: Services, itemId: Long, viewer: Viewer, clip: MediaLinkRequest) {
    checkClip(clip)
    val files = services.items.files(itemId, viewer) ?: notFound()
    val bytes = services.extractor.audioClip(
        services.storedFile(files.audioPath).toPath(),
        clip.startSeconds ?: 0.0,
        clip.durationSeconds ?: DEFAULT_CLIP_SECONDS,
    ) ?: throw ApiException(HttpStatusCode.UnprocessableEntity, "Kein Ton an dieser Stelle (hinter dem Ende oder ohne Tonspur)")
    respondBytes(bytes, ContentType.Audio.MPEG)
}

/** Schreibt den Body ab [offset] nach [target], ohne ihn im Speicher zu halten. */
private suspend fun ApplicationCall.receiveInto(target: Path, maxBytes: Long, offset: Long = 0) {
    fun tooLarge(): Nothing =
        throw ApiException(HttpStatusCode.PayloadTooLarge, "Datei zu groß, erlaubt sind ${maxBytes / (1024 * 1024)} MB")
    if (offset + (request.contentLength() ?: 0) > maxBytes) tooLarge()
    val channel = receiveChannel()
    withContext(Dispatchers.IO) {
        val options = if (offset == 0L) {
            arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        } else {
            arrayOf(StandardOpenOption.WRITE, StandardOpenOption.APPEND)
        }
        Files.newOutputStream(target, *options).use { out ->
            val buffer = ByteArray(64 * 1024)
            var total = offset
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read < 0) break
                total += read
                if (total > maxBytes) tooLarge()
                out.write(buffer, 0, read)
            }
        }
    }
}

/** Öffentliche Adresse aus der Konfiguration, sonst so, wie der Aufrufer den Server erreicht hat. */
private fun ApplicationCall.publicUrl(services: Services, path: String): String {
    val base = services.publicUrl ?: run {
        val scheme = request.header(HttpHeaders.XForwardedProto) ?: request.origin.scheme
        "$scheme://${request.header(HttpHeaders.Host) ?: request.host()}"
    }
    return base + path
}
