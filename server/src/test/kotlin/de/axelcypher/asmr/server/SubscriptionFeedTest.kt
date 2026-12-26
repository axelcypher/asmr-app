package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.server.db.Database
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.NewItem
import de.axelcypher.asmr.server.db.UserStore
import de.axelcypher.asmr.server.library.LibraryException
import de.axelcypher.asmr.server.sources.SubscriptionFeed
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionFeedTest {
    private val db = Database.open("jdbc:sqlite::memory:")
    private val sources = testSources(db)
    private val requests = mutableListOf<HttpRequestData>()
    private var status = HttpStatusCode.OK

    @AfterTest
    fun close() = db.close()

    private fun feed(answer: (HttpRequestData) -> String) = SubscriptionFeed(
        sources, ItemStore(db), ImportStore(db),
        HttpClient(MockEngine { requests += it; respond(answer(it), status) }),
    )

    @Test
    fun `patreon zeigt nur beitraege mit ton`() = runBlocking {
        sources.connect(SourceProvider.PATREON, "abc")
        val user = UserStore(db).create("tobias", "geheimes-passwort", isAdmin = true)
        ItemStore(db).add(NewItem(title = "Rain", creator = "Mia", durationSeconds = 1.0, audioPath = "a.mp3", coverPath = null, description = null, sourceUrl = "https://www.patreon.com/posts/1", sourceKey = "patreon:1-a", levels = emptyMap()))
        val imports = ImportStore(db)
        val job = imports.create("https://www.patreon.com/posts/2", user.id)
        imports.setStatus(job.id, ImportStatus.FAILED, error = "weg")

        val page = feed { if (it.url.parameters["page[cursor]"].isNullOrEmpty()) PATREON_PAGE else """{"data":[]}""" }
            .page(SourceProvider.PATREON, null, null)
        assertEquals(listOf("1", "2", "3", "5", "8"), page.posts.map { it.id })
        assertEquals(2, page.hidden)
        assertNull(page.nextCursor)
        val (first, second, locked) = page.posts
        assertEquals(1L, first.itemId)
        assertEquals("Mia ASMR", first.creator)
        assertEquals(1800.0, first.durationSeconds)
        assertEquals("https://c10.patreonusercontent.com/x.jpg", first.imageUrl)
        assertEquals(1767225600000, first.publishedAt)
        assertEquals(ImportStatus.FAILED to "weg", second.importStatus to second.importNote)
        assertTrue(locked.locked)

        assertEquals("true", requests[0].url.parameters["filter[is_following]"])
        assertEquals("cur=1", requests[1].url.parameters["page[cursor]"])
        assertEquals("session_id=abc", requests[0].headers["Cookie"])
    }

    @Test
    fun `fansly mit buendeln, gesperrten clips und mehreren waenden`() = runBlocking {
        sources.connect(SourceProvider.FANSLY, "token")
        val page = feed { request ->
            when (request.url.encodedPath.substringAfter("/v1/")) {
                "account" -> """{"response":[{"id":"9","walls":[{"id":"w2","pos":1},{"id":"w1","pos":0}]}]}"""
                "account/media" -> """{"response":[{"id":"m2","media":{"id":"x2","mimetype":"video/mp4","locations":[],"variants":[]}}]}"""
                else -> if (request.url.parameters["before"] == "0" && request.url.parameters["wallId"] == "w1") FANSLY_PAGE else """{"response":{"posts":[]}}"""
            }
        }.page(SourceProvider.FANSLY, "9", null)
        val post = page.posts.single()
        assertEquals("Tapping #asmr", post.title)
        assertEquals(2 to 1, post.clips to post.lockedClips)
        assertEquals(false, post.locked)
        assertEquals(61.5, post.durationSeconds)
        assertEquals("https://cdn/bild.jpg", post.imageUrl)
        assertEquals(1700000000000, post.publishedAt)
        assertEquals(1, page.hidden)
        // Erst die erste Wand bis zum Ende, dann die zweite.
        val timeline = requests.filter { "timelinenew" in it.url.encodedPath }.map { it.url.parameters["wallId"] to it.url.parameters["before"] }
        assertEquals(listOf<Pair<String?, String?>>("w1" to "0", "w1" to "40", "w2" to "0"), timeline)
        assertNull(page.nextCursor)
    }

    @Test
    fun `geladenes bleibt, wenn eine spaetere seite scheitert`() = runBlocking {
        sources.connect(SourceProvider.PATREON, "abc")
        val feed = feed { if (it.url.parameters["page[cursor]"].isNullOrEmpty()) PATREON_PAGE else """{"errors":[]}""" }
        val page = feed.page(SourceProvider.PATREON, null, null)
        assertEquals(5, page.posts.size)
        assertEquals("cur=1", page.nextCursor)
        assertTrue("Unerwartetes" in page.problem!!)
        assertFailsWith<LibraryException> { feed.page(SourceProvider.PATREON, null, page.nextCursor) }
        Unit
    }

    @Test
    fun `angeheftete alte beitraege ueberspringen nichts`() = runBlocking {
        sources.connect(SourceProvider.FANSLY, "token")
        feed { request ->
            val ids = when (request.url.parameters["before"]) { "0" -> listOf(10, 100, 91); "91" -> listOf(90, 11); else -> emptyList() }
            """{"response":{"posts":[${ids.joinToString(",") { """{"id":"$it","createdAt":17000000$it,"attachments":[]}""" }}]}}"""
        }.page(SourceProvider.FANSLY, null, null)
        assertEquals(listOf<String?>("0", "91", "11"), requests.map { it.url.parameters["before"] })
        assertEquals("0", requests[0].url.parameters["mode"])
    }

    @Test
    fun `abgelaufene sitzung und fehler der seite`() = runBlocking {
        val feed = feed { "" }
        assertTrue("nicht verbunden" in assertFailsWith<LibraryException> { feed.page(SourceProvider.FANSLY, null, null) }.message!!)
        sources.connect(SourceProvider.FANSLY, "token")
        assertFailsWith<LibraryException> { feed.page(SourceProvider.FANSLY, "9&x=1", null) }
        assertEquals(0, requests.size)
        status = HttpStatusCode.InternalServerError
        assertTrue("Fehler 500" in assertFailsWith<LibraryException> { feed.page(SourceProvider.FANSLY, null, null) }.message!!)
        status = HttpStatusCode.Unauthorized
        assertTrue("abgelaufen" in assertFailsWith<LibraryException> { feed.page(SourceProvider.FANSLY, null, null) }.message!!)
        assertTrue(sources.status(SourceProvider.FANSLY).expired)
    }

    private companion object {
        fun post(id: Int, attributes: String) =
            """{"id":"$id","type":"post","attributes":{"title":"T$id",$attributes},"relationships":{"campaign":{"data":{"id":"7","type":"campaign"}}}}"""

        val PATREON_PAGE = """{"data":[
            ${post(1, """"post_type":"audio_file","published_at":"2026-01-01T00:00:00.000+00:00","post_file":{"name":"a.mp3","duration":1800},"image":{"large_url":"https://c10.patreonusercontent.com/x.jpg"}""")},
            ${post(2, """"post_type":"text_only","content":"<div><video src=\"x\"></video></div>"""")},
            ${post(3, """"post_type":"video_external_file","current_user_can_view":false""")},
            ${post(4, """"post_type":"image_file","current_user_can_view":false""")},
            ${post(5, """"post_type":"link","embed":{"url":"https://www.youtube.com/watch?v=1"}""")},
            ${post(6, """"post_type":"text_only","content":"<p>Hallo</p>"""")},
            {"id":"8","type":"post","attributes":{"title":"Alt","post_type":"text_only"},"relationships":{"attachments":{"data":[{"id":"a","type":"attachment"}]}}}],
            "included":[{"type":"attachment","id":"a","attributes":{"name":"rain.mp3"}},{"type":"campaign","id":"7","attributes":{"name":"Mia ASMR"}}],
            "links":{"next":"www.patreon.com/api/stream?page%5Bcursor%5D=cur%3D1"}}"""

        const val FANSLY_PAGE = """{"response":{"posts":[
            {"id":"50","accountId":"9","createdAt":1700000000,"content":"\nTapping #asmr\nmehr","attachments":[{"contentType":2,"contentId":"b"}]},
            {"id":"40","accountId":"9","createdAt":1690000000,"content":"nur Text","attachments":[]}],
            "accounts":[{"id":"9","username":"mia"}],
            "accountMediaBundles":[{"id":"b","bundleContent":[{"accountMediaId":"m1"},{"accountMediaId":"m2"}]}],
            "accountMedia":[{"id":"m1","media":{"id":"x1","mimetype":"video/mp4","metadata":"{\"duration\":61.5}","locations":[],"variants":[
              {"id":"v1","mimetype":"video/mp4","locations":[{"location":"https://cdn/1.mp4"}]},
              {"id":"i1","mimetype":"image/jpeg","width":480,"locations":[{"location":"https://cdn/bild.jpg"}]}]}}]}}"""
    }
}
