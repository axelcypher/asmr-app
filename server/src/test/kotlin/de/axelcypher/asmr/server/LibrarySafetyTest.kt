package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.CategoryRequest
import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.library.MediaInfo
import de.axelcypher.asmr.server.library.MediaProbe
import de.axelcypher.asmr.server.library.Sidecars
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Was der Scan und die Verwaltung mit der Sammlung auf keinen Fall tun dürfen. */
class LibrarySafetyTest : LibraryFixture() {

    private fun move(from: String, to: String) {
        media.resolve(to).parent.createDirectories()
        Files.move(media.resolve(from), media.resolve(to))
    }

    @Test
    fun `einzelner verschobener track nimmt sperre und kategorie nicht mit`() = runBlocking {
        val alice = user("alice")
        val (_, secret, public) = scanned("Gesperrt/a.mp3", "Gesperrt/b.mp3", "Offen/c.mp3")
        folderAccess.set(FolderAccessDto("Gesperrt"))
        val category = categories.create(CategoryRequest("Nacht", "leaf", "#3B5A4C")).id
        categories.setFolder(category, "Gesperrt", true)

        move("Gesperrt/a.mp3", "Offen/a.mp3")
        scanner.scan()

        assertNull(items.get(secret, viewer(alice)), "b liegt weiter im gesperrten Ordner")
        assertNotNull(items.get(public, viewer(alice)))
        assertEquals(listOf("Gesperrt"), categories.members(category).folders)
    }

    @Test
    fun `gesperrter ordner bleibt gesperrt, wenn er auf dem nas woanders hinkommt`() = runBlocking {
        val alice = user("alice")
        val ids = scanned("Gesperrt/a.mp3", "Gesperrt/Sub/b.mp3", "Serien/Privat/c.mp3", "Offen/d.mp3")
        folderAccess.set(FolderAccessDto("Gesperrt"))
        folderAccess.set(FolderAccessDto("Serien/Privat"))

        move("Gesperrt", "Archiv/Gesperrt")
        move("Serien/Privat", "Privat")
        assertEquals(3, scanner.scan().moved)

        assertEquals(listOf(null, null, null), ids.take(3).map { items.get(it, viewer(alice)) })
        assertNotNull(items.get(ids[3], viewer(alice)))
        assertEquals(listOf("Archiv/Gesperrt", "Privat"), folderAccess.rules().map { it.path })
    }

    @Test
    fun `umbenannter ordner nimmt verschachtelte sperren, kategorien und ambiente mit`() = runBlocking {
        scanned("Alt/a.mp3", "Alt/Sub/b.mp3", "Alter/c.mp3")
        folderAccess.set(FolderAccessDto("Alt", groups = listOf("owls")))
        folderAccess.set(FolderAccessDto("Alt/Sub", userIds = listOf(7)))
        folderAccess.set(FolderAccessDto("Alter"))
        val category = categories.create(CategoryRequest("Nacht", "leaf", "#3B5A4C")).id
        listOf("Alt/Sub", "Alter").forEach { categories.setFolder(category, it, true) }
        ambientFolders.set("Alt", true)

        move("Alt", "Neu")
        assertEquals(2, scanner.scan().moved)

        assertEquals(
            listOf(FolderAccessDto("Alter"), FolderAccessDto("Neu", listOf("owls")), FolderAccessDto("Neu/Sub", userIds = listOf(7))),
            folderAccess.rules(),
        )
        assertEquals(listOf("Alter", "Neu/Sub"), categories.members(category).folders)
        assertEquals(listOf("Neu"), ambientFolders.list())
    }

