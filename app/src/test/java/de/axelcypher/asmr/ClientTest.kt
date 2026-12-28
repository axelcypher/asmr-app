package de.axelcypher.asmr

import de.axelcypher.asmr.api.ItemPage
import de.axelcypher.asmr.api.ItemSort
import org.junit.Assert.assertEquals
import org.junit.Test

/** Gespräch mit dem Server: Anmeldung, Token und die Anfragen, die etwas ändern. */
class ClientTest : AppFixture() {

    @Test
    fun `suche schickt nur gesetzte filter`() = test {
        signIn()
        server = { reply(ItemPage(listOf(item(1)), 1, 0, 200)) }
        client.search("  ", emptySet(), null, false, null, null, ItemSort.TITLE)
        assertEquals("/api/items?sort=TITLE&page=0&pageSize=200", sent.last().url)
        client.search(" regen ", setOf("Rain", "Tapping"), "Anna", true, 60, 900, ItemSort.RANDOM)
        assertEquals(
            "/api/items?q=regen&tag=Rain&tag=Tapping&creator=Anna&favorites=true&minDuration=60&maxDuration=900&sort=TITLE&page=0&pageSize=200",
            sent.last().url,
        )
    }

    @Test
    fun `mehr als eine seite treffer`() = test {
        signIn()
        val all = (1L..250L).map { item(it) }
        server = { request ->
            val query = io.ktor.http.parseQueryString(request.url.substringAfter('?'))
            val page = query["page"]?.toInt() ?: 0
            // Wie der Server: höchstens 200 je Seite.
            val size = (query["pageSize"]?.toInt() ?: 60).coerceIn(1, 200)
            reply(ItemPage(all.drop(page * size).take(size), all.size, page, size))
        }
        assertEquals(250, client.itemsWhere("favorites" to "true").size)
        assertEquals(250, client.search("track", emptySet(), null, false, null, null, ItemSort.TITLE).size)
        assertEquals(all.toSet(), client.search("track", emptySet(), null, false, null, null, ItemSort.RANDOM).toSet())
    }
}
