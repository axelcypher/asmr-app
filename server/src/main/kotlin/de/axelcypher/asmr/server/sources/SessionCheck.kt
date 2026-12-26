package de.axelcypher.asmr.server.sources

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.server.imports.get
import de.axelcypher.asmr.server.imports.text
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement

sealed interface SessionState {
    data class Valid(val account: String?) : SessionState
    data object Rejected : SessionState

    /** Seite nicht erreichbar oder Antwort nicht eindeutig, z.B. eine Bot-Abwehr. */
    data object Unknown : SessionState
}

fun interface SessionCheck {
    suspend fun check(provider: SourceProvider, session: String): SessionState
}

/** Keine Weiterleitungen: die Sitzung darf an keine andere Adresse gehen. */
fun HttpClientConfig<*>.sessionCheckDefaults() {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout) { requestTimeoutMillis = 20_000 }
}

/** Weist eine Anfrage mit [session] aus, mit derselben Programmkennung, mit der gallery-dl lädt. */
internal fun HttpRequestBuilder.signIn(provider: SourceProvider, session: String) = when (provider) {
    SourceProvider.PATREON -> {
        header(HttpHeaders.Cookie, "session_id=$session")
        header(HttpHeaders.UserAgent, "Patreon/126.24.0.9 (Android; Android 14; Scale/2.10)")
    }
    SourceProvider.FANSLY -> {
        header(HttpHeaders.Authorization, session)
        header(HttpHeaders.UserAgent, "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0")
    }
}

/** Fragt die Seite nach dem angemeldeten Konto. */
class HttpSessionCheck(private val http: HttpClient) : SessionCheck {

    override suspend fun check(provider: SourceProvider, session: String): SessionState = try {
        val response = when (provider) {
            SourceProvider.PATREON -> http.get("https://www.patreon.com/api/current_user?json-api-version=1.0") { signIn(provider, session) }
            SourceProvider.FANSLY -> http.get("https://apiv3.fansly.com/api/v1/account/me?ngsw-bypass=true") { signIn(provider, session) }
        }
        when (response.status) {
            HttpStatusCode.Unauthorized -> SessionState.Rejected
            HttpStatusCode.OK -> accountName(provider, ApiJson.parseToJsonElement(response.bodyAsText()))
            else -> SessionState.Unknown
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        SessionState.Unknown
    }

    private fun accountName(provider: SourceProvider, body: JsonElement): SessionState = when (provider) {
        SourceProvider.PATREON -> body["data"]["attributes"]?.let { SessionState.Valid(it["full_name"].text()) }
        SourceProvider.FANSLY -> body["response"]["account"]?.let { SessionState.Valid(it["username"].text()) }
    } ?: SessionState.Unknown
}
