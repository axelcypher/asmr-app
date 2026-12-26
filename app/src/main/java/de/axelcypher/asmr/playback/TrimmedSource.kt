package de.axelcypher.asmr.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.playedParts
import kotlin.math.roundToLong

/** Nur bis die Datei ihre echte Länge verrät; betrifft Tracks, deren Länge der Server nicht kennt. */
private const val UNKNOWN_LENGTH_MS = 60 * 60_000L

/**
 * Die Datei von [item] ohne die übersprungenen Teile: die übrigen hängen lückenlos aneinander und sind
 * für den Player ein einziger, kürzerer Titel. Position, Länge, Spulen, Loop, Sleep-Timer und
 * Lockscreen stimmen damit von selbst. Gelesen wird dieselbe Datei, auch aus den Downloads.
 */
@OptIn(UnstableApi::class)
internal fun MediaSource.Factory.trimmed(mediaItem: MediaItem, item: ItemDto): MediaSource {
    val parts = playedParts(item.skips, item.durationSeconds)
    // Nichts zu überspringen, oder die Marker lassen nichts übrig: dann lieber alles spielen als gar nichts.
    if (item.skips.isEmpty() || parts.isEmpty()) return createMediaSource(mediaItem)
    val builder = ConcatenatingMediaSource2.Builder().setMediaItem(mediaItem)
    parts.forEach { part ->
        val start = toMicros(part.startSeconds)
        val end = part.endSeconds?.let(::toMicros)
        val expected = (end ?: item.durationSeconds?.let(::toMicros))?.let { (it - start) / 1_000 } ?: UNKNOWN_LENGTH_MS
        builder.add(
            FixedStartSource(
                ClippingMediaSource.Builder(createMediaSource(mediaItem))
                    .setStartPositionUs(start)
                    .setEndPositionUs(end ?: C.TIME_END_OF_SOURCE)
                    // Manche Dateien lassen sich nicht spulen: dann bis zum Anfang des Teils durchlesen statt abbrechen.
                    .setAllowUnseekableMedia(true)
                    .build(),
                start,
            ),
            expected,
        )
    }
    return builder.build()
}

/**
 * Die Länge vom Server ist manchmal zu groß (gerundet, geschätzt, Datei ausgetauscht). Beginnt ein Teil
 * dann hinter dem echten Ende, verschiebt Media3 seinen Anfang nachträglich dorthin, und das Aneinanderhängen
 * bricht mit einer Exception ab, die die App beendet. Hier bleibt der Anfang [startUs]; der Teil ist nur leer.
 */
@OptIn(UnstableApi::class)
private class FixedStartSource(source: MediaSource, private val startUs: Long) : WrappingMediaSource(source) {
    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        val window = newTimeline.getWindow(0, Timeline.Window())
        refreshSourceInfo(if (window.positionInFirstPeriodUs == startUs) newTimeline else EmptyPart(newTimeline))
    }

    private inner class EmptyPart(timeline: Timeline) : ForwardingTimeline(timeline) {
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
            super.getWindow(windowIndex, window, defaultPositionProjectionUs).apply {
                positionInFirstPeriodUs = startUs
                defaultPositionUs = 0
                durationUs = 0
            }

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            super.getPeriod(periodIndex, period, setIds).apply {
                durationUs = startUs
                positionInWindowUs = -startUs
            }
    }
}

private fun toMicros(seconds: Double) = (seconds * C.MICROS_PER_SECOND).roundToLong()
