package de.axelcypher.asmr.server.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Prüft Passwörter mit einer Bremse je Kontoname. Nicht je Absender: Hinter dem Reverse-Proxy
 * sehen alle gleich aus, die Sperre träfe jeden.
 */
class LoginThrottle(
    private val maxFailures: Int = 10,
    private val windowMillis: Long = 15 * 60_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Failures(val until: Long, var count: Int)

    private val failures = LinkedHashMap<String, Failures>()
    /** Jede Prüfung rechnet spürbar; viele zugleich dürfen den Server nicht belegen. */
    private val slots = Semaphore(4)

    /** Ob [password] zu [hash] passt; null, wenn der Name gerade gesperrt ist. Ohne [hash] dauert es genauso lange. */
    suspend fun verify(username: String, password: String, hash: String?): Boolean? {
        val key = sha256Hex(username.lowercase())
        if (!begin(key)) return null
        val valid = slots.withPermit {
            withContext(Dispatchers.Default) { Passwords.verify(password, hash ?: UNKNOWN) } && hash != null
        }
        if (valid) synchronized(failures) { failures.remove(key) }
        return valid
    }

    /** Zählt den Versuch schon vor der Prüfung, sonst käme eine Salve gleichzeitiger Anfragen durch. */
    private fun begin(key: String): Boolean = synchronized(failures) {
        val time = now()
        failures.values.removeIf { it.until <= time }
        val entry = failures.getOrPut(key) {
            if (failures.size >= MAX_NAMES) failures.remove(failures.keys.first())
            Failures(time + windowMillis, 0)
        }
        if (entry.count >= maxFailures) return false
        entry.count++
        true
    }

    private companion object {
        const val MAX_NAMES = 10_000
        val UNKNOWN = Passwords.hash(randomToken())
    }
}
