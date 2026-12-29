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

    /** Der Auftrag, sofern ihn [userId] gestartet hat. */
    suspend fun getOwn(id: Long, userId: Long): ImportJobDto? =
        db.tx { queryOne("SELECT * FROM import_jobs WHERE id = ? AND requested_by = ?", id, userId) { it.toJob() } }

    suspend fun recent(limit: Int = 50): List<ImportJobDto> =
        db.tx { query("SELECT * FROM import_jobs ORDER BY id DESC LIMIT ?", limit) { it.toJob() } }

    suspend fun recentOwn(userId: Long, limit: Int = 50): List<ImportJobDto> =
        db.tx { query("SELECT * FROM import_jobs WHERE requested_by = ? ORDER BY id DESC LIMIT ?", userId, limit) { it.toJob() } }

    /** Der letzte Import jeder Adresse in [urls]; ein inzwischen gelöschter Track zählt nicht mehr. */
    suspend fun latestByUrl(urls: List<String>): Map<String, ImportJobDto> = if (urls.isEmpty()) emptyMap() else db.tx {
        query(
            "SELECT j.id, j.url, j.status, i.id AS item_id, j.error, j.created_at, j.updated_at FROM import_jobs j " +
                "LEFT JOIN items i ON i.id = j.item_id WHERE j.url IN (${urls.joinToString(",") { "?" }}) ORDER BY j.id",
            *urls.toTypedArray(),
        ) { it.toJob() }.associateBy { it.url }
    }

    /** Jobs, die beim letzten Herunterfahren noch offen waren. */
    suspend fun unfinished(): List<ImportJobDto> = db.tx {
        query(
            "SELECT * FROM import_jobs WHERE status IN (?, ?) ORDER BY id",
            ImportStatus.QUEUED.name, ImportStatus.RUNNING.name,
        ) { it.toJob() }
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
}
