package de.axelcypher.asmr

import de.axelcypher.asmr.data.api.Pkce
import de.axelcypher.asmr.data.api.normalizeServerUrl
import de.axelcypher.asmr.ui.formatDuration
import de.axelcypher.asmr.ui.imports.extractUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AppUnitTest {

    @Test
    fun `server url wird normalisiert`() {
        assertEquals("https://asmr.example.de", normalizeServerUrl(" asmr.example.de/ "))
        assertEquals("https://192.168.1.5:8443", normalizeServerUrl("https://192.168.1.5:8443/"))
        // Autokorrektur der Tastatur: Schema und Host klein, Pfad bleibt.
        assertEquals("https://asmr.example.de/Sub", normalizeServerUrl("Https://ASMR.example.de/Sub/"))
    }

    @Test
    fun `dauer wird formatiert`() {
        assertEquals("0:59", formatDuration(59.9))
        assertEquals("12:34", formatDuration(754.0))
        assertEquals("1:06:40", formatDuration(4000.0))
    }

    @Test
    fun `url aus geteiltem text`() {
        assertEquals(
            "https://youtu.be/abc123?si=xyz",
            extractUrl("Schau dir das an: https://youtu.be/abc123?si=xyz"),
        )
        assertEquals("youtube.com/watch?v=1", extractUrl("  youtube.com/watch?v=1 "))
    }

    @Test
    fun `pkce challenge nach rfc 7636`() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
        val verifier = Pkce.newVerifier()
        assertEquals(64, verifier.length)
        assertNotEquals(verifier, Pkce.newVerifier())
    }

    @Test
    fun `sitzung aus der cookie zeile`() {
        assertEquals("abc", de.axelcypher.asmr.ui.profile.sessionCookie("a=1; session_id=abc; b=2"))
        assertEquals(null, de.axelcypher.asmr.ui.profile.sessionCookie("old_session_id=1; session_id="))
        assertEquals(null, de.axelcypher.asmr.ui.profile.sessionCookie(null))
    }
}
