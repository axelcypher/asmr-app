package de.axelcypher.asmr.server.imports

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.SourceProvider
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

/**
 * Was laut Antwort der Seite im Beitrag steckt. gallery-dl übergeht manches ohne Meldung; erst der Vergleich
 * damit zeigt, ob ein Import vollständig ist.
 */
class PostInventory private constructor(
    /** Audio und Video bei Fansly, ohne Bilder. */
    val media: List<Media> = emptyList(),
    /** Im Beitrag genannte Medien, zu denen die Seite nichts geliefert hat. */
    val unknown: Int = 0,
    /** Clips im Anhang bei Patreon, für die es keine Adresse gibt. */
    val missingAttachments: Int = 0,
    /** Clips im Anhang älterer Patreon-Beiträge; ob sie ladbar sind, zeigt erst der Versuch. */
    val oldAttachments: List<OldAttachment> = emptyList(),
    /** Was als Anhang oder Hauptdatei schon geladen wird, auch wenn es im Text noch einmal vorkommt. */
    val attachmentIds: Set<String> = emptySet(),
    val hasArchive: Boolean = false,
) {
    class OldAttachment(val name: String, val url: String)

    /** [directUrl] fehlt bei Streams. */
    class Media(
        val id: String,
        val accessible: Boolean,
        val directUrl: String?,
        /** Das Medium samt aller Qualitätsstufen und Vorschaubilder. */
        val files: List<JsonElement>,
        val previews: List<JsonElement>,
    ) {
        val fileIds: Set<String> = files.mapNotNull { it["id"].text() }.toSet()
    }

    /** gallery-dl nennt die gewählte Qualitätsstufe; die Kennung des Mediums bleibt auch bei einer anderen gleich. */
    val mediaIdByFile: Map<String, String> = media.flatMap { m -> m.fileIds.map { it to m.id } }.toMap()

    companion object {
        /** Attachments anderer Art (Umfragen, geteilte Beiträge, Trinkgeldziele) sind keine Medien. */
        private val MEDIA_TYPES = setOf(null, "1", "2")

        /** [dir] enthält die Antworten, wie gallery-dl sie mit `write-pages` ablegt. */
        fun read(provider: SourceProvider, dir: Path): PostInventory {
            val pages = dir.listDirectoryEntries("*.txt").mapNotNull { file ->
                runCatching { ApiJson.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull()
            }
            return if (provider == SourceProvider.FANSLY) pages.mapNotNull { it["response"] }.let { answers -> fansly(answers.flatMap { it["posts"].items() }, answers) } else patreon(pages)
        }

        /** Bestand von [posts]; [responses] sind die Antworten mit den Medien dazu. */
        fun fansly(posts: List<JsonElement>, responses: List<JsonElement>): PostInventory {
            val known = responses.flatMap { (it as? JsonArray ?: it["accountMedia"]).items() }.associateBy { it["id"].text() }
            val bundles = responses.flatMap { it["accountMediaBundles"].items() }.associateBy { it["id"].text() }
            val ids = posts.flatMap { it["attachments"].items() }
                .filter { it["contentType"].text() in MEDIA_TYPES }
                .flatMap { attachment ->
                    val id = attachment["contentId"].text()
                    bundles[id]?.get("bundleContent")?.items()?.map { it["accountMediaId"].text() } ?: listOf(id)
                }.filterNotNull().distinct()
            val media = ids.mapNotNull { id -> known[id]?.let { id to it } }
                .filter { (_, entry) -> entry["media"]["mimetype"].text()?.startsWith("image/") != true }
                .map { (id, entry) ->
                    val media = entry["media"]
                    val files = listOfNotNull(media) + media["variants"].items()
                    val playable = files.filter { file ->
                        file["locations"].items().isNotEmpty() && file["mimetype"].text()?.startsWith("image/") != true
                    }
                    Media(
                        id = id,
                        accessible = playable.isNotEmpty(),
                        directUrl = playable.map { it["locations"].items().first() }.firstOrNull { it["metadata"] == null }
                            ?.get("location").text()?.takeIf { it.startsWith("https://") },
                        files = files,
                        previews = listOfNotNull(entry["preview"]) + entry["preview"]["variants"].items(),
                    )
                }
            return PostInventory(media, unknown = ids.count { it !in known })
        }

        private fun patreon(pages: List<JsonElement>): PostInventory {
            val post = pages.firstOrNull { it["data"]["type"].text() == "post" } ?: return PostInventory()
            val included = post["included"].items().filter { it["type"].text() == "media" }.associateBy { it["id"].text() }
            val attachments = post["data"]["relationships"]["attachments_media"]["data"].items()
                .mapNotNull { included[it["id"].text()]?.get("attributes") }
            val includedOld = post["included"].items().filter { it["type"].text() == "attachment" }.associateBy { it["id"].text() }
            val old = post["data"]["relationships"]["attachments"]["data"].items()
                .mapNotNull { includedOld[it["id"].text()]?.get("attributes") }
                .map { OldAttachment(it["name"].text().orEmpty(), it["url"].text().orEmpty()) }
            fun extension(name: String?) = name.orEmpty().substringAfterLast('.', "").lowercase()
            val names = attachments.map { it["file_name"].text() } + old.map { it.name } + post["data"]["attributes"]["post_file"]["name"].text()
            val attachmentIds = post["data"]["relationships"]["attachments_media"]["data"].items().mapNotNull { it["id"].text() } +
                post["data"]["attributes"]["post_file"]["media_id"].text()
            return PostInventory(
                attachmentIds = attachmentIds.filterNotNull().toSet(),
                missingAttachments = attachments.count {
                    it["download_url"].text() == null && extension(it["file_name"].text()) !in GalleryDlDownloader.SKIPPED_EXTENSIONS
                },
                oldAttachments = old.filter { extension(it.name) !in GalleryDlDownloader.SKIPPED_EXTENSIONS },
                hasArchive = names.any { extension(it) in GalleryDlDownloader.ARCHIVE_EXTENSIONS },
            )
        }
    }
}

internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)
internal fun JsonElement?.items(): List<JsonElement> = (this as? JsonArray).orEmpty()
internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
