package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.server.db.Viewer
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
