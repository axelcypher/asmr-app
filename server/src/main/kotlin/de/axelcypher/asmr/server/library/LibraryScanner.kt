package de.axelcypher.asmr.server.library

import de.axelcypher.asmr.api.DETECTED_TRIGGER_LEVEL
import de.axelcypher.asmr.api.UploadRequest
import de.axelcypher.asmr.api.normalizeSkips
import de.axelcypher.asmr.server.auth.sha256Hex
import de.axelcypher.asmr.server.db.FolderPathOwner
import de.axelcypher.asmr.server.db.ItemRecord
import de.axelcypher.asmr.server.db.ItemStore
import de.axelcypher.asmr.server.db.NewItem
import de.axelcypher.asmr.server.db.commonEnd
import de.axelcypher.asmr.server.db.folderOf
import de.axelcypher.asmr.server.db.folders
import de.axelcypher.asmr.server.db.normalizeLevels
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.imports.TriggerTags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.relativeTo
import kotlin.time.Duration

data class ScanResult(val found: Int, val added: Int, val removed: Int, val updated: Int = 0, val moved: Int = 0)

class LibraryException(message: String) : Exception(message)

/** Platte voll, NAS weg, keine Rechte: liegt am Server, nicht an der Anfrage. */
class StorageException(cause: IOException) : Exception(cause.toString(), cause)

internal inline fun <T> storing(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw StorageException(e)
}

/**
 * Alles, was Dateien im Medienordner anfasst: Scan, Abgleich von Cover und Metadaten-Datei,
 * Verschieben, Ordner anlegen. Teilt sich [libraryLock] mit dem Import, damit keine Datei doppelt
 * eingetragen oder während eines Imports verschoben wird.
 *
 * Cover-Reihenfolge: Bild mit dem Namen des Tracks, sonst `cover.*`/`folder.*` im Ordner, sonst (bei
 * Videos) ein erzeugtes Vorschaubild; danach greift beim Ausliefern noch das Creator-Profilbild.
 */
