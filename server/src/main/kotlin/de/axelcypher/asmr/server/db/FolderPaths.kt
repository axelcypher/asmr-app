package de.axelcypher.asmr.server.db

/** Speichert Ordnerpfade und zieht sie nach, wenn ein Ordner auf dem NAS umbenannt wird. */
interface FolderPathOwner {
    /** Ersetzt [from] (und alles darunter) durch [to]. */
    suspend fun renameFolder(from: String, to: String)

    /**
     * Dateien liegen auf dem NAS woanders ([moves]: alter und neuer Pfad). Läuft, bevor die Bibliothek die
     * neuen Pfade zeigt. [stayed] sind die bekannten Dateien, die noch an ihrem Platz liegen.
     */
    suspend fun filesMoved(moves: List<Pair<String, String>>, stayed: Set<String>) = Unit
}

/** Neuer Pfad, falls [path] gleich [from] ist oder darunter liegt, sonst null. */
fun renamedPath(path: String, from: String, to: String): String? = when {
    path == from -> to
    path.startsWith("$from/") -> to + path.removePrefix(from)
    else -> null
}

/** Pfad-Bereich für SQL: `audio_path >= 'Ordner/' AND audio_path < 'Ordner0'` (siehe ItemStore). */
fun folderRange(folder: String) = "$folder/" to "${folder}0"

/** Die Ordner eines Dateipfads: `A/B/t.mp3` -> `[A, B]`. */
internal fun folders(path: String): List<String> = path.split('/').dropLast(1)

/** Wie viele Ordner am Ende übereinstimmen. */
internal fun commonEnd(a: List<String>, b: List<String>): Int =
    a.asReversed().zip(b.asReversed()).takeWhile { (x, y) -> x == y }.size
