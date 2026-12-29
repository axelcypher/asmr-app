package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.db.update
import de.axelcypher.asmr.server.imports.DownloadException
import de.axelcypher.asmr.server.imports.Downloader
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.imports.YtDlpDownloader
import de.axelcypher.asmr.server.imports.httpHost
import de.axelcypher.asmr.server.imports.privateAddressRefusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Import: was aus einem Link wird und was bei Fehlern übrig bleibt. */
class ImportTest : LibraryFixture() {

    private val alice by lazy { runBlocking { user("alice") } }

    private suspend fun import(downloader: Downloader, url: String = "https://video.example.test/1"): ImportJobDto {
        val job = imports.create(url, alice)
        worker(downloader).process(job.id)
        return imports.get(job.id)!!
    }

    /** Ein Skript an der Stelle von yt-dlp; `$out` ist der Ordner, in den es schreiben soll. */
    private fun ytDlp(script: String): Downloader {
        assumeTrue("braucht eine Shell", Path.of("/bin/sh").exists())
        val file = root.resolve("yt-dlp")
        file.writeText(
            """
            |#!/bin/sh
            |printf '%s\n' "${'$'}@" > '${root.resolve("argumente")}'
            |for a in "${'$'}@"; do case "${'$'}a" in */media.%\(ext\)s) out="${'$'}{a%/*}";; esac; done
            |$script
            """.trimMargin(),
        )
        file.toFile().setExecutable(true)
        return YtDlpDownloader(file.toString())
    }

    private fun info(more: String = "") =
        """{"id":"vid1","extractor_key":"Youtube","title":"Regen","webpage_url":"https://video.example.test/1"$more}"""

    @Test
    fun `lange titel in anderen schriften`() = runBlocking {
        // YouTube erlaubt 100 Zeichen; ein japanisches belegt im Dateinamen drei Byte, erlaubt sind 255.
        val japanese = "雨".repeat(100)
        assumeTrue(runCatching { media.resolve(japanese) }.isSuccess)
        val emoji = "a".repeat(119) + "😴" + "b"
        for ((id, title) in listOf("vid1" to japanese, "vid2" to emoji)) {
            val job = import(source(id, title))
            assertEquals(null to ImportStatus.DONE, job.error to job.status)
            assertEquals(title, items.record(job.itemId!!)?.title)
        }
        assertEquals(0, scanner.scan().let { it.added + it.removed + it.updated })
    }

