package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.CATEGORY_ICONS
import de.axelcypher.asmr.api.CategoryDto
import de.axelcypher.asmr.api.CategoryRequest
import de.axelcypher.asmr.api.ChangePasswordRequest
import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportRequest
import de.axelcypher.asmr.api.ImportStatus
import de.axelcypher.asmr.api.LoginRequest
import de.axelcypher.asmr.api.UpdateUserRequest
import de.axelcypher.asmr.server.auth.Passwords
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.slf4j.Logger
import java.lang.reflect.Proxy
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Wer darf was: Anmeldung, Sitzungen, Verwaltung und gesperrte Ordner, jeweils über die API. */
class AccessTest : LibraryFixture() {

    private suspend fun HttpClient.login(name: String, password: String) =
        call("POST", "/api/auth/login", body = LoginRequest(name, password))

    @Test
    fun `passwort aendern braucht das alte und zehn zeichen`() = api { client ->
        val alice = users.create("alice", "altes-passwort", isAdmin = false).id
        val token = users.createSession(alice)
        suspend fun change(current: String?, new: String) = client.call("PUT", "/api/me/password", token, ChangePasswordRequest(current, new)).status

        assertEquals(HttpStatusCode.Forbidden, change(null, "neues-passwort"))
        assertEquals(HttpStatusCode.Forbidden, change("falsch", "neues-passwort"))
        assertEquals(HttpStatusCode.BadRequest, change("altes-passwort", "neunstell"))
        assertEquals(HttpStatusCode.OK, client.login("alice", "altes-passwort").status)
        assertEquals(HttpStatusCode.NoContent, change("altes-passwort", "neues-passwort"))
        assertEquals(HttpStatusCode.Unauthorized, client.login("alice", "altes-passwort").status)
        assertEquals(HttpStatusCode.OK, client.login("alice", "neues-passwort").status)
    }

    @Test
    fun `neues passwort beendet die anderen sitzungen`() = api { client ->
        val alice = users.create("alice", "altes-passwort", isAdmin = false).id
        val admin = users.createSession(user("chef", isAdmin = true))
        suspend fun alive(token: String) = client.call("GET", "/api/me", token).status == HttpStatusCode.OK

        val lost = users.createSession(alice)
        val own = users.createSession(alice)
        client.call("PUT", "/api/me/password", own, ChangePasswordRequest("altes-passwort", "neues-passwort"))
        assertFalse(alive(lost))
        assertTrue(alive(own), "wer es ändert, bleibt angemeldet")

        val stolen = users.createSession(alice)
        client.call("PATCH", "/api/users/$alice", admin, UpdateUserRequest(password = "vom-admin-gesetzt"))
        assertFalse(alive(stolen))
        assertTrue(alive(admin))

        // Auch das eigene Passwort lässt sich so setzen.
        val chef = users.userForToken(admin)!!.id
        val otherAdmin = users.createSession(chef)
        client.call("PATCH", "/api/users/$chef", admin, UpdateUserRequest(password = "neues-chef-passwort"))
        assertEquals(listOf(true, false), listOf(alive(admin), alive(otherAdmin)))
    }

    @Test
    fun `andere schreibweise des pfads umgeht die sperre nicht`() = api { client ->
        file("Serien/Nacht/cover.jpg", "geheim")
        scanned("Serien/Nacht/regen.mp3")
        folderAccess.set(FolderAccessDto("Serien/Nacht"))
        val token = users.createSession(user("alice"))
        for (path in listOf("Serien/Nacht", "Serien//Nacht", "Serien\\Nacht", "Serien/./Nacht", "Serien/Nacht/.", "Serien/x/../Nacht", "/Serien/Nacht/")) {
            val response = client.call("GET", "/api/folders/cover", token) { url.parameters.append("path", path) }
            assertEquals(HttpStatusCode.NotFound, response.status, path)
        }
    }

    @Test
    fun `import weist unvollstaendige adressen sofort ab`() = api { client ->
        val token = users.createSession(user("alice"))
        for (url in listOf("", "regen", "/etc/passwd", "-J", "http://", "http://localhost/x", "http://192.168.1.1/", "http://[::1]:8080/", "https://a@127.0.0.1/")) {
            assertEquals(HttpStatusCode.BadRequest, client.call("POST", "/api/imports", token, ImportRequest(url)).status, url)
        }
    }

