package de.axelcypher.asmr.server

import de.axelcypher.asmr.server.imports.DownloadException
import de.axelcypher.asmr.server.imports.YtDlpAvatarFetcher
import de.axelcypher.asmr.server.imports.runTool
import de.axelcypher.asmr.server.library.runMedia
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** Aufrufe fremder Programme: Profilbild per yt-dlp, Tags und Vorschaubild per ffmpeg. */
class ToolsTest : LibraryFixture() {

    private fun jpg(name: String, width: Int, height: Int): Path = root.resolve(name).also {
        ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpg", it.toFile())
    }

    /** Ein Skript an der Stelle von yt-dlp; `$out` ist der Ordner, in den es schreiben soll. */
    private fun fetcher(script: String, timeout: Duration = 2.minutes): YtDlpAvatarFetcher {
        assumeTrue("braucht eine Shell", Path.of("/bin/sh").exists())
        val file = root.resolve("yt-dlp")
        file.writeText(
            """
            |#!/bin/sh
            |printf '%s\n' "${'$'}@" > '${root.resolve("argumente")}'
            |for a in "${'$'}@"; do case "${'$'}a" in */thumb.%\(ext\)s) out="${'$'}{a%/*}";; esac; done
            |$script
            """.trimMargin(),
        )
        file.toFile().setExecutable(true)
        return YtDlpAvatarFetcher(file.toString(), root.resolve("tmp"), timeout, "http://127.0.0.1:1")
    }

    @Test
    fun `profilbild ist das quadratische, nicht das banner`() = runBlocking {
        jpg("banner.jpg", 640, 106)
        jpg("avatar.jpg", 90, 88)
        jpg("hoch.jpg", 40, 100)
        val target = root.resolve("neu/avatar.jpg")
        val url = "https://www.youtube.com/@a;touch x"
        fetcher("cp '$root'/*.jpg \"\$out/\"; mkdir \"\$out/ordner.jpg\"; echo kaputt > \"\$out/kaputt.jpg\"").fetch(url, target)
        assertEquals(90 to 88, ImageIO.read(target.toFile()).let { it.width to it.height })
        assertEquals(listOf("--", url), root.resolve("argumente").readLines().takeLast(2))
        assertTrue("--proxy=http://127.0.0.1:1" in root.resolve("argumente").readLines())
        assertEquals(emptyList(), root.resolve("tmp").listDirectoryEntries())
    }

    @Test
    fun `ohne bild nennt der fehler den grund und das alte bild bleibt`() = runBlocking {
        val target = jpg("alt.jpg", 7, 7)
        suspend fun reason(script: String) = assertFailsWith<DownloadException> { fetcher(script).fetch("https://www.youtube.com/@a", target) }.message
        assertEquals("ERROR: Kanal gibt es nicht", reason("echo 'ERROR: Kanal gibt es nicht'; exit 1"))
        assertEquals("Kein Profilbild gefunden", reason("echo fertig"))
        assertEquals(7, ImageIO.read(target.toFile()).width)
        assertEquals(emptyList(), root.resolve("tmp").listDirectoryEntries())
    }

    private fun ffmpeg(vararg arguments: String): Boolean = runCatching {
        ProcessBuilder("ffmpeg", "-v", "error", "-y", *arguments).inheritIO().start().waitFor() == 0
    }.getOrDefault(false)

    @Test
    fun `keine ausnahmen vom proxy aus der umgebung`() = runBlocking {
        assumeTrue("braucht env", Path.of("/usr/bin/env").exists())
        val names = runTool(listOf("/usr/bin/env")).output.lines().map { it.substringBefore('=').lowercase() }
        assertTrue("path" in names && "no_proxy" !in names)
    }

    @Test
    fun `haengende programme werden beendet`() = runBlocking {
        assumeTrue("braucht eine Shell", Path.of("/bin/sh").exists())
        val message = "yt-dlp hat zu lange gebraucht (mehr als 300ms)"
        val time = measureTime {
            // Der Enkelprozess hält die Ausgabe offen, wie ffmpeg unter yt-dlp.
            val hanging = fetcher("echo start; sleep 20; echo ende", 300.milliseconds)
            assertEquals(message, assertFailsWith<DownloadException> { hanging.fetch("https://www.youtube.com/@a", root.resolve("a.jpg")) }.message)
            assertEquals(
                message,
                assertFailsWith<DownloadException> { runTool(listOf(root.resolve("yt-dlp").toString()), timeout = 300.milliseconds) }.message,
            )
            assertTrue(runMedia(listOf("sleep", "20"), timeoutSeconds = 1).timedOut)
        }
        assertTrue(time < 10.seconds, "$time")
        assertEquals(emptyList(), root.resolve("tmp").listDirectoryEntries())
    }
}
