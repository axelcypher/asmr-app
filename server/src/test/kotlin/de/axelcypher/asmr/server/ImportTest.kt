package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.imports.DownloadException
import de.axelcypher.asmr.server.imports.Downloader
import de.axelcypher.asmr.server.imports.YtDlpDownloader
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
        return YtDlpDownloader(file.toString(), "http://127.0.0.1:1")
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
        assertEquals("http://127.0.0.1:1", arguments[arguments.indexOf("--proxy") + 1])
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
}
