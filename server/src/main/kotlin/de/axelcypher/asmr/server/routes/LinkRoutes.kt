package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.LinkDto
import de.axelcypher.asmr.api.MediaLinkRequest
import de.axelcypher.asmr.api.UploadProgressDto
import de.axelcypher.asmr.api.UploadRequest
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.auth.randomToken
import de.axelcypher.asmr.server.currentUser
import de.axelcypher.asmr.server.db.UserRecord
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.library.LibraryException
import de.axelcypher.asmr.server.library.storing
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
private const val DEFAULT_PAUSE_SECONDS = 5.0
private const val DEFAULT_PAUSE_DB = -45.0
private const val IDLE_TIMEOUT_MS = 60_000L

/**
 * Links ohne Anmeldung für Programme, die keinen Header setzen können: nur im Speicher, nach kurzer
 * Zeit (oder einem Neustart) ungültig. Der Token ist das einzige Geheimnis, also nie ins Log schreiben.
 */
class LinkStore(private val uploadDir: Path, private val now: () -> Long = System::currentTimeMillis) {

    /** Die Rechte von [user] gelten beim Abruf, nicht beim Ausstellen: Entzug wirkt sofort. */
    class Media(val item: ItemDto, val user: UserRecord, val clip: MediaLinkRequest?, val expiresAt: Long)

    class Upload(val request: UploadRequest, val user: UserRecord, val file: Path, val expiresAt: Long) {
        /** Der fertige Track: geht die Antwort unterwegs verloren, liefert eine Wiederholung ihn noch einmal. */
        @Volatile
        var itemId: Long? = null

        /** Teile eines Uploads kommen nacheinander; ein zweiter gleichzeitiger wird abgelehnt. */
        val busy = Mutex()
    }

    private val media = ConcurrentHashMap<String, Media>()
    private val uploads = ConcurrentHashMap<String, Upload>()

    /** Räumt stündlich abgelaufene Links und die Reste abgebrochener Uploads weg. */
    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            purge()
            delay(MEDIA_TTL_MS)
        }
    }

    fun addMedia(item: ItemDto, user: UserRecord, clip: MediaLinkRequest?): Pair<String, Long> {
        purge()
        val token = randomToken()
        val expiresAt = now() + MEDIA_TTL_MS
        media[token] = Media(item, user, clip, expiresAt)
        return token to expiresAt
    }

    fun addUpload(request: UploadRequest, user: UserRecord): Pair<String, Long> {
        purge()
        val token = randomToken()
        val expiresAt = now() + UPLOAD_TTL_MS
        uploads[token] = Upload(request, user, newUploadFile(), expiresAt)
        return token to expiresAt
    }

    fun media(token: String): Media? = media[token]?.takeIf { it.expiresAt > now() }

    fun upload(token: String): Upload? = uploads[token]?.takeIf { it.expiresAt > now() }

    fun removeUpload(token: String) {
        uploads.remove(token)?.let { Files.deleteIfExists(it.file) }
    }

    /** Uploads liegen zunächst auf der Platte der Datenbank und dürfen sie nicht füllen. */
    fun checkRoom(bytes: Long, isNew: Boolean = true) {
        if (uploadDir.createDirectories().toFile().usableSpace - bytes < RESERVED_BYTES) {
            throw ApiException(HttpStatusCode.InsufficientStorage, "Auf dem Server ist nicht genug Platz")
        }
        if (!isNew) return
        val open = Files.newDirectoryStream(uploadDir, "*.part").use { it.count() }
        if (open >= MAX_OPEN_UPLOADS) {
            throw ApiException(HttpStatusCode.ServiceUnavailable, "Gerade laufen zu viele Uploads, bitte gleich noch einmal versuchen")
        }
    }

    fun newUploadFile(): Path = uploadDir.createDirectories().resolve("${randomToken(12)}.part")

    /** Reste abgebrochener Uploads vom letzten Lauf. */
    fun clearLeftovers() {
        if (!uploadDir.exists()) return
        Files.newDirectoryStream(uploadDir, "*.part").use { files -> files.forEach(Files::deleteIfExists) }
    }

    private fun purge() {
        media.values.removeIf { it.expiresAt <= now() }
        uploads.entries.filter { it.value.expiresAt <= now() && !it.value.busy.isLocked }.forEach { removeUpload(it.key) }
    }

    companion object {
        const val MEDIA_TTL_MS = 60 * 60 * 1000L
        const val UPLOAD_TTL_MS = 6 * 60 * 60 * 1000L
        const val MAX_OPEN_UPLOADS = 20
        const val RESERVED_BYTES = 512L * 1024 * 1024
    }
}

