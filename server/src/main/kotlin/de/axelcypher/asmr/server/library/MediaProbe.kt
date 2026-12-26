package de.axelcypher.asmr.server.library

import de.axelcypher.asmr.api.ApiJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize

data class MediaInfo(
    val durationSeconds: Double?,
    val title: String?,
    val artist: String?,
    val comment: String?,
)

interface MediaProbe {
    fun probe(file: Path): MediaInfo?

    /** Schreibt ein Vorschaubild nach [target]; false, wenn das nicht ging. */
    fun thumbnail(file: Path, target: Path): Boolean
}

/**
 * Nur echte Mediencontainer: eine als .mp3 getarnte Playlist (HLS, concat) könnte ffmpeg sonst andere
 * Dateien des Servers oder Adressen im Netz öffnen lassen.
 */
internal const val MEDIA_FORMATS = "mp3,aac,ogg,flac,wav,w64,mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,mpegts"

/** ffprobe/ffmpeg aus dem Container-Image. */
class FfmpegProbe : MediaProbe {

    override fun probe(file: Path): MediaInfo? {
        val output = run("ffprobe", "-v", "quiet", "-format_whitelist", MEDIA_FORMATS, "-print_format", "json", "-show_format", file.toString())
            ?: return null
        val format = ApiJson.parseToJsonElement(output).let { it as? JsonObject }?.get("format") as? JsonObject
            ?: return null
        val tags = (format["tags"] as? JsonObject).orEmpty()
            .mapKeys { it.key.lowercase() }
            .mapValues { (it.value as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null } }
        return MediaInfo(
            durationSeconds = (format["duration"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull(),
            title = tags["title"],
            artist = tags["artist"] ?: tags["album_artist"],
            comment = tags["comment"] ?: tags["description"],
        )
    }

    override fun thumbnail(file: Path, target: Path): Boolean {
        target.parent.createDirectories()
        run(
            "ffmpeg", "-v", "quiet", "-y", "-ss", "30", "-format_whitelist", MEDIA_FORMATS, "-i", file.toString(),
            "-frames:v", "1", "-vf", "scale=480:-2", target.toString(),
        )
        if (target.exists() && target.fileSize() > 0) return true
        // Kürzer als 30 s: erstes Bild nehmen.
        run("ffmpeg", "-v", "quiet", "-y", "-format_whitelist", MEDIA_FORMATS, "-i", file.toString(), "-frames:v", "1", "-vf", "scale=480:-2", target.toString())
        if (target.exists() && target.fileSize() > 0) return true
        target.deleteIfExists()
        return false
    }

    private fun run(vararg command: String): String? = runMedia(command.toList(), TIMEOUT_SECONDS).output?.decodeToString()

    private companion object {
        /** Läuft unter der Sperre der Bibliothek, darf also nicht lange dauern; eine NAS-Platte wacht in der Zeit auf. */
        const val TIMEOUT_SECONDS = 30L
    }
}
