package de.axelcypher.asmr.server.db

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.ItemPage
import de.axelcypher.asmr.api.ItemSort
import de.axelcypher.asmr.api.SkipDto
import de.axelcypher.asmr.api.TagDto
import de.axelcypher.asmr.api.normalizeSkips
import de.axelcypher.asmr.server.library.isVideo
import kotlinx.serialization.builtins.ListSerializer
import java.sql.Connection
import java.sql.ResultSet
import kotlin.time.Duration.Companion.days

data class NewItem(
    val title: String,
    val creator: String?,
    val durationSeconds: Double?,
    /** Relativ zum Medienordner. */
    val audioPath: String,
    val coverPath: String?,
    val description: String?,
    val sourceUrl: String?,
    /** Eindeutige Quelle, z.B. `youtube:abc123`, verhindert Doppelimporte. */
    val sourceKey: String?,
    /** Bewertungsmatrix Trigger -> Stärke. */
    val levels: Map<String, Int>,
    val ambient: Boolean = false,
    /** Die Trigger stammen von einem Menschen oder Agenten, nicht nur aus der Erkennung. */
    val rated: Boolean = false,
    val skips: List<SkipDto> = emptyList(),
)

data class ItemFiles(val audioPath: String, val coverPath: String?)

/** Was der Scanner mit Metadaten-Datei und Cover abgleicht. */
data class ItemRecord(
    val id: Long,
    val title: String,
    val creator: String?,
    val audioPath: String,
    val coverPath: String?,
    val levels: Map<String, Int>,
    val sourceUrl: String?,
    val ambient: Boolean = false,
    val description: String? = null,
    val rated: Boolean = false,
    val durationSeconds: Double? = null,
    val skips: List<SkipDto> = emptyList(),
    /** Siehe [ItemStore.setFileStamp]; null, solange der Scan den Track noch nicht abgeglichen hat. */
    val fileStamp: String? = null,
)

/**
 * Wer fragt: bestimmt Favoriten und welche Ordner ausgeblendet sind (siehe [FolderAccessStore]).
 * [hiddenFolders] enthält Ordnerpfade ohne abschließenden Schrägstrich.
 */
data class Viewer(val userId: Long, val hiddenFolders: List<String> = emptyList()) {
    fun canSee(audioPath: String) = hiddenFolders.none { audioPath.startsWith("$it/") }
}

data class ItemQuery(
    val search: String? = null,
    val tags: List<String> = emptyList(),
    val creator: String? = null,
    val favoritesOnly: Boolean = false,
    /** Nur Tracks dieser Kategorie (direkt oder über einen zugeordneten Ordner). */
    val category: CategoryMembers? = null,
    /** Nur Ambiente: markierte Tracks oder Tracks in diesen Ordnern. */
    val ambientFolders: List<String>? = null,
    /** Hörbare Länge in Sekunden, ohne übersprungene Teile (jeweils inklusive). */
    val minDuration: Double? = null,
    val maxDuration: Double? = null,
    /** Nur Tracks ohne einen einzigen Trigger. */
    val untaggedOnly: Boolean = false,
    /** Nur Tracks, deren Trigger noch niemand bestätigt oder geändert hat. */
    val unratedOnly: Boolean = false,
    val sort: ItemSort = ItemSort.TITLE,
    val page: Int = 0,
    val pageSize: Int = 60,
)

/** Ordner eines relativen Pfads, "" für die oberste Ebene. */
fun folderOf(audioPath: String) = audioPath.substringBeforeLast('/', missingDelimiterValue = "")

/** So lange nach dem Hinzufügen tragen Tracks in App und Weboberfläche das Kennzeichen "Neu". */
val NEW_FOR = 5.days

class ItemStore(private val db: Database, private val now: () -> Long = System::currentTimeMillis) {

