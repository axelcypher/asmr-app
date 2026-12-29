package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.api.HomeDto
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.LinkDto
import de.axelcypher.asmr.api.SkipDto
import de.axelcypher.asmr.api.SkipsDto
import de.axelcypher.asmr.api.playedSeconds
import de.axelcypher.asmr.server.db.AmbientFolderStore
import de.axelcypher.asmr.server.db.CategoryStore
import de.axelcypher.asmr.server.db.CreatorStore
import de.axelcypher.asmr.server.db.Database
import de.axelcypher.asmr.server.db.FolderAccessStore
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.PlaylistStore
import de.axelcypher.asmr.server.db.TriggerCatalogStore
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.db.update
import de.axelcypher.asmr.server.imports.Download
import de.axelcypher.asmr.server.imports.Downloader
import de.axelcypher.asmr.server.imports.Downloads
import de.axelcypher.asmr.server.imports.SourceInfo
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.library.FfmpegExtractor
import de.axelcypher.asmr.server.library.FfmpegProbe
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.library.MediaExtractor
import de.axelcypher.asmr.server.library.MediaProbe
import de.axelcypher.asmr.server.library.Sidecars
import de.axelcypher.asmr.server.mcp.ToolException
import de.axelcypher.asmr.server.mcp.ChatFiles
import de.axelcypher.asmr.server.mcp.HttpChatFiles
import de.axelcypher.asmr.server.mcp.isPublic
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.net.InetAddress
import java.nio.file.Files
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val KEY = "agenten-schluessel-mit-genug-zeichen"

private object FakeExtractor : MediaExtractor {
    override suspend fun audioClip(file: Path, startSeconds: Double, durationSeconds: Double, skips: List<SkipDto>) =
        if (startSeconds > 1000) null else (listOf("ton", startSeconds, durationSeconds) + skips.map { "ohne ${it.startSeconds}-${it.endSeconds}" }).joinToString(" ").toByteArray()

    override suspend fun frame(file: Path, atSeconds: Double) =
        if (file.toString().endsWith(".mp4")) PNG else null

    override suspend fun webpToPng(file: Path): ByteArray? = null

    override suspend fun pauses(file: Path, minSeconds: Double, thresholdDb: Double) =
        listOf(SkipDto(10.0, 10.0 + minSeconds), SkipDto(115.0, Double.MAX_VALUE))
}

/** MCP-Endpunkt, Uploads, Links und Ausschnitte für Agenten. */
class AgentApiTest {

    private val root: Path = Files.createTempDirectory("asmr-agent")
    private val media = root.resolve("media").createDirectories()
    private val uploads = root.resolve("uploads")
    private val db = Database.open("jdbc:sqlite::memory:")
    private val users = UserStore(db)
    private val items = ItemStore(db)
    private val imports = ImportStore(db)

    @AfterTest
    fun cleanup() {
        db.close()
        root.toFile().deleteRecursively()
    }

    private class Api(val http: HttpClient, val scanner: LibraryScanner, val token: String = KEY, val services: Services) {
        suspend fun rpc(body: String, token: String? = this.token): HttpResponse = http.post("/mcp") {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        suspend fun result(method: String, params: String = "{}", token: String = this.token): JsonObject {
            val response = rpc("""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""", token)
            assertEquals(HttpStatusCode.OK, response.status)
            return ApiJson.parseToJsonElement(response.bodyAsText()).jsonObject
        }

        suspend fun raw(tool: String, arguments: String = "{}", token: String = this.token): JsonObject =
            result("tools/call", """{"name":"$tool","arguments":$arguments}""", token)["result"]!!.jsonObject

        suspend fun call(tool: String, arguments: String = "{}"): String {
            val result = raw(tool, arguments)
            assertFalse(result["isError"]!!.jsonPrimitive.boolean, "$tool: ${result.text()}")
            return result.text()
        }

        suspend fun fails(tool: String, arguments: String = "{}", token: String = this.token): String {
            val result = raw(tool, arguments, token)
            assertTrue(result["isError"]!!.jsonPrimitive.boolean, "$tool sollte scheitern: ${result.text()}")
            return result.text()
        }

        suspend fun uploadPath(arguments: String) = ApiJson.decodeFromString<LinkDto>(call("create_upload_link", arguments)).url
            .removePrefix("https://asmr.example")

        suspend fun item(id: Long): ItemDto = ApiJson.decodeFromString(call("get_item", """{"itemId":$id}"""))
    }

    private fun api(
        probe: MediaProbe = FakeProbe,
        extractor: MediaExtractor = FakeExtractor,
        maxUploadBytes: Long = 1024 * 1024,
        publicUrl: String? = "https://asmr.example",
        chatFiles: ChatFiles = ChatFiles { _, _ -> error("kein Netz") },
        block: suspend (Api) -> Unit,
    ) {
        val lock = Mutex()
        val folderAccess = FolderAccessStore(db)
        val categories = CategoryStore(db)
        val ambientFolders = AmbientFolderStore(db)
        val scanner = LibraryScanner(items, media, root.resolve("covers"), probe, lock, listOf(folderAccess, categories, ambientFolders))
        val agent = runBlocking { agentUser(users, "agent", org.slf4j.LoggerFactory.getLogger("test")) }
        lateinit var self: HttpClient
        val services = Services(
            users = users, items = items, imports = imports, folderAccess = folderAccess, categories = categories,
            ambientFolders = ambientFolders, playlists = PlaylistStore(db), triggers = TriggerCatalogStore(db),
            creators = CreatorStore(db),
            sources = testSources(db),
            worker = ImportWorker(imports, items, Downloader { _, _ -> error("kein Download") }, root.resolve("tmp"), media, lock),
            sso = null, scanner = scanner, avatarFetcher = { _, _ -> }, mediaDir = media,
            coverDir = root.resolve("covers"), avatarDir = root.resolve("avatars"),
            checkAddress = { null },
            extractor = extractor, chatFiles = chatFiles, publicUrl = publicUrl, maxUploadBytes = maxUploadBytes,
            agent = AgentAccess(KEY, agent, users), selfClient = { self },
        )
        testApplication {
            application { asmrModule(services) }
            self = createClient { }
            block(Api(self, scanner, services = services))
        }
    }

    private fun file(relative: String) = media.resolve(relative).also {
        it.parent.createDirectories()
        it.writeText("x")
    }

    private suspend fun Api.scanned(relative: String): Long {
        file(relative)
        scanner.scan()
        return items.idByAudioPath(relative)!!
    }

