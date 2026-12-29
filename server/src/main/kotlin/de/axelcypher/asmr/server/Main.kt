package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.server.auth.OidcClient
import de.axelcypher.asmr.server.auth.SsoService
import de.axelcypher.asmr.server.auth.randomToken
import de.axelcypher.asmr.server.db.AmbientFolderStore
import de.axelcypher.asmr.server.db.CategoryStore
import de.axelcypher.asmr.server.db.CreatorStore
import de.axelcypher.asmr.server.db.PlaylistStore
import de.axelcypher.asmr.server.db.TriggerCatalogStore
import de.axelcypher.asmr.server.db.Database
import de.axelcypher.asmr.server.db.FolderAccessStore
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.UserRecord
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.db.SourceAccountStore
import de.axelcypher.asmr.server.imports.GalleryDlDownloader
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.imports.SourceDownloader
import de.axelcypher.asmr.server.imports.YtDlpAvatarFetcher
import de.axelcypher.asmr.server.imports.YtDlpDownloader
import de.axelcypher.asmr.server.library.FfmpegProbe
import de.axelcypher.asmr.server.imports.privateAddressRefusal
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.routes.LinkStore
import de.axelcypher.asmr.server.sources.HttpSessionCheck
import de.axelcypher.asmr.server.sources.SecretBox
import de.axelcypher.asmr.server.sources.SourceAccounts
import de.axelcypher.asmr.server.sources.sessionCheckDefaults
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.minutes

fun main() {
    val log = LoggerFactory.getLogger("asmr")
    val config = Config.fromEnv()
    config.dataDir.createDirectories()
    config.mediaDir.createDirectories()

    val db = Database.open(config.dataDir.resolve("asmr.db"))
    val users = UserStore(db)
    val items = ItemStore(db)
    val imports = ImportStore(db)

    runBlocking { bootstrapAdmin(users, config.dataDir, log) }

    val sso = config.oidc?.let { oidc ->
        val http = HttpClient(CIO) {
            install(ContentNegotiation) { json(ApiJson) }
            install(HttpTimeout) { requestTimeoutMillis = 10_000 }
            defaultRequest { header("User-Agent", "asmr-server (OIDC client)") }
        }
        SsoService(oidc, OidcClient(oidc, http), users, "${config.publicUrl}/api/auth/sso/callback")
    }
    log.info("SSO {}", if (sso != null) "aktiv (${sso.providerName})" else "nicht eingerichtet")

    val libraryLock = Mutex()
    val coverDir = config.dataDir.resolve("covers").createDirectories()
    val folderAccess = FolderAccessStore(db)
    val categories = CategoryStore(db)
    val ambientFolders = AmbientFolderStore(db)
    val scanner = LibraryScanner(
        items, config.mediaDir, coverDir, FfmpegProbe(), libraryLock,
        folderOwners = listOf(folderAccess, categories, ambientFolders),
    )
    val sources = SourceAccounts(
        SourceAccountStore(db),
        SecretBox.fromFile(config.dataDir.resolve("source-accounts.key")),
        HttpSessionCheck(HttpClient(CIO) { sessionCheckDefaults() }),
    )
    val ytDlp = YtDlpDownloader(config.ytDlp, config.maxUploadBytes)
    val worker = ImportWorker(
        imports = imports,
        items = items,
        downloader = SourceDownloader(GalleryDlDownloader(config.galleryDl, sources, ytDlp), ytDlp),
        tempDir = config.dataDir.resolve("tmp").createDirectories(),
        mediaDir = config.mediaDir,
        libraryLock = libraryLock,
        // Die Adresse noch einmal: der Name kann inzwischen woandershin zeigen.
        refuse = { job -> privateAddressRefusal(job.url) ?: sources.refusal(job.url, imports.requestedByAdmin(job.id)) },
    )
    val agent = config.agentKey?.let { key ->
        val user = runBlocking { agentUser(users, config.agentUser, log) }
        log.info("Agenten-Zugang aktiv (Konto {})", user.username)
        AgentAccess(key, user, users)
    }
    // Umkodieren und Uploads dauern: kein Zeitlimit, die Routen selbst sind begrenzt.
    val selfClient = HttpClient(CIO) {
        engine { requestTimeout = 0 }
        defaultRequest { url("http://127.0.0.1:${config.port}") }
    }
    val links = LinkStore(config.dataDir.resolve("tmp/uploads")).also { it.clearLeftovers() }
    val services = Services(
        users = users,
        items = items,
        imports = imports,
        folderAccess = folderAccess,
        categories = categories,
        ambientFolders = ambientFolders,
        playlists = PlaylistStore(db),
        triggers = TriggerCatalogStore(db),
        creators = CreatorStore(db),
        worker = worker,
        sources = sources,
        sso = sso,
        scanner = scanner,
        avatarFetcher = YtDlpAvatarFetcher(config.ytDlp, config.dataDir.resolve("tmp")),
        mediaDir = config.mediaDir,
        coverDir = coverDir,
        avatarDir = config.dataDir.resolve("avatars").createDirectories(),
        links = links,
        publicUrl = config.publicUrl,
        maxUploadBytes = config.maxUploadBytes,
        agent = agent,
        selfClient = { selfClient },
    )

    embeddedServer(Netty, port = config.port) {
        asmrModule(services)
        worker.start(this)
        scanner.start(this, config.scanIntervalMinutes.minutes)
        links.start(this)
    }.start(wait = true)
}

/** Das Konto der Agenten; ein vorhandenes behält seine Rechte, ein fehlendes wird Admin ohne Passwort. */
internal suspend fun agentUser(users: UserStore, username: String, log: org.slf4j.Logger): UserRecord {
    val user = users.byUsername(username) ?: users.create(username, password = null, isAdmin = true)
    if (!user.isAdmin) log.warn("Konto {} ist kein Admin: Agenten können nur lesen und Importe starten", username)
    return user
}

/** Ohne Konten legt der Server einen Admin an; das Passwort steht nur in einer Datei, Logs werden oft gesammelt. */
internal suspend fun bootstrapAdmin(users: UserStore, dataDir: Path, log: org.slf4j.Logger) {
    if (users.count() > 0) return
    val password = randomToken(18)
    val file = dataDir.resolve("admin-password.txt")
    // Vor dem Konto: scheitert das Schreiben, versucht es der nächste Start noch einmal.
    file.deleteIfExists()
    if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
        file.createFile(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }
    file.writeText(password + "\n")
    users.create("admin", password, isAdmin = true)
    log.warn("Erster Start: Konto 'admin' angelegt, Passwort in {} (bitte nach dem ersten Login ändern und die Datei löschen)", file)
}
