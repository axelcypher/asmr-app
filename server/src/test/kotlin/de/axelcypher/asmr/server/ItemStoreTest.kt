package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.api.isNew
import de.axelcypher.asmr.server.db.CreatorStore
import de.axelcypher.asmr.server.db.ItemQuery
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.library.LibraryException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ItemStoreTest : LibraryFixture() {

    @Test
    fun `konto loeschen laesst tracks und fremde daten stehen`() = runBlocking {
        val alice = user("alice")
        val bob = user("bob")
        val id = item("a.mp3")
        listOf(alice, bob).forEach { items.setFavorite(it, id, true) }
        playlists.create(alice, "Alices Liste", shared = false)
        val bobsList = playlists.create(bob, "Bobs Liste", shared = false)
        val job = imports.create("https://video.example.test/1", alice)
        val aliceToken = users.createSession(alice)
        val bobToken = users.createSession(bob)

        users.delete(alice)

        assertNull(users.userForToken(aliceToken), "die Sitzung endet mit dem Konto")
        assertEquals(bob, users.userForToken(bobToken)?.id)
        assertEquals(listOf(bobsList), playlists.visibleTo(users.byId(bob)!!).map { it.id })
        assertEquals(true, items.get(id, Viewer(bob))?.isFavorite)
        assertNotNull(imports.get(job.id))
        Unit
    }

    @Test
    fun `neues konto erbt keine freigabe eines geloeschten`() = runBlocking {
        val berta = user("berta")
        item("Nacht/a.mp3")
        folderAccess.set(FolderAccessDto("Nacht", userIds = listOf(berta)))
        users.delete(berta)

        val carl = user("carl")
        assertEquals(emptyList(), items.inFolder(viewer(carl), ""))
    }

    @Test
    fun `alte freigaben eines laengst geloeschten kontos gelten fuer kein neues`() = runBlocking {
        item("Nacht/a.mp3")
        val next = user("berta").also { users.delete(it) }
        folderAccess.set(FolderAccessDto("Nacht", userIds = listOf(next, 99)))
        val carl = user("carl")
        assertEquals(next, carl, "SQLite vergibt die Nummer neu")
        assertEquals(emptyList(), items.inFolder(viewer(carl), ""))
        assertEquals(listOf(FolderAccessDto("Nacht", userIds = listOf(99))), folderAccess.rules())
    }

    @Test
    fun `nummer eines geloeschten tracks wird nicht neu vergeben`() = runBlocking {
        // Die App legt Offline-Dateien und Cover unter der Nummer ab.
        val wrong = item("falsch.mp3")
        items.delete(wrong)
        assertNotEquals(wrong, item("richtig.mp3"))
    }

    @Test
    fun `prozent und unterstrich in der suche sind keine platzhalter`() = runBlocking {
        listOf("100% Regen", "1000 Regen", "a_b", "axb", "c\\d").forEach { item("$it.mp3", title = it) }
        val viewer = Viewer(user("alice"))
        suspend fun search(text: String) = items.list(viewer, ItemQuery(search = text)).items.map { it.title }
        assertEquals(listOf("100% Regen"), search("100%"))
        assertEquals(listOf("a_b"), search("A_B"))
        assertEquals(listOf("c\\d"), search("\\"))
    }

    @Test
    fun `creator-links bekommen https und nur webadressen gelten`() = runBlocking {
        val creators = CreatorStore(db)
        creators.setLinks("Creator A", listOf(" patreon.com/abc ", "", "http://a.example:8080/x", "HTTPS://youtube.com/@a"))
        assertEquals(
            listOf("https://patreon.com/abc" to "Patreon", "http://a.example:8080/x" to "a.example", "HTTPS://youtube.com/@a" to "YouTube"),
            creators.get("Creator A").links.map { it.url to it.label },
        )
        for (bad in listOf("javascript:alert(1)", "mailto:a@b.example", "ftp://a.example", "nur text", "https://")) {
            assertFailsWith<LibraryException>(bad) { creators.setLinks("Creator A", listOf(bad)) }
        }
        assertEquals("https://patreon.com/alt", CreatorStore.link("patreon.com/alt").url)
        assertEquals(3, creators.get("Creator A").links.size)
    }

    @Test
    fun `tracks gelten fuenf tage lang als neu`() = runBlocking {
        val added = now
        val track = items.get(item("a.mp3"), Viewer(user("alice")))!!
        val fiveDays = 5 * 24 * 60 * 60 * 1000L
        assertEquals(true, track.isNew(added))
        assertEquals(true, track.isNew(added + fiveDays - 1))
        assertEquals(false, track.isNew(added + fiveDays))
        assertEquals(false, track.copy(newUntil = null).isNew(added), "ältere Server liefern das Feld nicht")
    }
}
