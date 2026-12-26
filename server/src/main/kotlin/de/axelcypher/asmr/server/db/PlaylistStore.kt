package de.axelcypher.asmr.server.db

import de.axelcypher.asmr.api.PlaylistAccessDto
import de.axelcypher.asmr.api.PlaylistDto
import java.sql.Connection
import java.sql.ResultSet

data class PlaylistRecord(
    val id: Long,
    val ownerId: Long,
    val ownerName: String,
    val name: String,
    val shared: Boolean,
    val ownerIsCurator: Boolean,
    /** null: ohne Einschränkung. */
    val access: PlaylistAccessDto?,
) {
    val isCurated get() = shared && ownerIsCurator

    /** Die Einschränkung gilt auch weiter, wenn der Besitzer kein Kurator mehr ist: sonst würde sie still aufgehoben. */
    fun isVisibleTo(user: UserRecord) = ownerId == user.id ||
        shared && (access == null || user.isAdmin || user.isAllowed(access.groups, access.userIds))
}

/**
 * Playlists gehören einem Benutzer, nur er ändert sie. Geteilte sehen alle, außer ein Admin hat sie
 * auf Gruppen und Benutzer eingeschränkt.
 */
class PlaylistStore(private val db: Database, private val now: () -> Long = System::currentTimeMillis) {

    /** Eigene und geteilte Playlists anderer, soweit [user] sie sehen darf. */
    suspend fun visibleTo(user: UserRecord): List<PlaylistRecord> = db.tx {
        query(
            "$SELECT WHERE p.owner_id = ? OR p.shared = 1 ORDER BY p.owner_id <> ?, p.name COLLATE NOCASE",
            user.id, user.id,
        ) { it.toRecord() }
    }.filter { it.isVisibleTo(user) }

    suspend fun get(id: Long): PlaylistRecord? = db.tx {
        queryOne("$SELECT WHERE p.id = ?", id) { it.toRecord() }
    }

    suspend fun create(ownerId: Long, name: String, shared: Boolean): Long = db.tx {
        insert("INSERT INTO playlists (owner_id, name, shared, created_at) VALUES (?, ?, ?, ?)", ownerId, name.trim(), shared, now())
    }

    suspend fun update(id: Long, name: String?, shared: Boolean?) = db.tx {
        name?.let { update("UPDATE playlists SET name = ? WHERE id = ?", it.trim(), id) }
        shared?.let { update("UPDATE playlists SET shared = ? WHERE id = ?", it, id) }
    }

    suspend fun delete(id: Long) = db.tx { update("DELETE FROM playlists WHERE id = ?", id) }

    /** Private Playlists je Besitzer. */
    suspend fun privateCounts(): Map<Long, Int> = db.tx {
        query("SELECT owner_id, COUNT(*) FROM playlists WHERE shared = 0 GROUP BY owner_id") { it.getLong(1) to it.getInt(2) }.toMap()
    }

    /** Liefert unbekannte Benutzer-IDs aus [access]; dann bleibt alles, wie es war. */
    suspend fun restrict(id: Long, access: PlaylistAccessDto): List<Long> = db.tx {
        val unknown = access.userIds - query("SELECT id FROM users") { it.getLong(1) }.toSet()
        if (unknown.isEmpty()) {
            update(
                "INSERT OR REPLACE INTO playlist_access (playlist_id, groups, user_ids) VALUES (?, ?, ?)",
                id, encodeGroups(access.groups), encodeUserIds(access.userIds),
            )
        }
        unknown
    }

    suspend fun removeAccess(id: Long) = db.tx { update("DELETE FROM playlist_access WHERE playlist_id = ?", id) }

    /** Track-IDs in Reihenfolge. */
    suspend fun itemIds(id: Long): List<Long> = db.tx {
        query("SELECT item_id FROM playlist_items WHERE playlist_id = ? ORDER BY position", id) { it.getLong(1) }
    }

    suspend fun add(id: Long, itemId: Long) = db.tx {
        val position = queryOne("SELECT COALESCE(MAX(position), 0) + 1 FROM playlist_items WHERE playlist_id = ?", id) { it.getInt(1) }!!
        update("INSERT OR IGNORE INTO playlist_items (playlist_id, item_id, position) VALUES (?, ?, ?)", id, itemId, position)
    }

    suspend fun remove(id: Long, itemId: Long) =
        db.tx { update("DELETE FROM playlist_items WHERE playlist_id = ? AND item_id = ?", id, itemId) }

    fun toDto(record: PlaylistRecord, viewer: UserRecord, visibleItemIds: List<Long>, coverItemId: Long?) = PlaylistDto(
        id = record.id,
        name = record.name,
        ownerName = record.ownerName,
        isMine = record.ownerId == viewer.id,
        shared = record.shared,
        itemCount = visibleItemIds.size,
        coverItemId = coverItemId,
        isCurated = record.isCurated,
        restricted = record.access != null && (viewer.isAdmin || record.ownerId == viewer.id),
        access = record.access.takeIf { viewer.isAdmin },
    )

    private fun ResultSet.toRecord() = PlaylistRecord(
        id = getLong("id"),
        ownerId = getLong("owner_id"),
        ownerName = getString("username"),
        name = getString("name"),
        shared = getInt("shared") == 1,
        ownerIsCurator = getInt("is_curator") == 1,
        access = getString("access_groups")?.let { PlaylistAccessDto(decodeGroups(it), decodeUserIds(getString("access_user_ids"))) },
    )

    private companion object {
        const val SELECT = """SELECT p.*, u.username, u.is_curator, a.groups AS access_groups, a.user_ids AS access_user_ids
            FROM playlists p JOIN users u ON u.id = p.owner_id LEFT JOIN playlist_access a ON a.playlist_id = p.id"""
    }
}

internal fun Connection.removeFromPlaylistAccess(userId: Long) =
    query("SELECT playlist_id, user_ids FROM playlist_access") { it.getLong(1) to decodeUserIds(it.getString(2)) }
        .filter { (_, ids) -> userId in ids }
        .forEach { (id, ids) -> update("UPDATE playlist_access SET user_ids = ? WHERE playlist_id = ?", encodeUserIds(ids - userId), id) }
