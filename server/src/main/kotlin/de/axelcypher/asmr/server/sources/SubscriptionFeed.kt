package de.axelcypher.asmr.server.sources

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.api.SubscriptionPageDto
import de.axelcypher.asmr.api.SubscriptionPostDto
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.imports.GalleryDlDownloader
import de.axelcypher.asmr.server.imports.PostInventory
import de.axelcypher.asmr.server.imports.get
import de.axelcypher.asmr.server.imports.items
import de.axelcypher.asmr.server.imports.text
import de.axelcypher.asmr.server.library.LibraryException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import java.time.OffsetDateTime

/**
 * Neue Beiträge der abonnierten Creator, direkt von der Seite und nur auf Anfrage; gespeichert wird nichts.
 * Beiträge ohne Audio und Video fallen weg.
 */
class SubscriptionFeed(
    private val accounts: SourceAccounts,
    private val items: ItemStore,
    private val imports: ImportStore,
    private val http: HttpClient = HttpClient(CIO) { sessionCheckDefaults() },
) {
    /** Eine Seite der Quelle: Clips, die Zahl der Beiträge ohne Ton, bis wann sie zurückreicht und der Anfang der nächsten. */
    private class Page(val posts: List<SubscriptionPostDto>, val hidden: Int, val reachesTo: Long?, val next: String?)

    /**
     * Neueste zuerst; [creator] ist die `creatorId` eines Beitrags, [cursor] der `nextCursor` der vorigen Seite.
     * Enthält eine Seite kaum Clips, lädt der Server gleich ein paar weitere.
     */
    suspend fun page(provider: SourceProvider, creator: String?, cursor: String?): SubscriptionPageDto {
        if (creator != null && !creator.matches(ID)) throw LibraryException("Unbekannter Creator")
        if (cursor != null && cursor.length > MAX_CURSOR) throw LibraryException("Ungültiger Seitenanfang")
        val session = accounts.session(provider)
            ?: throw LibraryException("${provider.label} ist nicht verbunden. Bitte in der App unter Profil verbinden")
        val posts = mutableListOf<SubscriptionPostDto>()
        var hidden = 0
        var next = cursor
        var reachesTo: Long? = null
        var problem: String? = null
        for (request in 1..MAX_REQUESTS) {
            val page = try {
                when (provider) {
                    SourceProvider.PATREON -> patreon(session, creator, next)
                    SourceProvider.FANSLY -> fansly(session, creator, next)
                }
            } catch (e: LibraryException) {
                // Was schon da ist, bleibt; der nächste Aufruf setzt an derselben Stelle an.
                if (request == 1) throw e
                problem = e.message
                break
            }
            reachesTo = page.reachesTo ?: reachesTo
            posts += page.posts
            hidden += page.hidden
            val stuck = page.next == next
            next = page.next.takeIf { !stuck }
            if (next == null || posts.size >= ENOUGH) break
        }
        return SubscriptionPageDto(withImports(posts.distinctBy { it.id }), next, hidden, reachesTo, problem)
    }

    private suspend fun withImports(posts: List<SubscriptionPostDto>): List<SubscriptionPostDto> {
        val urls = posts.map { it.url }
        val tracks = items.idsBySourceUrl(urls)
        val jobs = imports.latestByUrl(urls)
        return posts.map { post ->
            val job = jobs[post.url]
            post.copy(itemId = tracks[post.url] ?: job?.itemId, importId = job?.id, importStatus = job?.status, importNote = job?.error)
        }
    }

    // --- Patreon --------------------------------------------------------------------------------

    private suspend fun patreon(session: String, creator: String?, cursor: String?): Page {
        val body = request(SourceProvider.PATREON, session, "https://www.patreon.com/api/${if (creator == null) "stream" else "posts"}") {
            parameter("include", "campaign,attachments,attachments_media,audio,media")
            parameter("fields[campaign]", "name,avatar_photo_url")
            parameter(
                "fields[post]",
                "content,content_json_string,current_user_can_view,embed,image,post_file,post_type,published_at,thumbnail,title",
            )
            parameter("fields[media]", "id,file_name,metadata")
            parameter("page[cursor]", cursor.orEmpty())
            if (creator == null) {
                parameter("filter[is_following]", "true")
            } else {
                parameter("filter[campaign_id]", creator)
                parameter("filter[contains_exclusive_posts]", "true")
                parameter("filter[is_draft]", "false")
                parameter("sort", "-published_at")
            }
            parameter("json-api-use-default-includes", "false")
            parameter("json-api-version", "1.0")
        }
        val included = body["included"].items().associateBy { it["type"].text() to it["id"].text() }
        val all = (body["data"] as? JsonArray)?.toList() ?: throw unexpected(SourceProvider.PATREON)
        val posts = all.mapNotNull { patreonPost(it, included) }
        val next = body["links"]["next"].text()
            ?.let { link -> runCatching { Url(if ("://" in link) link else "https://$link").parameters["page[cursor]"] }.getOrNull() }
        return Page(posts, all.size - posts.size, publishedAt(all.lastOrNull()), next)
    }

    private fun patreonPost(post: JsonElement, included: Map<Pair<String?, String?>, JsonElement>): SubscriptionPostDto? {
        val id = post["id"].text()?.takeIf { it.matches(ID) } ?: return null
        val data = post["attributes"]
        val relations = post["relationships"]
        val media = listOf("attachments_media", "audio", "media").flatMap { key ->
            relations[key]["data"].let { it.items().ifEmpty { listOfNotNull(it) } }
        }.mapNotNull { included["media" to it["id"].text()]?.let { found -> it["id"].text() to found["attributes"] } }.distinctBy { it.first }
        val locked = data["current_user_can_view"].text() == "false"
        val files = media.map { it.second }.filter { isClip(it["file_name"].text()) } +
            relations["attachments"]["data"].items().mapNotNull { included["attachment" to it["id"].text()]?.get("attributes") }
                .filter { isClip(it["name"].text()) }
        val mainFile = data["post_file"].takeIf { isClip(it["name"].text()) || isClip(it["url"].text()?.substringBefore('?')) }
        val text = data["content"].text() ?: data["content_json_string"].text().orEmpty()
        val type = data["post_type"].text().orEmpty()
        // Bei gesperrten Beiträgen verrät nur noch die Art, ob etwas zu hören wäre.
        val playable = CLIP_TYPES.any { it in type } || !locked &&
            (files.isNotEmpty() || mainFile != null || CONTENT_CLIP.containsMatchIn(text) ||
                data["embed"]["url"].text()?.let(GalleryDlDownloader::isKnownPlayer) == true)
        if (!playable) return null
        val campaignId = relations["campaign"]["data"]["id"].text()
        val campaign = included["campaign" to campaignId]?.get("attributes")
        return SubscriptionPostDto(
            provider = SourceProvider.PATREON,
            id = id,
            url = SubscriptionPost(SourceProvider.PATREON, id).url,
            title = data["title"].text() ?: "Patreon-Beitrag $id",
            creator = campaign["name"].text(),
            creatorId = campaignId,
            creatorImageUrl = imageUrl(campaign["avatar_photo_url"]),
            publishedAt = publishedAt(post),
            durationSeconds = files.mapNotNull { duration(it["metadata"]) }.takeIf { it.isNotEmpty() }?.sum() ?: duration(data["post_file"]),
            clips = files.size.takeIf { it > 0 && !locked },
            locked = locked,
            imageUrl = listOf(data["thumbnail"]["url"], data["image"]["thumb_url"], data["image"]["large_url"], data["image"]["url"])
                .firstNotNullOfOrNull(::imageUrl),
        )
    }

    private fun publishedAt(post: JsonElement?): Long? = post["attributes"]["published_at"].text()
        ?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

    // --- Fansly ---------------------------------------------------------------------------------

    private suspend fun fansly(session: String, creator: String?, cursor: String?): Page {
        if (creator == null) {
            return fanslyPage(session, "timeline/home", cursor ?: "0") { parameter("mode", "0") }
        }
        // Ein Profil kann mehrere Wände haben: der Reihe nach, der Seitenanfang merkt sich die aktuelle.
        val walls = fanslyRequest(session, "account") { parameter("ids", creator) }.items().firstOrNull()["walls"].items()
            .sortedBy { it["pos"].text()?.toIntOrNull() ?: 0 }.mapNotNull { it["id"].text() }
        val index = cursor?.substringBefore(':')?.let(walls::indexOf) ?: 0
        val wall = walls.getOrNull(index) ?: return Page(emptyList(), 0, null, null)
        val page = fanslyPage(session, "timelinenew/$creator", cursor?.substringAfter(':') ?: "0") {
            parameter("wallId", wall)
            parameter("contentSearch", "")
        }
        val next = page.next?.let { "$wall:$it" } ?: walls.getOrNull(index + 1)?.let { "$it:0" }
        return Page(page.posts, page.hidden, page.reachesTo, next)
    }

    private suspend fun fanslyPage(session: String, path: String, before: String, configure: HttpRequestBuilder.() -> Unit): Page {
        val response = fanslyRequest(session, path) {
            parameter("before", before)
            parameter("after", "0")
            configure()
        }
        val posts = (response["posts"] as? JsonArray)?.toList() ?: throw unexpected(SourceProvider.FANSLY)
        if (posts.isEmpty()) return Page(emptyList(), 0, null, null)
        // Große Bündel nennen manche Medien nur mit Kennung.
        val known = response["accountMedia"].items().mapNotNull { it["id"].text() }.toSet()
        val missing = response["accountMediaBundles"].items().flatMap { it["bundleContent"].items() }
            .mapNotNull { it["accountMediaId"].text() }.filter { it !in known }.distinct()
        val extra = missing.chunked(MEDIA_BATCH).map { ids -> fanslyRequest(session, "account/media") { parameter("ids", ids.joinToString(",")) } }.filterNotNull()
        val creators = response["accounts"].items().associateBy { it["id"].text() }
        val clips = posts.mapNotNull { fanslyPost(it, creators, listOfNotNull(response) + extra) }
        // Weiter geht es ab dem letzten Beitrag, nicht ab dem ältesten: angeheftete alte stehen ganz oben.
        val ids = posts.mapNotNull { it["id"].text()?.toBigIntegerOrNull() }
        val start = before.toBigIntegerOrNull()?.takeIf { it.signum() > 0 }
        val next = listOfNotNull(ids.lastOrNull(), ids.minOrNull()).firstOrNull { start == null || it < start }
        return Page(clips, posts.size - clips.size, fanslyTime(posts.last()), next?.toString())
    }

    private fun fanslyPost(post: JsonElement, creators: Map<String?, JsonElement>, responses: List<JsonElement>): SubscriptionPostDto? {
        val id = post["id"].text()?.takeIf { it.matches(ID) } ?: return null
        val media = PostInventory.fansly(listOf(post), responses).media
        if (media.isEmpty()) return null
        val open = media.filter { it.accessible }
        val creatorId = post["accountId"].text()
        val creator = creators[creatorId]
        val lengths = (open.ifEmpty { media }).mapNotNull { clip -> clip.files.firstNotNullOfOrNull { duration(it["metadata"]) } }
        return SubscriptionPostDto(
            provider = SourceProvider.FANSLY,
            id = id,
            url = SubscriptionPost(SourceProvider.FANSLY, id).url,
            title = GalleryDlDownloader.fanslyTitle(post["content"].text(), id),
            creator = creator["displayName"].text() ?: creator["username"].text(),
            creatorId = creatorId,
            creatorImageUrl = creator["avatar"]?.let { fanslyImage(listOf(it) + it["variants"].items()) },
            publishedAt = fanslyTime(post),
            durationSeconds = lengths.takeIf { it.isNotEmpty() }?.sum(),
            clips = media.size,
            lockedClips = media.size - open.size,
            locked = open.isEmpty(),
            imageUrl = fanslyImage(media.flatMap { it.files + it.previews }),
        )
    }

    private fun fanslyTime(post: JsonElement): Long? =
        post["createdAt"].text()?.toLongOrNull()?.let { if (it < SECONDS_LIMIT) it * 1000 else it }

    /** Kleinstes Bild, das für die Übersicht reicht. */
    private fun fanslyImage(files: List<JsonElement>): String? = files
        .filter { it["mimetype"].text()?.startsWith("image/") == true && it["locations"].items().isNotEmpty() }
        .sortedBy { file -> (file["width"].text()?.toIntOrNull() ?: 0).let { if (it >= IMAGE_WIDTH) it else Int.MAX_VALUE - it } }
        .firstNotNullOfOrNull { imageUrl(it["locations"].items().first()["location"]) }

    private suspend fun fanslyRequest(session: String, path: String, configure: HttpRequestBuilder.() -> Unit): JsonElement? =
        request(SourceProvider.FANSLY, session, "https://apiv3.fansly.com/api/v1/$path") {
            configure()
            parameter("ngsw-bypass", "true")
            header("fansly-client-ts", System.currentTimeMillis().toString())
        }["response"]

    // --------------------------------------------------------------------------------------------

    private suspend fun request(
        provider: SourceProvider,
        session: String,
        url: String,
        configure: HttpRequestBuilder.() -> Unit,
    ): JsonElement {
        val name = provider.label
        val (status, body) = try {
            val response = http.get(url) {
                signIn(provider, session)
                configure()
            }
            response.status to response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw LibraryException("$name ist gerade nicht erreichbar")
        }
        when {
            status == HttpStatusCode.Unauthorized -> {
                accounts.markExpired(provider, session)
                throw LibraryException("Die Anmeldung bei $name ist abgelaufen. Bitte in der App unter Profil neu verbinden")
            }
            status == HttpStatusCode.Forbidden ->
                throw LibraryException("$name hat die Anfrage verweigert, vielleicht hält die Seite den Server für einen Bot")
            status != HttpStatusCode.OK -> throw LibraryException("$name antwortet gerade nicht richtig (Fehler ${status.value}), bitte später noch einmal")
        }
        return runCatching { ApiJson.parseToJsonElement(body) }.getOrNull()
            ?: throw unexpected(provider)
    }

    /** Eine unverständliche Antwort darf nicht wie eine leere Liste aussehen. */
    private fun unexpected(provider: SourceProvider) =
        LibraryException("${provider.label} hat etwas Unerwartetes geantwortet, bitte später noch einmal")

    private fun isClip(name: String?): Boolean =
        name != null && name.contains('.') && name.substringAfterLast('.').lowercase() in CLIP_EXTENSIONS

    private fun imageUrl(value: JsonElement?): String? = value.text()?.takeIf { it.startsWith("https://") }

    /** Mal ein Objekt, mal ein Text mit JSON darin. */
    private fun duration(metadata: JsonElement?): Double? =
        metadata?.let { DURATION.find(it.text() ?: it.toString()) }?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0 }

    private companion object {
        const val MAX_REQUESTS = 4
        const val ENOUGH = 10
        const val MAX_CURSOR = 500
        const val MEDIA_BATCH = 64
        const val IMAGE_WIDTH = 320
        const val SECONDS_LIMIT = 100_000_000_000L
        val ID = Regex("\\d{1,30}")
        val DURATION = Regex("\"duration(?:_s)?\"\\s*:\\s*\"?([\\d.]+)")
        val CLIP_TYPES = listOf("audio", "video", "podcast")
        val CLIP_EXTENSIONS = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma", "aiff", "mp4", "m4v", "mov", "mkv", "webm", "avi", "m3u8")
        val CONTENT_CLIP = Regex("<(?:video|audio|iframe)\\b|\"type\"\\s*:\\s*\"(?:video|audio)\"")
    }
}
