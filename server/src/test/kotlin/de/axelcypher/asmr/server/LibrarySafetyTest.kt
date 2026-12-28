package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.CategoryRequest
import de.axelcypher.asmr.api.FolderAccessDto
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
}
