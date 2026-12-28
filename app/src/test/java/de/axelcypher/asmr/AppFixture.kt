package de.axelcypher.asmr

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ErrorDto
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.data.api.AsmrClient
import de.axelcypher.asmr.data.settings.PlaybackSettings
import de.axelcypher.asmr.data.settings.Session
import de.axelcypher.asmr.data.settings.SessionStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** Eine Anfrage der App, so wie sie beim Server ankäme; [url] ist Pfad samt Parametern, kodiert. */
data class Sent(val method: String, val url: String, val host: String, val authorization: String?, val body: String)

/** Antwort des nachgestellten Servers: Status und JSON. */
class Reply(val json: String, val status: HttpStatusCode = HttpStatusCode.OK)

inline fun <reified T> reply(body: T) = Reply(ApiJson.encodeToString(body))
fun refuse(status: HttpStatusCode, message: String) = Reply(ApiJson.encodeToString(ErrorDto(message)), status)

/**
 * App ohne Gerät: Einstellungen in Temp-Dateien, der Server ist eine Funktion ([server]), und jede
 * Anfrage landet in [sent]. Der Main-Thread ist ein eigener Thread, damit auch ViewModels laufen.
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
abstract class AppFixture {
    @get:Rule
    val tmp = TemporaryFolder()

    private val mainThread = newSingleThreadContext("main")

    val sent = CopyOnWriteArrayList<Sent>()

    /** Null heißt: diesen Endpunkt gibt es nicht (404). */
    @Volatile
    var server: (Sent) -> Reply? = { null }

    val network = MockEngine { request ->
        val received = Sent(
            request.method.value,
            request.url.encodedPath + request.url.encodedQuery.let { if (it.isEmpty()) "" else "?$it" },
            request.url.host,
            request.headers[HttpHeaders.Authorization],
            request.body.toByteArray().decodeToString(),
        )
        sent += received
        val reply = server(received) ?: refuse(HttpStatusCode.NotFound, "Nicht gefunden")
        respond(reply.json, reply.status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
    }

    val sessionFile get() = tmp.root.resolve("session.preferences_pb")
    val settingsFile get() = tmp.root.resolve("settings.preferences_pb")
    val sessions by lazy { SessionStore(PreferenceDataStoreFactory.create { sessionFile }) }
    val settings by lazy { PlaybackSettings(PreferenceDataStoreFactory.create { settingsFile }) }
    val client by lazy { AsmrClient(network, sessions) }

    private val background = CopyOnWriteArrayList<CoroutineScope>()

    /** Beendet [scope] mit dem Test; was auf dem Main-Thread weiterliefe, brächte den nächsten Test durcheinander. */
    fun closing(scope: CoroutineScope) = scope.also { background += it }

    fun <T : ViewModel> closing(model: T) = model.also { closing(it.viewModelScope) }

    @Before
    fun startMainThread() = Dispatchers.setMain(mainThread)

    @After
    fun stopMainThread() {
        test { background.forEach { it.coroutineContext.job.cancelAndJoin() } }
        Dispatchers.resetMain()
        mainThread.close()
    }

    /** Echte Zeit statt Testuhr: die App misst mit der Systemuhr. */
    fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000, block) }

    suspend fun signIn(serverUrl: String = SERVER, username: String = "anna", token: String = "token-1") =
        sessions.save(Session(serverUrl, username, token))

    /** Wartet, bis der Zustand passt; bleibt er aus, schlägt der Test nach der Zeitgrenze fehl. */
    suspend fun <T> Flow<T>.await(what: suspend (T) -> Boolean): T = first(what)

    fun item(id: Long, title: String = "Track $id", isFavorite: Boolean = false, folder: String = "") =
        ItemDto(id, title, null, 60.0, emptyList(), false, isFavorite, null, 0, folder)

    companion object {
        const val SERVER = "https://asmr.example.test"
    }
}

/**
 * Legt ein Objekt ohne seinen Konstruktor an: für Klassen, die sonst ein Android-Gerät bräuchten
 * (Paketinstallation, Download-Datenbank, Player). Felder sind danach leer.
 */
fun <T : Any> withoutConstructor(type: Class<T>): T {
    val unsafe = Class.forName("sun.misc.Unsafe")
    val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return type.cast(unsafe.getMethod("allocateInstance", Class::class.java).invoke(instance, type))!!
}

/** Setzt ein privates Feld, siehe [withoutConstructor]. */
fun Any.setField(name: String, value: Any?) =
    javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
