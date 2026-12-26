package de.axelcypher.asmr.server.library

import de.axelcypher.asmr.api.SkipDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/** Größer wird kein Bild entpackt: kleine Dateien können riesige Bilder enthalten. */
internal const val MAX_IMAGE_PIXELS = 50_000_000L

/** Gerade zu viel zu tun; später noch einmal versuchen. */
class BusyException(message: String) : Exception(message)

/** Ausschnitte für Agenten, die einen Track anhören bzw. ansehen, ohne die ganze Datei zu laden. */
interface MediaExtractor {
    /**
     * MP3 in Stereo (ASMR lebt vom Raumklang); null, wenn an der Stelle kein Ton ist. Ohne die Teile in
     * [skips] (Zeiten der Datei): dafür reicht der Ausschnitt weiter, bis [durationSeconds] zu hören sind.
     */
    suspend fun audioClip(file: Path, startSeconds: Double, durationSeconds: Double, skips: List<SkipDto> = emptyList()): ByteArray?

    /**
     * Pausen ab [minSeconds] Länge, in denen kein Kanal lauter als [thresholdDb] wird; reicht die letzte bis
     * zum Schluss, ist ihr Ende [Double.MAX_VALUE]. Liest die ganze Datei; null, wenn sie keinen Ton hat.
     */
    suspend fun pauses(file: Path, minSeconds: Double, thresholdDb: Double): List<SkipDto>?

    /** Ton von [file] unverändert in einen MP4-Behälter nach [target]: dessen Index macht Spulen im Browser genau. */
    suspend fun remuxAudio(file: Path, target: Path): Boolean = false

    /** Einzelbild als JPEG; null, wenn die Datei an der Stelle kein Bild hat. */
    suspend fun frame(file: Path, atSeconds: Double): ByteArray?

    /** WebP-Bild als PNG; null, wenn es keines oder zu groß ist. */
    suspend fun webpToPng(file: Path): ByteArray?
}

class FfmpegExtractor(private val executable: String = "ffmpeg") : MediaExtractor {

    /** Umkodieren kostet CPU: höchstens zwei Aufrufe gleichzeitig, damit das Streaming flüssig bleibt. */
    private val slots = Slots(2, "Gerade laufen zu viele Ausschnitte, bitte gleich noch einmal versuchen")

    /** Eigener Platz: die Suche liest ganze Dateien und soll niemanden aufhalten, der nur kurz hineinhört. */
    private val pauseSlot = Slots(1, "Es läuft schon eine Suche nach Pausen, bitte in ein paar Minuten noch einmal versuchen")

    private class Slots(count: Int, val busyMessage: String) {
        val semaphore = Semaphore(count)
        val waiting = AtomicInteger()
    }

    override suspend fun audioClip(file: Path, startSeconds: Double, durationSeconds: Double, skips: List<SkipDto>) = run(
        "-ss", plain(startSeconds), "-format_whitelist", MEDIA_FORMATS, "-i", file.toString(), *without(skips, startSeconds),
        "-t", plain(durationSeconds), "-map", "0:a:0", "-ac", "2", "-ar", "44100", "-b:a", "96k", "-map_metadata", "-1",
        // Ohne Kopfdaten bleibt die Ausgabe leer, wenn an der Stelle kein Ton ist.
        "-id3v2_version", "0", "-write_xing", "0", "-f", "mp3", "pipe:1",
    )

    override suspend fun pauses(file: Path, minSeconds: Double, thresholdDb: Double): List<SkipDto>? {
        val filter = "silencedetect=noise=${plain(thresholdDb)}dB:duration=${plain(minSeconds)}"
        val output = execute(
            "-format_whitelist", MEDIA_FORMATS, "-i", file.toString(), "-map", "0:a:0",
            "-af", "$filter,ametadata=mode=print:file=-", "-f", "null", "-",
            slots = pauseSlot,
            timeoutSeconds = PAUSES_TIMEOUT_SECONDS,
            timeoutMessage = "Die Suche nach Pausen hat zu lange gedauert",
        ) ?: return null
        return parsePauses(output.decodeToString())
    }

    override suspend fun remuxAudio(file: Path, target: Path) = execute(
        "-format_whitelist", MEDIA_FORMATS, "-y", "-i", file.toString(), "-map", "0:a:0", "-c", "copy", "-map_metadata", "-1",
        "-movflags", "+faststart", "-f", "mp4", target.toString(),
    ) != null

