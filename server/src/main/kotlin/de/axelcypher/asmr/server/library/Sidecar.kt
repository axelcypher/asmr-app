package de.axelcypher.asmr.server.library

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.SkipDto
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Metadaten neben dem Track (`<name>.asmr.json`). Hat Vorrang vor Datei-Tags und Dateinamen, damit
 * Umbenennen in der App die Datei selbst nicht anfasst und die Daten auch ohne Datenbank erhalten bleiben.
 */
@Serializable
data class SidecarMetadata(
    val title: String? = null,
    val creator: String? = null,
    /** Bewertungsmatrix Trigger -> Stärke 1..10. */
    val levels: Map<String, Int>? = null,
    val sourceUrl: String? = null,
    /** Als Ambiente markiert. */
    val ambient: Boolean? = null,
    val description: String? = null,
    /** Trigger bestätigt oder geändert, nicht nur automatisch erkannt. */
    val rated: Boolean? = null,
    /** Teile, die der Player überspringt. */
    val skips: List<SkipDto>? = null,
)

object Sidecars {
    private const val SUFFIX = ".asmr.json"

    fun pathFor(audio: Path): Path = audio.resolveSibling(audio.nameWithoutExtension + SUFFIX)

    /** Liegen zwei Mediendateien gleichen Namens nebeneinander, bekommt jede ihre eigene Datei (`regen.mp3.asmr.json`). */
    fun ownPathFor(audio: Path): Path = audio.resolveSibling(audio.name + SUFFIX)

    /** Eine zweite Mediendatei gleichen Namens (`regen.mp3` und `regen.wav`, von Hand aufs NAS gelegt). */
    fun hasTwin(audio: Path): Boolean = LibraryScanner.MEDIA_EXTENSIONS.any {
        it != audio.extension.lowercase() && audio.resolveSibling("${audio.nameWithoutExtension}.$it").exists()
    }

    fun read(audio: Path): SidecarMetadata? {
        val file = ownPathFor(audio).takeIf { it.isRegularFile() } ?: pathFor(audio)
        if (!file.isRegularFile()) return null
        return runCatching { ApiJson.decodeFromString<SidecarMetadata>(file.readText()) }.getOrNull()
    }

    /** Schreibt über eine Temp-Datei, damit ein Abbruch keine halbe Datei auf dem NAS hinterlässt. */
    fun write(audio: Path, metadata: SidecarMetadata) {
        val own = ownPathFor(audio)
        val target = if (own.isRegularFile() || hasTwin(audio)) own else pathFor(audio)
        val temp = target.resolveSibling(target.fileName.toString() + ".tmp")
        temp.writeText(PRETTY.encodeToString(SidecarMetadata.serializer(), metadata))
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
    }

    private val PRETTY = kotlinx.serialization.json.Json(ApiJson) {
        prettyPrint = true
        explicitNulls = false
    }
}
