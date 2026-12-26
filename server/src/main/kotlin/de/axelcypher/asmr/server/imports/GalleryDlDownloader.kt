package de.axelcypher.asmr.server.imports

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.server.library.FfmpegProbe
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.library.MEDIA_FORMATS
import de.axelcypher.asmr.server.library.runMedia
import de.axelcypher.asmr.server.sources.SourceAccounts
import de.axelcypher.asmr.server.sources.SubscriptionPost
import de.axelcypher.asmr.server.sources.label
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

/** Beiträge von Patreon und Fansly lädt gallery-dl, alles andere yt-dlp. */
class SourceDownloader(private val posts: GalleryDlDownloader, private val other: Downloader) : Downloader {
    override suspend fun download(url: String, targetDir: Path): Downloads {
        val post = SubscriptionPost.parse(url)
        if (post == null && SubscriptionPost.providerOf(url) == SourceProvider.FANSLY) {
            throw DownloadException("Bei Fansly gehen nur einzelne Beiträge: https://fansly.com/post/…")
        }
        return if (post != null) posts.download(post, targetDir) else other.download(url, targetDir)
    }
}

/**
 * Lädt alle Clips eines Beitrags mit der gespeicherten Anmeldung und behält davon den Ton. Was das Konto
 * nicht sehen darf, bleibt weg; Fansly-Vorschauen gelten nicht als Ersatz.
 */