    override suspend fun frame(file: Path, atSeconds: Double) = run(
        "-ss", plain(atSeconds), "-format_whitelist", MEDIA_FORMATS, "-i", file.toString(),
        "-map", "0:v:0", "-frames:v", "1", "-vf", "scale='min(1024,iw)':-2", "-f", "image2pipe", "-c:v", "mjpeg", "pipe:1",
    )

    override suspend fun webpToPng(file: Path) = run(
        "-max_pixels", MAX_IMAGE_PIXELS.toString(), "-format_whitelist", "webp_pipe", "-i", file.toString(), "-frames:v", "1", "-f", "image2pipe", "-c:v", "png", "pipe:1",
    )

    /**
     * Nach `-ss` zählt ffmpeg die Zeit ab [startSeconds] neu.
     * Zusammengesetzt statt mit `aselect` ausgelassen: das verwirft in ffmpeg 8 bei Ton nichts mehr.
     */
    private fun without(skips: List<SkipDto>, startSeconds: Double): Array<String> {
        val ahead = skips.filter { it.endSeconds > startSeconds }
        if (ahead.isEmpty()) return emptyArray()
        val starts = listOf(0.0) + ahead.map { it.endSeconds - startSeconds }
        val ends = ahead.map { it.startSeconds - startSeconds }
        val parts = starts.mapIndexedNotNull { i, start ->
            val end = ends.getOrNull(i)
            when {
                end == null -> "atrim=start=${plain(start)}"
                end > start -> "atrim=start=${plain(start)}:end=${plain(end)}"
                else -> null
            }
        }
        val split = parts.indices.joinToString("", "asplit=${parts.size}", ";") { "[i$it]" }
        val trimmed = parts.withIndex().joinToString("") { (i, trim) -> "[i$i]$trim,asetpts=PTS-STARTPTS[o$i];" }
        return arrayOf("-af", split + trimmed + parts.indices.joinToString("") { "[o$it]" } + "concat=n=${parts.size}:v=0:a=1")
    }

    /** Double.toString liefert für kleine Werte 1.0E-4, das ffmpeg nicht versteht. */
    private fun plain(seconds: Double) = seconds.toBigDecimal().toPlainString()

    /** Ausgabe eines Aufrufs, der etwas liefern muss: leer heißt, an der Stelle ist nichts. */
    private suspend fun run(vararg arguments: String): ByteArray? = execute(*arguments)?.takeIf { it.isNotEmpty() }

    private suspend fun execute(
        vararg arguments: String,
        slots: Slots = this.slots,
        timeoutSeconds: Long = TIMEOUT_SECONDS,
        timeoutMessage: String = "Der Ausschnitt hat zu lange gedauert, bitte kürzer wählen",
    ): ByteArray? {
        // Abgebrochene Anfragen bemerkt der Server nicht: ohne Grenze stünden sie weiter vor allen anderen.
        var acquired = false
        try {
            if (slots.waiting.incrementAndGet() <= MAX_WAITING) {
                // Läuft die Zeit genau beim Erhalt ab, zählt der Platz trotzdem, sonst ginge er verloren.
                withTimeoutOrNull(MAX_WAIT_MS) {
                    slots.semaphore.acquire()
                    acquired = true
                }
            }
        } finally {
            slots.waiting.decrementAndGet()
        }
        if (!acquired) throw BusyException(slots.busyMessage)
        try {
            val command = listOf(executable, "-v", "error", "-nostdin", *arguments)
            val result = runInterruptible(Dispatchers.IO) { runMedia(command, timeoutSeconds) }
            if (result.timedOut) throw BusyException(timeoutMessage)
            return result.output
        } finally {
            slots.semaphore.release()
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 180L

        /** Reicht auch für viele Stunden Ton auf einem langsamen NAS. */
        const val PAUSES_TIMEOUT_SECONDS = 900L
        const val MAX_WAITING = 16
        const val MAX_WAIT_MS = 60_000L
    }
}

/** Liest `lavfi.silence_start=…` und `lavfi.silence_end=…`; der letzten Pause fehlt das Ende, wenn die Datei mit ihr aufhört. */
internal fun parsePauses(output: String): List<SkipDto> {
    val pauses = mutableListOf<SkipDto>()
    var start: Double? = null
    output.lineSequence().forEach { line ->
        val value = line.substringAfter('=', "").trim().toDoubleOrNull() ?: return@forEach
        if (line.startsWith("lavfi.silence_start=")) start = value.coerceAtLeast(0.0)
        if (line.startsWith("lavfi.silence_end=")) {
            start?.let { pauses += SkipDto(it, value) }
            start = null
        }
    }
    start?.let { pauses += SkipDto(it, Double.MAX_VALUE) }
    return pauses
}