class LibraryScanner(
    private val items: ItemStore,
    private val mediaDir: Path,
    private val coverDir: Path,
    private val probe: MediaProbe,
    private val libraryLock: Mutex,
    /** Speichern Ordnerpfade und wandern mit, wenn ein Ordner auf dem NAS umbenannt wird. */
    private val folderOwners: List<FolderPathOwner> = emptyList(),
) {
    private val log = LoggerFactory.getLogger(LibraryScanner::class.java)
    private val running = Mutex()
    private val imageStamp = AtomicLong(System.currentTimeMillis())

    /** Steigt mit jeder Änderung an einem Bild; die App hängt den Wert an Bild-URLs, um ihren Cache zu umgehen. */
    val imageVersion: Long get() = imageStamp.get()

    /** Zuletzt gesehenes Änderungsdatum je Cover: von Hand ersetzte Bilder behalten ihren Pfad. */
    private val coverTimes = ConcurrentHashMap<String, Long>()

    /** Änderungsdatum und Größe je Datei, als ihre Angaben zuletzt gelesen wurden. */
    private val mediaStamps = ConcurrentHashMap<String, Pair<FileTime, Long>>()

    fun imagesChanged() {
        imageStamp.updateAndGet { maxOf(it + 1, System.currentTimeMillis()) }
    }

    fun start(scope: CoroutineScope, interval: Duration): Job = scope.launch {
        while (isActive) {
            runCatching { scan() }.onFailure { log.warn("Scan fehlgeschlagen", it) }
            delay(interval)
        }
    }

    /** Läuft höchstens einmal gleichzeitig; ein zweiter Aufruf wartet und scannt dann erneut. */
    suspend fun scan(): ScanResult = running.withLock {
        val files = withContext(Dispatchers.IO) { mediaFiles() }
        val present = files.map(::relativePath).toSet()
        // Ist das NAS nicht gemountet, wirkt der Ordner leer: dann nichts verschieben oder löschen.
        val moved = if (files.isEmpty()) 0 else followMoves(files, present)
        val known = items.audioPaths()
        if (files.isNotEmpty() && known.size >= MIN_KNOWN_FOR_LOSS && mediaMissing(items, mediaDir)) {
            // Auch nichts eintragen, sonst wäre beim nächsten Scan ein Track da und die übrigen gälten als gelöscht.
            log.warn("Scan abgebrochen: {} Von Hand gelöschte Tracks bitte in der Verwaltung entfernen", MEDIA_MISSING)
            return@withLock ScanResult(files.size, 0, 0, 0, moved)
        }
        var added = 0
        for (file in files) {
            val relative = relativePath(file)
            if (relative in known) continue
            libraryLock.withLock {
                // Erneut prüfen: ein Import könnte die Datei gerade eingetragen haben.
                if (file.exists() && items.idByAudioPath(relative) == null) {
                    items.add(describe(file, relative))
                    added++
                }
            }
        }
        val removed = if (files.isEmpty()) 0 else removeMissing(present)
        val updated = if (files.isEmpty()) 0 else syncExisting()
        log.info(
            "Scan: {} Dateien, {} neu, {} verschoben, {} entfernt, {} aktualisiert",
            files.size, added, moved, removed, updated,
        )
        ScanResult(files.size, added, removed, updated, moved)
    }

    /**
     * Prüft billig (ein Verzeichnis lesen), ob ein Ordner noch zur Datenbank passt: gleiche Dateien
     * direkt darin, und alle bekannten Unterordner existieren noch. Fängt Umbenennungen auf dem NAS ab,
     * ohne bei jedem Aufruf alles zu scannen.
     */
    suspend fun isStale(folder: String): Boolean {
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val known = items.audioPaths().filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        val knownFiles = known.filter { '/' !in it }.toSet()
        val knownFolders = known.filter { '/' in it }.map { it.substringBefore('/') }.toSet()
        return withContext(Dispatchers.IO) {
            val dir = mediaDir.resolve(folder)
            if (!dir.isDirectory()) return@withContext known.isNotEmpty()
            val entries = dir.listDirectoryEntries().filterNot { isIgnored(it.name) }
            val diskFiles = entries.filter { it.isRegularFile() && it.extension.lowercase() in MEDIA_EXTENSIONS }
                .map { it.name }.toSet()
            val diskFolders = entries.filter { it.isDirectory() }.map { it.name }.toSet()
            diskFiles != knownFiles || !diskFolders.containsAll(knownFolders)
        }
    }

    /**
     * Ein Track, der verschwunden ist, und eine neue Datei gleichen Namens woanders gelten als
     * verschoben (z.B. Ordner auf dem NAS umbenannt): nur der Pfad ändert sich, Favoriten und
     * Bewertung bleiben. Nur bei eindeutigem Namen, sonst lieber neu anlegen.
     */
    private suspend fun followMoves(files: List<Path>, present: Set<String>): Int = libraryLock.withLock {
        val known = items.audioPathsById()
        val knownPaths = known.map { it.second }.toSet()
        val newByName = files.filter { relativePath(it) !in knownPaths }.groupBy { it.name }
        // exists: seit dem Einlesen kann ein Upload oder Import dazugekommen sein.
        val missing = known.filter { (_, path) -> path !in present && !mediaDir.resolve(path).exists() }
        val missingByName = missing.groupBy { it.second.substringAfterLast('/') }
        // Für Sperren zählt auch, was nicht eindeutig ist: dann der Ort, dessen Ordner am ehesten passen.
        val moves = missing.flatMap { (_, old) ->
            val places = newByName[old.substringAfterLast('/')].orEmpty().map(::relativePath).groupBy { commonEnd(folders(old), folders(it)) }
            places.maxByOrNull { it.key }?.value.orEmpty().map { old to it }
        }
        if (moves.isNotEmpty()) {
            val stayed = present.intersect(knownPaths)
            folderOwners.forEach { it.filesMoved(moves, stayed) }
        }
        val renames = mutableListOf<Pair<String, String>>()
        for ((name, gone) in missingByName) {
            val candidates = newByName[name] ?: continue
            if (gone.size != 1 || candidates.size != 1) continue
            val target = candidates.single()
            withContext(Dispatchers.IO) { items.setPaths(gone.single().first, relativePath(target), findCover(target)) }
            imagesChanged()
            renames += gone.single().second to relativePath(target)
        }
        if (renames.isNotEmpty()) followRenamedFolders(renames, present)
        renames.size
    }

    /**
     * Leitet aus verschobenen Tracks umbenannte Ordner ab (gemeinsames Ende der Pfade abschneiden:
     * `A/Alt/x/t.mp3` -> `A/Neu/x/t.mp3` heißt `A/Alt` -> `A/Neu`) und zieht alles nach, was Ordnerpfade
     * speichert (Zugriffsregeln, Kategorien, Ambiente). Nur eindeutige Zuordnungen; Sperren hat vorher
     * schon [FolderPathOwner.filesMoved] gesetzt.
     */
    private suspend fun followRenamedFolders(moves: List<Pair<String, String>>, present: Set<String>) {
        val mapping = moves.map { (old, new) -> renamedPrefix(old, new) }
            .filter { (from, to) -> from.isNotEmpty() && to.isNotEmpty() }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.distinct().size == 1 }
            .mapValues { it.value.first() }
        for ((from, to) in mapping) {
            // Liegen dort noch Tracks, wurden nur einzelne verschoben: die Sperre des Ordners muss bleiben.
            if (present.any { it.startsWith("$from/") }) continue
            folderOwners.forEach { it.renameFolder(from, to) }
            log.info("Ordner umbenannt: {} -> {}", from, to)
        }
    }

    /** Schreibt die aktuellen Metadaten eines Items in seine Metadaten-Datei, nach [change] an der Datenbank. */
    suspend fun saveMetadata(id: Long, change: suspend () -> Unit = {}) = libraryLock.withLock {
        val before = items.record(id) ?: throw LibraryException("Nicht gefunden")
        // Unter der Sperre, sonst setzt ein Scan die Änderung aus der noch alten Datei zurück.
        change()
        val record = items.record(id)!!
        try {
            withContext(Dispatchers.IO) { storing { Sidecars.write(mediaDir.resolve(record.audioPath), record.toSidecar()) } }
        } catch (e: StorageException) {
            items.restore(before)
            throw e
        }
    }

    /**
     * Wie [saveMetadata] für viele Tracks auf einmal: [change] liefert die IDs der geänderten. Ein Fehler bei
     * einem Track hält die übrigen nicht auf, sonst setzte der nächste Scan sie alle zurück.
     */
    suspend fun changeTracks(change: suspend () -> List<Long>) = libraryLock.withLock {
        val records = change().mapNotNull { items.record(it) }
        val errors = withContext(Dispatchers.IO) {
            records.mapNotNull { record ->
                runCatching { storing { Sidecars.write(mediaDir.resolve(record.audioPath), record.toSidecar()) } }.exceptionOrNull()
            }
        }
        errors.firstOrNull()?.let { throw it }
    }

    /**
     * Verschiebt Track, passendes Cover und Metadaten-Datei nach [folder] (relativ zum Medienordner)
     * und bestimmt das Cover am neuen Ort neu.
     */
    suspend fun move(id: Long, folder: String) = libraryLock.withLock {
        val record = items.record(id) ?: throw LibraryException("Nicht gefunden")
        val targetDir = resolveFolder(folder)
        val source = mediaDir.resolve(record.audioPath)
        val targetFolder = if (targetDir == mediaDir.normalize()) "" else relativePath(targetDir)
        if (folderOf(record.audioPath) == targetFolder) return@withLock
        val target = targetDir.resolve(source.fileName)
        withContext(Dispatchers.IO) {
            requireFreeName(target)
            storing {
                createDirectories(targetDir)
                val companions = companions(source)
                Files.move(source, target)
                companions.forEach { Files.move(it, targetDir.resolve(it.fileName)) }
            }
            thumbnailPath(source).deleteIfExists()
            items.setPaths(id, relativePath(target), findCover(target))
        }
        imagesChanged()
    }

    /**
     * Legt [jpeg] als eigenes Bild neben den Track und ersetzt ein vorhandenes; null entfernt das eigene
     * Bild, dann gilt wieder die Cover-Reihenfolge.
     */
    suspend fun setOwnCover(id: Long, jpeg: ByteArray?) = libraryLock.withLock {
        val audio = mediaDir.resolve(items.record(id)?.audioPath ?: throw LibraryException("Nicht gefunden"))
        val name = audio.nameWithoutExtension
        // Auf dem NAS umbenannt oder NAS nicht da: das Bild fände seinen Track nicht wieder.
        if (!withContext(Dispatchers.IO) { audio.isRegularFile() }) throw LibraryException("Die Datei liegt nicht mehr dort, bitte erst scannen")
        if (Sidecars.hasTwin(audio)) throw LibraryException("Eine zweite Datei heißt auch $name und würde das Bild mitbenutzen")
        if (name.lowercase() in FOLDER_COVER_NAMES) throw LibraryException("Ein Bild namens $name gilt für den ganzen Ordner")
        withContext(Dispatchers.IO) {
            val target = audio.resolveSibling("$name.jpg")
            storing {
                if (jpeg != null) {
                    // Erst vollständig schreiben: ein Abbruch lässt das alte Bild unversehrt.
                    val temp = target.resolveSibling(".${sha256Hex(name).take(16)}.part")
                    try {
                        Files.write(temp, jpeg)
                        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(temp)
                    }
                }
                ownImages(audio).filter { jpeg == null || it != target }.forEach { Files.deleteIfExists(it) }
            }
            if (jpeg != null) coverTimes[relativePath(target)] = target.toFile().lastModified()
            items.setCover(id, findCover(audio))
        }
        imagesChanged()
    }

    private fun ownImages(audio: Path) =
        IMAGE_EXTENSIONS.map { audio.resolveSibling("${audio.nameWithoutExtension}.$it") }.filter { it.isRegularFile() }

    /**
     * Bilder und Metadaten-Datei, die nur zu [audio] gehören; was eine zweite Mediendatei gleichen
     * Namens mitbenutzt, gehört nicht dazu.
     */
    private fun companions(audio: Path): List<Path> {
        return buildList {
            Sidecars.ownPathFor(audio).takeIf { it.isRegularFile() }?.let(::add)
            if (Sidecars.hasTwin(audio)) return@buildList
            addAll(ownImages(audio))
            Sidecars.pathFor(audio).takeIf { it.isRegularFile() }?.let(::add)
        }
    }

    /**
     * Löscht einen Track mit seinen eigenen Dateien (Bild gleichen Namens, Metadaten-Datei, erzeugtes
     * Vorschaubild). Ordner-Cover bleiben, sie gehören allen Tracks im Ordner.
     */
    suspend fun delete(id: Long) = libraryLock.withLock {
        val record = items.record(id) ?: throw LibraryException("Nicht gefunden")
        withContext(Dispatchers.IO) {
            val audio = mediaDir.resolve(record.audioPath)
            // Achtung: Path ist selbst Iterable<Path>, "liste + pfad" würde die Namensteile anhängen.
            val generated = record.coverPath?.takeIf { it.startsWith(DATA_COVER_PREFIX) }
                ?.let { coverDir.resolve(it.removePrefix(DATA_COVER_PREFIX)) }
            val files = buildList {
                addAll(companions(audio))
                generated?.let(::add)
                add(audio)
            }
            storing { files.forEach { Files.deleteIfExists(it) } }
        }
        items.delete(id)
    }

    /** Prüft vor dem Hochladen, was sich ohne die Datei prüfen lässt. */
    suspend fun checkUpload(request: UploadRequest) {
        val target = uploadTarget(request)
        withContext(Dispatchers.IO) { requireFreeName(target) }
    }

    private fun uploadTarget(request: UploadRequest): Path {
        val extension = request.fileName.substringAfterLast('.', "").lowercase()
        if (extension !in MEDIA_EXTENSIONS) {
            throw LibraryException("Dateityp nicht unterstützt; möglich sind ${MEDIA_EXTENSIONS.sorted().joinToString()}")
        }
        if (request.sourceUrl?.let { HTTP_URL.containsMatchIn(it) } == false) {
            throw LibraryException("sourceUrl muss eine http(s)-Adresse sein")
        }
        val folder = request.folder ?: visibleName(request.creator?.takeIf { it.isNotBlank() } ?: UPLOAD_FOLDER)
        val baseName = visibleName(request.fileName.replace('\\', '/').substringAfterLast('/').substringBeforeLast('.'))
        return resolveFolder(folder).resolve("$baseName.$extension")
    }

    /**
     * Track, Metadaten-Datei und Cover gehören über den Namen ohne Endung zusammen: `regen.wav` neben
     * `regen.mp3` würde dessen Metadaten übernehmen und beim Löschen mitnehmen.
     */
    private fun requireFreeName(target: Path) {
        val dir = target.parent
        if (!dir.exists()) return
        if (!dir.isDirectory()) throw LibraryException("Ungültiger Ordner: dort liegt eine Datei")
        val name = target.nameWithoutExtension
        val taken = storing { dir.listDirectoryEntries() }.firstOrNull {
            it.name.equals(Sidecars.pathFor(target).name, ignoreCase = true) ||
                it.name.equals(Sidecars.ownPathFor(target).name, ignoreCase = true) ||
                it.nameWithoutExtension.equals(name, ignoreCase = true) &&
                it.extension.lowercase().let { ext -> ext in MEDIA_EXTENSIONS || ext in IMAGE_EXTENSIONS }
        }
        if (taken != null) throw LibraryException("Im Zielordner gibt es schon ${taken.name}")
    }

    /**
     * Nimmt eine hochgeladene Datei ([source], außerhalb des Medienordners) in die Bibliothek auf und
     * liefert die ID des Tracks. Überschreibt nie eine vorhandene Datei.
     */
    suspend fun addUpload(source: Path, request: UploadRequest): Long {
        val target = uploadTarget(request)
        withContext(Dispatchers.IO) { probe.probe(source) } ?: throw LibraryException("Keine lesbare Audio- oder Videodatei")
        // Unter verstecktem Namen aufs NAS kopieren: das dauert, also ohne Sperre, und ein Abbruch
        // hinterlässt keinen halben Track.
        val temp = target.resolveSibling(".${sha256Hex(source.name).take(16)}.part")
        try {
            withContext(Dispatchers.IO) {
                requireFreeName(target)
                storing {
                    createDirectories(target.parent)
                    Files.move(source, temp, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            return libraryLock.withLock {
                if (mediaMissing(items, mediaDir)) throw LibraryException(MEDIA_MISSING)
                addPrepared(temp, target, request)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { Files.deleteIfExists(temp) } }
        }
    }

    private suspend fun addPrepared(temp: Path, target: Path, request: UploadRequest): Long {
        withContext(Dispatchers.IO) {
            requireFreeName(target)
            storing { Files.move(temp, target) }
        }
        try {
            val metadata = SidecarMetadata(
                title = request.title?.trim()?.ifEmpty { null },
                creator = request.creator?.trim()?.ifEmpty { null },
                levels = request.levels?.let(::normalizeLevels),
                rated = request.levels?.let { true },
                sourceUrl = request.sourceUrl,
                description = request.description?.ifBlank { null },
            )
            withContext(Dispatchers.IO) { storing { Sidecars.write(target, metadata) } }
            return items.add(describe(target, relativePath(target)))
        } catch (e: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                listOf(target, Sidecars.pathFor(target)).forEach { file -> runCatching { Files.deleteIfExists(file) } }
            }
            throw e
        }
    }

    private fun createDirectories(dir: Path) = try {
        dir.createDirectories()
    } catch (e: FileAlreadyExistsException) {
        throw LibraryException("Ungültiger Ordner: dort liegt eine Datei")
    }

    /** Datei- oder Ordnername ohne Sonderzeichen, den der Scan nicht als versteckt übergeht. */
    private fun visibleName(name: String): String =
        ImportWorker.visibleName(name).let {
            // Dateisysteme begrenzen Namen auf 255 Bytes, Endungen wie .asmr.json.tmp kommen noch dazu.
            var short = it
            while (short.toByteArray().size > 200) short = short.dropLast(if (short.last().isLowSurrogate()) 2 else 1)
            short.trimEnd()
        }

    /** Legt einen (auch verschachtelten) Ordner an. */
    suspend fun createFolder(folder: String) {
        val dir = resolveFolder(folder)
        if (dir == mediaDir) throw LibraryException("Ordnername fehlt")
        withContext(Dispatchers.IO) { storing { createDirectories(dir) } }
    }

    /** [folder] in der Schreibweise, in der die Bibliothek Pfade speichert; null, wenn es ihn nicht gibt. */
    suspend fun existingFolder(folder: String): String? {
        val dir = resolveFolder(folder)
        return withContext(Dispatchers.IO) { if (dir.isDirectory()) relativePath(dir) else null }
    }

    /** Alle Unterordner (rekursiv, relativ), auch leere; versteckte Ordner ausgenommen. */
    suspend fun folders(): List<String> = withContext(Dispatchers.IO) {
        if (!mediaDir.isDirectory()) return@withContext emptyList()
        Files.walk(mediaDir).use { stream ->
            stream.filter { it != mediaDir && it.isDirectory() }
                .map(::relativePath)
                .filter { path -> path.split('/').none(::isIgnored) }
                .toList()
        }
    }

    /** `cover.*`/`folder.*` eines Ordners, relativ zum Medienordner. */
    fun folderCover(folder: String): String? {
        val dir = runCatching { resolveFolder(folder) }.getOrNull() ?: return null
        return folderCoverIn(dir)?.let(::relativePath)
    }

    private fun resolveFolder(folder: String): Path {
        val clean = folder.replace('\\', '/').trim().trim('/')
        if (clean.split('/').any { it == ".." || isIgnored(it) }) throw LibraryException("Ungültiger Ordner")
        if (clean.split('/').any { it.toByteArray().size > 255 }) throw LibraryException("Ordnername zu lang")
        val dir = try {
            mediaDir.resolve(clean).normalize()
        } catch (e: InvalidPathException) {
            throw LibraryException("Ungültiger Ordner")
        }
        if (!dir.startsWith(mediaDir.normalize())) throw LibraryException("Ungültiger Ordner")
        return dir
    }

    private suspend fun removeMissing(present: Set<String>): Int {
        var removed = 0
        for ((id, path) in items.audioPathsById()) {
            // Verschwunden oder inzwischen in einem ignorierten Ordner (z.B. @eaDir): Eintrag entfernen.
            if (path !in present && (!mediaDir.resolve(path).exists() || path.split('/').any(::isIgnored))) {
                items.delete(id)
                removed++
            }
        }
        return removed
    }

    /** Übernimmt geänderte Metadaten-Dateien und neu hinzugekommene oder entfernte Cover. */
    private suspend fun syncExisting(): Int {
        var updated = 0
        for ((id, _) in items.audioPathsById()) {
            // Je Track unter der Sperre und frisch gelesen, damit keine Änderung dazwischen verloren geht.
            if (libraryLock.withLock { items.record(id)?.let { syncTrack(it) } == true }) updated++
        }
        return updated
    }

    /** Der Scan kann eine Datei mitten im Kopieren erwischt haben: ohne Länge noch einmal lesen, sobald sie sich ändert. */
    private suspend fun readAgain(record: ItemRecord): Boolean {
        val file = mediaDir.resolve(record.audioPath)
        val now = withContext(Dispatchers.IO) { runCatching { stamp(file) }.getOrNull() } ?: return false
        if (mediaStamps[record.audioPath] == now) return false
        val fresh = describe(file, record.audioPath)
        items.setDuration(record.id, fresh.durationSeconds ?: return false)
        // Gibt es eine Metadaten-Datei, sind Titel und Co. schon richtig.
        if (withContext(Dispatchers.IO) { Sidecars.read(file) } == null) {
            items.updateMetadata(record.id, fresh.title, fresh.creator, fresh.levels, fresh.description)
        }
        return true
    }

    private fun stamp(file: Path) = Files.getLastModifiedTime(file) to Files.size(file)

    private fun Pair<FileTime, Long>.asText() = "${first.toMillis()}:$second"

    /** Wurde die Datei unter gleichem Namen ausgetauscht? Merkt sich dabei ihren jetzigen Stand. */
    private suspend fun wasReplaced(known: ItemRecord): Boolean {
        val now = withContext(Dispatchers.IO) { runCatching { stamp(mediaDir.resolve(known.audioPath)) }.getOrNull() }?.asText() ?: return false
        val before = known.fileStamp ?: mediaStamps[known.audioPath]?.asText()
        if (now != known.fileStamp) items.setFileStamp(known.id, now)
        return before != null && before != now
    }

    private suspend fun syncTrack(known: ItemRecord): Boolean {
        val replaced = wasReplaced(known)
        val reread = (known.durationSeconds == null || replaced) && readAgain(known)
        // Das Vorschaubild eines Videos ist neu, sein Pfad nicht.
        if (reread && replaced) imagesChanged()
        val record = if (reread) items.record(known.id)!! else known
        val file = mediaDir.resolve(record.audioPath)
        val (cover, sidecar) = withContext(Dispatchers.IO) { findCover(file) to Sidecars.read(file) }
        var changed = reread
        if (cover != record.coverPath) {
            items.setCover(record.id, cover)
            imagesChanged()
            changed = true
        }
        if (cover != null && !cover.startsWith(DATA_COVER_PREFIX)) {
            val time = withContext(Dispatchers.IO) { mediaDir.resolve(cover).toFile().lastModified() }
            val seen = coverTimes.put(cover, time)
            if (seen != null && seen != time) imagesChanged()
        }
        if (sidecar != null) {
            val title = sidecar.title?.takeIf { it != record.title }
            val creator = sidecar.creator?.takeIf { it != record.creator }
            val levels = sidecar.levels?.let(::normalizeLevels)?.takeIf { it != record.levels }
            val description = sidecar.description?.takeIf { it != record.description }
            if (title != null || creator != null || levels != null || description != null) {
                items.updateMetadata(record.id, title, creator, levels, description)
                changed = true
            }
            val ambient = sidecar.ambient ?: false
            if (ambient != record.ambient) {
                items.setAmbient(record.id, ambient)
                changed = true
            }
            val skips = normalizeSkips(sidecar.skips.orEmpty(), record.durationSeconds)
            if (skips != record.skips) {
                items.setSkips(record.id, skips)
                changed = true
            }
        }
        val rated = sidecar?.rated ?: false
        if (rated && !record.rated) {
            items.setRated(record.id, true)
            changed = true
        }
        return changed
    }

    private fun mediaFiles(): List<Path> {
        if (!mediaDir.isDirectory()) return emptyList()
        return Files.walk(mediaDir).use { stream ->
            stream.filter { it.isRegularFile() && it.extension.lowercase() in MEDIA_EXTENSIONS }
                .filter { path -> path.relativeTo(mediaDir).none { isIgnored(it.toString()) } }
                .toList()
        }
    }

    /** Liest die Angaben einer Datei; [mediaStamps] merkt sich den Stand davor, sie könnte noch kopiert werden. */
    private suspend fun describe(file: Path, relative: String): NewItem {
        withContext(Dispatchers.IO) { runCatching { mediaStamps[relative] = stamp(file) } }
        val (info, sidecar) = withContext(Dispatchers.IO) {
            runCatching { probe.probe(file) }.getOrNull() to Sidecars.read(file)
        }
        val title = sidecar?.title ?: info?.title ?: cleanTitle(file.nameWithoutExtension)
        val segments = relative.split('/')
        val creator = sidecar?.creator ?: info?.artist ?: segments.takeIf { it.size >= 2 }?.first()?.takeIf { it != UPLOAD_FOLDER }
        val description = sidecar?.description ?: info?.comment
        return NewItem(
            title = title,
            creator = creator,
            durationSeconds = info?.durationSeconds,
            audioPath = relative,
            coverPath = withContext(Dispatchers.IO) {
                // Unter diesem Pfad lag vielleicht früher ein anderes Video.
                thumbnailPath(file).deleteIfExists()
                findCover(file)
            },
            description = description,
            sourceUrl = sidecar?.sourceUrl,
            ambient = sidecar?.ambient ?: false,
            sourceKey = null,
            levels = sidecar?.levels?.let(::normalizeLevels) ?: TriggerTags.detect(title, description, emptyList()),
            // Ältere Metadaten-Dateien kennen das Feld nicht; andere Stärken als die der Erkennung sind von Hand.
            rated = sidecar?.rated ?: sidecar?.levels.orEmpty().values.any { it != DETECTED_TRIGGER_LEVEL },
            skips = sidecar?.skips.orEmpty(),
        )
    }

    private fun findCover(file: Path): String? {
        ownImages(file).firstOrNull()?.let { return relativePath(it) }
        folderCoverIn(file.parent)?.let { return relativePath(it) }
        if (file.extension.lowercase() !in VIDEO_EXTENSIONS) return null
        val target = thumbnailPath(file)
        if (!target.exists() && !probe.thumbnail(file, target)) return null
        return DATA_COVER_PREFIX + target.fileName
    }

    private fun thumbnailPath(file: Path): Path = coverDir.resolve("${sha256Hex(relativePath(file)).take(24)}.jpg")

    private fun folderCoverIn(dir: Path): Path? {
        if (!dir.isDirectory()) return null
        return dir.listDirectoryEntries().filter { it.isRegularFile() }
            .filter { it.nameWithoutExtension.lowercase() in FOLDER_COVER_NAMES && it.extension.lowercase() in IMAGE_EXTENSIONS }
            .minByOrNull { FOLDER_COVER_NAMES.indexOf(it.nameWithoutExtension.lowercase()) }
    }

    private fun relativePath(file: Path) = file.relativeTo(mediaDir).toString().replace('\\', '/')

    private fun ItemRecord.toSidecar() =
        SidecarMetadata(
            title, creator, levels.takeIf { it.isNotEmpty() || rated }, sourceUrl, ambient.takeIf { it }, description,
            rated.takeIf { it }, skips.takeIf { it.isNotEmpty() },
        )

    companion object {
        /** Ab so vielen bekannten Tracks gilt „alle weg, aber etwas Neues da“ als Ausfall des NAS statt als Aufräumen. */
        private const val MIN_KNOWN_FOR_LOSS = 10

        /** Cover, die im Datenordner statt auf dem NAS liegen (erzeugte Video-Vorschauen). */
        const val DATA_COVER_PREFIX = "@covers/"

        /** Für hochgeladene Clips ohne Creator und Ordner; der Name ist deshalb kein Creator. */
        const val UPLOAD_FOLDER = "Uploads"

        val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "m4b", "aac", "opus", "ogg", "oga", "flac", "wav", "mka")
        val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "m4v")
        val MEDIA_EXTENSIONS = AUDIO_EXTENSIONS + VIDEO_EXTENSIONS
        val IMAGE_EXTENSIONS = listOf("jpg", "jpeg", "png", "webp")
        private val HTTP_URL = Regex("^https?://", RegexOption.IGNORE_CASE)
        private val FOLDER_COVER_NAMES = listOf("cover", "folder")
        private val TRAILING_ID = Regex("\\s*\\[[A-Za-z0-9_-]{6,}]$")

        /** "Rain Tapping [dQw4w9WgXcQ]" -> "Rain Tapping"; Unterstriche werden Leerzeichen. */
        fun cleanTitle(fileName: String): String =
            fileName.replace(TRAILING_ID, "").replace('_', ' ').trim().ifEmpty { fileName }
    }
}