    @Test
    fun `yt-dlp bekommt die adresse als letztes und nur als adresse`() = runBlocking {
        val url = "https://video.example.test/?a=\$(touch x);b `c` --exec=rm"
        val job = import(ytDlp("""echo ton > "${'$'}out/media.opus"; echo '${info()}' > "${'$'}out/media.info.json""""), url)
        assertNull(job.error)
        val arguments = root.resolve("argumente").readLines()
        assertEquals(listOf("--", url), arguments.takeLast(2))
        assertTrue("--no-playlist" in arguments)
        assertEquals(1, arguments.count { it.contains("video.example.test") })
    }

    @Test
    fun `link auf eine playlist mischt keine videos`() = runBlocking {
        // Nachgestellt wie yt-dlp 2026.12.12: --no-playlist wirkt nur bei Links auf ein Video, jedes Video der Liste
        // überschreibt das vorige, und zuletzt werden die Angaben der Liste selbst geschrieben.
        val downloader = ytDlp(
            """
            |n=3; list=ja
            |while [ ${'$'}# -gt 0 ]; do
            |  case "${'$'}1" in --playlist-items|-I) n="${'$'}2";; --no-write-playlist-metafiles) list=nein;; esac
            |  shift
            |done
            |for i in ${'$'}(seq 1 "${'$'}n"); do
            |  echo "ton ${'$'}i" > "${'$'}out/media.opus"
            |  echo '{"_type":"video","id":"vid'${'$'}i'","title":"Video '${'$'}i'","webpage_url":"https://video.example.test/'${'$'}i'"}' > "${'$'}out/media.info.json"
            |done
            |[ ${'$'}list = nein ] || echo '{"_type":"playlist","id":"PL1","title":"Alle Folgen","webpage_url":"https://video.example.test/liste"}' > "${'$'}out/media.info.json"
            """.trimMargin(),
        )
        val dir = root.resolve("ziel").createDirectories()
        // Ablehnen oder genau ein Video: beides ist in Ordnung.
        val download = try {
            downloader.download("https://video.example.test/liste", dir).clips.single()
        } catch (_: DownloadException) {
            return@runBlocking
        }
        assertEquals("Video ${download.audio.readText().removePrefix("ton ").trim()}", download.info.title)
    }

    @Test
    fun `eintrag einer liste bekommt einen hinweis, ein einzelnes video nicht`() = runBlocking {
        fun script(more: String) = """echo ton > "${'$'}out/media.opus"; echo '${info(more)}' > "${'$'}out/media.info.json""""
        assertNull(import(ytDlp(script(""))).error)
        val job = import(ytDlp(script(""","playlist":"Alle Folgen","playlist_count":3""")))
        assertEquals(ImportStatus.DONE to "Der Link führt zu einer Liste, importiert ist nur der erste Eintrag", job.status to job.error)
    }

    @Test
    fun `livestream wird abgelehnt`() = runBlocking {
        // Nachgestellt wie yt-dlp 2026.12.12: ausgefiltert heißt Erfolg ohne Datei.
        val job = import(ytDlp("echo '[download] Regen live does not pass filter (!is_live), skipping ..'"))
        assertEquals(ImportStatus.FAILED to "Livestreams lassen sich nicht importieren, erst die Aufzeichnung danach", job.status to job.error)
        val arguments = root.resolve("argumente").readLines()
        assertEquals("!is_live", arguments[arguments.indexOf("--match-filters") + 1])
    }

    @Test
    fun `erneuter import nach einer neuen datenbank laesst titel und bewertung stehen`() = runBlocking {
        // Der Scan baut die Bibliothek aus den Dateien wieder auf, weiß aber nicht, woher sie kamen.
        items.delete(import(source("vid1", "Regen")).itemId!!)
        scanner.scan()
        val (id) = items.audioPathsById().single()
        items.updateMetadata(id, "Mein Titel", null, mapOf("Fire" to 9))
        scanner.saveMetadata(id)

        val again = import(source("vid1", "Regen"))
        scanner.scan()
        assertEquals("Mein Titel" to mapOf("Fire" to 9), items.record(id)?.let { it.title to it.levels })
        assertEquals(null to id, again.error to again.itemId)
    }

    @Test
    fun `kanalname mit klammeraffe`() = runBlocking {
        scanned("Creator A/a.mp3")
        val job = import(source("vid1", "Regen", uploader = "@creator"))
        items.setFavorite(alice, job.itemId!!, true)
        scanner.scan()
        assertEquals(true, items.get(job.itemId!!, Viewer(alice))?.isFavorite)
    }

    @Test
    fun `zu grosse datei wird abgelehnt`() = runBlocking {
        // Nachgestellt wie yt-dlp 2026.12.12: zu groß heißt Erfolg ohne Datei.
        val job = import(ytDlp("echo '[download] File is larger than max-filesize (3 bytes > 2 bytes). Aborting.'"))
        assertEquals(ImportStatus.FAILED to "Die Datei ist zu groß, höchstens 2048 MB", job.status to job.error)
        val arguments = root.resolve("argumente").readLines()
        assertEquals("2147483648", arguments[arguments.indexOf("--max-filesize") + 1])
    }

    @Test
    fun `adressen im heimnetz werden abgelehnt`() = runBlocking {
        val private = "Die Adresse zeigt nicht ins öffentliche Internet"
        for (url in listOf("http://127.0.0.1:18999/a.mp3", "https://[::1]/", "http://192.0.2.1.@10.0.0.1/", "HTTP://10.0.0.1", "http://169.254.169.254/x", "http://localhost:8080/")) {
            assertTrue(privateAddressRefusal(url) in setOf(private, "Bitte eine http(s)-URL angeben"), url)
        }
        assertEquals(private, privateAddressRefusal("http://127.0.0.1:18999/a.mp3"))
        assertNull(privateAddressRefusal("https://8.8.8.8/a.mp3"))
        // Was yt-dlp anders lesen könnte als der Server, hat keinen eindeutigen Rechnernamen.
        for (url in listOf("https://a.example\\@10.0.0.1/", "https://user@a.example/", "https://a.exa\tmple/", "file:///etc/passwd", "https:///x")) {
            assertNull(httpHost(url), url)
        }
        assertEquals("a.example", httpHost("https://a.example?x=1"))
        assertEquals("a.example", httpHost("https://a.example:443/@name#x"))
    }

    /** Lässt den Arbeiter laufen, solange [block] ihn braucht. */
    private fun working(worker: ImportWorker, block: suspend () -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            worker.start(scope)
            withTimeout(20.seconds) { block() }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun waitFor(id: Long, status: ImportStatus) {
        while (imports.get(id)!!.status != status) delay(10)
    }

    @Test
    fun `abbrechen beendet den laufenden import und der naechste kommt dran`() {
        val slow = ytDlp("sleep 60")
        val quick = source("vid2", "Zweiter")
        val worker = worker { url, dir -> if (url.endsWith("haengt")) slow.download(url, dir) else quick.download(url, dir) }
        working(worker) {
            val first = imports.create("https://video.example.test/haengt", alice).id
            val waiting = imports.create("https://video.example.test/haengt", alice).id
            val last = imports.create("https://video.example.test/2", alice).id
            listOf(first, waiting, last).forEach(worker::enqueue)
            while (!root.resolve("argumente").exists()) delay(10)

            assertTrue(worker.cancel(waiting))
            assertTrue(worker.cancel(first))
            waitFor(last, ImportStatus.DONE)
            assertEquals(listOf("Abgebrochen", "Abgebrochen"), listOf(first, waiting).map { imports.get(it)!!.error })
            assertFalse(worker.cancel(last))
        }
    }

    @Test
    fun `unerwarteter fehler haelt die naechsten importe nicht auf`() {
        val worker = worker(source("vid1", "Regen"))
        working(worker) {
            // Die Datenbank nimmt keinen neuen Stand für den ersten Import an, etwa weil die Platte voll ist.
            db.tx { update("CREATE TRIGGER voll BEFORE UPDATE ON import_jobs WHEN OLD.id = 1 BEGIN SELECT RAISE(ABORT, 'voll'); END") }
            val (first, second) = List(2) { imports.create("https://video.example.test/$it", alice).id }
            listOf(first, second).forEach(worker::enqueue)
            waitFor(second, ImportStatus.DONE)
            assertEquals(ImportStatus.QUEUED, imports.get(first)!!.status)
        }
    }

    @Test
    fun `zweimal vom neustart unterbrochener import wird aufgegeben`() {
        val id = runBlocking {
            imports.create("https://video.example.test/1", alice).id.also {
                imports.begin(it)
                imports.begin(it)
            }
        }
        working(worker(source("vid1", "Regen"))) { waitFor(id, ImportStatus.FAILED) }
        assertTrue(runBlocking { items.audioPaths() }.isEmpty())
    }
}
