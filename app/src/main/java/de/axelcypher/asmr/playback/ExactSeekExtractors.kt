package de.axelcypher.asmr.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import java.util.TreeMap

/**
 * Liest eine Datei so, dass Spulen genau trifft; sonst lägen Schnitte daneben. Eine Instanz je Track:
 * seine Teile teilen sich, was über die Datei schon bekannt ist.
 *
 * - Ohne Index (z.B. rohes AAC): über die Bitrate, sonst wäre gar kein Spulen möglich.
 * - MP3 mit variabler Bitrate: siehe [ExactMp3Extractor].
 */
@OptIn(UnstableApi::class)
internal class ExactSeekExtractors : ExtractorsFactory {
    private val factory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
    private val index = FrameIndex()

    override fun createExtractors() = factory.createExtractors().exact()

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>) =
        factory.createExtractors(uri, responseHeaders).exact()

    private fun Array<Extractor>.exact(): Array<Extractor> =
        map { if (it.underlyingImplementation is Mp3Extractor) ExactMp3Extractor(it, index) else it }.toTypedArray()
}

/** Wo in der Datei welche Zeit beginnt, soweit sie schon gelesen ist. Playback- und Lade-Threads greifen zu. */
@OptIn(UnstableApi::class)
private class FrameIndex {
    private val positions = TreeMap(mapOf(0L to 0L))
    private val times = HashMap(mapOf(0L to 0L))

    @Synchronized
    fun add(timeUs: Long, position: Long) {
        // Beim Lesen von vorne wächst der Index hinten; alles davor ist schon dicht genug.
        if (timeUs < positions.lastKey() + POINT_DISTANCE_US) return
        positions[timeUs] = position
        times[position] = timeUs
    }

    @Synchronized
    fun before(timeUs: Long): SeekPoint = positions.floorEntry(timeUs.coerceAtLeast(0))!!.let { SeekPoint(it.key, it.value) }

    @Synchronized
    fun timeAt(position: Long): Long = times[position] ?: 0

    private companion object {
        const val POINT_DISTANCE_US = 500_000L
    }
}

/**
 * MP3 mit variabler Bitrate: Die Tabelle im Kopf hat nur 100 grobe Punkte und liegt gerade bei langen Pausen
 * viele Sekunden daneben, und Media3 hält die Zielzeit trotzdem für erreicht. Hier merkt sich [index] beim
 * Lesen, wo welche Zeit beginnt. Gespult wird zum letzten bekannten Punkt; was von dort bis zum Ziel fehlt,
 * wird gelesen und verworfen. Beim Streamen wird die Datei so höchstens einmal ganz geladen.
 */
@OptIn(UnstableApi::class)
private class ExactMp3Extractor(extractor: Extractor, private val index: FrameIndex) : ForwardingExtractor(extractor) {

    private var variable = false
    private var output: Track? = null

    /** Ende des zuletzt gelesenen Frames, also Anfang des nächsten. */
    private var nextFrame = C.INDEX_UNSET.toLong()

    override fun init(output: ExtractorOutput) = super.init(object : ForwardingExtractorOutput(output) {
        override fun track(id: Int, type: Int): TrackOutput = Track(super.track(id, type)).also { this@ExactMp3Extractor.output = it }

        override fun seekMap(seekMap: SeekMap) = super.seekMap(if (variable) ExactSeekMap(seekMap.durationUs) else seekMap)
    })

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val samples = output?.samples
        val result = super.read(if (variable) input else HeaderInput(input), seekPosition)
        if (output?.samples != samples) nextFrame = input.position
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        nextFrame = C.INDEX_UNSET.toLong()
        output?.startAt(index.timeAt(position), timeUs)
        super.seek(position, timeUs)
    }

    private inner class ExactSeekMap(private val lengthUs: Long) : SeekMap {
        override fun isSeekable() = true
        override fun getDurationUs() = lengthUs
        override fun getSeekPoints(timeUs: Long) = SeekMap.SeekPoints(index.before(timeUs))
    }

    /** Bemerkt den Kopf, den nur Dateien mit variabler Bitrate haben (bei fester heißt er Info). */
    private inner class HeaderInput(input: ExtractorInput) : ForwardingExtractorInput(input) {
        override fun peekFully(target: ByteArray, offset: Int, length: Int) {
            super.peekFully(target, offset, length)
            if (isVariableBitrateHeader(target, offset, length)) variable = true
        }
    }

    /** Berichtigt die Zeiten: nach dem Spulen zählt Media3 von der ungenauen Tabelle aus. */
    private inner class Track(track: TrackOutput) : ForwardingTrackOutput(track) {
        private val discarded = DiscardingTrackOutput()
        private var anchorUs = 0L
        private var targetUs = 0L
        private var offsetUs = 0L
        private var isFirst = true
        private var isDiscarding = false

        var samples = 0L
            private set

        fun startAt(knownUs: Long, targetUs: Long) {
            anchorUs = knownUs
            this.targetUs = targetUs
            isFirst = true
            isDiscarding = variable && anchorUs < targetUs - LEAD_US
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean) =
            if (isDiscarding) discarded.sampleData(input, length, allowEndOfInput) else super.sampleData(input, length, allowEndOfInput)

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) =
            if (isDiscarding) {
                discarded.sampleData(input, length, allowEndOfInput, sampleDataPart)
            } else {
                super.sampleData(input, length, allowEndOfInput, sampleDataPart)
            }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
            if (isDiscarding) discarded.sampleData(data, length, sampleDataPart) else super.sampleData(data, length, sampleDataPart)

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples++
            if (!variable) return super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            if (isFirst) offsetUs = anchorUs - timeUs
            isFirst = false
            val exactUs = timeUs + offsetUs
            if (nextFrame != C.INDEX_UNSET.toLong()) index.add(exactUs, nextFrame)
            if (!isDiscarding) super.sampleMetadata(exactUs, flags, size, offset, cryptoData)
            isDiscarding = exactUs < targetUs - LEAD_US
        }
    }

    private companion object {
        /** Ab hier vor dem Ziel wird wieder geliefert; den Rest bis zum Ziel verwirft der Player selbst. */
        const val LEAD_US = 200_000L
    }
}

/** Ob in [data] ein MPEG-Frame mit einem Xing- oder VBRI-Kopf steht; je nach Version und Kanälen an anderer Stelle. */
private fun isVariableBitrateHeader(data: ByteArray, offset: Int, length: Int): Boolean {
    if (length < 40 || data[offset] != 0xFF.toByte() || (data[offset + 1].toInt() and 0xE0) != 0xE0) return false
    fun marker(at: Int) = String(data, offset + at, 4, Charsets.ISO_8859_1)
    return marker(13) == "Xing" || marker(21) == "Xing" || marker(36) == "Xing" || marker(36) == "VBRI"
}
