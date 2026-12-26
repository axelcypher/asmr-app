package de.axelcypher.asmr.server.library

import de.axelcypher.asmr.server.routes.LinkStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries

/**
 * Fürs Beschneiden im Browser: MP3 mit variabler Bitrate spult er nur ungefähr und zeigt trotzdem die gewünschte
 * Zeit an, Schnitte lägen dann viele Sekunden daneben. Solche Dateien gibt es hier umgepackt (nicht umkodiert),
 * alle anderen unverändert. Die letzten [KEEP] bleiben in [dir] liegen.
 */
class SeekableAudio(private val dir: Path, private val extractor: MediaExtractor) {
    private val mutex = Mutex()

    suspend fun of(file: Path): Path = withContext(Dispatchers.IO) {
        if (!hasVariableBitrate(file)) return@withContext file
        mutex.withLock {
            dir.createDirectories()
            val version = "$file ${file.fileSize()} ${file.getLastModifiedTime().toMillis()}"
            val target = dir.resolve("${java.util.UUID.nameUUIDFromBytes(version.toByteArray())}.m4a")
            if (!target.exists()) {
                // Auf derselben Platte liegt die Datenbank.
                if (dir.toFile().usableSpace < file.fileSize() + LinkStore.RESERVED_BYTES) return@withContext file
                dir.listDirectoryEntries("*.m4a").sortedByDescending { it.getLastModifiedTime() }.drop(KEEP - 1).forEach { it.deleteIfExists() }
                val part = dir.resolve("neu.part")
                try {
                    if (!extractor.remuxAudio(file, part)) return@withContext file
                    Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    part.deleteIfExists()
                }
            }
            target
        }
    }

    private companion object {
        const val KEEP = 3
    }
}

/** Ob im ersten Frame hinter einem ID3-Block ein Xing- oder VBRI-Kopf steht; bei fester Bitrate heißt er Info. */
internal fun hasVariableBitrate(file: Path): Boolean {
    if (!file.extension.equals("mp3", ignoreCase = true)) return false
    return runCatching { Files.newInputStream(file).use { input ->
        var head = input.readNBytes(10)
        if (head.size == 10 && String(head, 0, 3, Charsets.ISO_8859_1) == "ID3") {
            val size = (6..9).fold(0L) { sum, i -> sum * 128 + (head[i].toInt() and 0x7F) }
            input.skipNBytes(size)
            head = ByteArray(0)
        }
        val frame = String(head + input.readNBytes(200), Charsets.ISO_8859_1)
        "Xing" in frame || "VBRI" in frame
    } }.getOrDefault(false)
}
