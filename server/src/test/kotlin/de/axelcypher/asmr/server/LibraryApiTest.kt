package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.CreateFolderRequest
import de.axelcypher.asmr.api.CreatorDto
import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.api.FolderListing
import de.axelcypher.asmr.api.HomeDto
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.ItemPage
import de.axelcypher.asmr.api.LoginRequest
import de.axelcypher.asmr.api.LoginResponse
import de.axelcypher.asmr.api.PlaylistAccessDto
import de.axelcypher.asmr.api.PlaylistDto
import de.axelcypher.asmr.api.PlaylistRequest
import de.axelcypher.asmr.api.UpdateCreatorRequest
import de.axelcypher.asmr.api.UpdateItemRequest
import de.axelcypher.asmr.api.UpdateUserRequest
import de.axelcypher.asmr.api.UserDto
import de.axelcypher.asmr.server.db.AmbientFolderStore
import de.axelcypher.asmr.server.db.CategoryStore
import de.axelcypher.asmr.server.db.CreatorStore
import de.axelcypher.asmr.server.db.PlaylistStore
import de.axelcypher.asmr.server.db.TriggerCatalogStore
import de.axelcypher.asmr.server.db.Database
import de.axelcypher.asmr.server.db.FolderAccessStore
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.db.queryOne
import de.axelcypher.asmr.server.db.update
import de.axelcypher.asmr.server.imports.Downloader
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.library.Sidecars
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation

/** Ein kleines, gültiges PNG für Profilbild-Tests. */
val PNG: ByteArray = ByteArrayOutputStream().also {
    ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), "png", it)
}.toByteArray()

class LibraryApiTest {

    private val root: Path = Files.createTempDirectory("asmr-lib")
    private val media = root.resolve("media").createDirectories()
    private val db = Database.open("jdbc:sqlite::memory:")
    private val users = UserStore(db)
    private val items = ItemStore(db)
    private val imports = ImportStore(db)
    private val folderAccess = FolderAccessStore(db)
    private val categories = CategoryStore(db)
    private val ambientFolders = AmbientFolderStore(db)
    private val playlists = PlaylistStore(db)
    private val creators = CreatorStore(db)
    private val lock = Mutex()
    private val scanner = LibraryScanner(
        items, media, root.resolve("covers"), FakeProbe, lock,
        folderOwners = listOf(folderAccess, categories, ambientFolders),
    )

    @AfterTest
    fun cleanup() {
        db.close()
        root.toFile().deleteRecursively()
    }

    private fun file(relative: String, content: String = "x") = media.resolve(relative).also {
        it.parent.createDirectories()
        it.writeText(content)
    }

    private fun api(block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) {
        val services = Services(
            users = users,
            items = items,
            imports = imports,
            folderAccess = folderAccess,
            categories = categories,
            ambientFolders = ambientFolders,
            playlists = playlists,
            triggers = TriggerCatalogStore(db),
            creators = creators,
            sources = testSources(db),
            worker = ImportWorker(imports, items, Downloader { _, _ -> error("kein Download") }, root.resolve("tmp"), media, lock),
            sso = null,
            scanner = scanner,
            avatarFetcher = { _, target -> target.writeBytes(PNG) },
            mediaDir = media,
            coverDir = root.resolve("covers"),
            checkAddress = { null },
            avatarDir = root.resolve("avatars"),
        )
        testApplication {
            application { asmrModule(services) }
            block(createClient { install(ClientContentNegotiation) { json(ApiJson) } })
        }
    }

    private suspend fun HttpClient.login(name: String): String = post("/api/auth/login") {
        contentType(ContentType.Application.Json)
        setBody(LoginRequest(name, "geheimes-passwort"))
    }.body<LoginResponse>().token

    private suspend fun HttpClient.folder(token: String, path: String = ""): FolderListing =
        get("/api/folders?path=$path") { bearerAuth(token) }.body()

