package de.axelcypher.asmr.api

import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

/** Teil eines Tracks, den der Player überspringt (Intro, lange Pause). Zeiten beziehen sich auf die unveränderte Datei. */
@Serializable
data class SkipDto(val startSeconds: Double, val endSeconds: Double)

/** Was von einem Track gespielt wird; [endSeconds] null heißt bis zum Ende der Datei. */
data class PlayedPart(val startSeconds: Double, val endSeconds: Double?)

/** Zu jeder ID die übersprungenen Teile; IDs, die es nicht (mehr) gibt oder die gesperrt sind, fehlen. */
@Serializable
data class SkipsDto(val skips: Map<Long, List<SkipDto>>)

/** Kürzere Reste zwischen zwei Teilen oder am Rand wären nur als Knacken zu hören und fallen mit weg. */
const val MIN_PLAYED_SECONDS = 0.5

/**
 * Sortiert, auf Millisekunden gerundet, auf die Länge begrenzt; überlappende und fast aneinander
 * liegende Teile werden einer. Teile ohne Länge oder hinter dem Ende fallen weg.
 */
fun normalizeSkips(skips: List<SkipDto>, durationSeconds: Double?): List<SkipDto> {
    val end = durationSeconds?.let(::toMillis) ?: Double.MAX_VALUE
    val merged = mutableListOf<SkipDto>()
    skips.map { SkipDto(toMillis(it.startSeconds).coerceAtLeast(0.0), minOf(toMillis(it.endSeconds), end)) }
        .filter { it.endSeconds > it.startSeconds }
        .sortedBy { it.startSeconds }
        .map { if (it.startSeconds < MIN_PLAYED_SECONDS) it.copy(startSeconds = 0.0) else it }
        .map { if (end - it.endSeconds < MIN_PLAYED_SECONDS) it.copy(endSeconds = end) else it }
        .forEach { skip ->
            val last = merged.lastOrNull()
            if (last != null && skip.startSeconds - last.endSeconds < MIN_PLAYED_SECONDS) {
                merged[merged.lastIndex] = last.copy(endSeconds = maxOf(last.endSeconds, skip.endSeconds))
            } else {
                merged += skip
            }
        }
    return merged
}

/** Die Teile zwischen den übersprungenen, in Reihenfolge; leer, wenn nichts übrig bleibt. */
fun playedParts(skips: List<SkipDto>, durationSeconds: Double?): List<PlayedPart> = buildList {
    var position = 0.0
    for (skip in normalizeSkips(skips, durationSeconds)) {
        if (skip.startSeconds > position) add(PlayedPart(position, skip.startSeconds))
        position = skip.endSeconds
    }
    if (durationSeconds == null || position < toMillis(durationSeconds)) add(PlayedPart(position, null))
}

/** Länge ohne die übersprungenen Teile, also so lang, wie der Track zu hören ist. */
val ItemDto.playedSeconds: Double?
    get() = durationSeconds?.let { length -> length - normalizeSkips(skips, length).sumOf { it.endSeconds - it.startSeconds } }

private fun toMillis(seconds: Double) = (seconds * 1000).roundToLong() / 1000.0
