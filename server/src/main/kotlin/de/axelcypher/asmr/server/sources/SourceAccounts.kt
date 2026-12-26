package de.axelcypher.asmr.server.sources

import de.axelcypher.asmr.api.SourceAccountDto
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.server.db.SourceAccountStore
import de.axelcypher.asmr.server.library.LibraryException

val SourceProvider.label: String
    get() = when (this) {
        SourceProvider.PATREON -> "Patreon"
        SourceProvider.FANSLY -> "Fansly"
    }

/** Anmeldungen des Servers bei Patreon und Fansly. Die Sitzung verlässt diese Klasse nur Richtung Download. */
class SourceAccounts(
    private val store: SourceAccountStore,
    private val box: SecretBox,
    private val check: SessionCheck,
) {
    suspend fun list(): List<SourceAccountDto> = SourceProvider.entries.map { status(it) }

    suspend fun status(provider: SourceProvider): SourceAccountDto {
        val record = store.get(provider) ?: return SourceAccountDto(provider, connected = false)
        val readable = box.open(record.secret, provider.name) != null
        return SourceAccountDto(provider, true, record.account, record.connectedAt, record.expired || !readable, record.verified)
    }

    suspend fun isConnected(provider: SourceProvider): Boolean = store.get(provider) != null

    /** Über eine hinterlegte Anmeldung importieren nur Admins, sonst käme jedes Konto an deren Abos. */
    suspend fun refusal(url: String, isAdmin: Boolean): String? {
        val provider = SubscriptionPost.providerOf(url) ?: return null
        return if (!isAdmin && isConnected(provider)) "Importe von ${provider.label} darf nur ein Admin starten" else null
    }

    /** Prüft die Sitzung bei der Seite und speichert sie; abgelehnte werden nicht gespeichert. */
    suspend fun connect(provider: SourceProvider, input: String): SourceAccountDto {
        val session = normalize(provider, input)
        val result = check.check(provider, session)
        if (result == SessionState.Rejected) {
            throw LibraryException("${provider.label} hat die Anmeldung nicht akzeptiert, bitte neu anmelden")
        }
        val current = status(provider)
        if (result == SessionState.Unknown && current.verified && !current.expired) {
            // Dieselbe noch einmal, etwa weil die erste Antwort nicht bei der App ankam.
            if (session == session(provider)) return current
            // Eine funktionierende Sitzung nicht gegen eine tauschen, die vielleicht falsch ist.
            throw LibraryException("${provider.label} hat die neue Sitzung nicht bestätigt, die bisherige bleibt. Zum Ersetzen erst trennen")
        }
        store.set(provider, box.seal(session, provider.name), (result as? SessionState.Valid)?.account, verified = result is SessionState.Valid)
        return status(provider)
    }

    suspend fun disconnect(provider: SourceProvider) {
        store.delete(provider)
    }

    /** Die entschlüsselte Sitzung, nur für den Download. */
    suspend fun session(provider: SourceProvider): String? =
        store.get(provider)?.let { box.open(it.secret, provider.name) }

    /** Mit dieser Sitzung hat ein Import geklappt. */
    suspend fun markWorking(provider: SourceProvider, session: String) {
        store.get(provider)?.takeIf { box.open(it.secret, provider.name) == session && (it.expired || !it.verified) }
            ?.let { store.setWorking(provider, it.secret) }
    }

    /** Die Seite hat [session] beim Laden mit 401 abgelehnt; eine inzwischen neu verbundene bleibt gültig. */
    suspend fun markExpired(provider: SourceProvider, session: String) {
        store.get(provider)?.takeIf { box.open(it.secret, provider.name) == session }
            ?.let { store.setExpired(provider, it.secret, true) }
    }

    /** Holt die Prüfung nach, wenn der Stand unklar ist; ein öffentlicher Beitrag lädt auch ohne gültige Sitzung. */
    suspend fun confirm(provider: SourceProvider) {
        if (status(provider).let { it.connected && (it.expired || !it.verified) }) recheckExpired(provider)
    }

    /** Nach einem verweigerten Zugriff: true, wenn die Sitzung abgelaufen ist (und nicht bloß das Abo fehlt). */
    suspend fun recheckExpired(provider: SourceProvider): Boolean {
        val record = store.get(provider) ?: return false
        val session = box.open(record.secret, provider.name) ?: return true
        return when (check.check(provider, session)) {
            SessionState.Rejected -> true.also { store.setExpired(provider, record.secret, true) }
            is SessionState.Valid -> false.also { store.setWorking(provider, record.secret) }
            SessionState.Unknown -> record.expired
        }
    }

    companion object {
        private const val MAX_LENGTH = 4096

        /** Nimmt den reinen Wert oder bei Patreon auch die ganze Cookie-Zeile. */
        internal fun normalize(provider: SourceProvider, input: String): String {
            var value = input.trim().trim('"')
            if (provider == SourceProvider.PATREON) {
                value = Regex("(?:^|;\\s*)session_id=([^;]*)").find(value)?.groupValues?.get(1)?.trim() ?: value
            }
            // Landet in einem HTTP-Header: keine Leerzeichen, Trenner oder Steuerzeichen.
            if (value.isEmpty() || value.length > MAX_LENGTH || value.any { it !in '!'..'~' || it == ';' || it == ',' }) {
                throw LibraryException("Das ist keine gültige Sitzung von ${provider.label}")
            }
            return value
        }
    }
}
