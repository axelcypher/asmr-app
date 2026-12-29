package de.axelcypher.asmr.server.imports

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.server.DEFAULT_MAX_UPLOAD_BYTES
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

data class SourceInfo(
    val id: String,
    val extractor: String,
    val title: String,
    val uploader: String?,
    val durationSeconds: Double?,
    val description: String?,
    val tags: List<String>,
    val webpageUrl: String,
    /** Der Link führte zu mehreren Einträgen, dies ist der erste. */
    val fromList: Boolean = false,
)

data class Download(val audio: Path, val cover: Path?, val info: SourceInfo)

/** Alle Clips einer Adresse; [note] sagt, was davon fehlt. */
data class Downloads(val clips: List<Download>, val note: String? = null)

fun interface Downloader {
    /** Lädt Audio, Cover und Metadaten nach [targetDir]; mindestens ein Clip, sonst [DownloadException]. */
    suspend fun download(url: String, targetDir: Path): Downloads
}

class DownloadException(message: String) : Exception(message)

internal data class ToolResult(val exitCode: Int, val output: String)

/** Startet ein Ladeprogramm, gibt ihm [stdin] und sammelt seine Ausgabe; nach [timeout] wird es beendet. */
internal suspend fun runTool(command: List<String>, stdin: String = "", workDir: Path? = null, timeout: Duration = 4.hours): ToolResult =
    killedOnCancel { onStart ->
        val process = ProcessBuilder(command).directory(workDir?.toFile()).redirectErrorStream(true)
            // yt-dlp ginge sonst zu den dort genannten Rechnern trotz --proxy direkt.
            .apply { environment().keys.removeAll { it.equals("no_proxy", ignoreCase = true) } }
            .start()
        onStart(process)
        // Der Wächter beendet einen hängenden Prozess und damit auch das Lesen der Ausgabe.
        val timedOut = AtomicBoolean()
        val watchdog = CompletableFuture.supplyAsync(
            { timedOut.set(true); process.kill() },
            CompletableFuture.delayedExecutor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS),
        )
        try {
            // Beendet sich das Programm vor dem Lesen, zählt seine Ausgabe, nicht die geplatzte Pipe.
            runCatching { process.outputStream.use { it.write(stdin.toByteArray()) } }
            val output = process.inputStream.bufferedReader().readText()
            val exit = process.waitFor()
            if (timedOut.get()) {
                throw DownloadException("${Path.of(command.first()).name} hat zu lange gebraucht (mehr als $timeout)")
            }
            ToolResult(exit, output)
        } finally {
            watchdog.cancel(false)
            process.destroyForcibly()
        }
    }

private fun Process.kill() {
    descendants().forEach(ProcessHandle::destroyForcibly)
    destroyForcibly()
}

/** Führt [block] aus und beendet das gemeldete Programm beim Abbrechen: das Lesen seiner Ausgabe allein ließe sich nicht unterbrechen. */
private suspend fun <T> killedOnCancel(block: (onStart: (Process) -> Unit) -> T): T = coroutineScope {
    val started = AtomicReference<Process>()
    val stopped = AtomicBoolean()
    val killer = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            stopped.set(true)
            started.get()?.kill()
        }
    }
    try {
        runInterruptible(Dispatchers.IO) {
            block { process ->
                started.set(process)
                if (stopped.get()) process.kill()
            }
        }
    } finally {
        killer.cancel()
    }
}

/**
 * Lädt mit yt-dlp nur die Audiospur (ohne Neukodierung) samt Thumbnail und Info-JSON; Dateien über
 * [maxBytes] lehnt er ab. [proxy] ist die Adresse eines [PublicProxy]; null lädt ohne ihn (nur für Tests).
 */
