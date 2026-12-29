package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ErrorDto
import de.axelcypher.asmr.server.auth.SsoService
import de.axelcypher.asmr.server.auth.constantTimeEquals
import de.axelcypher.asmr.server.db.AmbientFolderStore
import de.axelcypher.asmr.server.db.CategoryStore
import de.axelcypher.asmr.server.db.CreatorStore
import de.axelcypher.asmr.server.db.PlaylistStore
import de.axelcypher.asmr.server.db.TriggerCatalogStore
import de.axelcypher.asmr.server.db.FolderAccessStore
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.UserRecord
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.imports.AvatarFetcher
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.imports.privateAddressRefusal
import de.axelcypher.asmr.server.library.BusyException
import de.axelcypher.asmr.server.library.FfmpegExtractor
import de.axelcypher.asmr.server.library.LibraryException
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.library.MediaExtractor
import de.axelcypher.asmr.server.library.SeekableAudio
import de.axelcypher.asmr.server.library.StorageException
import de.axelcypher.asmr.server.mcp.ChatFiles
import de.axelcypher.asmr.server.mcp.HttpChatFiles
import de.axelcypher.asmr.server.mcp.mcpRoutes
import de.axelcypher.asmr.server.routes.LinkStore
import de.axelcypher.asmr.server.routes.agentMediaRoutes
import de.axelcypher.asmr.server.routes.linkRoutes
import de.axelcypher.asmr.server.routes.authRoutes
import de.axelcypher.asmr.server.routes.importRoutes
import de.axelcypher.asmr.server.routes.itemRoutes
import de.axelcypher.asmr.server.routes.sourceRoutes
import de.axelcypher.asmr.server.sources.SourceAccounts
import de.axelcypher.asmr.server.sources.SubscriptionFeed
import de.axelcypher.asmr.server.routes.homeRoutes
import de.axelcypher.asmr.server.routes.triggerRoutes
import de.axelcypher.asmr.server.routes.libraryRoutes
import de.axelcypher.asmr.server.routes.userRoutes
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.parseAuthorizationHeader
import io.ktor.server.auth.principal
import io.ktor.server.http.content.staticResources
import io.ktor.http.HttpMethod
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.http.Cookie
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.nio.file.Path
import kotlin.io.path.isRegularFile

/** Alles, was die Routen brauchen; in Tests mit Fakes befüllt. */
class Services(
    val users: UserStore,
    val items: ItemStore,
    val imports: ImportStore,
    val folderAccess: FolderAccessStore,
    val categories: CategoryStore,
    val ambientFolders: AmbientFolderStore,
    val playlists: PlaylistStore,
    val triggers: TriggerCatalogStore,
    val creators: CreatorStore,
    val worker: ImportWorker,
    val sources: SourceAccounts,
    val feed: SubscriptionFeed = SubscriptionFeed(sources, items, imports),
    val sso: SsoService?,
    val scanner: LibraryScanner,
    val avatarFetcher: AvatarFetcher,
    val mediaDir: Path,
    /** Erzeugte Video-Vorschaubilder (`@covers/…`). */
    val coverDir: Path,
    /** Creator-Profilbilder (`@avatars/…`). */
    val avatarDir: Path,
    /** Schneidet Ton und Bilder für Agenten aus Tracks. */
    val extractor: MediaExtractor = FfmpegExtractor(),
    val seekableAudio: SeekableAudio = SeekableAudio(avatarDir.resolveSibling("tmp").resolve("seekable"), extractor),
    val links: LinkStore = LinkStore(avatarDir.resolveSibling("uploads")),
    val chatFiles: ChatFiles = HttpChatFiles(),
    /** Basis der Links für Agenten; null nimmt die Adresse aus der Anfrage. */
    val publicUrl: String? = null,
    val maxUploadBytes: Long = DEFAULT_MAX_UPLOAD_BYTES,
    /** Fester Zugang für Agenten; null heißt abgeschaltet. */
    val agent: AgentAccess? = null,
    /** Grund, warum eine Adresse nicht importiert werden darf (Heimnetz, andere Container). */
    val checkAddress: suspend (String) -> String? = ::privateAddressRefusal,
    /** HTTP-Client, der diesen Server selbst erreicht; über ihn rufen die MCP-Tools die API auf. */
    val selfClient: () -> HttpClient = { error("selfClient fehlt") },
) {
    /**
     * Löst einen gespeicherten Pfad auf (relativ zum Medienordner oder mit Präfix für den Datenordner),
     * ohne den jeweiligen Ordner verlassen zu können.
     */
    fun storedFile(stored: String): java.io.File {
        val (root, relative) = when {
            stored.startsWith(LibraryScanner.DATA_COVER_PREFIX) -> coverDir to stored.removePrefix(LibraryScanner.DATA_COVER_PREFIX)
            stored.startsWith(AVATAR_PREFIX) -> avatarDir to stored.removePrefix(AVATAR_PREFIX)
            else -> mediaDir to stored
        }
        val base = root.toAbsolutePath().normalize()
        val file = base.resolve(relative).normalize()
        if (!file.startsWith(base) || !file.isRegularFile()) throw ApiException(HttpStatusCode.NotFound, "Nicht gefunden")
        return file.toFile()
    }

    companion object {
        const val AVATAR_PREFIX = "@avatars/"
    }
}

