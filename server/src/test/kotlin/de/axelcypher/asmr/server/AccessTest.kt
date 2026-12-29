package de.axelcypher.asmr.server

import de.axelcypher.asmr.api.ChangePasswordRequest
import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportRequest
import de.axelcypher.asmr.api.LoginRequest
import de.axelcypher.asmr.api.UpdateUserRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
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
    fun `importe sieht nur wer sie gestartet hat und jeder admin`() = api { client ->
        val alice = user("alice")
        val bob = user("bob")
        val job = imports.create("https://video.example.test/1", alice)
        suspend fun seen(id: Long) = users.createSession(id).let { token ->
            client.call("GET", "/api/imports", token).body<List<ImportJobDto>>().map { it.id } to
                client.call("GET", "/api/imports/${job.id}", token).status
        }
        assertEquals(listOf(job.id) to HttpStatusCode.OK, seen(alice))
        assertEquals(emptyList<Long>() to HttpStatusCode.NotFound, seen(bob))
        assertEquals(listOf(job.id) to HttpStatusCode.OK, seen(user("chefin", isAdmin = true)))
    }

    @Test
    fun `zu viele falsche passwoerter sperren die anmeldung`() = api { client ->
        users.create("alice", "geheimes-passwort", isAdmin = false)
        suspend fun login(password: String) = client.call("POST", "/api/auth/login", body = LoginRequest("alice", password)).status
        repeat(10) { assertEquals(HttpStatusCode.Unauthorized, login("falsch")) }
        assertEquals(HttpStatusCode.TooManyRequests, login("geheimes-passwort"))
    }
}