internal const val MEDIA_MISSING = "Im Medienordner fehlen alle bekannten Tracks. Ist das NAS verbunden?"

/** Vermutlich ist das NAS nicht da. Eine neue Datei ließe es so aussehen, als wäre alles andere gelöscht. */
internal suspend fun mediaMissing(items: ItemStore, mediaDir: Path): Boolean {
    val known = items.audioPaths()
    return known.isNotEmpty() && withContext(Dispatchers.IO) { known.none { mediaDir.resolve(it).exists() } }
}

fun isVideo(path: String) = path.substringAfterLast('.', "").lowercase() in LibraryScanner.VIDEO_EXTENSIONS

/**
 * Ordnerpaar (alt, neu) nach Abschneiden des gemeinsamen Endes; "" für den Medienordner selbst. Je ein Ordner
 * bleibt stehen: `Alt/t.mp3` -> `Archiv/Alt/t.mp3` heißt `Alt` -> `Archiv/Alt`.
 */
internal fun renamedPrefix(oldPath: String, newPath: String): Pair<String, String> {
    val old = folders(oldPath)
    val new = folders(newPath)
    val common = commonEnd(old, new).coerceAtMost(minOf(old.size, new.size) - 1).coerceAtLeast(0)
    return old.dropLast(common).joinToString("/") to new.dropLast(common).joinToString("/")
}

/**
 * Versteckte und System-Ordner, die nie zur Bibliothek gehören: `.xyz`, Synology-Vorschauen und
 * -Metadaten (`@eaDir`, `@tmp`, …) sowie Papierkorb und Snapshots.
 */
fun isIgnored(name: String): Boolean =
    name.startsWith(".") || name.startsWith("@") || name.equals("#recycle", true) || name.equals("#snapshot", true)
