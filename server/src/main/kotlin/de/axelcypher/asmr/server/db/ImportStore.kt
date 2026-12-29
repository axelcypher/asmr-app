package de.axelcypher.asmr.server.db

import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportStatus
import java.sql.ResultSet

class ImportStore(private val db: Database, private val now: () -> Long = System::currentTimeMillis) {

    suspend fun create(url: String, userId: Long): ImportJobDto = db.tx {
        val id = insert(
            "INSERT INTO import_jobs (url, status, requested_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
            url, ImportStatus.QUEUED.name, userId, now(), now(),
        )
        queryOne("SELECT * FROM import_jobs WHERE id = ?", id) { it.toJob() }!!
    }

    suspend fun get(id: Long): ImportJobDto? =
        db.tx { queryOne("SELECT * FROM import_jobs WHERE id = ?", id) { it.toJob() } }

    suspend fun requestedByAdmin(id: Long): Boolean = db.tx {
        queryOne("SELECT u.is_admin FROM import_jobs j JOIN users u ON u.id = j.requested_by WHERE j.id = ?", id) { it.getInt(1) != 0 } ?: false
    }

    suspend fun isRequestedBy(id: Long, userId: Long): Boolean =
        db.tx { queryOne("SELECT 1 FROM import_jobs WHERE id = ? AND requested_by = ?", id, userId) { true } ?: false }

    /** Wie viele Importe von [userId] noch warten oder laufen. */
    suspend fun openCount(userId: Long): Int = db.tx {
        queryOne("SELECT COUNT(*) FROM import_jobs WHERE requested_by = ? AND $IS_OPEN", userId) { it.getInt(1) }!!
    }

    /** Die letzten Importe; mit [requestedBy] nur die dieses Kontos. */
    suspend fun recent(limit: Int = 50, requestedBy: Long? = null): List<ImportJobDto> = db.tx {
        if (requestedBy == null) {
            query("SELECT * FROM import_jobs ORDER BY id DESC LIMIT ?", limit) { it.toJob() }
        } else {
            query("SELECT * FROM import_jobs WHERE requested_by = ? ORDER BY id DESC LIMIT ?", requestedBy, limit) { it.toJob() }
        }
    }

    /** Der letzte Import jeder Adresse in [urls]; ein inzwischen gelöschter Track zählt nicht mehr. */
    suspend fun latestByUrl(urls: List<String>): Map<String, ImportJobDto> = if (urls.isEmpty()) emptyMap() else db.tx {
        query(
            "SELECT j.id, j.url, j.status, i.id AS item_id, j.error, j.created_at, j.updated_at FROM import_jobs j " +
                "LEFT JOIN items i ON i.id = j.item_id WHERE j.url IN (${urls.joinToString(",") { "?" }}) ORDER BY j.id",
            *urls.toTypedArray(),
        ) { it.toJob() }.associateBy { it.url }
    }

    /** Jobs, die beim letzten Herunterfahren noch offen waren. */
    suspend fun unfinished(): List<ImportJobDto> =
        db.tx { query("SELECT * FROM import_jobs WHERE $IS_OPEN ORDER BY id") { it.toJob() } }

    /** Beginnt den Job; false, wenn er inzwischen abgebrochen wurde. */
    suspend fun begin(id: Long): Boolean = db.tx {
        update(
            "UPDATE import_jobs SET status = 'RUNNING', error = NULL, attempts = attempts + 1, updated_at = ? WHERE id = ? AND $IS_OPEN",
            now(), id,
        ) > 0
    }

    /** Beendet einen offenen Job als gescheitert; false, wenn er schon zu Ende ist. */
    suspend fun abort(id: Long, reason: String): Boolean = db.tx {
        update("UPDATE import_jobs SET status = 'FAILED', error = ?, updated_at = ? WHERE id = ? AND $IS_OPEN", reason, now(), id) > 0
    }

    /** Gibt Jobs auf, bei denen der Server schon [attempts]-mal mittendrin beendet wurde. */
    suspend fun abortInterrupted(attempts: Int, reason: String): Int = db.tx {
        update(
            "UPDATE import_jobs SET status = 'FAILED', error = ?, updated_at = ? WHERE status = 'RUNNING' AND attempts >= ?",
            reason, now(), attempts,
        )
    }

    suspend fun setStatus(id: Long, status: ImportStatus, itemId: Long? = null, error: String? = null) = db.tx {
        update(
            "UPDATE import_jobs SET status = ?, item_id = ?, error = ?, updated_at = ? WHERE id = ?",
            status.name, itemId, error, now(), id,
        )
    }

    private fun ResultSet.toJob() = ImportJobDto(
        id = getLong("id"),
        url = getString("url"),
        status = ImportStatus.valueOf(getString("status")),
        itemId = getLongOrNull("item_id"),
        error = getString("error"),
        createdAt = getLong("created_at"),
        updatedAt = getLong("updated_at"),
    )

    private companion object {
        const val IS_OPEN = "status IN ('QUEUED', 'RUNNING')"
    }
}
