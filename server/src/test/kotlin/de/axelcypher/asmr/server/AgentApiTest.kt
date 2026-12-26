package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.LinkDto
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
import de.axelcypher.asmr.server.imports.Downloader
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.library.FfmpegExtractor
import de.axelcypher.asmr.server.library.FfmpegProbe
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.library.MediaExtractor
import de.axelcypher.asmr.server.library.MediaProbe
import de.axelcypher.asmr.server.library.Sidecars
import de.axelcypher.asmr.server.mcp.ToolException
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
    override suspend fun audioClip(file: Path, startSeconds: Double, durationSeconds: Double) =
        if (startSeconds > 1000) null else "ton $startSeconds $durationSeconds".toByteArray()

    override suspend fun frame(file: Path, atSeconds: Double) =
        if (file.toString().endsWith(".mp4")) "bild $atSeconds".toByteArray() else null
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

    private class Api(val http: HttpClient, val scanner: LibraryScanner, val token: String = KEY) {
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

        suspend fun item(id: Long): ItemDto = ApiJson.decodeFromString(call("get_item", """{"itemId":$id}"""))
    }

    private fun api(
        probe: MediaProbe = FakeProbe,
        extractor: MediaExtractor = FakeExtractor,
        maxUploadBytes: Long = 1024 * 1024,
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
            worker = ImportWorker(imports, items, Downloader { _, _ -> error("kein Download") }, root.resolve("tmp"), media, lock),
            sso = null, scanner = scanner, avatarFetcher = { _, _ -> }, mediaDir = media,
            coverDir = root.resolve("covers"), avatarDir = root.resolve("avatars"),
            extractor = extractor, publicUrl = "https://asmr.example", maxUploadBytes = maxUploadBytes,
            agent = AgentAccess(KEY, agent.id, users), selfClient = { self },
        )
        testApplication {
            application { asmrModule(services) }
            self = createClient { }
            block(Api(self, scanner))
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
    fun `protokoll und anmeldung`() = api { api ->
        assertEquals(HttpStatusCode.Unauthorized, api.rpc("{}", token = null).status)
        assertEquals(HttpStatusCode.Unauthorized, api.rpc("{}", token = "falsch").status)
        assertEquals(HttpStatusCode.MethodNotAllowed, api.http.get("/mcp") { bearerAuth(KEY) }.status)

        val init = api.result("initialize", """{"protocolVersion":"2025-06-18","capabilities":{}}""")["result"]!!.jsonObject
        assertEquals("2025-06-18", init["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Accepted, api.rpc("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").status)
        assertEquals(HttpStatusCode.BadRequest, api.rpc("kaputt").status)
        assertEquals(HttpStatusCode.BadRequest, api.rpc("[]").status)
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
            assertEquals(name.startsWith("get_") || name.startsWith("list_"),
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
    fun `beschreibung ueberlebt den verlust der datenbank`() = api { api ->
        val id = api.scanned("a.mp3")
        api.call("update_item", """{"itemId":$id,"description":"Flüstern"}""")
        items.delete(id)
        api.scanner.scan()
        assertEquals("Flüstern", api.item(items.idByAudioPath("a.mp3")!!).description)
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

        api.call("create_playlist", """{"name":"Nacht","shared":true}""")
        api.call("create_user", """{"username":"gast","password":"zehn-zeichen-lang"}""")
        assertTrue("mindestens 10" in api.fails("create_user", """{"username":"x","password":"kurz"}"""))
    }

    @Test
    fun `ohne admin-rechte bleibt es beim lesen`() = api { api ->
        val id = api.scanned("Geheim/a.mp3")
        FolderAccessStore(db).set(de.axelcypher.asmr.api.FolderAccessDto("Geheim", listOf("vip")))
        val token = users.createSession(users.create("gast", "zehn-zeichen-lang", isAdmin = false).id)
        assertEquals("Nur für Admins", api.fails("delete_item", """{"itemId":$id}""", token))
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
        assertEquals(HttpStatusCode.NotFound, api.http.put(path) { setBody("nochmal") }.status)
        assertTrue(uploads.listDirectoryEntries().isEmpty())
    }

    @Test
    fun `dateien aus dem chat nur aus dem oeffentlichen netz`() {
        listOf("127.0.0.1", "10.0.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "::1", "fd00::1").forEach {
            assertFalse(isPublic(InetAddress.getByName(it)), it)
        }
        assertTrue(isPublic(InetAddress.getByName("8.8.8.8")))
        runBlocking {
            assertFailsWith<ToolException> { HttpChatFiles().fetch("https://127.0.0.1/x", 10) }
            assertFailsWith<ToolException> { HttpChatFiles().fetch("http://8.8.8.8/x", 10) }
        }
    }

    /** Mit echtem ffmpeg; läuft nur, wo es installiert ist. */
    @Test
    fun `echte medien`() {
        fun ffmpeg(vararg arguments: String) =
            ProcessBuilder("ffmpeg", "-v", "error", "-y", *arguments).redirectErrorStream(true).start().waitFor() == 0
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
            val content = api.raw("listen_item", """{"itemId":$id,"startSeconds":1,"durationSeconds":2}""")["content"] as JsonArray
            Files.write(heard, Base64.getDecoder().decode(content[1].jsonObject["data"]!!.jsonPrimitive.content))
            assertEquals(2.0, probe.probe(heard)!!.durationSeconds!!, 0.2)
            assertTrue("Kein Ton" in api.fails("listen_item", """{"itemId":$id,"startSeconds":60}"""))
            api.call("view_item_frames", """{"itemId":$id,"atSeconds":[2]}""")
            assertTrue("Kein Bild" in api.fails("view_item_frames", """{"itemId":$id,"atSeconds":[60]}"""))
            val fake = Base64.getEncoder().encodeToString("kein Ton".toByteArray())
            assertTrue("Keine lesbare" in api.fails("upload_clip", """{"fileName":"x.mp3","dataBase64":"$fake"}"""))
        }
    }
}

private fun JsonObject.text() = this["content"]!!.jsonArray
    .mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }.joinToString("\n")
