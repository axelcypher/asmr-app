package de.axelcypher.asmr

import de.axelcypher.asmr.api.AuthConfigDto
import de.axelcypher.asmr.api.CategoryDetailDto
import de.axelcypher.asmr.api.CategoryDto
import de.axelcypher.asmr.api.FolderDto
import de.axelcypher.asmr.api.FolderListing
import de.axelcypher.asmr.api.HomeDto
import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.LoginResponse
import de.axelcypher.asmr.api.UserDto
import de.axelcypher.asmr.data.settings.Session
import de.axelcypher.asmr.playback.OfflineStore
import de.axelcypher.asmr.ui.library.LibraryViewModel
import de.axelcypher.asmr.ui.login.LoginViewModel
import de.axelcypher.asmr.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

private val admin = UserDto(1, "anna", null, isAdmin = true, hasPassword = true)

/** Anmeldemaske: Adresse prüfen, anmelden, verständliche Meldungen. */
class LoginTest : AppFixture() {
    private fun login() = closing(LoginViewModel(client, sessions, emptyFlow()))

    @Test
    fun `erst die adresse, dann die anmeldung`() = test {
        server = {
            when (it.url) {
                "/api/auth/config" -> reply(AuthConfigDto(passwordLogin = true, sso = null))
                "/api/auth/login" -> reply(LoginResponse("token-5", admin))
                else -> null
            }
        }
        val login = login()
        assertFalse(login.state.value.canConnect)
        login.onServerUrlChange("ASMR.example.test/")
        login.connect()
        val connected = login.state.await { it.authConfig != null && !it.isLoading }
        assertEquals(SERVER, connected.serverUrl)

        assertFalse(connected.canLogin)
        login.login()
        login.onUsernameChange("anna")
        login.onPasswordChange("geheim")
        login.login()
        assertEquals("token-5", sessions.session.await { it != null }?.token)
        assertEquals(
            "ohne Eingaben geht nichts hinaus",
            listOf("""{"username":"anna","password":"geheim"}"""), sent.filter { it.method == "POST" }.map { it.body },
        )
    }

    @Test
    fun `server ohne tls wird abgelehnt`() = test {
        server = { reply(AuthConfigDto(passwordLogin = true, sso = null)) }
        val login = login()
        login.onServerUrlChange("Http://asmr.example.test")
        login.connect()
        val refused = login.state.await { it.error != null && !it.isLoading }
        assertEquals("Nur verschlüsselte Server sind erlaubt, die Adresse muss mit https:// beginnen", refused.error)
        assertEquals("es geht nichts hinaus", 0, sent.size)

        // Eine Anmeldung von früher gilt nicht mehr.
        sessions.save(Session("http://asmr.example.test", "anna", "token-1"))
        assertEquals(null, sessions.current())
        sessions.save(Session("https://asmr.example.test", "anna", "token-1"))
        assertEquals("token-1", sessions.current()?.token)
    }

    @Test
    fun `passwort bleibt nach der anmeldung nicht stehen`() = test {
        server = { reply(LoginResponse("token-5", admin)) }
        val login = login()
        login.onServerUrlChange("asmr.example.test")
        login.onUsernameChange("anna")
        login.onPasswordChange("geheim")
        login.login()
        sessions.session.await { it != null }
        login.state.await { !it.isLoading }
        // Android behält das ViewModel, solange die App offen ist; nach dem Abmelden zeigt die Maske denselben Stand.
        assertEquals("" to "", login.state.value.let { it.username to it.password })
    }
}

/** Bibliothek: Laden, Ändern und Meldungen; Paketinstallation und Downloads bleiben außen vor. */
class LibraryTest : AppFixture() {
    private val categories = listOf(1L, 2L, 3L).map { CategoryDto(it, "K$it", "bed", "#2F4A48") }

    /** Antworten für alles, was die Bibliothek beim Start lädt. */
    private fun library(sent: Sent): Reply? = when {
        sent.method != "GET" -> Reply("{}")
        sent.url.startsWith("/api/folders?") ->
            reply(FolderListing("", listOf(FolderDto("Regen", "Regen", 1, false)), listOf(item(1))))
        sent.url == "/api/me" -> reply(admin)
        sent.url == "/api/home" -> reply(HomeDto(emptyList(), emptyList(), emptyList(), emptyList(), categories))
        sent.url == "/api/imports" -> reply(emptyList<ImportJobDto>())
        sent.url == "/api/categories" -> reply(categories)
        sent.url.startsWith("/api/categories/") -> {
            val id = sent.url.substringAfterLast('/').toLong()
            // Track 1 steckt in Kategorie 1 und 2, der Ordner "Regen" in 3.
            reply(CategoryDetailDto(categories[id.toInt() - 1], if (id == 3L) listOf("Regen") else emptyList(), if (id < 3) listOf(1) else emptyList()))
        }
        else -> null
    }

    private suspend fun open(): LibraryViewModel {
        signIn()
        val offline = withoutConstructor(OfflineStore::class.java)
        offline.setField("_states", MutableStateFlow(emptyMap<Long, Any>()))
        val model = closing(LibraryViewModel(client, sessions, settings, withoutConstructor(AppUpdater::class.java), offline))
        model.state.await { it.isAdmin && it.home != null && it.serverUrl.isNotEmpty() }
        sent.clear()
        return model
    }

    @Test
    fun `gescheiterte suche nach updates`() = test {
        server = ::library
        val model = open()
        // Der Updater ist hier leer, jede Abfrage scheitert.
        model.checkForUpdate(manual = true)
        assertEquals("Suche nach Updates fehlgeschlagen", model.messages.first())
    }
}
