package de.axelcypher.asmr.server.imports

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.server.auth.sha256Hex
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
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import io.ktor.http.Url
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
        val provider = SubscriptionPost.providerOf(url)
        if (post == null && provider != null) {
            val example = SubscriptionPost(provider, "…").url
            throw DownloadException("Bei ${provider.label} gehen nur einzelne Beiträge, z.B. $example")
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
        val pages = targetDir.resolve("pages").createDirectories()
        val result = runTool(
            // Die Einstellungen samt Sitzung kommen über stdin: so stehen sie weder in der Prozessliste noch auf der Platte.
            listOf(executable, "--config-ignore", "--config-json", "/dev/stdin", "--no-input", "--no-colors", post.url),
            stdin = config(provider, session, dir).toString(),
            // Hierhin schreibt gallery-dl die Antworten der Seite (ohne Kopfzeilen), siehe PostInventory.
            workDir = pages,
        )
        val reason = if (result.exitCode != 0) errorLine(result.output, session) else null
        if (reason != null && "401 Unauthorized" in reason && session != null) {
            accounts.markExpired(provider, session)
            throw DownloadException(accessMessage(provider))
        }
        val meta = dir.resolve(POST_FILE).takeIf { it.exists() }?.let { ApiJson.parseToJsonElement(it.readText()) }
        if (meta == null) {
            throw DownloadException(
                if (reason == null || "NotFoundError" in reason) {
                    "${provider.label} kennt diesen Beitrag nicht (gelöscht oder nicht sichtbar)"
                } else {
                    httpMessage(provider, reason) ?: reason
                },
            )
        }
        if (meta["current_user_can_view"].text() == "false") throw DownloadException(accessMessage(provider))

        val inventory = PostInventory.read(provider, pages)
        val found = withContext(Dispatchers.IO) { collect(post, meta, dir, inventory) }
        val clips = found.clips.toMutableList()
        val broken = FAILED_FILE.findAll(result.output).count { !isImage(it.groupValues[1]) }
        val missing = inventory.oldAttachments.count { it.url !in found.loaded && it.name.lowercase() !in found.loaded } +
            contentMedia(meta).count { it !in found.mediaIds && it !in inventory.attachmentIds }
        // Dieselbe Datei kann in beiden Zahlen stecken, deshalb die größere statt der Summe.
        var failed = inventory.missingAttachments + maxOf(broken, missing)
        if (provider == SourceProvider.FANSLY) {
            // gallery-dl übergeht Medien ohne Bildmaße wie reine Tonspuren; ihre Adresse steht in der Antwort.
            val rest = inventory.media.filter { it.accessible && it.id !in found.mediaIds }
            failed = inventory.unknown
            for (media in rest) {
                val clip = media.directUrl?.let { extra(it, targetDir.resolve("extra-${media.id}")) }
                if (clip == null) failed++ else clips += clip.copy(info = postInfo(post, meta).copy(id = "${post.id}-${media.id}", durationSeconds = clip.info.durationSeconds))
            }
        }
        val players = players(meta)
        val embeds = listOfNotNull(embedUrl(meta, only = clips.isEmpty() && failed == 0)) + players.filter { EMBED_SITE.containsMatchIn(it) }
        val unknownPlayer = players.any { !EMBED_SITE.containsMatchIn(it) }
        val foreignLink = meta["embed"]["url"].text()?.takeIf { embeds.isEmpty() }
        var embedError: String? = null
        embeds.distinct().forEachIndexed { index, embed ->
            val dirForEmbed = targetDir.resolve("embed-$index").createDirectories()
            try {
                val clip = ytDlp.downloadOne(embed, dirForEmbed, referer = PATREON_REFERER)
                if (clips.any { it.info.extractor == clip.info.extractor && it.info.id == clip.info.id }) return@forEachIndexed
                // Behält die Kennung der eingebetteten Seite: dasselbe Video kommt so nicht doppelt.
                clips += clip.copy(
                    info = postInfo(post, meta).copy(extractor = clip.info.extractor, id = clip.info.id, durationSeconds = clip.info.durationSeconds),
                )
            } catch (e: DownloadException) {
                embedError = "Das eingebettete Video ließ sich nicht laden: ${e.message}"
            }
        }

        val locked = inventory.media.count { !it.accessible }
        if (clips.isEmpty()) {
            throw DownloadException(
                when {
                    locked > 0 -> accessMessage(provider)
                    embedError != null && failed == 0 -> embedError
                    reason != null && !reason.startsWith(FAILED_PREFIX) -> httpMessage(provider, reason) ?: reason
                    failed > 0 -> "Die Clips des Beitrags ließen sich nicht laden"
                    found.unreadable > 0 -> "Die Dateien des Beitrags sind defekt oder in einem unbekannten Format"
                    found.silent > 0 -> "Der Beitrag enthält nur Videos ohne Ton"
                    unknownPlayer -> "Der Beitrag enthält nur einen Player, den der Server nicht kennt"
                    inventory.hasArchive -> "Der Beitrag enthält nur ein Archiv (z.B. ZIP), das der Server nicht entpackt"
                    else -> "Der Beitrag enthält weder Audio noch Video"
                },
            )
        }
        if (session != null) {
            // Fansly lädt mit ungültiger Sitzung gar nichts, bei Patreon beweist erst ein bezahlter Beitrag etwas.
            val proven = provider == SourceProvider.FANSLY || (meta["min_cents_pledged_to_view"].text()?.toDoubleOrNull() ?: 0.0) > 0
            if (proven) accounts.markWorking(provider, session) else accounts.confirm(provider)
        }
        val expired = locked > 0 && accounts.recheckExpired(provider)
        val notes = listOfNotNull(
            count(locked, "1 Clip fehlt", "$locked Clips fehlen")
                ?.plus(if (expired) ": die Anmeldung ist abgelaufen" else ": für dein Konto nicht freigeschaltet"),
            count(failed, "1 Clip ließ sich nicht laden", "$failed Clips ließen sich nicht laden")?.plus(", bitte noch einmal importieren"),
            "Ein eingebettetes Video ließ sich nicht laden".takeIf { embedError != null },
            "Der Beitrag enthält einen Player, den der Server nicht kennt".takeIf { unknownPlayer },
            foreignLink?.let { "Der Beitrag verlinkt noch auf ${it.substringBefore('?').take(200)}" },
            count(found.unreadable, "1 Datei ist", "${found.unreadable} Dateien sind")?.plus(" defekt oder in einem unbekannten Format"),
            count(found.silent, "1 Datei ohne Ton ausgelassen", "${found.silent} Dateien ohne Ton ausgelassen"),
            "Ein Archiv (z.B. ZIP) im Beitrag entpackt der Server nicht".takeIf { inventory.hasArchive },
            UNKNOWN_BLOCK.find(result.output)?.let { "Vielleicht fehlt etwas, der Beitrag enthält einen unbekannten Baustein (${it.groupValues[1]})" },
            reason?.takeIf { failed == 0 }?.let { "Vielleicht unvollständig: $it" },
        )
        return Downloads(numbered(clips), notes.joinToString(". ").ifEmpty { null })
    }

    private suspend fun extra(url: String, dir: Path): Download? = try {
        ytDlp.downloadOne(url, dir.createDirectories())
    } catch (_: DownloadException) {
        null
    }

    private fun config(provider: SourceProvider, session: String?, dir: Path) = buildJsonObject {
        putJsonObject("extractor") {
            put("base-directory", dir.toString())
            putJsonArray("directory") {}
            put("filename", "{num:>03}.{extension}")
            put("cookies-update", false)
            put("write-pages", true)
            put("url-metadata", SOURCE_URL)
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
            putJsonObject("ytdl") {
                put("module", "yt_dlp")
                put("format", "bestaudio/best")
                // Sonst gälte ein Clip mit fehlenden Teilstücken als vollständig.
                putJsonObject("raw-options") { put("skip_unavailable_fragments", false) }
            }
        }
        putJsonObject("cache") { put("file", ":memory:") }
    }

    /** [clips] mit Ton; [silent] zählt Dateien ohne hörbaren Ton, [unreadable] solche, die ffmpeg nicht versteht. */
    private class Found(
        val clips: List<Download>,
        val silent: Int,
        val unreadable: Int,
        val mediaIds: Set<String>,
        /** Adressen und Namen (klein geschrieben) der geladenen Dateien. */
        val loaded: Set<String>,
    )

    private fun collect(post: SubscriptionPost, meta: JsonElement, dir: Path, inventory: PostInventory): Found {
        val files = dir.listDirectoryEntries().filter { it.extension !in setOf("json", "part", "ytdl") }.sortedBy { it.name }
            .map { file ->
                val info = dir.resolve("${file.name}.json").takeIf { it.exists() }?.let { ApiJson.parseToJsonElement(it.readText()) }
                file to (info ?: JsonObject(emptyMap()))
            }
        val (images, media) = files.partition { (file, info) -> info["type"].text() == "image_large" || isImage(file.name) }
        val postCover = images.firstNotNullOfOrNull { (file, _) -> toJpeg(file, dir.resolve("cover.jpg")) }
        val base = postInfo(post, meta)
        // Auch der Name zählt: eine Datei, die zugleich Hauptdatei ist, holt gallery-dl nur einmal.
        val loaded = media.flatMap { (file, info) ->
            listOfNotNull(info["file"]["url"].text(), info["filename"].text()?.let { "$it.${file.extension}".lowercase() })
        }.toSet()
        val mediaIds = mutableSetOf<String>()
        val fileIds = mutableMapOf<String, Int>()
        var silent = 0
        var unreadable = 0
        val clips = media.mapNotNull { (source, info) ->
            val mediaId = if (post.provider == SourceProvider.FANSLY) {
                info["file"]["id"].text()?.let { inventory.mediaIdByFile[it] ?: it }
            } else {
                patreonMediaId(info)
            }
            // Dasselbe Video kann Hauptdatei sein und noch einmal im Text stehen.
            if (mediaId != null && !mediaIds.add(mediaId)) return@mapNotNull null
            val audio = when (val sound = extractAudio(source)) {
                is Sound.Found -> sound.file
                Sound.Silent -> null.also { silent++ }
                Sound.Unreadable -> null.also { unreadable++ }
            } ?: return@mapNotNull null
            val name = source.nameWithoutExtension
            val fileId = (if (post.provider == SourceProvider.FANSLY) mediaId else patreonFileId(info, mediaId)) ?: name
            // Zwei Dateien mit derselben Kennung wären sonst ein Clip, und einer ginge still verloren.
            val copy = fileIds.merge(fileId, 1, Int::plus)
            val cover = dir.resolve("cover-$name.jpg").takeIf {
                if (postCover != null) {
                    // Jeder Track bekommt sein eigenes Bild, der Import verschiebt die Datei.
                    postCover.toFile().copyTo(it.toFile())
                    true
                } else {
                    source.extension.lowercase() in LibraryScanner.VIDEO_EXTENSIONS && probe.thumbnail(source, it)
                }
            }
            Download(
                audio, cover,
                base.copy(
                    id = "${post.id}-$fileId" + if (copy == 1) "" else "-$copy",
                    title = listOfNotNull(base.title, clipName(info)).joinToString(" – "),
                    durationSeconds = probe.probe(audio)?.durationSeconds,
                ),
            )
        }
        return Found(clips, silent, unreadable, mediaIds, loaded)
    }

    /** Unterscheidet gleichnamige Clips eines Beitrags. */
    private fun numbered(clips: List<Download>): List<Download> {
        val titles = clips.groupingBy { it.info.title }.eachCount()
        val seen = mutableMapOf<String, Int>()
        return clips.map { clip ->
            val title = clip.info.title
            if (titles.getValue(title) == 1) return@map clip
            val number = seen.merge(title, 1, Int::plus)
            clip.copy(info = clip.info.copy(title = "$title – Teil $number"))
        }
    }

    /** Kennung der Datei, an der ein zweiter Import den Clip wiedererkennt, egal an welcher Stelle er steht. */
    private fun patreonFileId(info: JsonElement, mediaId: String?): String? = info["hash"].text()?.take(12)
        ?: mediaId
        ?: (info["file"]["url"].text() ?: info["file"]["download_url"].text() ?: info[SOURCE_URL].text())?.let { sha256Hex(stableUrl(it)).take(12) }

    private fun patreonMediaId(info: JsonElement): String? = info["file"]["media_id"].text()
        ?: info["file"]["data"]["id"].text()
        ?: info[SOURCE_URL].text()?.let { MEDIA_URL.find(it)?.groupValues?.get(1) }

    /** Kennungen der Audios und Videos im Text eines Patreon-Beitrags. */
    private fun contentMedia(meta: JsonElement): Set<String> = MEDIA_TAG.findAll(meta["content"].text().orEmpty())
        .mapNotNull { MEDIA_URL.find(it.groupValues[1])?.groupValues?.get(1) }.toSet()

    /** Adressen der Player (iframes) im Text eines Patreon-Beitrags. */
    private fun players(meta: JsonElement): List<String> = PLAYER_TAG.findAll(meta["content"].text().orEmpty())
        .map { it.groupValues[1].replace("&amp;", "&").let { url -> if (url.startsWith("//")) "https:$url" else url } }
        // Embedly ist nur eine Hülle, die eigentliche Adresse steckt darin.
        .map { url -> if ("embedly.com/" in url) runCatching { Url(url).parameters["src"] }.getOrNull() ?: url else url }
        .map { if (it.startsWith("//")) "https:$it" else it }
        .toList()

    /** Ohne Signatur und Ablaufzeit. Alte Anhänge (`/file?h=…&i=…`) unterscheiden sich nur in diesen beiden Werten. */
    private fun stableUrl(url: String): String =
        url.substringBefore('?') + url.substringAfter('?', "").split('&').filter { it.startsWith("h=") || it.startsWith("i=") }.sorted().joinToString("&")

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
                title = fanslyTitle(content, post.id),
                uploader = meta["account"]["displayName"].text() ?: meta["account"]["username"].text(),
                durationSeconds = null,
                description = content,
                tags = content?.let { text -> HASHTAG.findAll(text).map { it.groupValues[1] }.toList() }.orEmpty(),
                webpageUrl = post.url,
            )
        }
    }

    /**
     * Bei Patreon eingebettete Player kennt gallery-dl nicht. Neben eigenen Dateien ([only] false) zählen nur
     * bekannte Medienseiten, sonst könnte es auch ein bloßer Link sein.
     */
    private fun embedUrl(meta: JsonElement, only: Boolean): String? {
        val url = meta["embed"]["url"].text()?.takeIf { it.startsWith("https://") } ?: return null
        // Vimeo gibt eingebettete Videos nur über die Player-Adresse heraus.
        VIMEO.find(url)?.let { match ->
            val (id, hash) = match.destructured
            return "https://player.vimeo.com/video/$id" + if (hash.isEmpty()) "" else "?h=$hash"
        }
        return url.takeIf { only || EMBED_SITE.containsMatchIn(it) }
    }

    private fun isImage(name: String) = name.substringAfterLast('.').lowercase() in IMAGE_EXTENSIONS

    private sealed interface Sound {
        class Found(val file: Path) : Sound
        data object Silent : Sound
        data object Unreadable : Sound
    }

    /** Audiospur ohne Neukodierung, wo der Container es zulässt. */
    private fun extractAudio(file: Path): Sound {
        val codec = runMedia(
            listOf(
                "ffprobe", "-v", "quiet", "-format_whitelist", IMPORT_FORMATS, "-select_streams", "a:0",
                "-show_entries", "stream=codec_name", "-of", "default=nw=1:nk=1", file.toString(),
            ),
            PROBE_SECONDS,
        ).output?.decodeToString()?.trim() ?: return Sound.Unreadable
        if (codec.isEmpty() || !audible(file)) return Sound.Silent
        if (file.extension.lowercase() in LibraryScanner.AUDIO_EXTENSIONS) return Sound.Found(file)

        val container = AUDIO_CONTAINERS[codec]
        val target = file.resolveSibling("${file.nameWithoutExtension}-audio.${container ?: "m4a"}")
        val codecOptions = if (container != null) listOf("-c:a", "copy") else listOf("-c:a", "aac", "-b:a", "256k")
        runMedia(
            listOf("ffmpeg", "-v", "quiet", "-y", "-format_whitelist", IMPORT_FORMATS, "-i", file.toString(), "-map", "0:a:0", "-vn") +
                codecOptions + target.toString(),
            CONVERT_SECONDS,
        ).output ?: return Sound.Unreadable
        return Sound.Found(target)
    }

    /** Stumme Videos tragen oft eine leere Tonspur. Bricht beim ersten hörbaren Ton ab; im Zweifel gilt die Datei als hörbar. */
    private fun audible(file: Path): Boolean = runMedia(
        listOf(
            "ffmpeg", "-v", "quiet", "-format_whitelist", IMPORT_FORMATS, "-i", file.toString(), "-map", "0:a:0",
            "-af", "silenceremove=start_periods=1:start_threshold=-80dB", "-t", "0.1", "-f", "s16le", "pipe:1",
        ),
        CONVERT_SECONDS,
    ).output?.isNotEmpty() ?: true

    private fun toJpeg(image: Path, target: Path): Path? {
        runMedia(
            listOf("ffmpeg", "-v", "quiet", "-y", "-format_whitelist", IMAGE_FORMATS, "-i", image.toString(), "-frames:v", "1", target.toString()),
            PROBE_SECONDS,
        ).output
        return target.takeIf { it.exists() && it.fileSize() > 0 }
    }

    /** Verständlicher Text zu einem HTTP-Fehler der Seite; null, wenn [reason] keiner ist. */
    private suspend fun httpMessage(provider: SourceProvider, reason: String): String? {
        val code = HTTP_ERROR.find(reason)?.groupValues?.get(1)?.toInt() ?: return null
        return when {
            code == 403 && (!accounts.isConnected(provider) || accounts.recheckExpired(provider)) -> accessMessage(provider)
            code == 403 -> "${provider.label} hat den Abruf verweigert: kein Zugriff für dein Konto, oder die Seite hält den Server für einen Bot"
            code == 429 || code >= 500 -> "${provider.label} antwortet gerade nicht richtig (Fehler $code), bitte später noch einmal"
            else -> null
        }
    }

    private suspend fun accessMessage(provider: SourceProvider): String {
        val name = provider.label
        return when {
            !accounts.isConnected(provider) -> "$name ist nicht verbunden. Abo-Inhalte brauchen eine Anmeldung: in der App unter Profil"
            accounts.recheckExpired(provider) -> "Die Anmeldung bei $name ist abgelaufen. Bitte in der App unter Profil neu verbinden"
            else -> "Dein Konto bei $name hat keinen Zugriff auf diesen Beitrag"
        }
    }

    internal companion object {
        private const val POST_FILE = "post.json"
        private const val FAILED_PREFIX = "Failed to download"
        private const val SOURCE_URL = "source_url"

        private const val PROBE_SECONDS = 60L
        private const val CONVERT_SECONDS = 1800L
        private const val IMPORT_FORMATS = "$MEDIA_FORMATS,avi,asf,flv,aiff"
        private const val IMAGE_FORMATS = "image2,jpeg_pipe,png_pipe,webp_pipe,gif,gif_pipe,mov"
        private const val MAX_TITLE = 100

        private val IMAGE_EXTENSIONS = listOf("jpg", "jpeg", "png", "gif", "webp", "heic", "avif", "bmp", "svg")
        internal val ARCHIVE_EXTENSIONS = listOf("zip", "rar", "7z")
        internal val SKIPPED_EXTENSIONS = IMAGE_EXTENSIONS + ARCHIVE_EXTENSIONS + listOf("psd", "pdf", "txt", "doc", "docx", "epub")
        private val AUDIO_CONTAINERS =
            mapOf("aac" to "m4a", "alac" to "m4a", "mp3" to "mp3", "opus" to "opus", "vorbis" to "ogg", "flac" to "flac")

        private const val PATREON_REFERER = "https://www.patreon.com/"
        private val HTTP_ERROR = Regex("['(](\\d{3}) ")
        private val MEDIA_URL = Regex("patreon\\.com/api/(?:video|media)/([\\w-]+)")
        private val MEDIA_TAG = Regex("<(?:video|audio)\\b[^>]*?\\ssrc=\"([^\"]+)")
        private val PLAYER_TAG = Regex("<iframe\\b[^>]*?\\ssrc=\"([^\"]+)")
        private val UNKNOWN_BLOCK = Regex("\\[tiptap]\\[warning] Unsupported content type '([\\w-]+)'")
        private val FAILED_FILE = Regex("$FAILED_PREFIX (\\S+)")
        private val VIMEO = Regex("^https://(?:www\\.)?vimeo\\.com/(\\d+)(?:/([\\da-f]+))?")
        private val EMBED_SITE = Regex("^https://(?:[\\w-]+\\.)*(?:youtube\\.com|youtu\\.be|vimeo\\.com|soundcloud\\.com|bandcamp\\.com|dailymotion\\.com|streamable\\.com|vids\\.io)/")
        private val MACHINE_NAME = Regex("[0-9a-fA-F-]{16,}|\\d*")
        private val HASHTAG = Regex("#([\\p{L}\\p{N}_]+)")

        private fun count(n: Int, one: String, many: String): String? = if (n == 0) null else if (n == 1) one else many

        /** Letzte Fehlerzeile ohne Zugangsdaten: signierte Adressen und die Sitzung gehören nicht in Datenbank und Log. */
        internal fun errorLine(output: String, session: String?): String {
            // Warum eine einzelne Datei scheitert, meldet gallery-dl nur als Warnung.
            val errors = output.lines().filter { "[error]" in it || "[downloader." in it && "][warning]" in it }
                .map { it.substringAfter("[error]").substringAfter("][warning]").trim() }
            // "Failed to download 001.mp4" steht zuletzt, der Grund davor.
            val line = (errors.lastOrNull { !it.startsWith(FAILED_PREFIX) } ?: errors.lastOrNull())
                // Übrig bleibt etwa ein Absturz; die Zeilen mit Pfaden sind bloß geladene Dateien.
                ?: output.lines().map { it.trim() }
                    .lastOrNull { it.isNotEmpty() && !it.startsWith("/") && !it.startsWith("#") && "][info]" !in it && "][debug]" !in it }
                ?: "Ein Teil des Beitrags war nicht abrufbar"
            return line.let { if (session != null) it.replace(session, "***") else it }
                .replace(Regex("\\?[^\\s'\")]+"), "?…").trim().take(500)
        }

        internal fun isKnownPlayer(url: String) = EMBED_SITE.containsMatchIn(url)

        /** Fansly kennt keine Titel, die erste Zeile des Textes dient als solcher. */
        internal fun fanslyTitle(content: String?, id: String): String =
            content?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }?.let(::shorten) ?: "Fansly-Beitrag $id"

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