    @Test
    fun `sperren ueberleben aufteilen, auspacken und gleiche dateinamen`() = runBlocking {
        val alice = user("alice")
        val bob = user("bob")
        val rule = FolderAccessDto("Gesperrt", userIds = listOf(bob))
        suspend fun seen(user: Long) = items.inFolder(viewer(user), "").map { it.id }.toSet()
        val open = scanned("Gesperrt/a.mp3", "Gesperrt/S1/01.mp3", "Gesperrt/S2/01.mp3", "Mix/Privat/p.mp3", "Mix/m.mp3", "Offen/o.mp3")
            .takeLast(2)
        folderAccess.set(rule)
        folderAccess.set(FolderAccessDto("Mix/Privat"))

        // Zwei Dateien heißen gleich, gelten also als neu; der Elternordner Mix bleibt, nur sein Unterordner geht.
        move("Gesperrt/S1", "S1")
        move("Gesperrt/S2", "S2")
        move("Gesperrt/a.mp3", "Einzeln/a.mp3")
        move("Mix/Privat", "Anders/Privat")
        scanner.scan()

        assertEquals(open.toSet(), seen(alice))
        assertEquals(6 - 1, seen(bob).size, "Bob sieht alles außer Privat")
        assertEquals(
            setOf("Einzeln", "S1", "S2").map { rule.copy(path = it) }.toSet(),
            folderAccess.rules().filter { it.path != "Gesperrt" && it.userIds == listOf(bob) }.toSet(),
        )
    }

    @Test
    fun `zusammengelegte gesperrte ordner oeffnen sich fuer niemanden zusaetzlich`() = runBlocking {
        val alice = user("alice")
        val bob = user("bob")
        val (a, b, c, d) = scanned("A/a.mp3", "B/b.mp3", "C/c.mp3", "D/d.mp3")
        folderAccess.set(FolderAccessDto("A", userIds = listOf(alice)))
        folderAccess.set(FolderAccessDto("B", userIds = listOf(bob)))
        folderAccess.set(FolderAccessDto("C", userIds = listOf(alice, bob)))
        folderAccess.set(FolderAccessDto("D", userIds = listOf(bob)))

        move("A/a.mp3", "B/a.mp3")
        move("C/c.mp3", "Neu/c.mp3")
        move("D/d.mp3", "Neu/d.mp3")
        scanner.scan()

        // B hat eine eigene Regel, die bleibt; den neuen Ordner sieht nur, wer beide alten sehen durfte.
        assertEquals(listOf(false, false, false, false), listOf(a, b, c, d).map { viewer(alice).let { v -> items.get(it, v) != null } })
        assertEquals(listOf(true, true, true, true), listOf(a, b, c, d).map { viewer(bob).let { v -> items.get(it, v) != null } })
    }

    @Test
    fun `gesperrter ordner im selben zug umbenannt und durch einen neuen ersetzt`() = runBlocking {
        val alice = user("alice")
        val (secret, public) = scanned("Gesperrt/a.mp3", "Offen/b.mp3")
        folderAccess.set(FolderAccessDto("Gesperrt"))

        move("Gesperrt", "Archiv")
        move("Offen", "Gesperrt")
        scanner.scan()

        assertNull(items.get(secret, viewer(alice)))
        assertNull(items.get(public, viewer(alice)), "die Regel des Namens gilt weiter")
    }

    @Test
    fun `import waehrend das nas fehlt loescht die sammlung nicht`() = runBlocking {
        val alice = user("alice")
        val (a) = scanned("A/a.mp3", "B/b.mp3")
        items.setFavorite(alice, a, true)

        Files.move(media, root.resolve("nas"))
        media.createDirectories()
        worker(source("vid1", "Neu")).process(imports.create("https://video.example.test/1", alice).id)
        assertEquals(0, scanner.scan().removed)

        media.toFile().deleteRecursively()
        Files.move(root.resolve("nas"), media)
        scanner.scan()
        assertEquals(true, items.get(a, Viewer(alice))?.isFavorite)
    }

    @Test
    fun `nicht lesbare datei wird trotzdem aufgenommen`() = runBlocking {
        val failing = object : MediaProbe {
            override fun probe(file: Path) = error("ffprobe fehlt")
            override fun thumbnail(file: Path, target: Path) = false
        }
        file("A/Rain Tapping [abcDEF123].mp4")
        file("b.mp3")
        assertEquals(2, LibraryScanner(items, media, root.resolve("covers"), failing, Mutex()).scan().added)
        val record = items.record(items.idByAudioPath("A/Rain Tapping [abcDEF123].mp4")!!)!!
        assertEquals("Rain Tapping" to "A", record.title to record.creator)
        assertNull(record.coverPath)
    }

