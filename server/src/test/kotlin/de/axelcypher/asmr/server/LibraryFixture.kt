package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.server.auth.SsoService
import de.axelcypher.asmr.server.db.AmbientFolderStore
import de.axelcypher.asmr.server.db.CategoryStore
import de.axelcypher.asmr.server.db.CreatorStore
import de.axelcypher.asmr.server.db.Database
import de.axelcypher.asmr.server.db.FolderAccessStore
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.NewItem
import de.axelcypher.asmr.server.db.PlaylistStore
import de.axelcypher.asmr.server.db.TriggerCatalogStore
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.imports.Download
import de.axelcypher.asmr.server.imports.Downloader
import de.axelcypher.asmr.server.imports.Downloads
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.imports.SourceInfo
import de.axelcypher.asmr.server.library.LibraryScanner
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest

/** Gemeinsame Grundlage der Tests: ein Temp-Ordner als NAS, die Datenbank im Speicher, eine feste Uhr. */
abstract class LibraryFixture {

    protected var now = 1_700_000_000_000L
    protected val root: Path = Files.createTempDirectory("asmr-fixture")
    protected val media: Path = root.resolve("media").createDirectories()
    protected val db = Database.open("jdbc:sqlite::memory:")
    protected val users = UserStore(db) { now }
    protected val items = ItemStore(db) { now }
    protected val imports = ImportStore(db) { now }
    protected val folderAccess = FolderAccessStore(db)
    protected val categories = CategoryStore(db)
    protected val ambientFolders = AmbientFolderStore(db)
    protected val playlists = PlaylistStore(db) { now }
    protected var avatarFetcher: suspend (url: String, target: Path) -> Unit = { _, target -> target.writeBytes(PNG) }
    /** Hält Scan und Import auseinander; beide bekommen dieselbe Sperre wie im Server. */
    protected val lock = Mutex()

    /** Alle Endpunkte des Servers, wie Ktor sie nennt; gefüllt, sobald [api] läuft. */
    protected var endpoints = emptyList<String>()

    protected val scanner = LibraryScanner(
        items, media, root.resolve("covers"), FakeProbe, lock,
        folderOwners = listOf(folderAccess, categories, ambientFolders),
    )

    @AfterTest
    fun cleanup() {
        db.close()
        root.toFile().deleteRecursively()
    }

    protected fun file(relative: String, content: String = "x"): Path = media.resolve(relative).also {
        it.parent.createDirectories()
        it.writeText(content)
    }

    /** Legt die Dateien an, liest sie ein und liefert ihre IDs in derselben Reihenfolge. */
    protected fun scanned(vararg paths: String): List<Long> = runBlocking {
        paths.forEach { file(it) }
        scanner.scan()
        paths.map { items.idByAudioPath(it)!! }
    }

    protected suspend fun item(path: String, title: String = path, creator: String? = null, levels: Map<String, Int> = emptyMap()) =
        items.add(NewItem(title, creator, 60.0, path, null, null, null, null, levels))

    /** Konto ohne Passwort, weil das Hashen Zeit kostet. */
    protected suspend fun user(name: String, isAdmin: Boolean = false) = users.create(name, password = null, isAdmin = isAdmin).id

    protected suspend fun viewer(userId: Long): Viewer = folderAccess.viewer(users.byId(userId)!!)

    protected fun worker(downloader: Downloader) = ImportWorker(imports, items, downloader, root.resolve("tmp"), media, lock)

    /** Tut so, als hätte yt-dlp eine Quelle mit diesen Angaben geladen. */
    protected fun source(id: String, title: String, uploader: String? = "Creator A") = Downloader { url, dir ->
        val clip = Download(
            audio = dir.resolve("media.opus").also { it.writeText("audio $id") },
            cover = dir.resolve("media.jpg").also { it.writeText("cover $id") },
            info = SourceInfo(id, "youtube", title, uploader, 60.0, null, emptyList(), url),
        )
        Downloads(listOf(clip))
    }

    protected fun api(sso: SsoService? = null, block: suspend (HttpClient) -> Unit) {
        val services = Services(
            users = users,
            items = items,
            imports = imports,
            folderAccess = folderAccess,
            categories = categories,
            ambientFolders = ambientFolders,
            playlists = playlists,
            triggers = TriggerCatalogStore(db),
            creators = CreatorStore(db),
            sources = testSources(db),
            worker = worker { _, _ -> error("kein Download") },
            sso = sso,
            scanner = scanner,
            avatarFetcher = { url, target -> avatarFetcher(url, target) },
            mediaDir = media,
            coverDir = root.resolve("covers"),
            checkAddress = { null },
            avatarDir = root.resolve("avatars"),
        )
        testApplication {
            application {
                asmrModule(services)
                endpoints = routing {}.getAllRoutes().map { it.toString() }
            }
            block(
                createClient {
                    install(ContentNegotiation) { json(ApiJson) }
                    followRedirects = false
                },
            )
        }
    }

    /** Eine Anfrage an die API; [body] geht als JSON raus. */
    protected suspend fun HttpClient.call(
        method: String,
        path: String,
        token: String? = null,
        body: Any? = null,
        more: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        token?.let { bearerAuth(it) }
        body?.let {
            contentType(ContentType.Application.Json)
            setBody(it)
        }
        more()
    }

    protected suspend inline fun <reified T> HttpClient.get(path: String, token: String): T = call("GET", path, token).body()
}