    /** Nummern gelöschter Tracks vergibt der Server nicht neu: die App legt Downloads und Bilder darunter ab. */
    suspend fun add(item: NewItem): Long = db.tx {
        val id = insert(
            """INSERT INTO items (id, title, creator, duration_seconds, audio_path, cover_path, description,
                                  source_url, source_key, added_at, is_ambient, is_rated)
               VALUES (1 + MAX((SELECT COALESCE(MAX(id), 0) FROM items), (SELECT COALESCE(MAX(id), 0) FROM last_item_id)),
                       ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            item.title, item.creator, item.durationSeconds, item.audioPath, item.coverPath, item.description,
            item.sourceUrl, item.sourceKey, now(), item.ambient, item.rated,
        )
        setLevels(id, item.levels)
        writeSkips(id, item.skips)
        id
    }

    suspend fun idByAudioPath(audioPath: String): Long? =
        db.tx { queryOne("SELECT id FROM items WHERE audio_path = ?", audioPath) { it.getLong(1) } }

    suspend fun audioPaths(): Set<String> =
        db.tx { query("SELECT audio_path FROM items") { it.getString(1) }.toSet() }

    suspend fun audioPathsById(): List<Pair<Long, String>> =
        db.tx { query("SELECT id, audio_path FROM items") { it.getLong(1) to it.getString(2) } }

    /** Zu jeder Adresse in [urls] der erste Track daraus. */
    suspend fun idsBySourceUrl(urls: List<String>): Map<String, Long> = if (urls.isEmpty()) emptyMap() else db.tx {
        query(
            "SELECT source_url, MIN(id) FROM items WHERE source_url IN (${urls.joinToString(",") { "?" }}) GROUP BY source_url",
            *urls.toTypedArray(),
        ) { it.getString(1) to it.getLong(2) }.toMap()
    }

    suspend fun idBySourceKey(sourceKey: String): Long? =
        db.tx { queryOne("SELECT id FROM items WHERE source_key = ?", sourceKey) { it.getLong(1) } }

    suspend fun record(id: Long): ItemRecord? = db.tx {
        queryOne("SELECT * FROM items WHERE id = ?", id) { it.toRecord() }?.let { it.copy(levels = levelsOf(it.id)) }
    }

    /** Liefert das Item nur, wenn der [viewer] es sehen darf. */
    suspend fun get(id: Long, viewer: Viewer): ItemDto? = db.tx {
        val where = mutableListOf("i.id = ?")
        val args = mutableListOf<Any?>(id)
        hiddenClause(viewer, where, args)
        queryOne("$SELECT_ITEM WHERE ${where.joinToString(" AND ")}", viewer.userId, *args.toTypedArray()) {
            it.toItem().copy(description = it.getString("description"))
        }?.withTags(this)
    }

    /** Dateien eines Items, sofern der [viewer] es sehen darf. */
    suspend fun files(id: Long, viewer: Viewer): ItemFiles? = db.tx {
        queryOne("SELECT audio_path, cover_path, c.avatar_path FROM items i $CREATOR_JOIN WHERE i.id = ?", id) {
            ItemFiles(it.getString("audio_path"), it.getString("cover_path") ?: it.getString("avatar_path"))
        }?.takeIf { viewer.canSee(it.audioPath) }
    }

    suspend fun list(viewer: Viewer, q: ItemQuery): ItemPage = db.tx {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        q.search?.takeIf { it.isNotBlank() }?.let {
            // Prozent- und Unterstrich sind hier Text, keine Platzhalter.
            val pattern = "%${it.replace(LIKE_SPECIAL, "\\\\$0")}%"
            where += "(i.title LIKE ? ESCAPE '\\' OR i.creator LIKE ? ESCAPE '\\')"
            args += pattern
            args += pattern
        }
        q.creator?.let {
            where += "i.creator = ? COLLATE NOCASE"
            args += it
        }
        q.tags.forEach {
            where += "EXISTS (SELECT 1 FROM item_tags t WHERE t.item_id = i.id AND t.tag = ?)"
            args += it
        }
        if (q.untaggedOnly) where += "NOT EXISTS (SELECT 1 FROM item_tags t WHERE t.item_id = i.id)"
        if (q.unratedOnly) where += "i.is_rated = 0"
        if (q.favoritesOnly) where += "f.item_id IS NOT NULL"
        q.category?.let { anyOf(where, args, it.itemIds, it.folders, extra = null) }
        q.ambientFolders?.let { anyOf(where, args, emptySet(), it, extra = "i.is_ambient = 1") }
        q.minDuration?.let {
            where += "i.duration_seconds - i.skipped_seconds >= ?"
            args += it
        }
        q.maxDuration?.let {
            where += "i.duration_seconds - i.skipped_seconds <= ?"
            args += it
        }
        hiddenClause(viewer, where, args)
        val whereSql = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        val order = when (q.sort) {
            ItemSort.TITLE -> "i.title COLLATE NOCASE, i.id"
            ItemSort.ADDED -> "i.added_at DESC, i.id DESC"
            ItemSort.RANDOM -> "RANDOM()"
        }
        val total = queryOne(
            "SELECT COUNT(*) FROM items i $FAVORITE_JOIN $whereSql", viewer.userId, *args.toTypedArray(),
        ) { it.getInt(1) }!!
        val items = query(
            "$SELECT_ITEM $whereSql ORDER BY $order LIMIT ? OFFSET ?",
            viewer.userId, *args.toTypedArray(), q.pageSize, q.page * q.pageSize,
        ) { it.toItem() }.map { it.withTags(this) }
        ItemPage(items, total, q.page, q.pageSize)
    }

    /** Alle für den [viewer] sichtbaren Items unterhalb von [folder] (rekursiv), für die Ordneransicht. */
    suspend fun inFolder(viewer: Viewer, folder: String): List<ItemDto> = db.tx {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        if (folder.isNotEmpty()) {
            where += "(i.audio_path >= ? AND i.audio_path < ?)"
            args += "$folder/"
            args += "${folder}0"
        }
        hiddenClause(viewer, where, args)
        val whereSql = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        query("$SELECT_ITEM $whereSql ORDER BY i.title COLLATE NOCASE, i.id", viewer.userId, *args.toTypedArray()) {
            it.toItem()
        }.map { it.withTags(this) }
    }

    suspend fun updateMetadata(
        id: Long,
        title: String?,
        creator: String?,
        levels: Map<String, Int>?,
        description: String? = null,
    ) = db.tx {
        title?.let { update("UPDATE items SET title = ? WHERE id = ?", it, id) }
        creator?.let { update("UPDATE items SET creator = ? WHERE id = ?", it.ifBlank { null }, id) }
        description?.let { update("UPDATE items SET description = ? WHERE id = ?", it.ifBlank { null }, id) }
        levels?.let { setLevels(id, it) }
    }

    /** Ändert einzelne Trigger in einem Schritt, damit gleichzeitige Änderungen sich nicht überschreiben. */
    suspend fun changeLevels(id: Long, changes: Map<String, Int>) = db.tx {
        val names = changes.keys.map { it.trim().lowercase() }.toSet()
        setLevels(id, levelsOf(id).filterKeys { it.lowercase() !in names } + changes)
    }

    suspend fun setDuration(id: Long, seconds: Double) =
        db.tx { update("UPDATE items SET duration_seconds = ? WHERE id = ?", seconds, id) }

    /** Änderungsdatum und Größe der Datei, zu der die Angaben gehören. */
    suspend fun setFileStamp(id: Long, stamp: String) =
        db.tx { update("UPDATE items SET file_stamp = ? WHERE id = ?", stamp, id) }

    suspend fun setSourceKey(id: Long, sourceKey: String) =
        db.tx { update("UPDATE items SET source_key = ? WHERE id = ?", sourceKey, id) }

    suspend fun setRated(id: Long, rated: Boolean) = db.tx { update("UPDATE items SET is_rated = ? WHERE id = ?", rated, id) }

    suspend fun setSkips(id: Long, skips: List<SkipDto>) = db.tx { writeSkips(id, skips) }

    /** Übersprungene Teile der sichtbaren Tracks aus [ids]; ohne Teile eine leere Liste. */
    suspend fun skips(viewer: Viewer, ids: List<Long>): Map<Long, List<SkipDto>> = if (ids.isEmpty()) emptyMap() else db.tx {
        val where = mutableListOf("i.id IN (${ids.joinToString { "?" }})")
        val args = ids.toMutableList<Any?>()
        hiddenClause(viewer, where, args)
        query("SELECT i.id, i.skips FROM items i WHERE ${where.joinToString(" AND ")}", *args.toTypedArray()) {
            it.getLong("id") to it.getSkips()
        }.toMap()
    }

    /** Setzt alles, was in der Metadaten-Datei steht, auf den Stand von [record] zurück. */
    suspend fun restore(record: ItemRecord) = db.tx {
        update(
            "UPDATE items SET title = ?, creator = ?, description = ?, is_ambient = ?, is_rated = ? WHERE id = ?",
            record.title, record.creator, record.description, record.ambient, record.rated, record.id,
        )
        setLevels(record.id, record.levels)
        writeSkips(record.id, record.skips)
    }

    suspend fun setPaths(id: Long, audioPath: String, coverPath: String?) = db.tx {
        update("UPDATE items SET audio_path = ?, cover_path = ? WHERE id = ?", audioPath, coverPath, id)
    }

    /**
     * Benennt einen Trigger in allen Tracks um (Groß/klein egal) und liefert die betroffenen IDs,
     * damit der Aufrufer die Metadaten-Dateien neu schreiben kann. Hat ein Track beide Namen,
     * gewinnt der höhere Wert.
     */
    suspend fun renameTag(old: String, new: String): List<Long> = db.tx {
        val affected = query("SELECT item_id, level FROM item_tags WHERE tag = ?", old) { it.getLong(1) to it.getInt(2) }
        affected.forEach { (itemId, level) ->
            val existing = queryOne("SELECT level FROM item_tags WHERE item_id = ? AND tag = ? AND tag <> ?", itemId, new, old) { it.getInt(1) }
            update("DELETE FROM item_tags WHERE item_id = ? AND tag = ?", itemId, old)
            update("DELETE FROM item_tags WHERE item_id = ? AND tag = ?", itemId, new)
            update("INSERT INTO item_tags (item_id, tag, level) VALUES (?, ?, ?)", itemId, new, maxOf(level, existing ?: 0))
        }
        affected.map { it.first }
    }

    /** Entfernt einen Trigger aus allen Tracks; liefert die betroffenen IDs. */
    suspend fun removeTag(name: String): List<Long> = db.tx {
        val affected = query("SELECT item_id FROM item_tags WHERE tag = ?", name) { it.getLong(1) }
        update("DELETE FROM item_tags WHERE tag = ?", name)
        affected
    }

    suspend fun setAmbient(id: Long, ambient: Boolean) =
        db.tx { update("UPDATE items SET is_ambient = ? WHERE id = ?", ambient, id) }

    /** Sichtbare Tracks in der Reihenfolge von [ids] (z.B. einer Playlist). */
    suspend fun byIds(viewer: Viewer, ids: List<Long>): List<ItemDto> {
        if (ids.isEmpty()) return emptyList()
        val found = db.tx {
            val where = mutableListOf("i.id IN (${ids.joinToString { "?" }})")
            val args = ids.toMutableList<Any?>()
            hiddenClause(viewer, where, args)
            query("$SELECT_ITEM WHERE ${where.joinToString(" AND ")}", viewer.userId, *args.toTypedArray()) { it.toItem() }
                .map { it.withTags(this) }
        }.associateBy { it.id }
        return ids.mapNotNull(found::get)
    }

    /** Creator der sichtbaren Tracks mit Anzahl, meiste zuerst. */
    /** [onlyMarked]: nur als Creator markierte (Übersicht der App); sonst alle Namen (Verwaltung, Filter). */
    suspend fun creators(viewer: Viewer, onlyMarked: Boolean = false): List<de.axelcypher.asmr.api.CreatorSummaryDto> = db.tx {
        val where = mutableListOf("i.creator IS NOT NULL")
        val args = mutableListOf<Any?>()
        hiddenClause(viewer, where, args)
        val having = if (onlyMarked) "HAVING MAX(COALESCE(c.is_creator, 0)) = 1" else ""
        query(
            """SELECT i.creator, COUNT(*) AS n, MAX(c.avatar_path) AS avatar, MAX(COALESCE(c.is_creator, 0)) AS marked
               FROM items i $CREATOR_JOIN WHERE ${where.joinToString(" AND ")}
               GROUP BY i.creator COLLATE NOCASE $having ORDER BY n DESC, i.creator""",
            *args.toTypedArray(),
        ) { de.axelcypher.asmr.api.CreatorSummaryDto(it.getString(1), it.getInt(2), it.getString(3) != null, it.getInt(4) == 1) }
    }

    /** "Einer von": Track-IDs, Ordner-Bereiche oder eine zusätzliche Bedingung. Leer heißt: nichts. */
    private fun anyOf(
        where: MutableList<String>,
        args: MutableList<Any?>,
        ids: Set<Long>,
        folders: List<String>,
        extra: String?,
    ) {
        val parts = mutableListOf<String>()
        if (ids.isNotEmpty()) {
            parts += "i.id IN (${ids.joinToString { "?" }})"
            args.addAll(ids)
        }
        folders.forEach {
            val (from, to) = folderRange(it)
            parts += "(i.audio_path >= ? AND i.audio_path < ?)"
            args += from
            args += to
        }
        extra?.let { parts += it }
        where += if (parts.isEmpty()) "0" else parts.joinToString(" OR ", "(", ")")
    }

    suspend fun setCover(id: Long, coverPath: String?) =
        db.tx { update("UPDATE items SET cover_path = ? WHERE id = ?", coverPath, id) }

    /** Löscht den Eintrag und gibt die Dateien zurück, die der Aufrufer entfernen soll. */
    suspend fun delete(id: Long): ItemFiles? = db.tx {
        val files = queryOne("SELECT audio_path, cover_path FROM items WHERE id = ?", id) {
            ItemFiles(it.getString("audio_path"), it.getString("cover_path"))
        }
        if (files != null) update("UPDATE last_item_id SET id = MAX(id, ?)", id)
        update("DELETE FROM items WHERE id = ?", id)
        files
    }

    suspend fun setFavorite(userId: Long, itemId: Long, favorite: Boolean) = db.tx {
        if (favorite) {
            update("INSERT OR IGNORE INTO favorites (user_id, item_id, created_at) VALUES (?, ?, ?)", userId, itemId, now())
        } else {
            update("DELETE FROM favorites WHERE user_id = ? AND item_id = ?", userId, itemId)
        }
    }

    suspend fun tags(viewer: Viewer): List<TagDto> = db.tx {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        hiddenClause(viewer, where, args)
        val whereSql = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        query(
            """SELECT t.tag, COUNT(*) AS n FROM item_tags t JOIN items i ON i.id = t.item_id $whereSql
               GROUP BY t.tag COLLATE NOCASE ORDER BY n DESC, t.tag""",
            *args.toTypedArray(),
        ) { TagDto(it.getString("tag"), it.getInt("n")) }
    }

    /** Pfad-Bereich statt LIKE: nichts zu escapen, und '0' folgt in ASCII direkt auf '/'. */
    private fun hiddenClause(viewer: Viewer, where: MutableList<String>, args: MutableList<Any?>) {
        viewer.hiddenFolders.forEach {
            where += "NOT (i.audio_path >= ? AND i.audio_path < ?)"
            args += "$it/"
            args += "${it}0"
        }
    }

    private fun Connection.setLevels(itemId: Long, levels: Map<String, Int>) {
        update("DELETE FROM item_tags WHERE item_id = ?", itemId)
        normalizeLevels(levels).forEach { (tag, level) ->
            update("INSERT INTO item_tags (item_id, tag, level) VALUES (?, ?, ?)", itemId, tag, level)
        }
    }

    private fun Connection.writeSkips(itemId: Long, skips: List<SkipDto>) {
        val duration = queryOne("SELECT duration_seconds FROM items WHERE id = ?", itemId) { it.getDoubleOrNull("duration_seconds") }
        val clean = normalizeSkips(skips, duration)
        update(
            "UPDATE items SET skips = ?, skipped_seconds = ? WHERE id = ?",
            ApiJson.encodeToString(SKIPS, clean), clean.sumOf { it.endSeconds - it.startSeconds }, itemId,
        )
    }

    private fun ResultSet.getSkips(): List<SkipDto> = ApiJson.decodeFromString(SKIPS, getString("skips"))

    /** Stärkste zuerst, bei Gleichstand alphabetisch. */
    private fun Connection.levelsOf(itemId: Long): Map<String, Int> =
        query("SELECT tag, level FROM item_tags WHERE item_id = ? ORDER BY level DESC, tag", itemId) {
            it.getString(1) to it.getInt(2)
        }.toMap()

    private fun ItemDto.withTags(connection: Connection): ItemDto {
        val levels = connection.levelsOf(id)
        return copy(tags = levels.keys.toList(), levels = levels)
    }

    private fun ResultSet.toItem(): ItemDto {
        val audioPath = getString("audio_path")
        val coverPath = getString("cover_path")
        return ItemDto(
            id = getLong("id"),
            title = getString("title"),
            creator = getString("creator"),
            durationSeconds = getDoubleOrNull("duration_seconds"),
            tags = emptyList(),
            hasCover = coverPath != null || getString("avatar_path") != null,
            isFavorite = getLongOrNull("fav_item") != null,
            sourceUrl = getString("source_url"),
            addedAt = getLong("added_at"),
            folder = folderOf(audioPath),
            isAmbient = getInt("is_ambient") == 1,
            isRated = getInt("is_rated") == 1,
            isVideo = isVideo(audioPath),
            hasOwnCover = coverPath != null && coverPath.substringBeforeLast('.') == audioPath.substringBeforeLast('.'),
            skips = getSkips(),
            newUntil = getLong("added_at") + NEW_FOR.inWholeMilliseconds,
        )
    }

    private fun ResultSet.toRecord() = ItemRecord(
        id = getLong("id"),
        title = getString("title"),
        creator = getString("creator"),
        audioPath = getString("audio_path"),
        coverPath = getString("cover_path"),
        levels = emptyMap(),
        sourceUrl = getString("source_url"),
        ambient = getInt("is_ambient") == 1,
        description = getString("description"),
        rated = getInt("is_rated") == 1,
        durationSeconds = getDoubleOrNull("duration_seconds"),
        skips = getSkips(),
        fileStamp = getString("file_stamp"),
    )

    private companion object {
        val SKIPS = ListSerializer(SkipDto.serializer())
        val LIKE_SPECIAL = Regex("[%_\\\\]")
        const val CREATOR_JOIN = "LEFT JOIN creators c ON c.name = i.creator"

        /** Der erste Parameter ist immer die Benutzer-ID für den Favoriten-Join. */
        const val FAVORITE_JOIN = "LEFT JOIN favorites f ON f.item_id = i.id AND f.user_id = ?"
        const val SELECT_ITEM =
            "SELECT i.*, f.item_id AS fav_item, c.avatar_path FROM items i $FAVORITE_JOIN $CREATOR_JOIN"
    }
}

/** Trimmt Namen, entfernt Doppelte (Groß/klein egal) und alles mit Stärke 0; begrenzt auf 1..10. */
fun normalizeLevels(levels: Map<String, Int>): Map<String, Int> =
    levels.entries
        .map { it.key.trim() to it.value.coerceIn(0, de.axelcypher.asmr.api.MAX_TRIGGER_LEVEL) }
        .filter { (tag, level) -> tag.isNotEmpty() && level > 0 }
        .distinctBy { it.first.lowercase() }
        .toMap()
