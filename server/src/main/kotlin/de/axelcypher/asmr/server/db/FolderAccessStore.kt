package de.axelcypher.asmr.server.db

import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.FolderAccessDto
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Zugriffsregeln pro Ordner. Ein Ordner mit Regel ist samt Unterordnern nur für die genannten
 * SSO-Gruppen und Benutzer sichtbar; ohne Regel sehen ihn alle. Admins sehen immer alles.
 * Verschachtelte Regeln gelten zusätzlich: wer den Elternordner nicht sieht, sieht auch keinen Unterordner.
 */
class FolderAccessStore(private val db: Database) : FolderPathOwner {

    override suspend fun renameFolder(from: String, to: String) {
        for (rule in rules()) {
            val newPath = renamedPath(rule.path, from, to) ?: continue
            remove(rule.path)
            set(rule.copy(path = newPath))
        }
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

    /** SQLite vergibt freie IDs neu: ein späterer Benutzer darf die Rechte des gelöschten nicht erben. */
    suspend fun removeUser(userId: Long) = rules().filter { userId in it.userIds }
        .forEach { set(it.copy(userIds = it.userIds - userId)) }

    /** Ordnerpfade, die [user] nicht sehen darf. */
    suspend fun hiddenFor(user: UserRecord): List<String> =
        if (user.isAdmin) emptyList() else rules().filterNot { user.isAllowed(it.groups, it.userIds) }.map { it.path }

    suspend fun viewer(user: UserRecord) = Viewer(user.id, hiddenFor(user))

}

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