/** API-Schlüssel für Agenten (z.B. das MCP-Gateway) und das Konto, als das er handelt. */
class AgentAccess(private val key: String, private val account: UserRecord, private val users: UserStore) {
    /**
     * Liest das Konto jedes Mal neu, damit entzogene Rechte sofort gelten. Der Name muss noch stimmen:
     * die ID eines gelöschten Kontos kann an einen anderen Benutzer gehen.
     */
    suspend fun userFor(token: String): UserRecord? =
        if (constantTimeEquals(token, key)) users.byId(account.id)?.takeIf { it.username == account.username } else null
}

data class UserPrincipal(val user: UserRecord, val token: String)

/** Fehler, die als `{"error": …}` mit passendem Status beim Client ankommen. */
class ApiException(val status: HttpStatusCode, message: String) : Exception(message)

fun ApplicationCall.currentUser(): UserRecord = principal<UserPrincipal>()!!.user

fun ApplicationCall.requireAdmin(): UserRecord =
    currentUser().also { if (!it.isAdmin) throw ApiException(HttpStatusCode.Forbidden, "Nur für Admins") }

/** Wer fragt, mit den für ihn ausgeblendeten Ordnern. */
suspend fun ApplicationCall.viewer(services: Services) = services.folderAccess.viewer(currentUser())

fun ApplicationCall.longParameter(name: String): Long =
    parameters[name]?.toLongOrNull() ?: throw ApiException(HttpStatusCode.BadRequest, "Ungültige $name")

fun Application.asmrModule(services: Services) {
    val log = LoggerFactory.getLogger("asmr")

    install(ContentNegotiation) { json(ApiJson) }
    install(RequestBodyLimit) { bodyLimit { call -> maxBodyBytes(call.request.path()) } }
    install(PartialContent)
    install(AutoHeadResponse)
    install(CallLogging) {
        level = Level.INFO
        filter { it.request.path() != "/health" }
        format { call ->
            "${call.response.status() ?: "Unhandled"}: ${call.request.httpMethod.value} - ${call.safePath()} in ${call.processingTimeMillis()}ms"
        }
    }
    install(StatusPages) {
        exception<ApiException> { call, e -> call.respond(e.status, ErrorDto(e.message ?: e.status.description)) }
        exception<LibraryException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorDto(e.message ?: "Fehlgeschlagen"))
        }
        exception<BusyException> { call, e ->
            call.respond(HttpStatusCode.ServiceUnavailable, ErrorDto(e.message ?: "Gerade ausgelastet"))
        }
        exception<StorageException> { call, e ->
            log.error("Speichern fehlgeschlagen bei {}", call.safePath(), e)
            call.respond(HttpStatusCode.InsufficientStorage, ErrorDto("Speichern auf dem Server fehlgeschlagen"))
        }
        exception<PayloadTooLargeException> { call, _ -> call.respondTooLarge() }
        exception<BadRequestException> { call, e ->
            if (generateSequence<Throwable>(e) { it.cause }.any { it is PayloadTooLargeException }) return@exception call.respondTooLarge()
            call.respond(HttpStatusCode.BadRequest, ErrorDto(e.message ?: "Ungültige Anfrage"))
        }
        exception<Throwable> { call, e ->
            // Der Player bricht Streams beim Spulen und Titelwechsel ab; das ist kein Serverfehler.
            val causes = generateSequence(e) { it.cause }
            if (causes.any { it is java.io.IOException } && causes.none { it is java.nio.file.FileSystemException }) {
                log.debug("Verbindung abgebrochen bei {}", call.safePath())
                return@exception
            }
            log.error("Unbehandelter Fehler bei {}", call.safePath(), e)
            call.respond(HttpStatusCode.InternalServerError, ErrorDto("Interner Fehler"))
        }
    }
    install(Authentication) {
        bearer("api") {
            // Die Weboberfläche lädt Audio und Cover per <audio>/<img>, die keinen Header senden können:
            // dafür gilt das Session-Cookie, aber nur für lesende Anfragen (Schutz vor CSRF).
            authHeader { call ->
                call.request.parseAuthorizationHeader()
                    ?: call.request.cookies[SESSION_COOKIE]
                        ?.takeIf { call.request.httpMethod == HttpMethod.Get }
                        ?.let { HttpAuthHeader.Single("Bearer", it) }
            }
            authenticate { credential ->
                (services.agent?.userFor(credential.token) ?: services.users.userForToken(credential.token))
                    ?.let { UserPrincipal(it, credential.token) }
            }
        }
    }

    routing {
        get("/health") { call.respondText("ok") }
        // Admin-Weboberfläche (statisch, spricht die API wie die App).
        staticResources("/admin", "admin", index = "index.html")
        authenticate("api") { mcpRoutes(services) }
        route("/api") {
            authRoutes(services)
            linkRoutes(services)
            authenticate("api") {
                userRoutes(services)
                itemRoutes(services)
                libraryRoutes(services)
                homeRoutes(services)
                triggerRoutes(services)
                importRoutes(services)
                sourceRoutes(services)
                agentMediaRoutes(services)
            }
        }
    }
}

