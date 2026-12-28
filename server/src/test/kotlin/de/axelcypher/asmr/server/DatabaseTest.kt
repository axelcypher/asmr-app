package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.api.TRIGGER_CATALOG
import de.axelcypher.asmr.server.auth.Passwords
import de.axelcypher.asmr.server.db.AmbientFolderStore
import de.axelcypher.asmr.server.db.CategoryMembers
import de.axelcypher.asmr.server.db.CategoryStore
import de.axelcypher.asmr.server.db.CreatorStore
import de.axelcypher.asmr.server.db.Database
import de.axelcypher.asmr.server.db.FolderAccessStore
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemFiles
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.PlaylistStore
import de.axelcypher.asmr.server.db.TriggerCatalogStore
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.db.Viewer
import de.axelcypher.asmr.server.db.query
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DatabaseTest {

    private val dir: Path = Files.createTempDirectory("asmr-db")
    private val file = dir.resolve("asmr.db")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    /** Führt SQL an der App vorbei aus, z.B. eine eingefrorene Datenbank aus den Testdaten. */
    private fun raw(sql: String) =
        DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().executeUpdate(sql) }

    private fun resource(name: String) = javaClass.getResource("/$name")!!.readText()

    private fun <T> open(block: suspend CoroutineScope.(Database) -> T): T {
        val db = Database.open(file)
        return try {
            runBlocking { block(db) }
        } finally {
            db.close()
        }
    }

    /** Spalten, Fremdschlüssel und Indizes aller Tabellen, unabhängig von der Schreibweise des SQL. */
    private suspend fun schema(db: Database): Set<String> = db.tx {
        fun rows(sql: String, columns: Int) = query(sql) { rs -> (1..columns).joinToString("|") { rs.getString(it) ?: "-" } }
        val tables = "sqlite_master m JOIN"
        (
            rows("""SELECT 'spalte', m.name, c.name, c.type, c."notnull", c.dflt_value, c.pk FROM $tables pragma_table_info(m.name) c""", 7) +
                rows("""SELECT 'verweis', m.name, f."from", f."table", f."to", f.on_delete FROM $tables pragma_foreign_key_list(m.name) f""", 6) +
                rows(
                    """SELECT 'index', m.name, i."unique", c.seqno, c.name, c.coll
                       FROM $tables pragma_index_list(m.name) i JOIN pragma_index_xinfo(i.name) c WHERE c.key = 1""",
                    6,
                )
            ).toSet()
    }

    @Test
    fun `heutige datenbank behaelt beim oeffnen alle daten`() {
        raw(resource("db-version-9.sql"))
        // Zweimal: auch der übernächste Start muss dieselben Daten sehen.
        repeat(2) {
            open { db ->
                val users = UserStore(db) { 1_700_000_000_001 }
                val alice = users.byUsername("ALICE")!!
                assertTrue(alice.isAdmin)
                assertTrue(Passwords.verify("altes-passwort", alice.passwordHash!!))
                assertEquals("alice", users.userForToken("alte-sitzung")?.username, "niemand wird abgemeldet")
                val bob = users.bySubject("sub-bob")!!
                assertEquals(listOf("night-owls"), bob.groups)

                val items = ItemStore(db)
                val viewer = Viewer(bob.id)
                val rain = items.get(1, viewer)!!
                assertEquals("Regen am Fenster" to "Creator A", rain.title to rain.creator)
                assertEquals(1834.5, rain.durationSeconds)
                assertEquals(mapOf("Rain" to 8, "Tapping" to 5), rain.levels)
                assertTrue(rain.isFavorite && rain.isAmbient && rain.hasCover)
                assertEquals(ItemFiles("Creator A/regen.mp3", "Creator A/regen.jpg"), items.files(1, viewer))
                assertEquals(1L, items.idBySourceKey("youtube:vid1"))
                assertEquals("Gesperrt/Sub", items.get(2, viewer)!!.folder)

                val rule = FolderAccessDto("Gesperrt", listOf("night-owls"), listOf(7))
                assertEquals(listOf(rule), FolderAccessStore(db).rules())
                val creator = CreatorStore(db).get("creator a")
                assertEquals(listOf("Patreon"), creator.links.map { it.label })
                assertTrue(creator.hasAvatar && creator.isCreator)
                val category = CategoryStore(db).list().single()
                assertEquals(Triple("Natur", true, "category-1-17"), Triple(category.name, category.isAmbient, category.imageVersion))
                assertEquals(CategoryMembers(setOf(1), listOf("Gesperrt/Sub")), CategoryStore(db).members(1))
                assertEquals(listOf("Creator A"), AmbientFolderStore(db).list())
                val playlist = PlaylistStore(db).visibleTo(bob).single()
                assertEquals("Einschlafen" to true, playlist.name to playlist.shared)
                assertEquals(listOf(2L, 1L), PlaylistStore(db).itemIds(playlist.id))
                assertEquals(listOf(2L), ImportStore(db).unfinished().map { it.id })
                assertEquals(ImportStatus.DONE to 1L, ImportStore(db).get(1)!!.let { it.status to it.itemId })
                assertEquals(listOf("Eigener Regler"), TriggerCatalogStore(db).catalog().single { it.name == "Eigene Gruppe" }.triggers)
            }
        }
    }

    @Test
    fun `alte sicherung wird ohne verlust hochgezogen`() {
        raw(resource("db-version-4.sql"))
        open { db ->
            val items = ItemStore(db)
            val rain = items.get(1, Viewer(1))!!
            assertEquals(mapOf("Rain" to 8), rain.levels)
            assertTrue(rain.isFavorite)
            assertEquals(listOf(2L, 1L), PlaylistStore(db).itemIds(1))
            assertEquals(CategoryMembers(setOf(1), emptyList()), CategoryStore(db).members(1))
            // Wer schon gepflegt war (Links oder Bild), gilt als Creator, reine Namen nicht.
            val creators = CreatorStore(db)
            assertEquals(
                mapOf("Creator A" to true, "Creator B" to false, "Creator C" to true),
                listOf("Creator A", "Creator B", "Creator C").associateWith { creators.get(it).isCreator },
            )
            assertEquals(TRIGGER_CATALOG.map { it.first }, TriggerCatalogStore(db).catalog().map { it.name })
        }
    }

    @Test
    fun `gewachsene und frische datenbank haben dasselbe schema`() {
        val fresh = open { schema(it) }
        assertTrue(fresh.any { it.startsWith("spalte|items|audio_path") } && fresh.any { it.startsWith("verweis|") })
        for (old in listOf("db-version-4.sql", "db-version-9.sql")) {
            Files.delete(file)
            raw(resource(old))
            assertEquals(fresh, open { schema(it) }, "Eine bestehende Migration wurde geändert ($old)")
        }
    }

    @Test
    fun `abgebrochene migration laesst sich wiederholen`() {
        raw(resource("db-version-4.sql"))
        // Schema 5 legt erst eine Spalte an und füllt sie dann; dabei ist hier die Platte voll.
        raw("CREATE TRIGGER voll BEFORE UPDATE ON creators BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END")
        assertFailsWith<SQLException> { Database.open(file) }

        raw("DROP TRIGGER voll")
        open { db -> assertTrue(CreatorStore(db).get("Creator A").isCreator) }
    }
}
