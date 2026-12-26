package de.axelcypher.asmr.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mp3.Mp3Extractor

/**
 * Liest Dateien so, dass Spulen genau trifft; sonst lägen Schnitte daneben.
 *
 * - Ohne Index (z.B. rohes AAC): über die Bitrate, sonst wäre gar kein Spulen möglich.
 * - MP3 mit variabler Bitrate: Die Tabelle im Xing-Kopf hat nur 100 grobe Punkte und liegt gerade bei langen
 *   Pausen viele Sekunden daneben. Ohne sie zählt Media3 die Frames vom letzten bekannten Punkt bis zum Ziel.
 *   Das liest beim Streamen die Datei bis dorthin mit, trifft aber genau.
 */
@OptIn(UnstableApi::class)
internal class ExactSeekExtractors : ExtractorsFactory {
    private val factory = DefaultExtractorsFactory()
        .setConstantBitrateSeekingEnabled(true)
        .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)

    override fun createExtractors() = factory.createExtractors().exact()

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>) =
        factory.createExtractors(uri, responseHeaders).exact()

    private fun Array<Extractor>.exact(): Array<Extractor> =
        map { if (it.underlyingImplementation is Mp3Extractor) WithoutXingTable(it) else it }.toTypedArray()
}

@OptIn(UnstableApi::class)
private class WithoutXingTable(extractor: Extractor) : ForwardingExtractor(extractor) {
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = super.read(Input(input), seekPosition)

    private class Input(input: ExtractorInput) : ForwardingExtractorInput(input) {
        override fun peekFully(target: ByteArray, offset: Int, length: Int) {
            super.peekFully(target, offset, length)
            removeXingTable(target, offset, length)
        }
    }
}

/** Nimmt die Tabelle aus einem Xing-Kopf und rückt den Rest (u.a. die Angaben für lückenloses Abspielen) auf. */
internal fun removeXingTable(data: ByteArray, offset: Int, length: Int) {
    val isFrame = length > 4 && data[offset] == 0xFF.toByte() && (data[offset + 1].toInt() and 0xE0) == 0xE0
    if (!isFrame) return
    // Je nach MPEG-Version und Kanälen steht der Kopf an einer dieser Stellen.
    val start = XING_OFFSETS.map { offset + it }.firstOrNull { it + 8 <= offset + length && String(data, it, 4, Charsets.ISO_8859_1) == "Xing" } ?: return
    val flags = data[start + 7].toInt()
    if (flags and HAS_TABLE == 0) return
    val table = start + 8 + (if (flags and HAS_FRAMES != 0) 4 else 0) + (if (flags and HAS_SIZE != 0) 4 else 0)
    val rest = offset + length - table - TABLE_SIZE
    if (rest < 0) return
    data[start + 7] = (flags and HAS_TABLE.inv()).toByte()
    data.copyInto(data, table, table + TABLE_SIZE, offset + length)
    data.fill(0, table + rest, offset + length)
}

private val XING_OFFSETS = listOf(13, 21, 36)
private const val HAS_FRAMES = 1
private const val HAS_SIZE = 2
private const val HAS_TABLE = 4
private const val TABLE_SIZE = 100
