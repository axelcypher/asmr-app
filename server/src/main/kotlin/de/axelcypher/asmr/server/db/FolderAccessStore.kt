package de.axelcypher.asmr.server.db

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.FolderAccessDto
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import java.sql.Connection

/**
 * Zugriffsregeln pro Ordner. Ein Ordner mit Regel ist samt Unterordnern nur für die genannten
 * SSO-Gruppen und Benutzer sichtbar; ohne Regel sehen ihn alle. Admins sehen immer alles.
 * Verschachtelte Regeln gelten zusätzlich: wer den Elternordner nicht sieht, sieht auch keinen Unterordner.
 */
class FolderAccessStore(private val db: Database) : FolderPathOwner {
    private val log = LoggerFactory.getLogger(FolderAccessStore::class.java)

    override suspend fun renameFolder(from: String, to: String) {
        val rules = rules()
        for (rule in rules) {
            val newPath = renamedPath(rule.path, from, to) ?: continue
            // Eine eigene Regel des Zielordners bleibt, sonst öffnete ihn die des alten für andere.
            if (rules.none { it.path == newPath }) set(rule.copy(path = newPath))
            remove(rule.path)
        }
    }

    /**
     * Sperrt jeden Ordner, in den der Inhalt eines gesperrten gewandert ist, wenn dort nichts zurückblieb:
     * lieber einer zu viel als ein Track, den plötzlich alle sehen. Vorhandene Regeln bleiben.
     */
    override suspend fun filesMoved(moves: List<Pair<String, String>>, stayed: Set<String>) {
        val rules = rules()
        val added = mutableMapOf<String, FolderAccessDto>()
        for (rule in rules) {
            val inside = "${rule.path}/"
            if (stayed.any { it.startsWith(inside) }) continue
            val left = moves.filter { (old, new) -> old.startsWith(inside) && !new.startsWith(inside) }
            for (target in left.map { (old, new) -> movedFolder(old.removePrefix(inside), new) }.distinct()) {
                if (target == null) {
                    log.warn("Tracks aus dem gesperrten Ordner {} liegen jetzt ohne Ordner im Medienordner und sind für alle sichtbar", rule.path)
                } else if (rules.none { it.path == target }) {
                    // Kommen zwei gesperrte Ordner zusammen, sieht den neuen nur, wer beide sehen durfte.
                    added.merge(target, rule.copy(path = target)) { a, b ->
                        a.copy(groups = a.groups.intersect(b.groups.toSet()).toList(), userIds = a.userIds.intersect(b.userIds.toSet()).toList())
                    }
                    log.warn("Ordner {} übernimmt die Sperre von {}", target, rule.path)
                }
            }
        }
        added.values.forEach { set(it) }
    }

    /** Wohin ein Ordner gewandert ist, wenn seine Datei [inside] jetzt unter [new] liegt; null ohne Ordner. */
    private fun movedFolder(inside: String, new: String): String? {
        val target = folders(new).ifEmpty { return null }
        return target.dropLast(commonEnd(folders(inside), target).coerceAtMost(target.size - 1)).joinToString("/")
    }

    suspend fun rules(): List<FolderAccessDto> = db.tx {
        query("SELECT * FROM folder_access ORDER BY path") {
            FolderAccessDto(
                path = it.getString("path"),
                groups = decodeGroups(it.getString("groups")),
                userIds = decodeUserIds(it.getString("user_ids")),
            )
        }
    }

    suspend fun set(rule: FolderAccessDto) = db.tx {
        update(
            "INSERT OR REPLACE INTO folder_access (path, groups, user_ids) VALUES (?, ?, ?)",
            rule.path,
            encodeGroups(rule.groups),
            encodeUserIds(rule.userIds),
        )
    }

    suspend fun remove(path: String) = db.tx { update("DELETE FROM folder_access WHERE path = ?", path) }

    /** Ordnerpfade, die [user] nicht sehen darf. */
    suspend fun hiddenFor(user: UserRecord): List<String> =
        if (user.isAdmin) emptyList() else rules().filterNot { user.isAllowed(it.groups, it.userIds) }.map { it.path }

    suspend fun viewer(user: UserRecord) = Viewer(user.id, hiddenFor(user))
}

internal fun Connection.removeFromFolderAccess(userId: Long) =
    query("SELECT path, user_ids FROM folder_access") { it.getString(1) to decodeUserIds(it.getString(2)) }
        .filter { (_, ids) -> userId in ids }
        .forEach { (path, ids) -> update("UPDATE folder_access SET user_ids = ? WHERE path = ?", encodeUserIds(ids - userId), path) }

/** Freigabe über eine SSO-Gruppe (Groß/klein egal) oder direkt; Admins behandelt der Aufrufer. */
internal fun UserRecord.isAllowed(ruleGroups: List<String>, ruleUserIds: List<Long>) =
    id in ruleUserIds || ruleGroups.any { group -> groups.any { it.equals(group, ignoreCase = true) } }

internal fun encodeGroups(groups: List<String>) =
    ApiJson.encodeToString(STRINGS, groups.map(String::trim).filter(String::isNotEmpty).distinctBy(String::lowercase))

internal fun encodeUserIds(ids: List<Long>) = ApiJson.encodeToString(LONGS, ids.distinct())
internal fun decodeGroups(json: String) = ApiJson.decodeFromString(STRINGS, json)
internal fun decodeUserIds(json: String) = ApiJson.decodeFromString(LONGS, json)

private val STRINGS = ListSerializer(String.serializer())
private val LONGS = ListSerializer(Long.serializer())
