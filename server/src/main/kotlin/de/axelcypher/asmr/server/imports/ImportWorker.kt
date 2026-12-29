package de.axelcypher.asmr.server.imports

import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.server.db.ImportStore
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.NewItem
import de.axelcypher.asmr.server.library.LibraryScanner
import de.axelcypher.asmr.server.library.MEDIA_MISSING
import de.axelcypher.asmr.server.library.SidecarMetadata
import de.axelcypher.asmr.server.library.Sidecars
import de.axelcypher.asmr.server.library.isIgnored
import de.axelcypher.asmr.server.library.mediaMissing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.relativeTo

/** Arbeitet Import-Jobs nacheinander ab, damit die Downloads den Server nicht parallel fluten. */
class ImportWorker(
    private val imports: ImportStore,
    private val items: ItemStore,
    private val downloader: Downloader,
    private val tempDir: Path,
    private val mediaDir: Path,
    /** Mit dem [de.axelcypher.asmr.server.library.LibraryScanner] geteilt. */
    private val libraryLock: Mutex,
    /** Grund, warum dieser Import nicht laufen darf; geprüft erst beim Start, weil sich bis dahin etwas ändern kann. */
    private val refuse: suspend (ImportJobDto) -> String? = { null },
) {
    private val log = LoggerFactory.getLogger(ImportWorker::class.java)
    private val queue = Channel<Long>(Channel.UNLIMITED)

    @Volatile
    private var running: Pair<Long, Job>? = null

    fun start(scope: CoroutineScope): Job = scope.launch {
        imports.abortInterrupted(MAX_ATTEMPTS, "Zweimal durch einen Neustart des Servers unterbrochen, bitte neu importieren")
        imports.unfinished().forEach { queue.send(it.id) }
        for (jobId in queue) {
            val run = launch(start = CoroutineStart.LAZY) {
                // Ein Fehler hier (Datenbank, Aufräumen) darf die übrigen Importe nicht mitreißen.
                try {
                    process(jobId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("Import {} mit unerwartetem Fehler beendet", jobId, e)
                }
            }
            running = jobId to run
            run.join()
        }
    }

    /** Bricht einen wartenden oder laufenden Import ab; false, wenn er schon zu Ende ist. */
    suspend fun cancel(jobId: Long): Boolean {
        val aborted = imports.abort(jobId, "Abgebrochen")
        if (aborted) running?.takeIf { it.first == jobId }?.second?.cancel()
        return aborted
    }

    fun enqueue(jobId: Long) {
        queue.trySend(jobId)
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    suspend fun process(jobId: Long) {
        val job = imports.get(jobId) ?: return
        if (!imports.begin(jobId)) return
        val workDir = tempDir.resolve("import-$jobId")
        try {
            refuse(job)?.let { throw DownloadException(it) }
            checkMedia()
            workDir.deleteRecursively()
            workDir.createDirectories()
            val downloads = downloader.download(job.url, workDir)
            // Ab hier zu Ende bringen: ein Abbruch ließe Dateien ohne Eintrag zurück.
            withContext(NonCancellable) {
                val itemIds = downloads.clips.map { store(it) }
                imports.setStatus(jobId, ImportStatus.DONE, itemId = itemIds.first(), error = downloads.note)
                log.info("Import {} fertig: {} -> Items {}", jobId, job.url, itemIds)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Import {} fehlgeschlagen: {}", jobId, e.message)
            imports.setStatus(jobId, ImportStatus.FAILED, error = e.message ?: e::class.simpleName)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private suspend fun checkMedia() {
        if (mediaMissing(items, mediaDir)) throw DownloadException(MEDIA_MISSING)
    }

    private suspend fun store(download: Download): Long = libraryLock.withLock {
        checkMedia()
        val info = download.info
        val sourceKey = "${info.extractor}:${info.id}"
        items.idBySourceKey(sourceKey)?.let { return@withLock it }

        val folder = mediaDir.resolve(visibleName(info.uploader ?: "Unbekannt")).createDirectories()
        val baseName = "${visibleName(info.title)} [${safeName(info.id)}]"
        // Derselbe Clip kann schon hochgeladen oder von Hand abgelegt sein, auch mit eigenen Metadaten.
        LibraryScanner.MEDIA_EXTENSIONS.map { folder.resolve("$baseName.$it") }.filter { it.exists() }.forEach { existing ->
            val id = items.idByAudioPath(relativePath(existing))
                ?: throw DownloadException("${existing.fileName} liegt schon im Medienordner, bitte die Bibliothek scannen")
            items.setSourceKey(id, sourceKey)
            return@withLock id
        }
        val audio = move(download.audio, folder.resolve("$baseName.${download.audio.extension}"))
        val cover = download.cover?.let { move(it, folder.resolve("$baseName.jpg")) }

        val levels = TriggerTags.detect(info.title, info.description, info.tags)
        Sidecars.write(audio, SidecarMetadata(info.title, info.uploader, levels.takeIf { it.isNotEmpty() }, info.webpageUrl, description = info.description))
        items.add(
            NewItem(
                title = info.title,
                creator = info.uploader,
                durationSeconds = info.durationSeconds,
                audioPath = relativePath(audio),
                coverPath = cover?.let(::relativePath),
                description = info.description,
                sourceUrl = info.webpageUrl,
                sourceKey = sourceKey,
                levels = levels,
            ),
        )
    }

    /**
     * Temp-Ordner und NFS-Share liegen auf verschiedenen Dateisystemen: Move ist dort Copy + Delete. Der
     * versteckte Zwischenname verhindert, dass ein Abbruch eine halbe Datei als Track hinterlässt.
     */
    private fun move(source: Path, target: Path): Path {
        val temp = target.resolveSibling(".import.part")
        try {
            Files.move(source, temp, StandardCopyOption.REPLACE_EXISTING)
            return Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun relativePath(file: Path) = file.relativeTo(mediaDir).toString().replace('\\', '/')

    companion object {
        /** So oft darf ein Import laufen, wenn der Server dabei jedes Mal endet; sonst hinge er womöglich ewig fest. */
        private const val MAX_ATTEMPTS = 2

        private val UNSAFE = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

        /** Dateisysteme begrenzen Namen auf 255 Bytes, nicht Zeichen; dazu kommen noch Kennung und Endung. */
        private const val MAX_NAME_BYTES = 180

        fun safeName(value: String): String =
            shortened(value.replace(UNSAFE, "_").trim().trim('.')).ifEmpty { "_" }

        /** Wie [safeName]; was wie ein versteckter oder System-Ordner aussähe (`@name`), überginge der Scan. */
        fun visibleName(value: String): String = safeName(value).let { if (isIgnored(it)) "_$it" else it }

        /** Kürzt nur zwischen ganzen Zeichen, ein halbes Emoji ergäbe einen ungültigen Dateinamen. */
        private fun shortened(name: String): String {
            var end = 0
            var bytes = 0
            while (end < name.length) {
                val next = name.offsetByCodePoints(end, 1)
                bytes += name.substring(end, next).toByteArray().size
                if (next > 120 || bytes > MAX_NAME_BYTES) break
                end = next
            }
            return name.substring(0, end)
        }
    }
}