class GalleryDlDownloader(
    private val executable: String,
    private val accounts: SourceAccounts,
    private val ytDlp: YtDlpDownloader,
) {
    private val probe = FfmpegProbe()

    suspend fun download(post: SubscriptionPost, targetDir: Path): Downloads {
        val provider = post.provider
        val session = accounts.session(provider)
        if (session == null && provider == SourceProvider.FANSLY) throw DownloadException(accessMessage(provider))

        val dir = targetDir.resolve("post").createDirectories()
        val result = runTool(
            // Die Einstellungen samt Sitzung kommen über stdin: so stehen sie weder in der Prozessliste noch auf der Platte.
            listOf(executable, "--config-ignore", "--config-json", "/dev/stdin", "--no-input", "--no-colors", post.url),
            stdin = config(provider, session, dir).toString(),
        )
        if (result.exitCode != 0) {
            val reason = errorLine(result.output, session)
            if ("401 Unauthorized" in reason && session != null) {
                accounts.markExpired(provider)
                throw DownloadException(accessMessage(provider))
            }
            if (DENIED.containsMatchIn(reason)) throw DownloadException("${accessMessage(provider)} ($reason)")
            if ("NotFoundError" in reason) throw DownloadException(unknownPost(provider))
            throw DownloadException(reason)
        }

        val meta = dir.resolve(POST_FILE).takeIf { it.exists() }?.let { ApiJson.parseToJsonElement(it.readText()) }
            ?: throw DownloadException(unknownPost(provider))
        if (meta["current_user_can_view"].text() == "false") throw DownloadException(accessMessage(provider))

        val (clips, silent) = withContext(Dispatchers.IO) { collect(post, meta, dir) }
        val locked = LOCKED.findAll(result.output).count()
        if (clips.isNotEmpty()) return Downloads(clips, missingNote(locked, silent))

        embedUrl(meta)?.let { url ->
            val embedded = ytDlp.downloadOne(url, targetDir.resolve("embed").createDirectories(), referer = "https://www.patreon.com/")
            val info = postInfo(post, meta).copy(durationSeconds = embedded.info.durationSeconds)
            return Downloads(listOf(embedded.copy(info = info)))
        }
        throw DownloadException(
            when {
                locked > 0 -> accessMessage(provider)
                silent > 0 -> "Der Beitrag enthält nur Videos ohne Ton"
                else -> "Der Beitrag enthält weder Audio noch Video"
            },
        )
    }

    private fun config(provider: SourceProvider, session: String?, dir: Path) = buildJsonObject {
        putJsonObject("extractor") {
            put("base-directory", dir.toString())
            putJsonArray("directory") {}
            put("filename", "{num:>03}.{extension}")
            put("cookies-update", false)
            putJsonArray("postprocessors") {
                addJsonObject { put("name", "metadata"); put("event", "post"); put("filename", POST_FILE) }
                addJsonObject { put("name", "metadata") }
            }
            putJsonObject("patreon") {
                putJsonArray("files") { listOf("image_large", "postfile", "attachments", "content").forEach { add(it) } }
                put("image-filter", "type == 'image_large' or extension.lower() not in (${SKIPPED_EXTENSIONS.joinToString(",") { "'$it'" }})")
                if (provider == SourceProvider.PATREON && session != null) putJsonObject("cookies") { put("session_id", session) }
            }
            putJsonObject("fansly") {
                put("previews", false)
                put("image-filter", "file['type'] != 'image'")
                if (provider == SourceProvider.FANSLY) put("token", session)
            }
        }
        putJsonObject("downloader") {
            put("mtime", false)
            putJsonObject("ytdl") { put("module", "yt_dlp"); put("format", "bestaudio/best") }
        }
        putJsonObject("cache") { put("file", ":memory:") }
    }

    /** Die Clips mit Ton und die Zahl der Dateien ohne Tonspur, die wegfallen. */
    private fun collect(post: SubscriptionPost, meta: JsonElement, dir: Path): Pair<List<Download>, Int> {
        val files = dir.listDirectoryEntries().filter { it.extension != "json" && it.extension != "part" }.sortedBy { it.name }
            .map { it to ApiJson.parseToJsonElement(dir.resolve("${it.name}.json").readText()) }
        val (images, media) = files.partition { (_, info) -> info["type"].text() == "image_large" }
        val postCover = images.firstNotNullOfOrNull { (file, _) -> toJpeg(file, dir.resolve("cover.jpg")) }
        val clips = media.mapNotNull { (file, info) -> extractAudio(file)?.let { Triple(file, it, info) } }

        val base = postInfo(post, meta)
        val downloads = clips.mapIndexed { index, (source, audio, info) ->
            val cover = if (postCover != null) {
                // Jeder Track bekommt sein eigenes Bild, der Import verschiebt die Datei.
                dir.resolve("cover-$index.jpg").also { postCover.toFile().copyTo(it.toFile()) }
            } else {
                dir.resolve("cover-$index.jpg").takeIf {
                    source.extension.lowercase() in LibraryScanner.VIDEO_EXTENSIONS && probe.thumbnail(source, it)
                }
            }
            Download(
                audio, cover,
                base.copy(
                    id = clipId(post, index, info),
                    title = if (clips.size == 1) base.title else "${base.title} – ${clipName(info) ?: "Teil ${index + 1}"}",
                    durationSeconds = probe.probe(audio)?.durationSeconds,
                ),
            )
        }
        return downloads to media.size - clips.size
    }

    /**
     * Kennung, an der ein zweiter Import den Clip wiedererkennt. Der erste Clip bei Patreon behält die
     * Nummer des Beitrags, wie yt-dlp sie früher vergeben hat.
     */
    private fun clipId(post: SubscriptionPost, index: Int, info: JsonElement): String = when (post.provider) {
        SourceProvider.FANSLY -> "${post.id}-${info["file"]["id"].text() ?: (index + 1)}"
        SourceProvider.PATREON -> if (index == 0) post.id else "${post.id}-${info["hash"].text()?.take(12) ?: (index + 1)}"
    }

    /** Anhänge bei Patreon tragen oft den eigentlichen Namen der Variante, z.B. "No Talking.mp3". */
    private fun clipName(info: JsonElement): String? =
        info["filename"].text()?.takeIf { info["type"].text() == "attachment" && !it.matches(MACHINE_NAME) }

    private fun postInfo(post: SubscriptionPost, meta: JsonElement): SourceInfo = when (post.provider) {
        SourceProvider.PATREON -> SourceInfo(
            id = post.id,
            extractor = "patreon",
            title = meta["title"].text() ?: "Patreon-Beitrag ${post.id}",
            uploader = meta["campaign"]["name"].text() ?: meta["creator"]["full_name"].text(),
            durationSeconds = null,
            description = meta["content"].text()?.let(::plainText),
            tags = (meta["tags"] as? JsonArray).orEmpty().mapNotNull { it.text() },
            webpageUrl = post.url,
        )
        SourceProvider.FANSLY -> {
            val content = meta["content"].text()
            SourceInfo(
                id = post.id,
                extractor = "fansly",
                title = content?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }?.let(::shorten)
                    ?: "Fansly-Beitrag ${post.id}",
                uploader = meta["account"]["displayName"].text() ?: meta["account"]["username"].text(),
                durationSeconds = null,
                description = content,
                tags = content?.let { text -> HASHTAG.findAll(text).map { it.groupValues[1] }.toList() }.orEmpty(),
                webpageUrl = post.url,
            )
        }
    }

    /** Bei Patreon eingebettete Player (YouTube, Vimeo) kennt gallery-dl nicht. */
    private fun embedUrl(meta: JsonElement): String? = meta["embed"]["url"].text()?.takeIf { it.startsWith("https://") }

    /** Audiospur ohne Neukodierung, wo der Container es zulässt; null, wenn die Datei keinen Ton hat. */
    private fun extractAudio(file: Path): Path? {
        val codec = runMedia(
            listOf(
                "ffprobe", "-v", "quiet", "-format_whitelist", MEDIA_FORMATS, "-select_streams", "a:0",
                "-show_entries", "stream=codec_name", "-of", "default=nw=1:nk=1", file.toString(),
            ),
            PROBE_SECONDS,
        ).output?.decodeToString()?.trim()?.ifEmpty { null } ?: return null
        if (file.extension.lowercase() in LibraryScanner.AUDIO_EXTENSIONS) return file

        val container = AUDIO_CONTAINERS[codec]
        val target = file.resolveSibling("${file.nameWithoutExtension}-audio.${container ?: "m4a"}")
        val codecOptions = if (container != null) listOf("-c:a", "copy") else listOf("-c:a", "aac", "-b:a", "256k")
        runMedia(
            listOf("ffmpeg", "-v", "quiet", "-y", "-format_whitelist", MEDIA_FORMATS, "-i", file.toString(), "-map", "0:a:0", "-vn") +
                codecOptions + target.toString(),
            CONVERT_SECONDS,
        ).output ?: throw DownloadException("Der Ton aus ${file.name} ließ sich nicht herauslösen")
        return target
    }

    private fun toJpeg(image: Path, target: Path): Path? {
        runMedia(
            listOf("ffmpeg", "-v", "quiet", "-y", "-format_whitelist", IMAGE_FORMATS, "-i", image.toString(), "-frames:v", "1", target.toString()),
            PROBE_SECONDS,
        ).output
        return target.takeIf { it.exists() && it.fileSize() > 0 }
    }

    private suspend fun accessMessage(provider: SourceProvider): String {
        val name = provider.label
        return when {
            !accounts.isConnected(provider) -> "$name ist nicht verbunden. Abo-Inhalte brauchen eine Anmeldung: in der App unter Profil"
            accounts.recheckExpired(provider) -> "Die Anmeldung bei $name ist abgelaufen. Bitte in der App unter Profil neu verbinden"
            else -> "Dein Konto bei $name hat keinen Zugriff auf diesen Beitrag"
        }
    }

    private fun unknownPost(provider: SourceProvider) = "${provider.label} kennt diesen Beitrag nicht (gelöscht oder nicht sichtbar)"

    internal companion object {
        private const val POST_FILE = "post.json"
        private const val PROBE_SECONDS = 60L
        private const val CONVERT_SECONDS = 1800L
        private const val IMAGE_FORMATS = "image2,jpeg_pipe,png_pipe,webp_pipe,gif,gif_pipe,mov"
        private const val MAX_TITLE = 100

        private val SKIPPED_EXTENSIONS =
            listOf("jpg", "jpeg", "png", "gif", "webp", "heic", "avif", "bmp", "svg", "psd", "pdf", "txt", "doc", "docx", "zip", "rar", "7z", "epub")
        private val AUDIO_CONTAINERS =
            mapOf("aac" to "m4a", "alac" to "m4a", "mp3" to "mp3", "opus" to "opus", "vorbis" to "ogg", "flac" to "flac")

        private val DENIED = Regex("'40[13] ")
        private val LOCKED = Regex("No format available|Failed to extract media")
        private val MACHINE_NAME = Regex("[0-9a-fA-F-]{16,}|\\d*")
        private val HASHTAG = Regex("#([\\p{L}\\p{N}_]+)")

        private fun missingNote(locked: Int, silent: Int): String? = listOfNotNull(
            when (locked) {
                0 -> null
                1 -> "1 Clip des Beitrags fehlt: für dein Konto nicht freigeschaltet"
                else -> "$locked Clips des Beitrags fehlen: für dein Konto nicht freigeschaltet"
            },
            when (silent) {
                0 -> null
                1 -> "1 Datei ohne Ton ausgelassen"
                else -> "$silent Dateien ohne Ton ausgelassen"
            },
        ).joinToString(". ").ifEmpty { null }

        /** Letzte Fehlerzeile ohne Zugangsdaten: signierte Adressen und die Sitzung gehören nicht in Datenbank und Log. */
        internal fun errorLine(output: String, session: String?): String {
            val errors = output.lines().filter { "[error]" in it }.map { it.substringAfter("[error]").trim() }
            // "Failed to download 001.mp4" steht zuletzt, der Grund davor.
            val line = (errors.lastOrNull { !it.startsWith("Failed to download") } ?: errors.lastOrNull())
                ?: output.trim().takeLast(500).ifEmpty { "gallery-dl ist ohne Meldung gescheitert" }
            return line.let { if (session != null) it.replace(session, "***") else it }
                .replace(Regex("\\?[^\\s'\")]+"), "?…").trim().take(500)
        }

        internal fun plainText(html: String): String? = html
            .replace(Regex("(?i)<br\\s*/?>|</(?:p|li|h\\d|div)>"), "\n")
            .replace(Regex("<[^>]*>"), "")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
            .replace(Regex("\n{3,}"), "\n\n").trim().ifEmpty { null }

        private fun shorten(title: String): String =
            if (title.length <= MAX_TITLE) title else title.take(MAX_TITLE).substringBeforeLast(' ').trimEnd() + " …"
    }
}

private operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)
private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
