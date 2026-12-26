package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.server.db.Database
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.SourceAccountStore
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.imports.DownloadException
import de.axelcypher.asmr.server.imports.Downloader
import de.axelcypher.asmr.server.imports.GalleryDlDownloader
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.imports.PostInventory
import de.axelcypher.asmr.server.imports.SourceDownloader
import de.axelcypher.asmr.server.imports.YtDlpDownloader
import de.axelcypher.asmr.server.library.LibraryException
import de.axelcypher.asmr.server.sources.HttpSessionCheck
import de.axelcypher.asmr.server.sources.SecretBox
import de.axelcypher.asmr.server.sources.SessionCheck
import de.axelcypher.asmr.server.sources.SessionState
import de.axelcypher.asmr.server.sources.SourceAccounts
import de.axelcypher.asmr.server.sources.SubscriptionPost
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Für Tests, die keine Anmeldungen brauchen. */
fun testSources(db: Database, check: SessionCheck = SessionCheck { _, _ -> SessionState.Valid("tester") }) =
    SourceAccounts(SourceAccountStore(db), SecretBox(ByteArray(32) { it.toByte() }), check)

class SourcesTest {
    private val root: Path = Files.createTempDirectory("asmr-sources")
    private val db = Database.open("jdbc:sqlite::memory:")
    private var state: SessionState = SessionState.Valid("tester")
    private val sources = testSources(db) { _, _ -> state }
    private val fansly = SourceProvider.FANSLY
    private val patreon = SourceProvider.PATREON

    @AfterTest
    fun cleanup() {
        db.close()
        root.toFile().deleteRecursively()
    }

    @Test
    fun `sitzung liegt verschluesselt in der datenbank`() = runBlocking {
        val status = sources.connect(fansly, "  geheimes-token ")
        assertEquals("tester", status.account)
        val stored = SourceAccountStore(db).get(fansly)!!.secret
        assertFalse("geheimes-token" in stored)
        assertEquals("geheimes-token", sources.session(fansly))
        // Unter anderem Namen oder mit anderem Schlüssel lässt sich der Wert nicht öffnen.
        assertNull(SecretBox(ByteArray(32) { it.toByte() }).open(stored, "PATREON"))
        assertNull(SecretBox(ByteArray(32)).open(stored, "FANSLY"))
        sources.disconnect(fansly)
        assertFalse(sources.status(fansly).connected)
        assertNull(sources.session(fansly))
    }

    @Test
    fun `abgelehnte und ungueltige sitzungen werden nicht gespeichert`() = runBlocking {
        for (bad in listOf("", "a b", "x\r\nHost: evil", "ä")) assertFailsWith<LibraryException> { sources.connect(fansly, bad) }
        state = SessionState.Rejected
        assertFailsWith<LibraryException> { sources.connect(patreon, "abc") }
        assertFalse(sources.isConnected(patreon))
        state = SessionState.Unknown
        assertNull(sources.connect(patreon, "a=1; session_id=abc123; b=2").account)
        assertEquals("abc123", sources.session(patreon))
    }