/** Mit Anmeldung: Ausschnitte, Uploads und das Ausstellen von Links. */
fun Route.agentMediaRoutes(services: Services) {
    // MP3-Ausschnitt zum Anhören: ?start=Sekunden&duration=Sekunden, mit applySkips=true wie im Player ohne die übersprungenen Teile
    get("/items/{id}/clip") {
        val clip = MediaLinkRequest(call.secondsParameter("start"), call.secondsParameter("duration"), call.request.queryParameters["applySkips"] == "true")
        call.respondClip(services, call.longParameter("id"), call.viewer(services), clip)
    }

    // Stille Stellen als Vorschlag zum Überspringen: ?minSeconds=5&thresholdDb=-45
    get("/items/{id}/pauses") {
        call.requireAdmin()
        val id = call.longParameter("id")
        val item = services.items.get(id, call.viewer(services)) ?: notFound()
        val minSeconds = call.secondsParameter("minSeconds") ?: DEFAULT_PAUSE_SECONDS
        val threshold = call.request.queryParameters["thresholdDb"]?.let { it.toDoubleOrNull() ?: Double.NaN } ?: DEFAULT_PAUSE_DB
        if (minSeconds !in 0.5..3600.0 || threshold !in -90.0..-10.0) {
            throw ApiException(HttpStatusCode.BadRequest, "Erlaubt sind minSeconds von 0.5 bis 3600 und thresholdDb von -90 bis -10")
        }
        val files = services.items.files(id, call.viewer(services)) ?: notFound()
        val pauses = services.extractor.pauses(services.storedFile(files.audioPath).toPath(), minSeconds, threshold)
            ?: throw ApiException(HttpStatusCode.UnprocessableEntity, "Der Track hat keine lesbare Tonspur")
        // Bis zum Schluss still, aber die Länge ist unbekannt: dann gibt es kein Ende, das sich eintragen ließe.
        val length = item.durationSeconds ?: Double.MAX_VALUE
        call.respond(pauses.map { it.copy(endSeconds = minOf(it.endSeconds, length)) }.filter { it.endSeconds > it.startSeconds && it.endSeconds < Double.MAX_VALUE })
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
        val item = services.items.get(id, call.viewer(services)) ?: notFound()
        val request = call.receive<MediaLinkRequest>().also(::checkClip)
        val clip = request.takeIf { it.startSeconds != null || it.durationSeconds != null || it.applySkips }
        val (token, expiresAt) = services.links.addMedia(item, call.currentUser(), clip)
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
            services.scanner.checkUpload(request)
            withContext(Dispatchers.IO) { services.links.checkRoom(call.request.contentLength() ?: 0) }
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
            val user = call.requireAdmin()
            val request = call.receive<UploadRequest>()
            services.scanner.checkUpload(request)
            val (token, expiresAt) = services.links.addUpload(request, user)
            call.respond(LinkDto(call.publicUrl(services, "/api/uploads/$token"), expiresAt))
        }
    }
}