    @Test
    fun `abos nur fuer admins`() = api { api ->
        assertTrue("nicht verbunden" in api.fails("list_subscription_posts", """{"provider":"PATREON"}"""))
        val guest = users.createSession(users.create("gast", "zehn-zeichen-lang", isAdmin = false).id)
        assertEquals(HttpStatusCode.Forbidden, api.http.get("/api/sources/PATREON/posts") { bearerAuth(guest) }.status)
        assertEquals(HttpStatusCode.NotFound, api.http.get("/api/sources/x/posts") { bearerAuth(KEY) }.status)
    }

    @Test
    fun `protokoll und anmeldung`() = api { api ->
        assertEquals(HttpStatusCode.Unauthorized, api.rpc("{}", token = null).status)
        assertEquals(HttpStatusCode.Unauthorized, api.rpc("{}", token = "falsch").status)
        assertEquals(HttpStatusCode.MethodNotAllowed, api.http.get("/mcp") { bearerAuth(KEY) }.status)

        val init = api.result("initialize", """{"protocolVersion":"2025-06-18","capabilities":{}}""")["result"]!!.jsonObject
        assertEquals("2025-06-18", init["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Accepted, api.rpc("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").status)
        assertEquals(HttpStatusCode.BadRequest, api.rpc("kaputt").status)
        assertEquals(HttpStatusCode.BadRequest, api.rpc("[]").status)
        assertEquals(HttpStatusCode.Accepted, api.rpc("""{"jsonrpc":"2.0","id":1,"result":{}}""").status)
        assertEquals(-32601, api.result("gibtsnicht")["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

        val tools = api.result("tools/list")["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
        val names = tools.map { it["name"]!!.jsonPrimitive.content }
        assertEquals(names.distinct(), names)
        tools.forEach { tool ->
            val name = tool["name"]!!.jsonPrimitive.content
            val annotations = tool["annotations"]!!.jsonObject
            if (name.startsWith("delete_") || name.startsWith("remove_")) {
                assertTrue(annotations["destructiveHint"]!!.jsonPrimitive.boolean, name)
            }
            assertEquals(name.startsWith("get_") || name.startsWith("list_") || name.startsWith("find_"),
                annotations["readOnlyHint"]!!.jsonPrimitive.boolean && !name.startsWith("listen") && !name.startsWith("view") && name != "create_media_link", name)
        }
    }

    @Test
    fun `tracks klassifizieren, auch mehrere auf einmal`() = api { api ->
        val a = api.scanned("Gibi/a.mp3")
        val b = api.scanned("Gibi/b.mp3")
        api.call("set_triggers", """{"itemIds":[$a,$b],"levels":{"Whispering":8,"Tapping":3}}""")
        // Nicht genannte bleiben, 0 entfernt, Groß/klein ist egal.
        api.call("set_triggers", """{"itemIds":[$a],"levels":{"whispering":0,"Rain":10}}""")
        assertEquals(mapOf("Rain" to 10, "Tapping" to 3), api.item(a).levels)
        assertEquals(mapOf("Whispering" to 8, "Tapping" to 3), api.item(b).levels)

        api.call("update_item", """{"itemId":$a,"title":"Regen","description":"Regen auf Blech, ohne Stimme"}""")
        assertEquals("Regen auf Blech, ohne Stimme", api.item(a).description)
        assertEquals("Regen auf Blech, ohne Stimme", Sidecars.read(media.resolve("Gibi/a.mp3"))!!.description)

        api.call("move_items", """{"itemIds":[$a],"folder":"Regen"}""")
        assertTrue(media.resolve("Regen/a.mp3").exists())
        assertTrue("1 von 2 erledigt" in api.fails("set_triggers", """{"itemIds":[$a,999],"levels":{"Rain":4}}"""))
        assertEquals(4, api.item(a).levels["Rain"])

        assertTrue("Unbekannte Parameter" in api.fails("update_item", """{"itemId":$a,"titel":"x"}"""))
        assertTrue("Es fehlt" in api.fails("get_item"))
        assertTrue("levels" in api.fails("set_triggers", """{"itemIds":[$a],"levels":{"Rain":11}}"""))
        assertTrue("Ungültiger Ordner" in api.fails("move_items", """{"itemIds":[$a],"folder":"../raus"}"""))

        api.call("delete_item", """{"itemId":$a}""")
        assertFalse(media.resolve("Regen/a.mp3").exists())
    }

    @Test
    fun `gleichzeitige trigger-aenderungen gehen nicht verloren`() = api { api ->
        val id = api.scanned("a.mp3")
        val names = listOf("Rain", "Tapping", "Whispering", "Kisses", "Water", "Brushing")
        coroutineScope {
            names.forEach { launch { api.call("set_triggers", """{"itemIds":[$id],"levels":{"$it":4}}""") } }
            launch { api.scanner.scan() }
        }
        assertEquals(names.toSet(), api.item(id).levels.keys)
        assertEquals(names.toSet(), Sidecars.read(media.resolve("a.mp3"))!!.levels!!.keys)
        // Schreibweise des Katalogs; der Hinweis auf Tippfehler kommt auch, wenn einzelne IDs scheitern.
        api.call("set_triggers", """{"itemIds":[$id],"levels":{" tapping ":2}}""")
        assertEquals(2, api.item(id).levels["Tapping"])
        assertTrue("Wispering" in api.fails("set_triggers", """{"itemIds":[$id,999],"levels":{"Wispering":4}}"""))
    }

    @Test
    fun `unbewertete tracks finden`() = api { api ->
        val automatic = api.scanned("Rain.mp3")
        val confirmed = api.scanned("Rain b.mp3")
        assertEquals(mapOf("Rain" to 5), api.item(automatic).levels)
        // Auch wer nichts ändert, bestätigt damit; das übersteht den Verlust der Datenbank.
        api.call("set_triggers", """{"itemIds":[$confirmed],"levels":{}}""")
        items.delete(confirmed)
        api.scanner.scan()
        val page = ApiJson.decodeFromString<de.axelcypher.asmr.api.ItemPage>(api.call("list_items", """{"unrated":true}"""))
        assertEquals(listOf(automatic), page.items.map { it.id })
        api.call("update_item", """{"itemId":$automatic,"title":"nur der Titel"}""")
        assertFalse(api.item(automatic).isRated)
        assertTrue("TITLE" in api.fails("list_items", """{"sort":"foo"}"""))
    }

    @Test
    fun `falscher ordner aendert nichts`() = api { api ->
        val id = api.scanned("a.mp3")
        assertTrue("Ungültiger Ordner" in api.fails("update_item", """{"itemId":$id,"title":"neu","folder":"../x"}"""))
        assertEquals("a", api.item(id).title)
        assertTrue("Ordner nicht gefunden" in api.fails("set_folder_access", """{"path":"Nix"}"""))
        file("Da/b.mp3")
        assertTrue("Benutzer nicht gefunden" in api.fails("set_folder_access", """{"path":"Da","userIds":[55]}"""))
        assertEquals("Da sehen jetzt nur noch: Admins.", api.call("set_folder_access", """{"path":"Da"}"""))
        // Andere Schreibweisen treffen denselben Ordner.
        val guest = users.create("gast", "zehn-zeichen-lang", isAdmin = false)
        listOf("Da/", "Da\\\\", "//Da").forEach {
            api.call("remove_folder_access", """{"path":"Da"}""")
            api.call("set_folder_access", """{"path":"$it"}""")
            assertEquals(listOf("Da"), FolderAccessStore(db).viewer(guest).hiddenFolders, it)
        }
        assertTrue("Keine Regel" in api.fails("remove_folder_access", """{"path":"Dax"}"""))
    }

    @Test
    fun `beschreibung ueberlebt den verlust der datenbank`() = api { api ->
        val id = api.scanned("a.mp3")
        api.call("update_item", """{"itemId":$id,"description":"Flüstern"}""")
        items.delete(id)
        api.scanner.scan()
        assertEquals("Flüstern", api.item(items.idByAudioPath("a.mp3")!!).description)
    }

    @Test
    fun `teile ueberspringen, ohne die datei zu aendern`() = api { api ->
        val id = api.scanned("a.mp3") // 120 s
        val other = api.scanned("b.mp3")
        fun set(vararg skips: Pair<Number, Number>) =
            """{"itemId":$id,"skips":[${skips.joinToString { (a, b) -> """{"startSeconds":$a,"endSeconds":$b}""" }}]}"""

        // Sortiert, zusammengelegt und auf das Ende begrenzt.
        api.call("set_item_skips", set(100 to 500, 0.2 to 12.5, 12 to 20))
        val skips = listOf(SkipDto(0.0, 20.0), SkipDto(100.0, 120.0))
        assertEquals(skips, api.item(id).skips)
        assertEquals(120.0, api.item(id).durationSeconds)
        assertEquals(80.0, api.item(id).playedSeconds)
        assertEquals("x", media.resolve("a.mp3").readText())
        assertTrue("\"total\":1" in api.call("list_items", """{"maxDuration":80}"""))

        // Andere Änderungen lassen die Marker stehen.
        api.call("update_item", """{"itemId":$id,"title":"Neu"}""")
        assertEquals(skips, api.item(id).skips)

        listOf(set(5 to 5), set(130 to 140), set(-1 to 5), set(0 to 120), set(*Array(101) { it to it + 1 })).forEach {
            api.fails("set_item_skips", it)
        }
        assertTrue("startSeconds" in api.fails("set_item_skips", """{"itemId":$id,"skips":[{"startSeconds":1}]}"""))
        assertEquals(skips, api.item(id).skips)

        val guest = users.createSession(users.create("gast", "zehn-zeichen-lang", isAdmin = false).id)
        assertEquals("Nur für Admins", api.fails("set_item_skips", set(), guest))
        assertEquals("Nur für Admins", api.fails("find_pauses", """{"itemId":$id}""", guest))
        // Der Player fragt vor dem Abspielen; Unbekanntes und Gesperrtes fehlt.
        val answer = api.http.get("/api/items/skips?ids=$id,$other,999,x") { bearerAuth(guest) }.bodyAsText()
        assertEquals(mapOf(id to skips, other to emptyList()), ApiJson.decodeFromString<SkipsDto>(answer).skips)
        FolderAccessStore(db).set(de.axelcypher.asmr.api.FolderAccessDto("Geheim", listOf("vip")))
        val secret = api.scanned("Geheim/c.mp3")
        val hidden = api.http.get("/api/items/skips?ids=$secret") { bearerAuth(guest) }.bodyAsText()
        assertEquals(emptyMap(), ApiJson.decodeFromString<SkipsDto>(hidden).skips)

        // Die Metadaten-Datei trägt sie über einen Datenbankverlust, und Änderungen daran kommen an.
        items.delete(id)
        api.scanner.scan()
        val again = items.idByAudioPath("a.mp3")!!
        assertEquals(skips, api.item(again).skips)
        assertEquals(0, api.scanner.scan().updated)
        val sidecar = Sidecars.pathFor(media.resolve("a.mp3"))
        sidecar.writeText("""{"title":"Neu","skips":[{"startSeconds":1,"endSeconds":2}]}""")
        api.scanner.scan()
        assertEquals(listOf(SkipDto(1.0, 2.0)), api.item(again).skips)
        api.call("set_item_skips", """{"itemId":$again,"skips":[]}""")
        assertEquals(emptyList(), api.item(again).skips)
        assertFalse("skips" in sidecar.readText())
    }

    @Test
    fun `pausen vorschlagen`() = api { api ->
        val id = api.scanned("a.mp3")
        val found = ApiJson.decodeFromString<List<SkipDto>>(api.call("find_pauses", """{"itemId":$id,"minSeconds":7}"""))
        assertEquals(listOf(SkipDto(10.0, 17.0), SkipDto(115.0, 120.0)), found)
        assertTrue("minSeconds" in api.fails("find_pauses", """{"itemId":$id,"minSeconds":0}"""))
        assertTrue("thresholdDb" in api.fails("find_pauses", """{"itemId":$id,"thresholdDb":5}"""))
        assertEquals(emptyList(), api.item(id).skips)
    }

    @Test
    fun `verwaltung wie in der weboberflaeche`() = api { api ->
        val id = api.scanned("Gibi/a.mp3")
        val category = ApiJson.parseToJsonElement(
            api.call("create_category", """{"name":"Schlaf","icon":"moon","color":"#112233"}"""),
        ).jsonObject["id"]!!.jsonPrimitive.content
        api.call("update_category", """{"categoryId":$category,"name":"Einschlafen"}""")
        api.call("set_category_items", """{"categoryId":$category,"itemIds":[$id],"member":true}""")
        api.call("set_category_folder", """{"categoryId":$category,"path":"Gibi","member":true}""")
        val image = Base64.getEncoder().encodeToString(PNG)
        api.call("set_category_image", """{"categoryId":$category,"imageBase64":"$image"}""")
        val detail = api.call("get_category", """{"categoryId":$category}""")
        assertTrue("Einschlafen" in detail && "#112233" in detail && "Gibi" in detail && "[$id]" in detail, detail)
        val picture = api.raw("get_image", """{"kind":"category","key":"$category"}""")["content"]!!.jsonArray[0].jsonObject
        assertEquals("image", picture["type"]!!.jsonPrimitive.content)

        // Namen mit Sonderzeichen landen richtig in der Adresse.
        api.call("set_creator_links", """{"name":"Ä/B & C?","links":["https://www.patreon.com/x"]}""")
        assertTrue("Patreon" in api.call("get_creator", """{"name":"Ä/B & C?"}"""))
        api.call("set_creator_avatar", """{"name":"Gibi","imageBase64":"$image"}""")

        api.call("set_folder_access", """{"path":"Gibi","groups":["familie"]}""")
        assertTrue("familie" in api.call("get_access"))
        api.call("remove_folder_access", """{"path":"Gibi"}""")

        val group = ApiJson.parseToJsonElement(api.call("create_trigger_group", """{"name":"Neu"}""")).jsonObject["id"]!!.jsonPrimitive.content
        val trigger = ApiJson.parseToJsonElement(
            api.call("create_trigger", """{"groupId":$group,"name":"Kratzen"}"""),
        ).jsonObject["id"]!!.jsonPrimitive.content
        api.call("set_triggers", """{"itemIds":[$id],"levels":{"Kratzen":6}}""")
        api.call("update_trigger", """{"triggerId":$trigger,"name":"Kratzgeräusche"}""")
        assertEquals(mapOf("Kratzgeräusche" to 6), api.item(id).levels)
        api.call("delete_trigger", """{"triggerId":$trigger,"purge":true}""")
        assertTrue(api.item(id).levels.isEmpty())

        val playlist = ApiJson.parseToJsonElement(
            api.call("create_playlist", """{"name":"Nacht","shared":true}"""),
        ).jsonObject["playlist"]!!.jsonObject["id"]!!.jsonPrimitive.content
        api.call("update_user", """{"userId":${users.byUsername("agent")!!.id},"isCurator":true}""")
        assertTrue("familie" in api.call("set_playlist_access", """{"playlistId":$playlist,"groups":["familie"]}"""))
        assertTrue("familie" in api.call("get_playlist", """{"playlistId":$playlist}"""))
        api.call("remove_playlist_access", """{"playlistId":$playlist}""")
        assertFalse("familie" in api.call("list_playlists"))
        api.call("create_user", """{"username":"gast","password":"zehn-zeichen-lang"}""")
        assertTrue("mindestens 10" in api.fails("create_user", """{"username":"x","password":"kurz"}"""))
    }

    @Test
    fun `ohne admin-rechte bleibt es beim lesen`() = api { api ->
        val id = api.scanned("Geheim/a.mp3")
        FolderAccessStore(db).set(de.axelcypher.asmr.api.FolderAccessDto("Geheim", listOf("vip")))
        val token = users.createSession(users.create("gast", "zehn-zeichen-lang", isAdmin = false).id)
        assertEquals("Nur für Admins", api.fails("delete_item", """{"itemId":$id}""", token))
        val image = """{"name":"x","image":{"download_url":"http://127.0.0.1/x","file_id":"1"}}"""
        assertEquals("Nur für Admins", api.fails("set_creator_avatar", image, token))
        assertEquals("Nur für Admins", api.fails("create_upload_link", """{"fileName":"a.mp3"}""", token))
        listOf("get_item", "listen_item", "create_media_link").forEach {
            assertEquals("Nicht gefunden", api.fails(it, """{"itemId":$id}""", token))
        }
    }

    @Test
    fun `importe einreihen`() = api { api ->
        val text = api.call("import_urls", """{"urls":["https://example.com/a","file:///etc/passwd"]}""")
        assertTrue("QUEUED" in text && "FEHLER bei file:///etc/passwd" in text, text)
        assertEquals(ImportStatus.QUEUED, imports.recent().single().status)
        api.call("import_urls", """{"urls":["https://patreon.com/posts/rain-5?utm=x"]}""")
        assertTrue(imports.recent().any { it.url == "https://www.patreon.com/posts/5" })
    }

    @Test
    fun `anhoeren, bilder und links`() = api { api ->
        val audio = api.scanned("a.mp3")
        val video = api.scanned("v.mp4")
        val content = api.raw("listen_item", """{"itemId":$audio,"startSeconds":30,"durationSeconds":60}""")["content"]!!.jsonArray
        val clip = content[1].jsonObject
        assertEquals("audio", clip["type"]!!.jsonPrimitive.content)
        assertEquals("ton 30.0 60.0", Base64.getDecoder().decode(clip["data"]!!.jsonPrimitive.content).decodeToString())
        assertTrue("Kein Ton" in api.fails("listen_item", """{"itemId":$audio,"startSeconds":5000}"""))
        // Einen Schnitt anhören, direkt oder über einen Link.
        api.call("set_item_skips", """{"itemId":$audio,"skips":[{"startSeconds":40,"endSeconds":50}]}""")
        val cut = api.raw("listen_item", """{"itemId":$audio,"startSeconds":37,"durationSeconds":6,"applySkips":true}""")["content"]!!.jsonArray[1]
        assertEquals("ton 37.0 6.0 ohne 40.0-50.0", Base64.getDecoder().decode(cut.jsonObject["data"]!!.jsonPrimitive.content).decodeToString())
        val cutLink = ApiJson.decodeFromString<LinkDto>(api.call("create_media_link", """{"itemId":$audio,"applySkips":true}""")).url
        assertEquals("ton 0.0 180.0 ohne 40.0-50.0", api.http.get(cutLink.removePrefix("https://asmr.example")).bodyAsText())
        assertTrue("600" in api.fails("listen_item", """{"itemId":$audio,"durationSeconds":601}"""))
        assertEquals(4, api.raw("view_item_frames", """{"itemId":$video,"atSeconds":[1,2]}""")["content"]!!.jsonArray.size)
        assertTrue("Kein Bild" in api.fails("view_item_frames", """{"itemId":$audio,"atSeconds":[1]}"""))

        val link = ApiJson.decodeFromString<LinkDto>(api.call("create_media_link", """{"itemId":$audio}""")).url
        assertTrue(link.startsWith("https://asmr.example/api/links/"))
        val part = api.http.get(link.removePrefix("https://asmr.example")) { header(HttpHeaders.Range, "bytes=0-0") }
        assertEquals(HttpStatusCode.PartialContent, part.status)
        assertContentEquals("x".toByteArray(), part.bodyAsBytes())
        assertEquals(HttpStatusCode.NotFound, api.http.get("/api/links/geraten").status)
    }

    private fun ffmpeg(vararg arguments: String) =
        ProcessBuilder("ffmpeg", "-v", "error", "-y", *arguments).redirectErrorStream(true).start().waitFor() == 0

    @Test
    fun `browser bekommt mp3 mit variabler bitrate spulbar`() {
        assumeTrue(runCatching { ffmpeg("-version") }.getOrDefault(false))
        api(extractor = FfmpegExtractor()) { api ->
            val tone = arrayOf("-f", "lavfi", "-i", "sine=duration=5")
            assertTrue(ffmpeg(*tone, "-q:a", "2", media.resolve("variabel.mp3").toString()))
            assertTrue(ffmpeg(*tone, "-b:a", "96k", media.resolve("fest.mp3").toString()))
            api.scanner.scan()
            val (variable, fixed) = listOf("variabel.mp3", "fest.mp3").map { items.idByAudioPath(it)!! }
            suspend fun audio(id: Long, token: String = KEY) = api.http.get("/api/items/$id/audio?seekable=true") { bearerAuth(token) }
            repeat(2) { assertEquals("ftyp", String(audio(variable).bodyAsBytes(), 4, 4)) }
            assertContentEquals(media.resolve("fest.mp3").readBytes(), audio(fixed).bodyAsBytes())
            val original = api.http.get("/api/items/$variable/audio") { bearerAuth(KEY) }.bodyAsBytes()
            assertContentEquals(media.resolve("variabel.mp3").readBytes(), original)
            val guest = users.createSession(users.create("gast", "zehn-zeichen-lang", isAdmin = false).id)
            assertEquals(HttpStatusCode.Forbidden, audio(variable, guest).status)
        }
    }

    /** Ein 40x80 großes Bild (rot oben links, sonst blau), so abgelegt, wie es eine Kamera mit dieser EXIF-Drehung speichert. */
    private fun turnedPhoto(orientation: Int): ByteArray {
        val (width, height) = if (orientation > 4) 80 to 40 else 40 to 80
        val stored = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 40) for (y in 0 until 80) {
            // Zeile 0 und Spalte 0 der gespeicherten Datei liegen laut EXIF an diesen Seiten des Bildes.
            val (column, row) = when (orientation) {
                1 -> x to y
                2 -> 39 - x to y
                3 -> 39 - x to 79 - y
                4 -> x to 79 - y
                5 -> y to x
                6 -> y to 39 - x
                7 -> 79 - y to 39 - x
                else -> 79 - y to x
            }
            stored.setRGB(column, row, if (x < 20 && y < 40) 0xFF0000 else 0x0000FF)
        }
        val jpeg = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(stored, "jpg", it) }.toByteArray()
        val exif = "FFE1002245786966000049492A000800000001001201030001000000${"%02X".format(orientation)}00000000000000"
        return jpeg.copyOf(2) + java.util.HexFormat.of().parseHex(exif) + jpeg.drop(2)
    }

    @Test
    fun `cover eines tracks setzen und entfernen`() = api(
        chatFiles = { address, _ -> if (address == "https://bilder.example/a.png") PNG else throw ToolException("Datei nicht abrufbar") },
    ) { api ->
        suspend fun coverStatus(id: Long) = api.http.get("/api/items/$id/cover") { bearerAuth(KEY) }.status
        suspend fun imageVersion() = ApiJson.decodeFromString<HomeDto>(api.http.get("/api/home") { bearerAuth(KEY) }.bodyAsText()).imageVersion
        val id = api.scanned("Gibi/regen.mp3")
        assertFalse(api.item(id).hasCover)
        val before = imageVersion()

        assertTrue("\"hasCover\":true" in api.call("set_item_cover", """{"itemId":$id,"imageUrl":"https://bilder.example/a.png"}"""))
        assertTrue(imageVersion() > before)
        assertTrue(api.item(id).hasOwnCover)
        assertEquals(HttpStatusCode.OK, coverStatus(id))
        assertEquals(listOf("regen.jpg", "regen.mp3"), media.resolve("Gibi").listDirectoryEntries().map { it.fileName.toString() }.sorted())

        // Ein Bild anderen Formats wird ersetzt, das Bild des Ordners bleibt.
        file("Gibi/regen.png")
        file("Gibi/cover.jpg")
        api.call("set_item_cover", """{"itemId":$id,"imageBase64":"${Base64.getEncoder().encodeToString(PNG)}"}""")
        assertFalse(media.resolve("Gibi/regen.png").exists())
        api.scanner.scan()
        assertEquals("Gibi/regen.jpg", items.record(id)!!.coverPath)
        api.call("remove_item_cover", """{"itemId":$id}""")
        assertEquals("Gibi/cover.jpg", items.record(id)!!.coverPath)
        assertEquals(true to false, api.item(id).run { hasCover to hasOwnCover })
        assertFalse(media.resolve("Gibi/regen.jpg").exists())

        // Unlesbares lässt das vorhandene Bild in Ruhe.
        api.call("set_item_cover", """{"itemId":$id,"imageUrl":"https://bilder.example/a.png"}""")
        val stored = media.resolve("Gibi/regen.jpg").readBytes()
        assertTrue("Kein lesbares Bild" in api.fails("set_item_cover", """{"itemId":$id,"imageBase64":"eHh4"}"""))
        assertTrue("Genau eines" in api.fails("set_item_cover", """{"itemId":$id}"""))
        assertTrue("Genau eines" in api.fails("set_item_cover", """{"itemId":$id,"imageBase64":"eHh4","atSeconds":1}"""))
        assertTrue("Kein Bild" in api.fails("set_item_cover", """{"itemId":$id,"atSeconds":1}"""))
        assertContentEquals(stored, media.resolve("Gibi/regen.jpg").readBytes())

        // Jede EXIF-Drehung zeigt am Ende dasselbe Bild: rot oben links, sonst blau.
        for (orientation in 1..8) {
            api.call("set_item_cover", """{"itemId":$id,"imageBase64":"${Base64.getEncoder().encodeToString(turnedPhoto(orientation))}"}""")
            val upright = javax.imageio.ImageIO.read(media.resolve("Gibi/regen.jpg").toFile())
            assertEquals(40 to 80, upright.width to upright.height, "Drehung $orientation")
            val red = listOf(10 to 20, 30 to 20, 10 to 60, 30 to 60).map { (x, y) -> java.awt.Color(upright.getRGB(x, y)).red > 128 }
            assertEquals(listOf(true, false, false, false), red, "Drehung $orientation")
        }

        val video = api.scanned("film.mp4")
        api.call("set_item_cover", """{"itemId":$video,"atSeconds":1}""")
        assertEquals("film.jpg", items.record(video)!!.coverPath)

        // Das Bild würde für mehrere Tracks gelten.
        val twin = api.scanned("Gibi/regen.wav")
        assertTrue("zweite Datei" in api.fails("set_item_cover", """{"itemId":$twin,"imageUrl":"https://bilder.example/a.png"}"""))
        val cover = api.scanned("B/cover.mp3")
        assertTrue("ganzen Ordner" in api.fails("set_item_cover", """{"itemId":$cover,"imageUrl":"https://bilder.example/a.png"}"""))

        // Von Hand auf dem NAS geändert: ersetztes Bild, umbenannte Datei.
        api.scanner.scan()
        val seen = imageVersion()
        api.scanner.scan()
        assertEquals(seen, imageVersion())
        media.resolve("film.jpg").toFile().setLastModified(1_000_000)
        api.scanner.scan()
        assertTrue(imageVersion() > seen)
        val renamed = api.scanned("C/alt.mp3")
        Files.move(media.resolve("C/alt.mp3"), media.resolve("C/neu.mp3"))
        assertTrue("erst scannen" in api.fails("set_item_cover", """{"itemId":$renamed,"imageUrl":"https://bilder.example/a.png"}"""))

        val guest = users.createSession(users.create("gast", "zehn-zeichen-lang", isAdmin = false).id)
        listOf("""{"itemId":$video,"atSeconds":1}""", """{"itemId":$video,"imageUrl":"https://bilder.example/a.png"}""").forEach {
            assertEquals("Nur für Admins", api.fails("set_item_cover", it, guest))
        }
        assertEquals("Nur für Admins", api.fails("remove_item_cover", """{"itemId":$video}""", guest))
    }

    @Test
    fun `clips hochladen`() = api(maxUploadBytes = 20) { api ->
        val data = Base64.getEncoder().encodeToString("inhalt".toByteArray())
        val item = ApiJson.decodeFromString<ItemDto>(
            api.call("upload_clip", """{"fileName":"../../boese/re:gen.mp3","creator":"@Gibi","title":"Regen","levels":{"Rain":7},"dataBase64":"$data"}"""),
        )
        assertEquals(listOf("Regen", "@Gibi", "_@Gibi", mapOf("Rain" to 7)), listOf(item.title, item.creator, item.folder, item.levels))
        assertEquals("inhalt", media.resolve("_@Gibi/re_gen.mp3").readText())
        // Auch ein Scan danach legt nichts doppelt an und löscht nichts.
        assertEquals(listOf(0, 0), api.scanner.scan().let { listOf(it.added, it.removed) })

        assertTrue("gibt es schon" in api.fails("upload_clip", """{"fileName":"re:gen.mp3","creator":"@Gibi","dataBase64":"$data"}"""))
        assertEquals("inhalt", media.resolve("_@Gibi/re_gen.mp3").readText())
        assertTrue("Dateityp" in api.fails("upload_clip", """{"fileName":"a.exe","dataBase64":"$data"}"""))
        assertTrue("zu groß" in api.fails("upload_clip", """{"fileName":"a.mp3","dataBase64":"${Base64.getEncoder().encodeToString(ByteArray(21))}"}"""))
    }

    @Test
    fun `upload in teilen ueber einen link`() = api { api ->
        val path = ApiJson.decodeFromString<LinkDto>(api.call("create_upload_link", """{"fileName":"lang.mp3"}""")).url
            .removePrefix("https://asmr.example")
        assertTrue("\"receivedBytes\":3" in api.http.put("$path?offset=0&complete=false") { setBody("abc") }.bodyAsText())
        assertEquals(HttpStatusCode.Conflict, api.http.put("$path?offset=2") { setBody("x") }.status)
        assertEquals(HttpStatusCode.Created, api.http.put("$path?offset=3") { setBody("def") }.status)
        assertEquals("abcdef", media.resolve("Uploads/lang.mp3").readText())
        // Ging die Antwort verloren, liefert die Wiederholung denselben Track.
        assertEquals("lang", ApiJson.decodeFromString<ItemDto>(api.http.put("$path?offset=3") { setBody("def") }.bodyAsText()).title)
        assertEquals(1, items.audioPaths().size)
        assertTrue(uploads.listDirectoryEntries().isEmpty())
    }

    @Test
    fun `upload uebernimmt nichts von gleichnamigen dateien`() = api { api ->
        val id = api.scanned("S/rain.mp3")
        file("S/bild.jpg")
        listOf("rain.wav", "Rain.mp3", "bild.mp3").forEach {
            assertTrue("gibt es schon" in api.fails("create_upload_link", """{"fileName":"$it","folder":"S"}"""), it)
        }
        assertTrue("dort liegt eine Datei" in api.fails("create_upload_link", """{"fileName":"x.mp3","folder":"S/rain.mp3"}"""))
        assertTrue("Ungültiger Ordner" in api.fails("create_upload_link", """{"fileName":"x.mp3","folder":"a\u0000b"}"""))
        assertTrue("sourceUrl" in api.fails("create_upload_link", """{"fileName":"x.mp3","sourceUrl":"javascript:alert(1)"}"""))
        assertEquals("rain", api.item(id).title)

        // Die Datei kam erst nach dem Ausstellen dazu: sie bleibt, der Upload ist weg.
        val path = api.uploadPath("""{"fileName":"neu.mp3","folder":"S"}""")
        file("S/neu.mp3")
        assertEquals(HttpStatusCode.BadRequest, api.http.put(path) { setBody("anders") }.status)
        assertEquals("x", media.resolve("S/neu.mp3").readText())
        assertTrue(uploads.listDirectoryEntries().isEmpty())

        val long = "雨".repeat(110)
        val data = Base64.getEncoder().encodeToString("inhalt".toByteArray())
        val item = ApiJson.decodeFromString<ItemDto>(
            api.call("upload_clip", """{"fileName":"$long.mp3","description":"rain sounds","dataBase64":"$data"}"""),
        )
        assertEquals(listOf(null, mapOf("Rain" to 5), false), listOf(item.creator, item.levels, item.isRated))
    }

    @Test
    fun `trigger umbenennen waehrend eines scans`() = api { api ->
        val ids = (1..40).map { file("$it.mp3") }.let { api.scanner.scan(); items.audioPathsById().map { it.first } }
        api.call("set_triggers", """{"itemIds":$ids,"levels":{"Tapping":4}}""")
        val matrix = ApiJson.parseToJsonElement(api.http.get("/api/admin/triggers") { bearerAuth(KEY) }.bodyAsText()).toString()
        val id = Regex(""""id":(\d+),"name":"Tapping"""").find(matrix)!!.groupValues[1]
        coroutineScope {
            launch(kotlinx.coroutines.Dispatchers.IO) { repeat(5) { api.scanner.scan() } }
            launch { api.call("update_trigger", """{"triggerId":$id,"name":"Klopfen"}""") }
        }
        api.scanner.scan()
        ids.forEach { assertEquals(mapOf("Klopfen" to 4), api.item(it).levels) }
    }

    @Test
    fun `import ueberschreibt keinen vorhandenen clip`() = api { api ->
        val id = api.scanned("Chan/Rain [abc123].mp3")
        api.call("update_item", """{"itemId":$id,"title":"MEIN"}""")
        val download = Downloader { _, dir ->
            val info = SourceInfo("abc123", "youtube", "Rain", "Chan", 5.0, null, emptyList(), "https://example.com/a")
            Downloads(listOf(Download(dir.resolve("a.m4a").also { it.writeText("neu") }, null, info)))
        }
        val job = imports.create("https://example.com/a", users.byUsername("agent")!!.id)
        ImportWorker(imports, items, download, root.resolve("tmp"), media, Mutex()).process(job.id)
        assertEquals(id, imports.get(job.id)!!.itemId)
        assertEquals("MEIN", api.item(id).title)
        assertEquals("x", media.resolve("Chan/Rain [abc123].mp3").readText())
    }

    @Test
    fun `sperre bleibt, wenn nur ein track den ordner verlaesst`() = api { api ->
        api.scanned("Geheim/a.mp3")
        api.scanned("Geheim/b.mp3")
        api.call("set_folder_access", """{"path":"Geheim"}""")
        media.resolve("Offen").createDirectories()
        Files.move(media.resolve("Geheim/a.mp3"), media.resolve("Offen/a.mp3"))
        api.scanner.scan()
        assertEquals(listOf("Geheim"), FolderAccessStore(db).rules().map { it.path })
        Files.move(media.resolve("Geheim"), media.resolve("Privat"))
        api.scanner.scan()
        assertEquals(listOf("Privat"), FolderAccessStore(db).rules().map { it.path })
    }

    @Test
    fun `gescheiterte uploads belegen keinen platz`() = api { api ->
        // Eine Datei statt des Ordners, in den kopiert wird: der Upload kommt an, das Speichern scheitert.
        media.toFile().deleteRecursively()
        media.writeText("NAS weg")
        val data = Base64.getEncoder().encodeToString("inhalt".toByteArray())
        repeat(21) { api.fails("upload_clip", """{"fileName":"a.mp3","dataBase64":"$data"}""") }
        media.toFile().delete()
        media.createDirectories()
        val item = ApiJson.decodeFromString<ItemDto>(
            api.call("upload_clip", """{"fileName":"a.mp3","levels":{"whispering":7},"dataBase64":"$data"}"""),
        )
        assertEquals(mapOf("Whispering" to 7), item.levels)
        assertTrue("zu lang" in api.fails("create_folder", """{"path":"${"x".repeat(300)}"}"""))
    }

    @Test
    fun `verschieben laesst gleichnamige dateien in ruhe`() = api { api ->
        val mp3 = api.scanned("A/regen.mp3")
        val wav = api.scanned("B/regen.wav")
        api.call("update_item", """{"itemId":$mp3,"title":"MP3"}""")
        api.call("update_item", """{"itemId":$wav,"title":"WAV"}""")
        assertTrue("gibt es schon" in api.fails("move_items", """{"itemIds":[$wav],"folder":"A"}"""))
        assertEquals("MP3", Sidecars.read(media.resolve("A/regen.mp3"))!!.title)

        // Von Hand danebengelegt: die gemeinsame Metadaten-Datei bleibt beim Löschen des einen.
        val other = api.scanned("A/regen.wav")
        api.call("delete_item", """{"itemId":$other}""")
        assertEquals("MP3", Sidecars.read(media.resolve("A/regen.mp3"))!!.title)
    }

    @Test
    fun `fehler beim schreiben aendert nichts`() = api { api ->
        val id = api.scanned("a.mp3")
        media.resolve("a.asmr.json.tmp").createDirectories()
        assertTrue("Speichern" in api.fails("update_item", """{"itemId":$id,"title":"neu","levels":{"Rain":3}}"""))
        assertEquals(listOf("a", emptyMap<String, Int>(), false), api.item(id).let { listOf(it.title, it.levels, it.isRated) })
    }

    @Test
    fun `neu vergebene ids erben nichts`() = api { api ->
        api.scanned("Da/a.mp3")
        val bob = users.create("bob", "zehn-zeichen-lang", isAdmin = false)
        api.call("set_folder_access", """{"path":"Da","userIds":[${bob.id}]}""")
        api.call("delete_user", """{"userId":${bob.id}}""")
        val carol = users.create("carol", "zehn-zeichen-lang", isAdmin = false)
        assertEquals(bob.id, carol.id)
        assertEquals(listOf("Da"), FolderAccessStore(db).viewer(carol).hiddenFolders)

        val old = api.scanned("x.mp3")
        val link = ApiJson.decodeFromString<LinkDto>(api.call("create_media_link", """{"itemId":$old}""")).url.removePrefix("https://asmr.example")
        items.delete(old)
        delay(5)
        media.resolve("x.mp3").toFile().delete()
        // Ältere Versionen vergaben Nummern neu; auch dann darf der Link nicht weitergelten.
        db.tx { update("UPDATE last_item_id SET id = 0") }
        assertEquals(old, api.scanned("y.mp3"))
        assertEquals(HttpStatusCode.NotFound, api.http.get(link).status)

        users.delete(carol.id)
        users.delete(users.byUsername("agent")!!.id)
        users.create("dora", "zehn-zeichen-lang", isAdmin = false)
        assertEquals(HttpStatusCode.Unauthorized, api.rpc("{}").status)
    }

    @Test
    fun `links verlieren ihre rechte mit dem konto`() = api { api ->
        val id = api.scanned("Da/a.mp3")
        val guest = users.create("gast", "zehn-zeichen-lang", isAdmin = false)
        val session = users.createSession(guest.id)
        val link = ApiJson.decodeFromString<LinkDto>(api.raw("create_media_link", """{"itemId":$id}""", session).text()).url
            .removePrefix("https://asmr.example")
        assertEquals(HttpStatusCode.OK, api.http.get(link).status)
        api.call("set_folder_access", """{"path":"Da"}""")
        assertEquals(HttpStatusCode.NotFound, api.http.get(link).status)

        val admin = users.create("chef", "zehn-zeichen-lang", isAdmin = true)
        val upload = ApiJson.decodeFromString<LinkDto>(
            api.raw("create_upload_link", """{"fileName":"b.mp3"}""", users.createSession(admin.id)).text(),
        ).url.removePrefix("https://asmr.example")
        users.delete(admin.id)
        assertEquals(HttpStatusCode.NotFound, api.http.put(upload) { setBody("x") }.status)
    }

    @Test
    fun `links zeigen ohne oeffentliche adresse auf die der anfrage`() = api(publicUrl = null) { api ->
        val answer = api.http.post("/mcp") {
            bearerAuth(KEY)
            header(HttpHeaders.Host, "nas.example")
            header(HttpHeaders.XForwardedProto, "https")
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_upload_link","arguments":{"fileName":"a.mp3"}}}""")
        }.bodyAsText()
        assertTrue("https://nas.example/api/uploads/" in answer, answer)
    }

    /** Über einen echten Socket: der Testclient kann eine Verbindung nicht mittendrin verlieren. */
    @Test
    fun `abgebrochener upload wird kein track`() = api { api ->
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { asmrModule(api.services) }.start()
        try {
            val port = server.engine.resolvedConnectors().single().port
            val path = api.uploadPath("""{"fileName":"halb.mp3"}""")
            java.net.Socket("127.0.0.1", port).use {
                it.getOutputStream().write("PUT $path HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nhalb".toByteArray())
                it.getOutputStream().flush()
                delay(300)
            }
            withTimeout(5_000) { while (uploads.listDirectoryEntries().none { it.readText() == "halb" }) delay(20) }
            delay(300)
            assertTrue(items.audioPaths().isEmpty())
            // Derselbe Link gilt weiter, auch zum Fortsetzen.
            assertEquals(HttpStatusCode.Created, api.http.put("$path?offset=4") { setBody("ganz") }.status)
            assertEquals("halbganz", media.resolve("Uploads/halb.mp3").readText())
        } finally {
            server.stop(0, 0)
        }
    }

    @Test
    fun `dateien aus dem chat nur aus dem oeffentlichen netz`() {
        listOf("127.0.0.1", "10.0.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.1.2.3", "198.18.0.1", "255.255.255.255", "::1", "fd00::1", "64:ff9b::a00:1", "2002:a00:1::1").forEach {
            assertFalse(isPublic(InetAddress.getByName(it)), it)
        }
        listOf("8.8.8.8", "2606:4700::1111").forEach { assertTrue(isPublic(InetAddress.getByName(it)), it) }
        runBlocking {
            assertFailsWith<ToolException> { HttpChatFiles().fetch("https://127.0.0.1/x", 10) }
            assertFailsWith<ToolException> { HttpChatFiles().fetch("http://8.8.8.8/x", 10) }
        }
    }

    /** Mit echtem ffmpeg; läuft nur, wo es installiert ist. */
    @Test
    fun `echte medien`() {
        assumeTrue(runCatching { ffmpeg("-version") }.getOrDefault(false))
        val tone = arrayOf("-f", "lavfi", "-i", "sine=duration=5")
        val inputs = listOf("ton.mp3", "ton.m4a", "ton.ogg", "ton.flac", "ton.wav", "ton.mka").map { root.resolve(it) }
        inputs.forEach { assertTrue(ffmpeg(*tone, it.toString()), it.toString()) }
        val video = root.resolve("film.mp4")
        assertTrue(ffmpeg("-f", "lavfi", "-i", "testsrc=duration=5:size=320x240", *tone, "-shortest", video.toString()))

        val probe = FfmpegProbe()
        (inputs + listOf(video)).forEach { assertEquals(5.0, probe.probe(it)!!.durationSeconds!!, 0.2, it.toString()) }
        val playlist = root.resolve("getarnt.mp3").also { it.writeText("#EXTM3U\n#EXTINF:5,\n${inputs[0]}\n#EXT-X-ENDLIST\n") }
        assertNull(probe.probe(playlist))

        api(probe = probe, extractor = FfmpegExtractor()) { api ->
            val id = ApiJson.decodeFromString<ItemDto>(
                api.call("upload_clip", """{"fileName":"film.mp4","dataBase64":"${Base64.getEncoder().encodeToString(video.readBytes())}"}"""),
            ).id
            val heard = root.resolve("gehoert.mp3")
            val content = api.raw("listen_item", """{"itemId":$id,"startSeconds":0.0001,"durationSeconds":2}""")["content"] as JsonArray
            Files.write(heard, Base64.getDecoder().decode(content[1].jsonObject["data"]!!.jsonPrimitive.content))
            assertEquals(2.0, probe.probe(heard)!!.durationSeconds!!, 0.2)
            assertTrue("Kein Ton" in api.fails("listen_item", """{"itemId":$id,"startSeconds":60}"""))
            api.call("set_item_skips", """{"itemId":$id,"skips":[{"startSeconds":1.5,"endSeconds":3}]}""")
            val cut = api.raw("listen_item", """{"itemId":$id,"startSeconds":1,"applySkips":true}""")["content"] as JsonArray
            Files.write(heard, Base64.getDecoder().decode(cut[1].jsonObject["data"]!!.jsonPrimitive.content))
            assertEquals(2.5, probe.probe(heard)!!.durationSeconds!!, 0.2)
            api.call("view_item_frames", """{"itemId":$id,"atSeconds":[2]}""")
            assertTrue("Kein Bild" in api.fails("view_item_frames", """{"itemId":$id,"atSeconds":[60]}"""))
            val webp = root.resolve("bild.webp")
            if (ffmpeg("-f", "lavfi", "-i", "testsrc=size=1600x900", "-frames:v", "1", webp.toString())) {
                api.call("set_item_cover", """{"itemId":$id,"imageBase64":"${Base64.getEncoder().encodeToString(webp.readBytes())}"}""")
                val cover = javax.imageio.ImageIO.read(media.resolve(items.record(id)!!.coverPath!!).toFile())
                assertEquals(1280 to 720, cover.width to cover.height)
                assertTrue(ffmpeg("-f", "lavfi", "-i", "color=size=8000x8000", "-frames:v", "1", webp.toString()))
                val huge = """{"itemId":$id,"imageBase64":"${Base64.getEncoder().encodeToString(webp.readBytes())}"}"""
                assertTrue("Megapixel" in api.fails("set_item_cover", huge))
            }
            assertEquals("[]", api.call("find_pauses", """{"itemId":$id,"minSeconds":1}"""))
            val quiet = root.resolve("pause.m4a")
            assertTrue(ffmpeg("-f", "lavfi", "-i", "sine=duration=9,volume='if(between(t,2,4)+gt(t,7),0,1)':eval=frame", quiet.toString()))
            val pauses = FfmpegExtractor().pauses(quiet, 1.0, -45.0)!!
            assertEquals(listOf(2.0, 4.0, 7.0), listOf(pauses[0].startSeconds, pauses[0].endSeconds, pauses[1].startSeconds).map { Math.round(it).toDouble() })
            assertTrue(pauses[1].endSeconds > 8.9)
            val silentFilm = root.resolve("stumm.mp4")
            assertTrue(ffmpeg("-f", "lavfi", "-i", "testsrc=duration=1:size=320x240", silentFilm.toString()))
            assertNull(FfmpegExtractor().pauses(silentFilm, 1.0, -45.0))
            val fake = Base64.getEncoder().encodeToString("kein Ton".toByteArray())
            assertTrue("Keine lesbare" in api.fails("upload_clip", """{"fileName":"x.mp3","dataBase64":"$fake"}"""))
        }
    }
}

private fun JsonObject.text() = this["content"]!!.jsonArray
    .mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }.joinToString("\n")
