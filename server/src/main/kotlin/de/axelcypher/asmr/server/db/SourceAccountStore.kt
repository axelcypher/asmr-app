package de.axelcypher.asmr.server.db

import de.axelcypher.asmr.api.SourceProvider

/** Eine Anmeldung bei Patreon oder Fansly; [secret] ist verschlüsselt. */
class SourceAccountRecord(
    val provider: SourceProvider,
    val secret: String,
    val account: String?,
    val connectedAt: Long,
    val expired: Boolean,
    val verified: Boolean,
)

class SourceAccountStore(private val db: Database, private val now: () -> Long = System::currentTimeMillis) {

    suspend fun get(provider: SourceProvider): SourceAccountRecord? = db.tx {
        queryOne("SELECT * FROM source_accounts WHERE provider = ?", provider.name) {
            SourceAccountRecord(
                provider = provider,
                secret = it.getString("secret"),
                account = it.getString("account"),
                connectedAt = it.getLong("connected_at"),
                expired = it.getInt("expired") != 0,
                verified = it.getInt("verified") != 0,
            )
        }
    }

    suspend fun set(provider: SourceProvider, secret: String, account: String?, verified: Boolean) = db.tx {
        update(
            "INSERT OR REPLACE INTO source_accounts (provider, secret, account, connected_at, expired, verified) VALUES (?, ?, ?, ?, 0, ?)",
            provider.name, secret, account, now(), verified,
        )
    }

    /** Nur für genau diese Sitzung: inzwischen kann neu verbunden worden sein. */
    suspend fun setExpired(provider: SourceProvider, secret: String, expired: Boolean) = db.tx {
        update("UPDATE source_accounts SET expired = ? WHERE provider = ? AND secret = ?", expired, provider.name, secret)
    }

    suspend fun setWorking(provider: SourceProvider, secret: String) = db.tx {
        update("UPDATE source_accounts SET expired = 0, verified = 1 WHERE provider = ? AND secret = ?", provider.name, secret)
    }

    suspend fun delete(provider: SourceProvider) = db.tx {
        update("DELETE FROM source_accounts WHERE provider = ?", provider.name)
    }
}
