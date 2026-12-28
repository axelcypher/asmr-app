package de.axelcypher.asmr.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import de.axelcypher.asmr.api.CategoryRequest
import de.axelcypher.asmr.api.ErrorDto
import de.axelcypher.asmr.api.UpdateItemRequest
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Verwaltung über die API: Tracks, Ordner, Playlists, Kategorien, Creator und Bewertungsmatrix. */
class ManageTest : LibraryFixture() {

    private val chef by lazy { runBlocking { user("chef", isAdmin = true) } }
    private val admin by lazy { runBlocking { users.createSession(chef) } }

    @Test
    fun `abgelehnte aenderungen nennen den grund`() = api { client ->
        val (id) = scanned("A/a.mp3", "B/a.mp3")
        val category = categories.create(CategoryRequest("Nacht", "leaf", "#3B5A4C")).id
        val occupied = client.call("PATCH", "/api/items/$id", admin, UpdateItemRequest(folder = "B"))
        assertEquals("Im Zielordner gibt es schon a.mp3", occupied.body<ErrorDto>().error)
        assertEquals("Ungültiger Ordner", client.call("PATCH", "/api/items/$id", admin, UpdateItemRequest(folder = "../x")).body<ErrorDto>().error)
        assertEquals(HttpStatusCode.NotFound, client.call("DELETE", "/api/items/999", admin).status)
        assertEquals(HttpStatusCode.NotFound, client.call("PUT", "/api/categories/$category/items/999", admin).status)
    }

    @Test
    fun `was angezeigt wird, uebersteht den naechsten scan`() = api { client ->
        val (id) = scanned("A/a.mp3")
        client.call("PATCH", "/api/items/$id", admin, UpdateItemRequest(title = "Alt"))
        // Ein Ordner an der Stelle der Temp-Datei steht für ein NAS, das nichts mehr annimmt.
        media.resolve("A/a.asmr.json.tmp/belegt").createDirectories()
        val failed = client.call("PATCH", "/api/items/$id", admin, UpdateItemRequest(title = "Neu"))
        assertTrue(failed.status.value >= 400, "${failed.status}")
        val shown = items.record(id)!!.title
        scanner.scan()
        assertEquals(shown, items.record(id)!!.title)
    }

    @Test
    fun `schreibfehler stehen im log`() = api { client ->
        val (id) = scanned("A/a.mp3")
        media.resolve("A/a.asmr.json.tmp/belegt").createDirectories()
        val events = ListAppender<ILoggingEvent>().apply { start() }
        val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        rootLogger.addAppender(events)
        val answer = try {
            client.call("PATCH", "/api/items/$id", admin, UpdateItemRequest(title = "Neu"))
        } finally {
            rootLogger.detachAppender(events)
        }
        // Die Testmaschine meldet jeden unbeantworteten Fehler selbst, der echte Server nicht.
        val reported = events.list.filter { it.loggerName != "io.ktor.test" && it.level.isGreaterOrEqual(Level.WARN) }
        assertTrue(reported.isNotEmpty(), "${events.list}")
        assertEquals(HttpStatusCode.InsufficientStorage, answer.status)
        assertFalse(media.toString() in answer.bodyAsText(), "Pfade des Servers gehen niemanden etwas an")
    }
}