class YtDlpDownloader(
    private val executable: String,
    private val proxy: String? = null,
    private val maxBytes: Long = DEFAULT_MAX_UPLOAD_BYTES,
) : Downloader {

    override suspend fun download(url: String, targetDir: Path): Downloads {
        val clip = downloadOne(url, targetDir)
        return Downloads(listOf(clip), "Der Link führt zu einer Liste, importiert ist nur der erste Eintrag".takeIf { clip.info.fromList })
    }

    /** [referer] brauchen eingebettete Player, die nur auf bestimmten Seiten laufen. */
    suspend fun downloadOne(url: String, targetDir: Path, referer: String? = null): Download {
        val result = runTool(
            buildList {
                add(executable)
                proxy?.let { addAll(listOf("--proxy", it)) }
                // Zeigt der Link nur auf eine Liste, hilft --no-playlist nicht: dann nur ihr erster Eintrag.
                add("--no-playlist")
                addAll(listOf("--playlist-items", "1"))
                add("--no-write-playlist-metafiles")
                // Ein Livestream liefe bis zu seinem Ende und hielte alle anderen Importe auf.
                addAll(listOf("--match-filters", NOT_LIVE))
                addAll(listOf("--max-filesize", maxBytes.toString()))
                add("--no-progress")
                referer?.let { addAll(listOf("--referer", it)) }
                addAll(listOf("--format", "bestaudio$VIA_PROXY/best$VIA_PROXY"))
                add("--extract-audio")
                add("--write-thumbnail")
                addAll(listOf("--convert-thumbnails", "jpg"))
                add("--write-info-json")
                addAll(listOf("--output", targetDir.resolve("media.%(ext)s").toString()))
                add("--")
                add(url)
            },
            timeout = TIMEOUT,
        )
        if (result.exitCode != 0) {
            val reason = result.output.lines().lastOrNull { it.startsWith("ERROR") } ?: result.output.takeLast(500)
            throw DownloadException(reason.trim())
        }
        if ("does not pass filter ($NOT_LIVE)" in result.output) {
            throw DownloadException("Livestreams lassen sich nicht importieren, erst die Aufzeichnung danach")
        }
        if (TOO_LARGE in result.output) {
            throw DownloadException("Die Datei ist zu groß, höchstens ${maxBytes / (1024 * 1024)} MB")
        }
        return collect(targetDir)
    }

    private fun collect(dir: Path): Download {
        val files = dir.listDirectoryEntries()
        val infoFile = files.firstOrNull { it.name.endsWith(".info.json") }
            ?: throw DownloadException("yt-dlp hat keine Metadaten geschrieben")
        val cover = files.firstOrNull { it.name.endsWith(".jpg") }
        val audio = files.firstOrNull { it != infoFile && it != cover && !it.name.endsWith(".part") }
            ?: throw DownloadException("yt-dlp hat keine Audiodatei geschrieben")
        val info = ApiJson.decodeFromString<YtDlpInfo>(infoFile.readText())
        return Download(audio, cover, info.toSourceInfo())
    }

    @Serializable
    private data class YtDlpInfo(
        val id: String,
        @SerialName("extractor_key") val extractor: String = "generic",
        val title: String,
        val uploader: String? = null,
        val channel: String? = null,
        val duration: Double? = null,
        val description: String? = null,
        val tags: List<String> = emptyList(),
        @SerialName("webpage_url") val webpageUrl: String,
        val playlist: String? = null,
        @SerialName("playlist_count") val playlistCount: Int? = null,
    ) {
        fun toSourceInfo() = SourceInfo(
            id = id,
            extractor = extractor.lowercase(),
            title = title,
            uploader = channel ?: uploader,
            durationSeconds = duration,
            description = description,
            tags = tags,
            webpageUrl = webpageUrl,
            fromList = playlist != null && playlistCount != 1,
        )
    }

    private companion object {
        const val NOT_LIVE = "!is_live"
        const val TOO_LARGE = "File is larger than max-filesize"

        /** Importe laufen nacheinander, ein hängender hält alle anderen auf. */
        val TIMEOUT = 2.hours

        /** rtmp, rtsp und mms laden eigene Programme am Proxy vorbei. */
        const val VIA_PROXY = "[protocol!^=rt][protocol!^=mms]"
    }
}