    @Test
    fun `ordneransicht und zugriff ueber gruppen und benutzer`() = api { client ->
        file("Gibi ASMR/rain.mp3")
        file("Gibi ASMR/Roleplays/rp.mp3")
        file("Spicy/Creator X/late.mp3")
        file("loose.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        val alice = users.create("alice", "geheimes-passwort", isAdmin = false)
        val bob = users.create("bob", "geheimes-passwort", isAdmin = false)
        users.updateFromSso(bob.id, null, null, null, groups = listOf("night-owls"))
        scanner.scan()

        val admin = client.login("admin")
        client.put("/api/admin/access") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(FolderAccessDto("Spicy", groups = listOf("Night-Owls")))
        }

        // Oberste Ebene: Ordner mit rekursiver Anzahl, Track direkt darin.
        val adminRoot = client.folder(admin)
        assertEquals(listOf("Gibi ASMR" to 2, "Spicy" to 1), adminRoot.folders.map { it.name to it.itemCount })
        assertTrue(adminRoot.folders.single { it.name == "Spicy" }.restricted)
        assertEquals(listOf("loose"), adminRoot.items.map { it.title })
        assertEquals(listOf("Roleplays"), client.folder(admin, "Gibi ASMR").folders.map { it.name })

        // Alice ist weder in der Gruppe noch freigegeben.
        val aliceToken = client.login("alice")
        assertEquals(listOf("Gibi ASMR"), client.folder(aliceToken).folders.map { it.name })
        assertEquals(3, client.get("/api/items") { bearerAuth(aliceToken) }.body<ItemPage>().total)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/folders?path=Spicy/Creator X") { bearerAuth(aliceToken) }.status)
        val hiddenId = items.idByAudioPath("Spicy/Creator X/late.mp3")!!
        assertEquals(HttpStatusCode.NotFound, client.get("/api/items/$hiddenId/audio") { bearerAuth(aliceToken) }.status)

        // Bob über die SSO-Gruppe (Groß/klein egal), Alice nach Freigabe als Benutzerin.
        assertEquals(4, client.get("/api/items") { bearerAuth(client.login("bob")) }.body<ItemPage>().total)
        client.put("/api/admin/access") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(FolderAccessDto("Spicy", groups = listOf("night-owls"), userIds = listOf(alice.id)))
        }
        assertEquals(4, client.get("/api/items") { bearerAuth(aliceToken) }.body<ItemPage>().total)
    }

    @Test
    fun `umbenennen schreibt metadaten-datei und ueberlebt neuen scan`() = api { client ->
        val audio = file("Gibi ASMR/raw_file_name.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        users.create("alice", "geheimes-passwort", isAdmin = false)
        scanner.scan()
        val id = items.idByAudioPath("Gibi ASMR/raw_file_name.mp3")!!
        val admin = client.login("admin")

        val forbidden = client.patch("/api/items/$id") {
            bearerAuth(client.login("alice"))
            contentType(ContentType.Application.Json)
            setBody(UpdateItemRequest(title = "Nope"))
        }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)

        val updated = client.patch("/api/items/$id") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(UpdateItemRequest(title = "Gute Nacht", levels = mapOf("Kisses" to 8, "Talking" to 2, "Rain" to 0)))
        }.body<ItemDto>()
        assertEquals("Gute Nacht", updated.title)
        assertEquals(listOf("Kisses", "Talking"), updated.tags)
        assertEquals(mapOf("Kisses" to 8, "Talking" to 2), updated.levels)
        assertTrue(audio.exists(), "Datei bleibt unverändert")
        assertTrue("Gute Nacht" in Sidecars.pathFor(audio).readText())

        // Datenbank verloren: die Metadaten-Datei stellt Titel und Matrix wieder her.
        runBlocking { items.delete(id) }
        scanner.scan()
        val restored = items.get(items.idByAudioPath("Gibi ASMR/raw_file_name.mp3")!!, de.axelcypher.asmr.server.db.Viewer(1))!!
        assertEquals("Gute Nacht", restored.title)
        assertEquals(mapOf("Kisses" to 8, "Talking" to 2), restored.levels)
    }

    @Test
    fun `verschieben nimmt bild und metadaten mit, loeschen laesst ordner-cover stehen`() = api { client ->
        file("Inbox/track.mp3")
        file("Inbox/track.jpg", "own-cover")
        file("Inbox/cover.png", "folder-cover")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        scanner.scan()
        val id = items.idByAudioPath("Inbox/track.mp3")!!
        val admin = client.login("admin")

        client.post("/api/folders") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(CreateFolderRequest("Gibi ASMR/Favoriten"))
        }
        assertEquals(listOf("Favoriten"), client.folder(admin, "Gibi ASMR").folders.map { it.name })

        val moved = client.patch("/api/items/$id") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(UpdateItemRequest(title = "Umbenannt", folder = "Gibi ASMR/Favoriten"))
        }.body<ItemDto>()
        assertEquals("Gibi ASMR/Favoriten", moved.folder)
        assertTrue(media.resolve("Gibi ASMR/Favoriten/track.jpg").exists())
        assertTrue(Sidecars.pathFor(media.resolve("Gibi ASMR/Favoriten/track.mp3")).exists())
        assertFalse(media.resolve("Inbox/track.mp3").exists())
        assertContentEquals("own-cover".toByteArray(), client.get("/api/items/$id/cover") { bearerAuth(admin) }.bodyAsBytes())

        // Ein zweiter Track im Inbox-Ordner nutzt das Ordner-Cover; Löschen darf es nicht mitnehmen.
        file("Inbox/other.mp3")
        scanner.scan()
        val other = items.idByAudioPath("Inbox/other.mp3")!!
        assertContentEquals("folder-cover".toByteArray(), client.get("/api/items/$other/cover") { bearerAuth(admin) }.bodyAsBytes())
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/items/$other") { bearerAuth(admin) }.status)
        assertFalse(media.resolve("Inbox/other.mp3").exists())
        assertTrue(media.resolve("Inbox/cover.png").exists())
    }

    @Test
    fun `ordner auf dem nas umbenannt - sofort sichtbar, ids, favoriten und sperre bleiben`() = api { client ->
        file("Spicy/Alt/a.mp3")
        file("Spicy/Alt/Sub/b.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        users.create("alice", "geheimes-passwort", isAdmin = false)
        scanner.scan()
        val idA = items.idByAudioPath("Spicy/Alt/a.mp3")!!
        val idB = items.idByAudioPath("Spicy/Alt/Sub/b.mp3")!!
        val admin = client.login("admin")
        client.put("/api/items/$idA/favorite") { bearerAuth(admin) }
        client.put("/api/admin/access") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(FolderAccessDto("Spicy/Alt/Sub"))
        }

        Files.move(media.resolve("Spicy/Alt"), media.resolve("Spicy/Neu"))

        // Ohne expliziten Scan: die Ordneransicht merkt die Abweichung selbst.
        val listing = client.folder(admin, "Spicy")
        assertEquals(listOf("Neu"), listing.folders.map { it.name })
        assertEquals(idA, items.idByAudioPath("Spicy/Neu/a.mp3"))
        assertEquals(idB, items.idByAudioPath("Spicy/Neu/Sub/b.mp3"))
        assertTrue(client.get("/api/items/$idA") { bearerAuth(admin) }.body<ItemDto>().isFavorite)

        // Die Sperre ist mitgewandert: Alice sieht b weiterhin nicht.
        assertEquals(listOf("Spicy/Neu/Sub"), runBlocking { folderAccess.rules() }.map { it.path })
        val aliceToken = client.login("alice")
        assertEquals(HttpStatusCode.NotFound, client.get("/api/items/$idB") { bearerAuth(aliceToken) }.status)
    }

    @Test
    fun `startseite mit kategorien, ambiente und playlists`() = api { client ->
        file("Natur/rain.mp3")
        file("Natur/Wald/birds.mp3")
        file("Gibi ASMR/tapping.mp3")
        file("Spicy/late.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        users.create("alice", "geheimes-passwort", isAdmin = false)
        scanner.scan()
        val admin = client.login("admin")
        val alice = client.login("alice")
        val tapping = items.idByAudioPath("Gibi ASMR/tapping.mp3")!!
        val late = items.idByAudioPath("Spicy/late.mp3")!!
        client.put("/api/admin/access") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(FolderAccessDto("Spicy"))
        }

        // Kategorie mit einem Ordner (rekursiv) und einem einzelnen Track; nur Admins legen an.
        val forbidden = client.post("/api/categories") {
            bearerAuth(alice)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.CategoryRequest("Natur", "leaf", "#3B5A4C"))
        }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        val natur = client.post("/api/categories") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.CategoryRequest("Natur", "leaf", "#3B5A4C"))
        }.body<de.axelcypher.asmr.api.CategoryDto>()
        client.put("/api/categories/${natur.id}/folders?path=Natur") { bearerAuth(admin) }
        client.put("/api/categories/${natur.id}/items/$tapping") { bearerAuth(admin) }
        client.put("/api/categories/${natur.id}/items/$late") { bearerAuth(admin) }

        // Ambiente: ein ganzer Ordner und ein einzelner Track (der in die Metadaten-Datei wandert).
        client.put("/api/folders/ambient?path=Natur/Wald") { bearerAuth(admin) }
        client.put("/api/items/$tapping/ambient") { bearerAuth(admin) }
        assertTrue("\"ambient\": true" in Sidecars.pathFor(media.resolve("Gibi ASMR/tapping.mp3")).readText())

        // Playlists: privat, dann geteilt; ändern darf nur der Besitzer.
        val playlist = client.post("/api/playlists") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.PlaylistRequest(name = "Einschlafen"))
        }.body<de.axelcypher.asmr.api.PlaylistDto>()
        client.put("/api/playlists/${playlist.id}/items/$tapping") { bearerAuth(admin) }
        client.put("/api/playlists/${playlist.id}/items/$late") { bearerAuth(admin) }
        assertEquals(HttpStatusCode.NotFound, client.get("/api/playlists/${playlist.id}") { bearerAuth(alice) }.status)
        client.patch("/api/playlists/${playlist.id}") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.PlaylistRequest(shared = true))
        }
        val forAlice = client.get("/api/playlists/${playlist.id}") { bearerAuth(alice) }.body<de.axelcypher.asmr.api.PlaylistDetailDto>()
        assertEquals(listOf(tapping), forAlice.items.map { it.id }, "gesperrter Track bleibt unsichtbar")
        assertFalse(forAlice.playlist.isMine)
        val aliceEdit = client.put("/api/playlists/${playlist.id}/items/$tapping") { bearerAuth(alice) }
        assertEquals(HttpStatusCode.Forbidden, aliceEdit.status)

        // Nur markierte Creator erscheinen in der Übersicht.
        client.put("/api/creators/Gibi ASMR/marked") { bearerAuth(admin) }
        val adminHome = client.get("/api/home") { bearerAuth(admin) }.body<de.axelcypher.asmr.api.HomeDto>()
        assertEquals(4, adminHome.categories.single().itemCount)
        assertTrue(adminHome.ambientCategories.isEmpty())
        assertEquals(setOf("birds", "tapping"), adminHome.ambient.map { it.title }.toSet())
        assertTrue(adminHome.ambient.all { it.isAmbient })
        assertEquals(2, adminHome.playlists.single().itemCount)

        val aliceHome = client.get("/api/home") { bearerAuth(alice) }.body<de.axelcypher.asmr.api.HomeDto>()
        assertEquals(3, aliceHome.categories.single().itemCount, "Spicy zählt für Alice nicht mit")
        assertEquals(listOf("Gibi ASMR"), aliceHome.creators.map { it.name })
        val all = client.get("/api/creators") { bearerAuth(alice) }.body<List<de.axelcypher.asmr.api.CreatorSummaryDto>>()
        assertEquals(setOf("Gibi ASMR", "Natur"), all.map { it.name }.toSet(), "Verwaltung und Filter sehen alle Namen")
        assertEquals(1, aliceHome.playlists.single().itemCount)

        val inCategory = client.get("/api/items?category=${natur.id}") { bearerAuth(alice) }.body<ItemPage>()
        assertEquals(setOf("rain", "birds", "tapping"), inCategory.items.map { it.title }.toSet())

        // Ordner auf dem NAS umbenannt: Kategorie- und Ambient-Zuordnung wandern mit.
        Files.move(media.resolve("Natur"), media.resolve("Natur & Wetter"))
        scanner.scan()
        val after = client.get("/api/home") { bearerAuth(admin) }.body<de.axelcypher.asmr.api.HomeDto>()
        assertEquals(4, after.categories.single().itemCount)

        // Ambiente-Kategorie: landet in der Ambiente-Reihe statt im Kategorien-Raster.
        val rain = client.post("/api/categories") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.CategoryRequest("Regen", "water", "#36485A", isAmbient = true))
        }.body<de.axelcypher.asmr.api.CategoryDto>()
        client.put("/api/categories/${rain.id}/folders?path=Natur%20%26%20Wetter") { bearerAuth(admin) }
        val withAmbient = client.get("/api/home") { bearerAuth(admin) }.body<de.axelcypher.asmr.api.HomeDto>()
        assertEquals(listOf("Natur"), withAmbient.categories.map { it.name })
        assertEquals(listOf("Regen" to 2), withAmbient.ambientCategories.map { it.name to it.itemCount })
        assertEquals(listOf("Natur & Wetter/Wald"), runBlocking { ambientFolders.list() })
        assertNull(withAmbient.ambientCategories.single().imageVersion)

        // Eigenes Bild für die Ambiente-Kachel: hochladen, ausliefern, entfernen.
        assertEquals(HttpStatusCode.NotFound, client.get("/api/categories/${rain.id}/image") { bearerAuth(alice) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.put("/api/categories/${rain.id}/image") { bearerAuth(alice); setBody(PNG) }.status)
        assertTrue(client.put("/api/categories/${rain.id}/image") { bearerAuth(admin); setBody(PNG) }.status.isSuccess())
        val withImage = client.get("/api/home") { bearerAuth(alice) }.body<de.axelcypher.asmr.api.HomeDto>()
        assertNotNull(withImage.ambientCategories.single().imageVersion)
        assertEquals(HttpStatusCode.OK, client.get("/api/categories/${rain.id}/image") { bearerAuth(alice) }.status)
        client.delete("/api/categories/${rain.id}/image") { bearerAuth(admin) }
        assertEquals(HttpStatusCode.NotFound, client.get("/api/categories/${rain.id}/image") { bearerAuth(alice) }.status)
    }

    @Test
    fun `datenbank ohne kuratoren wird uebernommen`() = runBlocking {
        val url = "jdbc:sqlite:${root.resolve("alt.db")}"
        Database.open(url).also { old ->
            val kim = UserStore(old).create("kim", "geheimes-passwort", isAdmin = false)
            PlaylistStore(old).create(kim.id, "Alt", shared = false)
            old.tx {
                update("ALTER TABLE import_jobs DROP COLUMN attempts")
                update("ALTER TABLE items DROP COLUMN file_stamp")
                update("DROP TABLE last_item_id")
                update("DROP TABLE playlist_access")
                update("ALTER TABLE items DROP COLUMN skips")
                update("ALTER TABLE items DROP COLUMN skipped_seconds")
                update("ALTER TABLE users DROP COLUMN is_curator")
                update("PRAGMA user_version = ${queryOne("PRAGMA user_version") { it.getInt(1) }!! - 4}")
            }
        }.close()
        val upgraded = Database.open(url)
        val kim = UserStore(upgraded).byUsername("kim")!!
        assertFalse(kim.isCurator)
        assertEquals(listOf("Alt" to false), PlaylistStore(upgraded).visibleTo(kim).map { it.name to it.shared })
        upgraded.close()
    }

    @Test
    fun `kuratierte playlists`() = api { client ->
        file("Gibi/tapping.mp3")
        file("Spicy/late.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        val kim = users.create("kim", "geheimes-passwort", isAdmin = false)
        val alice = users.create("alice", "geheimes-passwort", isAdmin = false)
        val bob = users.create("bob", "geheimes-passwort", isAdmin = false)
        users.updateFromSso(bob.id, null, null, null, groups = listOf("night-owls"))
        scanner.scan()
        val tapping = items.idByAudioPath("Gibi/tapping.mp3")!!
        val late = items.idByAudioPath("Spicy/late.mp3")!!
        folderAccess.set(FolderAccessDto("Spicy", userIds = listOf(kim.id)))
        val (admin, kimToken, aliceToken, bobToken) = listOf("admin", "kim", "alice", "bob").map { client.login(it) }

        suspend fun create(name: String) = client.post("/api/playlists") {
            bearerAuth(kimToken)
            contentType(ContentType.Application.Json)
            setBody(PlaylistRequest(name = name))
        }.body<PlaylistDto>()
        suspend fun add(playlist: PlaylistDto, item: Long) =
            client.put("/api/playlists/${playlist.id}/items/$item") { bearerAuth(kimToken) }
        suspend fun seenBy(token: String) = client.get("/api/home") { bearerAuth(token) }.body<HomeDto>().playlists
        suspend fun patchKim(request: UpdateUserRequest, token: String = admin) = client.patch("/api/users/${kim.id}") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        suspend fun restrict(playlist: PlaylistDto, access: PlaylistAccessDto, token: String = admin) =
            client.put("/api/playlists/${playlist.id}/access") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(access)
            }.status

        // Vor dem Ernennen angelegt: privat, und das bleibt es auch.
        val diary = create("Tagebuch")
        add(diary, tapping)
        assertFalse(diary.shared)
        val listed = client.get("/api/users") { bearerAuth(admin) }.body<List<UserDto>>()
        assertEquals(1, listed.single { it.id == kim.id }.privatePlaylists)
        assertEquals(HttpStatusCode.Forbidden, patchKim(UpdateUserRequest(isCurator = true), kimToken).status)
        assertEquals(HttpStatusCode.BadRequest, patchKim(UpdateUserRequest(sharePlaylists = true)).status)
        assertTrue(patchKim(UpdateUserRequest(isCurator = true)).body<UserDto>().let { it.isCurator && it.privatePlaylists == 1 })
        assertTrue(seenBy(aliceToken).isEmpty())
        assertTrue(seenBy(admin).isEmpty())
        assertEquals(HttpStatusCode.NotFound, restrict(diary, PlaylistAccessDto()))

        // Neue Playlists sind sofort für alle da, gesperrte Tracks darin nicht.
        val sleep = create("Einschlafen")
        add(sleep, tapping)
        add(sleep, late)
        val night = create("Nacht")
        add(night, late)
        val forAlice = seenBy(aliceToken).single()
        assertEquals("Einschlafen" to 1, forAlice.name to forAlice.itemCount)
        assertTrue(forAlice.isCurated)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/playlists/${night.id}") { bearerAuth(aliceToken) }.status, "verrät auch den Namen nicht")
        assertEquals(setOf("Einschlafen", "Nacht"), seenBy(admin).map { it.name }.toSet())

        // Einschränken dürfen nur Admins; danach zählen Gruppe, Freigabe, Besitzer und Admin.
        assertEquals(HttpStatusCode.Forbidden, restrict(sleep, PlaylistAccessDto(), kimToken))
        assertEquals(HttpStatusCode.BadRequest, restrict(sleep, PlaylistAccessDto(userIds = listOf(999))))
        assertEquals(HttpStatusCode.NoContent, restrict(sleep, PlaylistAccessDto(listOf("Night-Owls"))))
        assertTrue(seenBy(aliceToken).isEmpty())
        assertEquals(HttpStatusCode.NotFound, client.get("/api/playlists/${sleep.id}") { bearerAuth(aliceToken) }.status)
        val forBob = seenBy(bobToken).single()
        assertFalse(forBob.restricted)
        assertNull(forBob.access)
        val forKim = seenBy(kimToken).single { it.id == sleep.id }
        assertTrue(forKim.restricted)
        assertNull(forKim.access)
        assertEquals(listOf("Night-Owls"), seenBy(admin).single { it.id == sleep.id }.access?.groups)
        restrict(sleep, PlaylistAccessDto(userIds = listOf(alice.id)))
        assertEquals(1, seenBy(aliceToken).size)
        assertTrue(seenBy(bobToken).isEmpty())

        // Ohne Kurator-Rolle bleibt die Einschränkung bestehen und änderbar.
        patchKim(UpdateUserRequest(isCurator = false))
        assertTrue(seenBy(bobToken).none { it.id == sleep.id })
        assertFalse(seenBy(aliceToken).single { it.id == sleep.id }.isCurated)
        assertTrue(seenBy(aliceToken).none { it.id == night.id })
        assertEquals(HttpStatusCode.NoContent, restrict(night, PlaylistAccessDto()))
        client.delete("/api/playlists/${sleep.id}/access") { bearerAuth(admin) }
        assertTrue(seenBy(bobToken).any { it.id == sleep.id })
        assertFalse(create("Wieder privat").shared)

        // Beim Entfernen lassen sich alle wieder privat machen.
        patchKim(UpdateUserRequest(isCurator = false, sharePlaylists = false))
        assertTrue(seenBy(bobToken).isEmpty())

        // Auf Wunsch gibt das Ernennen auch die privaten frei.
        patchKim(UpdateUserRequest(isCurator = true, sharePlaylists = true))
        assertEquals(setOf("Einschlafen", "Tagebuch"), seenBy(bobToken).map { it.name }.toSet())

        // Eine neu vergebene Benutzer-ID erbt keine Freigabe.
        restrict(sleep, PlaylistAccessDto(userIds = listOf(bob.id)))
        client.delete("/api/users/${bob.id}") { bearerAuth(admin) }
        assertEquals(bob.id, users.create("carol", "geheimes-passwort", isAdmin = false).id)
        assertTrue(seenBy(client.login("carol")).none { it.id == sleep.id })
    }

    @Test
    fun `weboberflaeche, cookie nur fuer lesen, benutzer und reihenfolge`() = api { client ->
        file("a.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        val bob = users.create("bob", "geheimes-passwort", isAdmin = false)
        scanner.scan()
        val id = items.idByAudioPath("a.mp3")!!

        val page = client.get("/admin/")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue("ASMR Admin" in String(page.bodyAsBytes()))

        // Login aus der Weboberfläche setzt ein HttpOnly-Cookie ...
        val login = client.post("/api/auth/login") {
            header("X-Asmr-Web", "1")
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("admin", "geheimes-passwort"))
        }
        val setCookie = login.headers.getAll(HttpHeaders.SetCookie).orEmpty().single { it.startsWith("$SESSION_COOKIE=") }
        assertTrue("HttpOnly" in setCookie)
        val cookie = setCookie.substringBefore(';')

        // ... das zum Lesen (Audio im <audio>-Tag) reicht, zum Ändern aber nicht (CSRF).
        assertEquals(HttpStatusCode.OK, client.get("/api/items/$id/audio") { header(HttpHeaders.Cookie, cookie) }.status)
        val forged = client.patch("/api/items/$id") {
            header(HttpHeaders.Cookie, cookie)
            contentType(ContentType.Application.Json)
            setBody(UpdateItemRequest(title = "gekapert"))
        }
        assertEquals(HttpStatusCode.Unauthorized, forged.status)

        val token = login.body<LoginResponse>().token
        val promoted = client.patch("/api/users/${bob.id}") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.UpdateUserRequest(isAdmin = true, password = "neues-passwort-1"))
        }.body<de.axelcypher.asmr.api.UserDto>()
        assertTrue(promoted.isAdmin)
        assertEquals(HttpStatusCode.OK, client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("bob", "neues-passwort-1"))
        }.status)

        val first = categories.create(de.axelcypher.asmr.api.CategoryRequest("Eins", "leaf", "#3B5A4C"))
        val second = categories.create(de.axelcypher.asmr.api.CategoryRequest("Zwei", "leaf", "#3B5A4C"))
        val third = categories.create(de.axelcypher.asmr.api.CategoryRequest("Drei", "leaf", "#3B5A4C"))
        client.put("/api/categories/order") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.OrderRequest(listOf(second.id, first.id, third.id)))
        }
        assertEquals(listOf("Zwei", "Eins", "Drei"), runBlocking { categories.list() }.map { it.name })

        // Ambiente und normale Kategorien werden getrennt sortiert: die übrigen behalten ihre Plätze.
        client.put("/api/categories/order") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.OrderRequest(listOf(third.id, second.id)))
        }
        assertEquals(listOf("Drei", "Eins", "Zwei"), runBlocking { categories.list() }.map { it.name })
    }

    @Test
    fun `bewertungsmatrix verwalten`() = api { client ->
        val audio = file("tapping.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        scanner.scan()
        val id = items.idByAudioPath("tapping.mp3")!!
        val admin = client.login("admin")
        client.patch("/api/items/$id") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(UpdateItemRequest(levels = mapOf("Tapping" to 7, "Kisses" to 3)))
        }

        // Der eingebaute Katalog ist übernommen.
        val catalog = client.get("/api/catalog") { bearerAuth(admin) }.body<de.axelcypher.asmr.api.CatalogDto>()
        assertEquals(de.axelcypher.asmr.api.TRIGGER_CATALOG.map { it.first }, catalog.triggers.map { it.name })

        // Neue Gruppe mit neuem Regler.
        client.post("/api/admin/triggers/groups") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.NameRequest("Rollenspiel"))
        }
        var groups = client.get("/api/admin/triggers") { bearerAuth(admin) }.body<List<de.axelcypher.asmr.api.TriggerGroupAdminDto>>()
        val roleplay = groups.last()
        assertEquals("Rollenspiel", roleplay.name)
        client.post("/api/admin/triggers") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.TriggerRequest(name = "Doctor RP", groupId = roleplay.id))
        }
        val duplicate = client.post("/api/admin/triggers") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.TriggerRequest(name = "doctor rp", groupId = roleplay.id))
        }
        assertEquals(HttpStatusCode.Conflict, duplicate.status)

        // Umbenennen zieht Werte in Track und Metadaten-Datei nach.
        groups = client.get("/api/admin/triggers") { bearerAuth(admin) }.body()
        val tapping = groups.flatMap { it.triggers }.single { it.name == "Tapping" }
        assertEquals(1, tapping.usage)
        client.patch("/api/admin/triggers/${tapping.id}") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(de.axelcypher.asmr.api.TriggerRequest(name = "Fingertapping"))
        }
        assertEquals(mapOf("Fingertapping" to 7, "Kisses" to 3), client.get("/api/items/$id") { bearerAuth(admin) }.body<ItemDto>().levels)
        assertTrue("Fingertapping" in Sidecars.pathFor(audio).readText())

        // Löschen mit purge entfernt den Wert aus den Tracks.
        val kisses = groups.flatMap { it.triggers }.single { it.name == "Kisses" }
        client.delete("/api/admin/triggers/${kisses.id}?purge=true") { bearerAuth(admin) }
        assertEquals(mapOf("Fingertapping" to 7), client.get("/api/items/$id") { bearerAuth(admin) }.body<ItemDto>().levels)
        assertFalse("Kisses" in Sidecars.pathFor(audio).readText())
    }

    @Test
    fun `creator links und profilbild als cover-fallback`() = api { client ->
        file("Gibi ASMR/no_cover.mp3")
        users.create("admin", "geheimes-passwort", isAdmin = true)
        scanner.scan()
        val id = items.idByAudioPath("Gibi ASMR/no_cover.mp3")!!
        val admin = client.login("admin")
        assertFalse(client.get("/api/items/$id") { bearerAuth(admin) }.body<ItemDto>().hasCover)

        val creator = client.put("/api/creators/Gibi ASMR") {
            bearerAuth(admin)
            contentType(ContentType.Application.Json)
            setBody(UpdateCreatorRequest(listOf("https://www.youtube.com/@GibiASMR", "https://patreon.com/gibi", "https://example.org/x")))
        }.body<CreatorDto>()
        assertEquals(listOf("YouTube", "Patreon", "example.org"), creator.links.map { it.label })

        // Upload aus der Galerie (rohe Bytes), danach Abruf vom YouTube-Kanal.
        val uploaded = client.put("/api/creators/Gibi ASMR/avatar") {
            bearerAuth(admin)
            contentType(ContentType.Application.OctetStream)
            setBody(PNG)
        }
        assertEquals(HttpStatusCode.OK, uploaded.status)
        assertTrue(uploaded.body<CreatorDto>().hasAvatar)
        val fetched = client.post("/api/creators/Gibi ASMR/avatar/fetch") { bearerAuth(admin) }.body<CreatorDto>()
        assertTrue(fetched.hasAvatar)

        val item = client.get("/api/items/$id") { bearerAuth(admin) }.body<ItemDto>()
        assertTrue(item.hasCover)
        assertEquals(HttpStatusCode.OK, client.get("/api/items/$id/cover") { bearerAuth(admin) }.status)
        // Der gleichnamige Ordner bekommt das Profilbild ebenfalls als Kachel.
        assertTrue(client.folder(admin).folders.single().hasCover)
    }
}

class RenameTest {
    @Test
    fun `gemeinsames ende wird abgeschnitten`() {
        assertEquals("A/Alt" to "A/Neu", de.axelcypher.asmr.server.library.renamedPrefix("A/Alt/x/t.mp3", "A/Neu/x/t.mp3"))
        assertEquals("" to "B", de.axelcypher.asmr.server.library.renamedPrefix("t.mp3", "B/t.mp3"))
        assertEquals("Alt" to "Archiv/Alt", de.axelcypher.asmr.server.library.renamedPrefix("Alt/t.mp3", "Archiv/Alt/t.mp3"))
    }
}
