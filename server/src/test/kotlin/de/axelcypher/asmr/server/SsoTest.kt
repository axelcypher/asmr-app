package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.server.auth.OidcClient
import de.axelcypher.asmr.server.auth.OidcIdentity
import de.axelcypher.asmr.server.auth.SsoService
import de.axelcypher.asmr.server.auth.pkceChallenge
import de.axelcypher.asmr.server.auth.randomToken
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Anmeldung über den SSO-Anbieter: Ablauf, Fristen und welches Konto daraus wird. */
class SsoTest : LibraryFixture() {

    /** Antworten des nachgestellten Anbieters; `null` heißt: nicht erreichbar. */
    private var userinfo: String? = """{"sub":"sub-1","preferred_username":"alice","name":"Alice","groups":["users"]}"""
    private var tokenStatus = HttpStatusCode.OK
    private var userinfoStatus = HttpStatusCode.OK
    private var discovery: String? = """{"authorization_endpoint":"https://idp.example.test/authorize?tenant=1",
        "token_endpoint":"https://idp.example.test/token","userinfo_endpoint":"https://idp.example.test/userinfo"}"""
    private val seen = mutableListOf<String>()
    private var tokenRequest: Map<String, String> = emptyMap()

    private val http = HttpClient(
        MockEngine { request ->
            seen += request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when (request.url.encodedPath) {
                "/discovery" -> respond(discovery ?: throw IOException("Connection refused"), headers = json)
                "/token" -> {
                    tokenRequest = (request.body as FormDataContent).formData.entries().associate { it.key to it.value.single() } +
                        ("Authorization" to request.headers[HttpHeaders.Authorization].orEmpty())
                    respond("""{"access_token":"zugang"}""", tokenStatus, json)
                }
                "/userinfo" -> {
                    assertEquals("Bearer zugang", request.headers[HttpHeaders.Authorization])
                    respond(userinfo ?: throw IOException("Connection reset"), userinfoStatus, json)
                }
                else -> error("unerwartet: ${request.url}")
            }
        },
    ) { install(ContentNegotiation) { json(ApiJson) } }

    private fun config(matching: AccountMatching = AccountMatching.AUTO_PROVISION, adminGroup: String? = "admin", secret: String? = null) = OidcConfig(
        providerName = "Anbieter",
        discoveryUrl = "https://idp.example.test/discovery",
        clientId = "asmr",
        clientSecret = secret,
        scopes = "openid email profile",
        usernameClaim = "preferred_username",
        adminGroup = adminGroup,
        accountMatching = matching,
    )

    private fun sso(config: OidcConfig = config()) =
        SsoService(config, OidcClient(config, http) { now }, users, "https://asmr.example.test/api/auth/sso/callback") { now }

    private val verifier = randomToken(48)
    private val challenge = pkceChallenge(verifier)

    /** Erster Schritt: liefert den `state`, den der Anbieter zurückgibt. */
    private suspend fun SsoService.begin(web: Boolean = false) = Url(start(challenge, web)).parameters["state"]!!

    private suspend fun SsoService.code(): String =
        assertNotNull(Url(callback(begin(), "idp-code", null)).parameters["code"])

    private fun identity(
        subject: String = "sub-1",
        username: String? = "alice",
        email: String? = null,
        verified: Boolean = false,
        groups: List<String> = emptyList(),
    ) = OidcIdentity(subject, username, null, email, verified, groups)

    @Test
    fun `anbieter nicht erreichbar`() = api(sso()) { client ->
        discovery = null
        val start = client.get("/api/auth/sso/start?code_challenge=$challenge")
        assertEquals(HttpStatusCode.BadGateway, start.status, start.bodyAsText())

        discovery = """{"authorization_endpoint":"https://idp.example.test/authorize",
            "token_endpoint":"https://idp.example.test/token","userinfo_endpoint":"https://idp.example.test/userinfo"}"""
        val state = Url(client.get("/api/auth/sso/start?code_challenge=$challenge").headers[HttpHeaders.Location]!!).parameters["state"]
        userinfo = null
        val callback = client.get("/api/auth/sso/callback?state=$state&code=idp-code")
        assertEquals(HttpStatusCode.Found, callback.status)
        assertNotNull(Url(callback.headers[HttpHeaders.Location]!!).parameters["error"])
    }
}