private const val MAX_AUTH_BODY_BYTES = 16L * 1024
private const val MAX_JSON_BODY_BYTES = 1024L * 1024
private const val MAX_IMAGE_BODY_BYTES = 20L * 1024 * 1024

/**
 * Wie groß der Body einer Anfrage sein darf. Ohne Grenze liest Ktor ihn ganz in den Speicher, bei der
 * Anmeldung sogar von Unbekannten. MCP und Uploads begrenzen sich selbst (Uploads gehen direkt auf die Platte).
 */
private fun maxBodyBytes(path: String): Long {
    val parts = path.split('/').filter { it.isNotEmpty() }
    return when {
        parts.firstOrNull() == "mcp" -> Long.MAX_VALUE
        parts.getOrNull(1) == "auth" -> MAX_AUTH_BODY_BYTES
        parts.getOrNull(1) == "uploads" && parts.getOrNull(2) != "link" -> Long.MAX_VALUE
        parts.lastOrNull() in setOf("cover", "avatar", "image") -> MAX_IMAGE_BODY_BYTES
        else -> MAX_JSON_BODY_BYTES
    }
}

private suspend fun ApplicationCall.respondTooLarge() =
    respond(HttpStatusCode.PayloadTooLarge, ErrorDto("Anfrage zu groß"))

private val LINK_TOKEN = Regex("^(/+api/+(?:links|uploads)/+)(?!link$).+", RegexOption.DOT_MATCHES_ALL)

/** Pfad fürs Log: der Token in Medien- und Upload-Links ersetzt die Anmeldung und gehört nicht hinein. */
private fun ApplicationCall.safePath(): String {
    val path = request.path()
    return (runCatching { path.decodeURLPart() }.getOrNull() ?: path).replace(LINK_TOKEN, "$1***")
}

/** Session-Cookie der Weboberfläche. */
const val SESSION_COOKIE = "asmr_session"

/** Die Weboberfläche schickt diesen Header beim Login; dann gibt es zusätzlich das Cookie. */
private const val WEB_HEADER = "X-Asmr-Web"

/** Setzt nach dem Login das Cookie für die Weboberfläche (nur wenn sie danach fragt). */
fun ApplicationCall.setSessionCookieIfWeb(token: String) {
    if (request.header(WEB_HEADER) != "1") return
    val https = request.header("X-Forwarded-Proto") == "https" || request.local.scheme == "https"
    response.cookies.append(
        Cookie(
            name = SESSION_COOKIE,
            value = token,
            httpOnly = true,
            secure = https,
            path = "/",
            maxAge = 180 * 24 * 3600,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

fun ApplicationCall.clearSessionCookie() {
    response.cookies.append(Cookie(name = SESSION_COOKIE, value = "", path = "/", maxAge = 0, httpOnly = true))
}