    @Test
    fun `importe sieht nur wer sie gestartet hat und admins`() = api { client ->
        val alice = user("alice")
        val job = imports.create("https://video.example.test/1", alice)
        imports.setStatus(job.id, ImportStatus.FAILED, error = "ERROR: weg\nTraceback /data/tmp")
        val open = imports.create("https://video.example.test/2", alice)
        val owner = users.createSession(alice)
        val other = users.createSession(user("bob"))
        val admin = users.createSession(user("chefin", isAdmin = true))

        assertEquals(emptyList(), client.get<List<ImportJobDto>>("/api/imports", other))
        assertEquals(HttpStatusCode.NotFound, client.call("GET", "/api/imports/${job.id}", other).status)
        assertEquals(HttpStatusCode.NotFound, client.call("DELETE", "/api/imports/${open.id}", other).status)
        assertEquals(listOf(null, "ERROR: weg"), client.get<List<ImportJobDto>>("/api/imports", owner).map { it.error })
        assertEquals("ERROR: weg\nTraceback /data/tmp", client.get<ImportJobDto>("/api/imports/${job.id}", admin).error)
        assertEquals(HttpStatusCode.NoContent, client.call("DELETE", "/api/imports/${open.id}", owner).status)
        assertEquals(HttpStatusCode.Conflict, client.call("DELETE", "/api/imports/${open.id}", owner).status)
    }

    @Test
    fun `normale konten koennen die warteschlange nicht fluten`() = api { client ->
        val token = users.createSession(user("alice"))
        val admin = users.createSession(user("chefin", isAdmin = true))
        val last = (1..21).map { client.call("POST", "/api/imports", token, ImportRequest("https://video.example.test/$it")).status }.last()
        assertEquals(HttpStatusCode.TooManyRequests, last)
        repeat(21) { assertEquals(HttpStatusCode.Accepted, client.call("POST", "/api/imports", admin, ImportRequest("https://video.example.test/$it")).status) }
    }

    @Test
    fun `admin meldet ein konto ueberall ab`() = api { client ->
        val alice = user("alice")
        val sessions = List(2) { users.createSession(alice) }
        val chief = user("chefin", isAdmin = true)
        val admin = users.createSession(chief)
        val otherDevice = users.createSession(chief)
        assertEquals(HttpStatusCode.Forbidden, client.call("DELETE", "/api/users/$alice/sessions", sessions[0]).status)
        assertEquals(HttpStatusCode.NoContent, client.call("DELETE", "/api/users/$alice/sessions", admin).status)
        sessions.forEach { assertEquals(HttpStatusCode.Unauthorized, client.call("GET", "/api/me", it).status) }
        assertEquals(HttpStatusCode.NoContent, client.call("DELETE", "/api/users/$chief/sessions", admin).status)
        assertEquals(HttpStatusCode.OK, client.call("GET", "/api/me", admin).status)
        assertEquals(HttpStatusCode.Unauthorized, client.call("GET", "/api/me", otherDevice).status)
    }

    @Test
    fun `leere kategorien sehen nur admins`() = api { client ->
        categories.create(CategoryRequest("Geheim", CATEGORY_ICONS.first(), "#112233"))
        assertEquals(emptyList(), client.get<List<CategoryDto>>("/api/categories", users.createSession(user("alice"))))
        assertEquals(1, client.get<List<CategoryDto>>("/api/categories", users.createSession(user("chefin", isAdmin = true))).size)
    }

    @Test
    fun `startpasswort steht in einer datei und nicht im log`() = runBlocking {
        val logged = mutableListOf<String>()
        val log = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Logger::class.java)) { _, _, args -> logged += args.orEmpty().flatMap { (it as? Array<*>)?.toList() ?: listOf(it) }.joinToString(); null } as Logger
        bootstrapAdmin(users, root, log)
        val file = root.resolve("admin-password.txt")
        val password = file.readText().trim()
        assertTrue(Passwords.verify(password, users.byUsername("admin")!!.passwordHash!!))
        assertTrue(logged.isNotEmpty() && logged.none { password in it })
        assertEquals("rw-------", PosixFilePermissions.toString(file.getPosixFilePermissions()))
    }

    @Test
    fun `zu viele falsche passwoerter sperren die anmeldung`() = api { client ->
        users.create("alice", "geheimes-passwort", isAdmin = false)
        suspend fun login(password: String) = client.call("POST", "/api/auth/login", body = LoginRequest("alice", password)).status
        repeat(10) { assertEquals(HttpStatusCode.Unauthorized, login("falsch")) }
        assertEquals(HttpStatusCode.TooManyRequests, login("geheimes-passwort"))
    }
}
