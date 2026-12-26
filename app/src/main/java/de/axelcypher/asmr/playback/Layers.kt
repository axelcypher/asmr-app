package de.axelcypher.asmr.playback

import de.axelcypher.asmr.api.ItemDto

/** Was eine Spur gerade tut, so wie man es hört. */
enum class TrackStatus { Playing, Loading, Paused, Off, Ended, Error }

/** Eine Zusatzspur unter der Hauptspur. [enabled] ist der Schalter, [status] das, was wirklich passiert. */
data class LayerState(
    val item: ItemDto,
    val volume: Float,
    val enabled: Boolean,
    val status: TrackStatus = TrackStatus.Off,
)

/** Zusatzspuren neben der Hauptspur: Spur 2 und Spur 3. */
const val LAYER_COUNT = 2

const val DEFAULT_LAYER_VOLUME = 0.5f

/** Nummer für die Oberfläche: Spur 1 ist die Hauptspur, Zusatzspuren zählen ab 2. */
fun trackNumber(slot: Int) = slot + 2

/**
 * Platz für einen neuen Sound, wenn niemand einen bestimmten gewählt hat: dort, wo er schon liegt,
 * sonst der erste freie, sonst der erste ausgeschaltete, sonst der letzte.
 */
fun slotFor(layers: List<LayerState?>, itemId: Long): Int {
    val same = layers.indexOfFirst { it?.item?.id == itemId }
    if (same >= 0) return same
    val free = layers.indexOfFirst { it == null }
    if (free >= 0) return free
    val off = layers.indexOfFirst { it?.enabled == false }
    return if (off >= 0) off else layers.lastIndex
}

/** Momentaufnahme eines Players ohne Media3-Typen, damit [trackStatus] testbar bleibt. */
data class PlayerFacts(
    val isPlaying: Boolean,
    val wantsToPlay: Boolean,
    val hasEnded: Boolean = false,
    val hasError: Boolean = false,
)

fun trackStatus(facts: PlayerFacts, enabled: Boolean = true): TrackStatus = when {
    !enabled -> TrackStatus.Off
    facts.hasError -> TrackStatus.Error
    facts.isPlaying -> TrackStatus.Playing
    facts.hasEnded -> TrackStatus.Ended
    facts.wantsToPlay -> TrackStatus.Loading
    else -> TrackStatus.Paused
}
