package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.PlayedPart
import de.axelcypher.asmr.api.SkipDto
import de.axelcypher.asmr.api.normalizeSkips
import de.axelcypher.asmr.api.playedParts
import de.axelcypher.asmr.api.DETECTED_TRIGGER_LEVEL
import de.axelcypher.asmr.server.auth.Passwords
import de.axelcypher.asmr.server.imports.ImportWorker
import de.axelcypher.asmr.server.imports.TriggerTags
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnitTest {

    @Test
    fun `trigger tags aus titel und beschreibung`() {
        val tags = TriggerTags.detect(
            title = "ASMR Ear Cleaning RP | Soft-Spoken",
            description = "Layered sounds with crinkles and keyboard typing",
            sourceTags = listOf("no talking"),
        )
        assertEquals(
            listOf("Soft Spoken", "No Talking", "Ear Cleaning", "Roleplay", "Crinkles", "Typing", "Layered"),
            tags.keys.toList(),
        )
        assertTrue(tags.values.all { it == DETECTED_TRIGGER_LEVEL })
    }

    @Test
    fun `trigger tags ohne falsche treffer`() {
        // "brain", "terrain", "strap", "therapy" dürfen nicht Rain/Tapping/Roleplay auslösen.
        assertEquals(emptyMap(), TriggerTags.detect("Brain melting terrain therapy, single licence", "strap", emptyList()))
    }

    @Test
    fun `passwort hash`() {
        val hash = Passwords.hash("korrekt-pferd")
        assertTrue(Passwords.verify("korrekt-pferd", hash))
        assertFalse(Passwords.verify("falsch", hash))
        assertFalse(Passwords.verify("korrekt-pferd", "kaputt"))
    }

    @Test
    fun `dateinamen werden bereinigt`() {
        assertEquals("a_b_c", ImportWorker.safeName("a/b:c"))
        assertEquals("_", ImportWorker.safeName("..."))
    }

    @Test
    fun `gespielte teile zwischen den uebersprungenen`() {
        val skips = listOf(SkipDto(0.0, 10.0), SkipDto(50.0, 60.0))
        assertEquals(listOf(PlayedPart(10.0, 50.0), PlayedPart(60.0, null)), playedParts(skips, 100.0))
        assertEquals(listOf(PlayedPart(0.0, 90.0)), playedParts(listOf(SkipDto(90.0, 99.8)), 100.0))
        assertEquals(listOf(PlayedPart(0.0, null)), playedParts(emptyList(), 100.0))
        assertEquals(listOf(PlayedPart(5.0, null)), playedParts(listOf(SkipDto(0.0, 5.0)), null))
        assertEquals(emptyList(), playedParts(listOf(SkipDto(0.3, 100.0)), 100.0))
        // Ein Rest unter einer halben Sekunde zwischen zwei Teilen fällt mit weg.
        assertEquals(listOf(SkipDto(10.0, 30.0)), normalizeSkips(listOf(SkipDto(20.3, 30.0), SkipDto(10.0, 20.0)), 100.0))
    }
}
