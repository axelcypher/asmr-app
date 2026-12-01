package de.axelcypher.asmr.server

import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SecretFilesTest {
    private val dir = Files.createTempDirectory("asmr-secrets")
    private fun file(name: String, content: String) = dir.resolve(name).also { it.writeText(content) }.toString()
    private val oidc = mapOf(
        "ASMR_OIDC_CLIENT_ID" to "asmr",
        "ASMR_OIDC_DISCOVERY_URL" to "https://sso.example/.well-known/openid-configuration",
        "ASMR_PUBLIC_URL" to "https://asmr.example",
    )

    @Test
    fun `reads the file without its trailing newline`() {
        assertEquals("from-file", Config.fromEnv(oidc + ("ASMR_OIDC_CLIENT_SECRET_FILE" to file("a", "from-file\r\n"))).oidc?.clientSecret)
        assertEquals("line\n", resolveFileVariables(mapOf("ASMR_OIDC_CLIENT_SECRET_FILE" to file("b", "line\n\n")))["ASMR_OIDC_CLIENT_SECRET"])
    }

    @Test
    fun `a non-blank variable wins`() {
        val f = file("c", "from-file\n")
        assertEquals("from-env", Config.fromEnv(oidc + mapOf("ASMR_OIDC_CLIENT_SECRET" to "from-env", "ASMR_OIDC_CLIENT_SECRET_FILE" to f)).oidc?.clientSecret)
        assertEquals("from-file", Config.fromEnv(oidc + mapOf("ASMR_OIDC_CLIENT_SECRET" to " ", "ASMR_OIDC_CLIENT_SECRET_FILE" to f)).oidc?.clientSecret)
    }

    @Test
    fun `an empty file counts as unset`() {
        assertNull(Config.fromEnv(oidc + ("ASMR_OIDC_CLIENT_SECRET_FILE" to file("d", "\n"))).oidc?.clientSecret)
    }

    @Test
    fun `a missing file or a directory stops the start`() {
        assertFailsWith<IllegalStateException> { Config.fromEnv(oidc + ("ASMR_OIDC_CLIENT_SECRET_FILE" to dir.resolve("missing").toString())) }
        assertFailsWith<IllegalStateException> { Config.fromEnv(oidc + ("ASMR_OIDC_CLIENT_SECRET_FILE" to dir.toString())) }
    }
}