/** Ohne Anmeldung: der Token im Pfad ist die Berechtigung. */
fun Route.linkRoutes(services: Services) {
    get("/links/{token}") {
        val link = services.links.media(call.parameters["token"]!!) ?: linkGone()
        val viewer = services.folderAccess.viewer(services.sameUser(link.user) ?: linkGone())
        // Die ID eines gelöschten Tracks kann inzwischen ein anderer tragen.
        if (services.items.get(link.item.id, viewer)?.addedAt != link.item.addedAt) linkGone()
        if (link.clip != null) return@get call.respondClip(services, link.item.id, viewer, link.clip)
        val files = services.items.files(link.item.id, viewer) ?: notFound()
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
        val user = services.sameUser(upload.user)?.takeIf { it.isAdmin } ?: linkGone()
        if (!upload.busy.tryLock()) throw ApiException(HttpStatusCode.Conflict, "Für diesen Link läuft schon ein Upload")
        try {
            // Zwischen Nachschlagen und Sperre könnte ein anderer Request den Upload verworfen haben.
            if (services.links.upload(token) !== upload) linkGone()
            val viewer = services.folderAccess.viewer(user)
            upload.itemId?.let { return@put call.respond(services.items.get(it, viewer) ?: linkGone()) }
            val offset = call.request.queryParameters["offset"]?.let {
                it.toLongOrNull() ?: throw ApiException(HttpStatusCode.BadRequest, "Ungültiger offset")
            } ?: 0L
            val received = withContext(Dispatchers.IO) { if (upload.file.exists()) upload.file.fileSize() else 0L }
            if (offset != 0L && offset != received) {
                throw ApiException(HttpStatusCode.Conflict, "Falscher offset, angekommen sind $received Bytes")
            }
            withContext(Dispatchers.IO) { services.links.checkRoom(call.request.contentLength() ?: 0, isNew = received == 0L) }
            call.receiveInto(upload.file, services.maxUploadBytes, offset)
            if (call.request.queryParameters["complete"] == "false") {
                return@put call.respond(UploadProgressDto(withContext(Dispatchers.IO) { upload.file.fileSize() }))
            }
            val id = try {
                services.scanner.addUpload(upload.file, upload.request)
            } catch (e: LibraryException) {
                // Liegt an Datei oder Angaben: mit diesem Link klappt es nie mehr.
                withContext(Dispatchers.IO) { services.links.removeUpload(token) }
                throw e
            }
            upload.itemId = id
            withContext(Dispatchers.IO) { Files.deleteIfExists(upload.file) }
            call.respond(HttpStatusCode.Created, services.items.get(id, viewer)!!)
        } finally {
            upload.busy.unlock()
        }
    }
}

/** Das Konto auf heutigem Stand; die ID eines gelöschten kann inzwischen ein anderes tragen. */
private suspend fun Services.sameUser(user: UserRecord) = users.byId(user.id)?.takeIf { it.username == user.username }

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
    val item = services.items.get(itemId, viewer) ?: notFound()
    val files = services.items.files(itemId, viewer) ?: notFound()
    val bytes = services.extractor.audioClip(
        services.storedFile(files.audioPath).toPath(),
        clip.startSeconds ?: 0.0,
        clip.durationSeconds ?: DEFAULT_CLIP_SECONDS,
        if (clip.applySkips) item.skips else emptyList(),
    ) ?: throw ApiException(HttpStatusCode.UnprocessableEntity, "Kein Ton an dieser Stelle (hinter dem Ende, ohne Tonspur oder ab hier alles übersprungen)")
    respondBytes(bytes, ContentType.Audio.MPEG)
}

/**
 * Schreibt den Body ab [offset] nach [target], ohne ihn im Speicher zu halten. Bricht die Verbindung ab,
 * sieht das wie ein normales Ende aus: nur die angekündigte Länge verrät, dass etwas fehlt.
 */
private suspend fun ApplicationCall.receiveInto(target: Path, maxBytes: Long, offset: Long = 0) {
    fun tooLarge(): Nothing =
        throw ApiException(HttpStatusCode.PayloadTooLarge, "Datei zu groß, erlaubt sind ${maxBytes / (1024 * 1024)} MB")
    val length = request.contentLength() ?: throw ApiException(HttpStatusCode.LengthRequired, "Content-Length fehlt")
    if (offset + length > maxBytes) tooLarge()
    val channel = receiveChannel()
    withContext(Dispatchers.IO) {
        val options = if (offset == 0L) {
            arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        } else {
            arrayOf(StandardOpenOption.WRITE, StandardOpenOption.APPEND)
        }
        var total = offset
        storing { Files.newOutputStream(target, *options) }.use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = withTimeoutOrNull(IDLE_TIMEOUT_MS) { channel.readAvailable(buffer, 0, buffer.size) }
                    ?: throw ApiException(HttpStatusCode.RequestTimeout, "Übertragung stockt, angekommen sind $total Bytes")
                if (read < 0) break
                total += read
                if (total > maxBytes) tooLarge()
                storing { out.write(buffer, 0, read) }
            }
        }
        if (total - offset != length) {
            throw ApiException(HttpStatusCode.BadRequest, "Übertragung abgebrochen, angekommen sind $total Bytes")
        }
    }
}

/** Öffentliche Adresse aus der Konfiguration, sonst so, wie der Aufrufer den Server erreicht hat. */
internal fun ApplicationCall.publicUrl(services: Services, path: String): String {
    val base = services.publicUrl ?: run {
        val scheme = request.header(HttpHeaders.XForwardedProto) ?: request.origin.scheme
        "$scheme://${request.header(HttpHeaders.XForwardedHost) ?: request.header(HttpHeaders.Host) ?: request.host()}"
    }
    return base + path
}