    @Test
    fun `schluesseldatei entsteht einmal und nur fuer den server lesbar`() {
        val file = root.resolve("key")
        val sealed = SecretBox.fromFile(file).seal("wert", "X")
        assertEquals("wert", SecretBox.fromFile(file).open(sealed, "X"))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `pruefung bei der seite`() = runBlocking {
        fun check(status: HttpStatusCode, body: String) = HttpSessionCheck(HttpClient(MockEngine { respond(body, status) }))
        assertEquals(
            SessionState.Valid("Tobi"),
            check(HttpStatusCode.OK, """{"data":{"id":"1","attributes":{"full_name":"Tobi"}}}""").check(patreon, "x"),
        )
        assertEquals(
            SessionState.Valid("tobi"),
            check(HttpStatusCode.OK, """{"success":true,"response":{"account":{"username":"tobi"}}}""").check(fansly, "x"),
        )
        assertEquals(SessionState.Rejected, check(HttpStatusCode.Unauthorized, "").check(fansly, "x"))
        assertEquals(SessionState.Unknown, check(HttpStatusCode.Forbidden, "<html>").check(patreon, "x"))
        assertEquals(SessionState.Unknown, check(HttpStatusCode.OK, "<html>").check(patreon, "x"))
    }

    @Test
    fun `adressen von beitraegen`() {
        assertEquals("123", SubscriptionPost.parse("https://www.patreon.com/posts/rain-sounds-123?utm=1")?.id)
        assertEquals("123", SubscriptionPost.parse("https://patreon.com/creator/posts/123")?.id)
        assertEquals("456", SubscriptionPost.parse("https://fansly.com/post/456")?.id)
        assertEquals("123", SubscriptionPost.parse("https://www.patreon.com/cw/creator/posts/rain-123")?.id)
        assertEquals("456", SubscriptionPost.parse("fansly.com/post/456")?.id)
        assertNull(SubscriptionPost.parse("https://fansly.com/creator/posts"))
        assertNull(SubscriptionPost.parse("https://evil.example/patreon.com/posts/1"))
        assertNull(SubscriptionPost.parse("https://patreon.com.evil.example/posts/1"))
    }

    // --- gallery-dl, ersetzt durch ein Skript, das dieselben Dateien ablegt -----------------------

    private val seen = root.resolve("stdin.json")

    private fun fake(script: String): Downloader {
        val file = root.resolve("fake-gallery-dl")
        file.writeText("#!/bin/bash\ncat > '$seen'\nprintf '%s\\n' \"\$@\" > '$seen.args'\nD=\$(sed -E 's/.*\"base-directory\":\"([^\"]+)\".*/\\1/' '$seen')\nPAGES=\$PWD\ncd \"\$D\"\n$script\n")
        file.toFile().setExecutable(true)
        val ytDlp = YtDlpDownloader("/bin/false")
        return SourceDownloader(GalleryDlDownloader(file.toString(), sources, ytDlp), ytDlp)
    }

    private fun tone(name: String) = "ffmpeg -v quiet -f lavfi -i sine=d=1 -c:a aac $name"
    private fun video(name: String) = "ffmpeg -v quiet -f lavfi -i testsrc=d=1:s=64x64 -f lavfi -i sine=d=1 -c:v mpeg4 -c:a aac $name"
    private fun json(name: String, body: String) = "echo '$body' > $name"
    /** Legt eine Antwort der Seite ab, wie gallery-dl es mit write-pages im Arbeitsordner tut. */
    private fun page(body: String) = "echo '$body' > \"\$PAGES/01_antwort.txt\""
    private fun work() = Files.createTempDirectory(root, "work")

    @Test
    fun `fansly beitrag mit mehreren clips`() = runBlocking {
        sources.connect(fansly, "geheimes-token")
        val downloader = fake(
            listOf(
                json("post.json", """{"id":"9","content":"\nTapping & Rain #asmr\nmehr","account":{"username":"u","displayName":"Mia"}}"""),
                video("001.mp4"), json("001.mp4.json", """{"file":{"id":"71","type":"video"},"num":1}"""),
                video("002.mp4"), json("002.mp4.json", """{"file":{"id":"72","type":"video"},"num":2}"""),
                page(FANSLY_PAGE.replace(""",{"accountMediaId":"5"},{"accountMediaId":"6"}""", "")),
            ).joinToString("\n"),
        )
        val items = ItemStore(db)
        val imports = ImportStore(db)
        val user = UserStore(db).create("tobias", "geheimes-passwort", isAdmin = true)
        val media = root.resolve("media").createDirectories()
        val worker = ImportWorker(imports, items, downloader, root.resolve("tmp"), media, Mutex())
        val job = imports.create("https://fansly.com/post/9", user.id)
        worker.process(job.id)

        val done = imports.get(job.id)!!
        assertEquals(ImportStatus.DONE, done.status)
        assertEquals("1 Clip fehlt: für dein Konto nicht freigeschaltet", done.error)
        assertTrue(media.resolve("Mia/Tapping & Rain #asmr – Teil 1 [9-1].m4a").exists())
        assertTrue(media.resolve("Mia/Tapping & Rain #asmr – Teil 2 [9-2].m4a").exists())
        assertTrue(media.resolve("Mia/Tapping & Rain #asmr – Teil 2 [9-2].jpg").exists())
        assertEquals(2, items.audioPathsById().size)

        // Die Sitzung geht nur über stdin an gallery-dl, nie über die Prozessliste.
        assertTrue("geheimes-token" in seen.readText())
        assertTrue("\"previews\":false" in seen.readText())
        assertFalse("geheimes-token" in Path.of("$seen.args").readText())

        // Noch einmal: keine Dubletten.
        worker.process(imports.create("https://fansly.com/post/9", user.id).id)
        assertEquals(2, items.audioPathsById().size)
    }

    @Test
    fun `patreon beitrag mit anhang und bild`() = runBlocking {
        sources.connect(patreon, "abc")
        val result = fake(
            listOf(
                json("post.json", """{"id":5,"title":"Rain","current_user_can_view":true,"content":"<p>Hallo<br>Welt &amp; mehr</p>","campaign":{"name":"Mia ASMR"},"creator":{"full_name":"Mia"},"tags":["asmr"]}"""),
                "ffmpeg -v quiet -f lavfi -i testsrc=d=1:s=64x64 -frames:v 1 001.png", json("001.png.json", """{"type":"image_large","num":1}"""),
                tone("002.m4a"), json("002.m4a.json", """{"type":"postfile","filename":"x","hash":"0123456789abcdef","num":2}"""),
                tone("003.m4a"), json("003.m4a.json", """{"type":"attachment","filename":"No Talking","hash":"fedcba9876543210","num":3}"""),
            ).joinToString("\n"),
        ).download("https://www.patreon.com/posts/rain-5", work())
        assertEquals(listOf("Rain", "Rain – No Talking"), result.clips.map { it.info.title })
        assertEquals(listOf("5-0123456789ab", "5-fedcba987654"), result.clips.map { it.info.id })
        assertEquals("Mia ASMR", result.clips[0].info.uploader)
        assertEquals("Hallo\nWelt & mehr", result.clips[0].info.description)
        assertTrue(result.clips.all { it.cover!!.exists() && it.info.durationSeconds!! > 0.5 })
        assertNull(result.note)
        assertTrue(sources.status(patreon).verified)
    }

    @Test
    fun `kein clip geht still verloren`() = runBlocking {
        sources.connect(patreon, "abc")
        fun old(i: Int) = """{"type":"attachment","filename":"a","hash":"","file":{"url":"https://www.patreon.com/file?h=5&i=$i"}}"""
        val result = fake(
            listOf(
                json("post.json", """{"id":5,"title":"Rain"}"""),
                tone("001.m4a"), json("001.m4a.json", old(1)),
                tone("002.m4a"), json("002.m4a.json", old(2)),
                tone("003.m4a"), json("003.m4a.json", old(2)),
                "ffmpeg -v quiet -f lavfi -i sine=d=1 -c:a pcm_s16le 004.avi", json("004.avi.json", old(4)),
                "echo kaputt > 005.mp3", json("005.mp3.json", old(5)),
                "ffmpeg -v quiet -f lavfi -i anullsrc=d=1 -t 1 -c:a aac 006.m4a", json("006.m4a.json", old(6)),
            ).joinToString("\n"),
        ).download("https://www.patreon.com/posts/5", work())
        assertEquals(4, result.clips.map { it.info.id }.distinct().size)
        assertEquals("1 Datei ist defekt oder in einem unbekannten Format. 1 Datei ohne Ton ausgelassen", result.note)
    }

    @Test
    fun `archive, fehlende alte anhaenge und links stehen im hinweis`() = runBlocking {
        sources.connect(patreon, "abc")
        val old = page("""{"data":{"type":"post","relationships":{"attachments":{"data":[{"id":"1"},{"id":"2"},{"id":"3"}]}}},"included":[
            {"type":"attachment","id":"1","attributes":{"name":"Teil1.m4a","url":"https://x/file?h=1&i=1"}},
            {"type":"attachment","id":"2","attributes":{"name":"Teil2.mp3","url":"https://x/file?h=1&i=2"}},
            {"type":"attachment","id":"3","attributes":{"name":"Full Set.zip","url":"https://x/file?h=1&i=3"}}]}""")
        val part = listOf(tone("001.m4a"), json("001.m4a.json", """{"type":"attachment","filename":"Teil1","file":{"url":"https://x/file?h=1&i=1"}}"""))
        val post = json("post.json", """{"id":5,"title":"Rain"}""")
        val result = fake((listOf(post, old) + part).joinToString("\n")).download("https://www.patreon.com/posts/5", work())
        assertEquals("1 Clip ließ sich nicht laden, bitte noch einmal importieren. Ein Archiv (z.B. ZIP) im Beitrag entpackt der Server nicht", result.note)

        val vague = fake((listOf(post) + part + "echo '[patreon][info] Writing x'; exit 4").joinToString("\n")).download("https://www.patreon.com/posts/5", work())
        assertEquals("Vielleicht unvollständig: Ein Teil des Beitrags war nicht abrufbar", vague.note)

        val linked = json("post.json", """{"id":5,"title":"Rain","embed":{"url":"https://drive.example/x?key=1"}}""")
        val note = fake((listOf(linked) + part).joinToString("\n")).download("https://www.patreon.com/posts/5", work()).note
        assertEquals("Der Beitrag verlinkt noch auf https://drive.example/x", note)

        // Der Link auf einen Shop ist kein Ersatz für die gescheiterte Datei.
        val shop = json("post.json", """{"id":5,"title":"Rain","embed":{"url":"https://shop.example/x"}}""")
        assertTrue("404" in failure("https://www.patreon.com/posts/5", "$shop\necho \"[downloader.http][warning] '404 Not Found' for 'https://x'\"; echo '[download][error] Failed to download 001.mp4'; exit 4"))
    }

    @Test
    fun `clips im text eines patreon beitrags`() = runBlocking {
        sources.connect(patreon, "abc")
        fun video(id: String) = """{"type":"content","file":{"media_id":""},"source_url":"ytdl:https://www.patreon.com/api/video/$id/video.m3u8"}"""
        val html = """<video src=\"https://www.patreon.com/api/video/11/video.m3u8\" x></video><audio src=\"https://www.patreon.com/api/media/12\"></audio>"""
        val result = fake(
            listOf(
                json("post.json", """{"id":5,"title":"Rain","content":"$html"}"""),
                tone("001.m4a"), json("001.m4a.json", """{"type":"postfile","file":{"media_id":"11","url":"https://stream.mux.com/x.m3u8"}}"""),
                tone("002.m4a"), json("002.m4a.json", video("11")),
                tone("003.m4a"), json("003.m4a.json", video("13")),
                "echo \"[tiptap][warning] Unsupported content type 'embed'\"",
            ).joinToString("\n"),
        ).download("https://www.patreon.com/posts/5", work())
        assertEquals(listOf("5-11", "5-13"), result.clips.map { it.info.id })
        assertEquals("1 Clip ließ sich nicht laden, bitte noch einmal importieren. Vielleicht fehlt etwas, der Beitrag enthält einen unbekannten Baustein (embed)", result.note)
    }

    @Test
    fun `oeffentlicher beitrag bestaetigt keine patreon sitzung`() = runBlocking {
        state = SessionState.Unknown
        sources.connect(patreon, "abc")
        suspend fun import(post: String) =
            fake(listOf(json("post.json", post), tone("001.m4a"), json("001.m4a.json", "{}")).joinToString("\n"))
                .download("https://www.patreon.com/posts/5", work())
        import("""{"id":5,"title":"Rain","min_cents_pledged_to_view":0}""")
        assertFalse(sources.status(patreon).verified)
        state = SessionState.Rejected
        import("""{"id":5,"title":"Rain"}""")
        assertTrue(sources.status(patreon).expired)
        import("""{"id":5,"title":"Rain","min_cents_pledged_to_view":500}""")
        assertFalse(sources.status(patreon).expired)
    }

    @Test
    fun `dateinamen bleiben kurz genug`() {
        assertEquals(60, ImportWorker.safeName("雨".repeat(110)).length)
        assertEquals("a".repeat(119), ImportWorker.safeName("a".repeat(119) + "🌧"))
    }

    @Test
    fun `gute clips bleiben, wenn einer scheitert`() = runBlocking {
        sources.connect(patreon, "abc")
        val result = fake(
            listOf(
                json("post.json", """{"id":5,"title":"Rain"}"""),
                tone("001.m4a"), json("001.m4a.json", """{"type":"attachment","filename":"a","hash":"0123456789abcdef"}"""),
                page("""{"data":{"type":"post","relationships":{"attachments_media":{"data":[{"id":"1"},{"id":"2"},{"id":"3"}]}}},
                    "included":[{"type":"media","id":"1","attributes":{"file_name":"a.mp3","download_url":"https://x/a"}},
                    {"type":"media","id":"2","attributes":{"file_name":"b.mp3","download_url":null}},
                    {"type":"media","id":"3","attributes":{"file_name":"bild.jpg","download_url":null}}]}"""),
                "echo '[download][error] Failed to download 002.mp4'; echo '[download][error] Failed to download 003.jpg'; exit 4",
            ).joinToString("\n"),
        ).download("https://www.patreon.com/posts/5", work())
        assertEquals(1, result.clips.size)
        assertEquals("2 Clips ließen sich nicht laden, bitte noch einmal importieren", result.note)
    }

    @Test
    fun `bestand eines fansly beitrags`() {
        val dir = work()
        dir.resolve("01.txt").writeText(FANSLY_PAGE)
        dir.resolve("02.txt").writeText("""{"response":[{"id":"6","media":{"id":"m6","mimetype":"audio/mp4","locations":[{"location":"https://cdn/x.m4a"}],"variants":[]}}]}""")
        dir.resolve("03.txt").writeText("kein json")
        val inventory = PostInventory.read(fansly, dir)
        assertEquals(listOf("1" to true, "2" to true, "3" to false, "6" to true), inventory.media.map { it.id to it.accessible })
        assertEquals("https://cdn/x.m4a", inventory.media.last().directUrl)
        assertNull(inventory.media[1].directUrl)
        assertEquals(1, inventory.unknown)
        assertEquals("1", inventory.mediaIdByFile["71"])
    }

    @Test
    fun `ungepruefte sitzung ersetzt keine funktionierende`() = runBlocking {
        sources.connect(patreon, "gut")
        state = SessionState.Unknown
        assertFailsWith<LibraryException> { sources.connect(patreon, "vielleicht") }
        assertEquals("gut", sources.session(patreon))
        sources.markExpired(patreon, "alt")
        assertFalse(sources.status(patreon).expired)
        sources.markExpired(patreon, "gut")
        assertFalse(sources.connect(patreon, "vielleicht").verified)
        sources.markWorking(patreon, "vielleicht")
        assertTrue(sources.status(patreon).verified)
    }

    @Test
    fun `nur admins importieren ueber eine anmeldung`() = runBlocking {
        val url = "https://www.patreon.com/posts/5"
        assertNull(sources.refusal(url, isAdmin = false))
        sources.connect(patreon, "abc")
        assertNull(sources.refusal(url, isAdmin = true))
        assertNull(sources.refusal("https://youtube.com/x", isAdmin = false))
        val imports = ImportStore(db)
        val guest = UserStore(db).create("gast", "geheimes-passwort", isAdmin = false)
        val worker = ImportWorker(imports, ItemStore(db), { _, _ -> error("darf nicht laden") }, root.resolve("tmp"), root, Mutex()) {
            sources.refusal(it.url, imports.requestedByAdmin(it.id))
        }
        val job = imports.create(url, guest.id)
        worker.process(job.id)
        assertEquals("Importe von Patreon darf nur ein Admin starten", imports.get(job.id)!!.error)
    }

    private fun failure(url: String, script: String) =
        assertFailsWith<DownloadException> { runBlocking { fake(script).download(url, work()) } }.message!!

    @Test
    fun `verstaendliche fehler`() {
        val fanslyPost = "https://fansly.com/post/9"
        val patreonPost = "https://www.patreon.com/posts/5"
        assertTrue("nicht verbunden" in failure(fanslyPost, "exit 0"))
        assertTrue("einzelne Beiträge" in failure("https://fansly.com/mia/posts", "exit 0"))

        runBlocking { sources.connect(fansly, "geheimes-token"); sources.connect(patreon, "abc") }
        val locked = json("post.json", """{"id":5,"current_user_can_view":false}""")
        assertTrue("keinen Zugriff" in failure(patreonPost, locked))
        state = SessionState.Rejected
        assertTrue("abgelaufen" in failure(patreonPost, locked))
        assertTrue(runBlocking { sources.status(patreon).expired })

        assertTrue("kennt diesen Beitrag nicht" in failure(fanslyPost, "exit 0"))
        assertTrue("weder Audio noch Video" in failure(fanslyPost, json("post.json", """{"id":"9"}""")))
        val silent = "ffmpeg -v quiet -f lavfi -i testsrc=d=1:s=64x64 -c:v mpeg4 001.mp4"
        assertTrue(
            "nur Videos ohne Ton" in failure(fanslyPost, listOf(json("post.json", """{"id":"9"}"""), silent, json("001.mp4.json", """{"num":1}""")).joinToString("\n")),
        )
        assertTrue("für einen Bot" in runBlocking {
            state = SessionState.Unknown
            sources.connect(patreon, "neu")
            failure(patreonPost, "echo \"[patreon][error] ChallengeError: Cloudflare challenge (403 Forbidden) for 'https://x'\"; exit 8")
        })
        val redacted = failure(fanslyPost, "echo \"[fansly][error] 500 for 'https://cdn/x.mp4?Policy=abc&Signature=s' geheimes-token\"; exit 4")
        assertEquals("500 for 'https://cdn/x.mp4?…' ***", redacted)
    }

    private companion object {
        /** Zwei freie Clips (einer davon als Stream), ein gesperrter, ein Bild, eine unbekannte und eine Tonspur. */
        const val FANSLY_PAGE = """{"response":{"posts":[{"id":"9","attachments":[{"contentType":2,"contentId":"b"},{"contentType":7,"contentId":"99"}]}],
            "accountMediaBundles":[{"id":"b","bundleContent":[{"accountMediaId":"1"},{"accountMediaId":"2"},{"accountMediaId":"3"},{"accountMediaId":"4"},{"accountMediaId":"5"},{"accountMediaId":"6"}]}],
            "accountMedia":[
            {"id":"1","media":{"id":"m1","mimetype":"video/mp4","locations":[],"variants":[{"id":"71","mimetype":"video/mp4","locations":[{"location":"https://cdn/1.mp4"}]}]}},
            {"id":"2","media":{"id":"m2","mimetype":"video/mp4","locations":[],"variants":[{"id":"72","mimetype":"application/dash+xml","locations":[{"location":"https://cdn/2.mpd","metadata":{"Policy":"p"}}]}]}},
            {"id":"3","media":{"id":"m3","mimetype":"video/mp4","locations":[],"variants":[]}},
            {"id":"4","media":{"id":"m4","mimetype":"image/jpeg","locations":[],"variants":[]}}]}}"""
    }
}