    @Test
    fun `ton und video mit gleichem namen kommen sich nicht in die quere`() = runBlocking {
        file("A/regen.jpg", "bild")
        val (audio, video) = scanned("A/regen.mp3", "A/regen.mp4")
        items.updateMetadata(video, "Mit Bild", null, mapOf("Rain" to 9))
        scanner.saveMetadata(video)
        scanner.scan()
        assertEquals("regen", items.record(audio)?.title, "nur das Video wurde umbenannt")

        scanner.delete(audio)
        assertTrue(media.resolve("A/regen.jpg").exists(), "das Bild gehört auch zum Video")
        assertEquals("Mit Bild", Sidecars.read(media.resolve("A/regen.mp4"))?.title)
    }

    @Test
    fun `halb kopierte datei wird spaeter vollstaendig gelesen`() = runBlocking {
        val path = file("A/regen.mp4", "halb")
        val probe = object : MediaProbe {
            override fun probe(file: Path) = MediaInfo(1834.0, "Regen am Fenster", "Creator A", null).takeIf { file.readText() == "ganz" }
            override fun thumbnail(file: Path, target: Path) = false
        }
        val scanner = LibraryScanner(items, media, root.resolve("covers"), probe, Mutex())
        scanner.scan()
        path.writeText("ganz")
        scanner.scan()
        val item = items.get(items.idByAudioPath("A/regen.mp4")!!, Viewer(user("alice")))!!
        assertEquals(1834.0 to "Regen am Fenster", item.durationSeconds to item.title)
    }

    @Test
    fun `eigene metadaten-datei wandert mit und gilt auch ohne zwilling weiter`() = runBlocking {
        val (audio, video) = scanned("A/regen.mp3", "A/regen.mp4")
        items.updateMetadata(audio, "Nur Ton", null, null)
        scanner.saveMetadata(audio)
        scanner.move(audio, "B")
        assertTrue(media.resolve("B/regen.mp3.asmr.json").exists())
        items.updateMetadata(audio, "Neuer Titel", null, null)
        scanner.saveMetadata(audio)
        scanner.scan()
        assertEquals("Neuer Titel" to "regen", items.record(audio)?.title to items.record(video)?.title)

        scanner.delete(audio)
        assertEquals(emptyList(), media.resolve("B").toFile().list()!!.toList())
    }

    @Test
    fun `von hand abgelegte datei bei fehlendem nas loescht die sammlung nicht`() = runBlocking {
        val alice = user("alice")
        val ids = scanned(*Array(10) { "A/$it.mp3" })
        items.setFavorite(alice, ids[0], true)

        Files.move(media, root.resolve("nas"))
        file("B/neu.mp3")
        repeat(2) { assertEquals(0, scanner.scan().let { it.removed + it.added }) }

        media.toFile().deleteRecursively()
        Files.move(root.resolve("nas"), media)
        scanner.scan()
        assertEquals(true, items.get(ids[0], Viewer(alice))?.isFavorite)
    }

    @Test
    fun `ausgetauschte datei bekommt ihre neue laenge, auch nach einem neustart`() = runBlocking {
        val path = file("A/regen.mp3", "kurz")
        val probe = object : MediaProbe {
            override fun probe(file: Path) = MediaInfo(file.readText().length * 60.0, null, null, null)
            override fun thumbnail(file: Path, target: Path) = false
        }
        fun restarted() = LibraryScanner(items, media, root.resolve("covers"), probe, Mutex())
        restarted().scan()
        val id = items.idByAudioPath("A/regen.mp3")!!
        items.updateMetadata(id, "Mein Titel", null, null)
        restarted().saveMetadata(id)
        path.writeText("viel laenger")
        val scanner = restarted()
        assertEquals(1, scanner.scan().updated)
        assertEquals(720.0 to "Mein Titel", items.record(id)!!.let { it.durationSeconds to it.title })
        assertEquals(0, scanner.scan().updated)
    }
}
