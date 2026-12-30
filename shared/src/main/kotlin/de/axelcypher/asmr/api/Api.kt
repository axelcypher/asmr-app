package de.axelcypher.asmr.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** JSON-Einstellungen, die App und Server gleich verwenden. */
val ApiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** Redirect-URI, unter der die App das Ergebnis des SSO-Logins entgegennimmt. */
const val APP_SSO_REDIRECT = "de.axelcypher.asmr://sso"

// --- Auth ---------------------------------------------------------------------------------------

@Serializable
data class AuthConfigDto(
    val passwordLogin: Boolean,
    val sso: SsoConfigDto?,
)

@Serializable
data class SsoConfigDto(val providerName: String)

@Serializable
data class LoginRequest(val username: String, val password: String)

/** Tauscht den Einmal-Code aus dem SSO-Redirect gegen ein Session-Token (PKCE zwischen App und Server). */
@Serializable
data class SsoExchangeRequest(val code: String, val codeVerifier: String)

@Serializable
data class LoginResponse(val token: String, val user: UserDto)

@Serializable
data class UserDto(
    val id: Long,
    val username: String,
    val displayName: String?,
    val isAdmin: Boolean,
    val hasPassword: Boolean,
    /** SSO-Gruppen vom letzten Login. */
    val groups: List<String> = emptyList(),
    /** Geteilte Playlists eines Kurators erscheinen bei allen, gekennzeichnet als kuratiert. */
    val isCurator: Boolean = false,
    /** Playlists, die nur der Besitzer sieht; nur in Antworten der Benutzerverwaltung gefüllt. */
    val privatePlaylists: Int = 0,
)

@Serializable
data class CreateUserRequest(val username: String, val password: String, val isAdmin: Boolean = false)

@Serializable
data class ChangePasswordRequest(val currentPassword: String? = null, val newPassword: String)

// --- Bibliothek ---------------------------------------------------------------------------------

@Serializable
data class ItemDto(
    val id: Long,
    val title: String,
    val creator: String?,
    val durationSeconds: Double?,
    /** Trigger mit Stärke > 0, stärkste zuerst. */
    val tags: List<String>,
    val hasCover: Boolean,
    val isFavorite: Boolean,
    val sourceUrl: String?,
    val addedAt: Long,
    /** Ordner relativ zum Medienordner, "" für die oberste Ebene. */
    val folder: String = "",
    /** Bewertungsmatrix: Trigger -> Stärke 1..10 (nur Einträge > 0). */
    val levels: Map<String, Int> = emptyMap(),
    /** Als Ambiente markiert (direkt oder über den Ordner). */
    val isAmbient: Boolean = false,
    /** Beschreibung des Inhalts; nur beim Abruf eines einzelnen Tracks gefüllt, nicht in Listen. */
    val description: String? = null,
    /** Jemand hat die Trigger bestätigt oder geändert; sonst stammen sie nur aus der Erkennung. */
    val isRated: Boolean = false,
    val isVideo: Boolean = false,
    /** Das Cover gehört nur diesem Track; sonst stammt es von Ordner, Vorschaubild oder Creator. */
    val hasOwnCover: Boolean = false,
    /** Teile, die der Player überspringt; [durationSeconds] bleibt die Länge der Datei, siehe [playedSeconds]. */
    val skips: List<SkipDto> = emptyList(),
    /** Bis zu diesem Zeitpunkt gilt der Track als neu; wie lange, legt der Server fest. */
    val newUntil: Long? = null,
)

/** Ist der Track zum Zeitpunkt [now] noch neu in der Bibliothek? */
fun ItemDto.isNew(now: Long = System.currentTimeMillis()): Boolean = newUntil.let { it != null && now < it }

@Serializable
data class ItemPage(val items: List<ItemDto>, val total: Int, val page: Int, val pageSize: Int)

@Serializable
enum class ItemSort { TITLE, ADDED, RANDOM }

/** Nur gesetzte Felder werden geändert; [folder] verschiebt die Datei auf dem NAS. */
@Serializable
data class UpdateItemRequest(
    val title: String? = null,
    val creator: String? = null,
    /** Ersetzt die komplette Matrix; Stärke 0 entfernt einen Trigger. */
    val levels: Map<String, Int>? = null,
    val folder: String? = null,
    /** Leer entfernt die Beschreibung. */
    val description: String? = null,
    /** Ändert nur diese Trigger, die übrigen bleiben; Stärke 0 entfernt einen Trigger. */
    val levelChanges: Map<String, Int>? = null,
    /** Ersetzt alle übersprungenen Teile; leer spielt wieder den ganzen Track. */
    val skips: List<SkipDto>? = null,
)

@Serializable
data class TagDto(val name: String, val count: Int)

// --- Import -------------------------------------------------------------------------------------

@Serializable
data class ImportRequest(val url: String)

@Serializable
enum class ImportStatus { QUEUED, RUNNING, DONE, FAILED }

@Serializable
data class ImportJobDto(
    val id: Long,
    val url: String,
    val status: ImportStatus,
    /** Der (erste) importierte Track; ein Beitrag mit mehreren Clips legt mehrere an. */
    val itemId: Long?,
    /** Grund bei [ImportStatus.FAILED]; bei [ImportStatus.DONE] ein Hinweis, wenn Clips des Beitrags fehlen. */
    val error: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** Seiten, bei denen sich der Server mit dem eigenen Konto anmelden kann, um Abo-Inhalte zu importieren. */
@Serializable
enum class SourceProvider { PATREON, FANSLY }

/** Stand einer Anmeldung. Die Sitzung selbst gibt der Server nie heraus. */
@Serializable
data class SourceAccountDto(
    val provider: SourceProvider,
    val connected: Boolean,
    /** Name des Kontos, wenn die Seite ihn genannt hat. */
    val account: String? = null,
    val connectedAt: Long? = null,
    /** Die Seite hat die Sitzung zuletzt abgelehnt: neu verbinden. */
    val expired: Boolean = false,
    /** Falsch, solange die Seite die Sitzung weder bestätigt noch einen Import damit erlaubt hat. */
    val verified: Boolean = false,
)

/** [session]: bei Patreon das Cookie `session_id`, bei Fansly der Header `authorization`. */
@Serializable
data class ConnectSourceRequest(val session: String)

/** Beitrag eines abonnierten Creators mit Audio oder Video. */
@Serializable
data class SubscriptionPostDto(
    val provider: SourceProvider,
    val id: String,
    /** Adresse für den Import. */
    val url: String,
    val title: String,
    val creator: String? = null,
    val creatorId: String? = null,
    val creatorImageUrl: String? = null,
    val publishedAt: Long? = null,
    /** Länge der Clips zusammen, soweit die Seite sie nennt. */
    val durationSeconds: Double? = null,
    /** Zahl der Clips; fehlt, wenn die Seite sie nicht nennt. Ob ein Video Ton hat, zeigt erst der Import. */
    val clips: Int? = null,
    /** So viele davon gibt das Konto nicht frei. */
    val lockedClips: Int = 0,
    /** Das Konto darf keinen der Clips sehen. */
    val locked: Boolean = false,
    /** Vorschaubild direkt von der Seite. */
    val imageUrl: String? = null,
    /** Ein Track daraus, wenn der Beitrag schon importiert ist. */
    val itemId: Long? = null,
    /** Der letzte Import dieses Beitrags und sein Stand. */
    val importId: Long? = null,
    val importStatus: ImportStatus? = null,
    val importNote: String? = null,
)

/** Ein Stück der Liste; mit [nextCursor] geht es weiter, ohne ist sie zu Ende. */
@Serializable
data class SubscriptionPageDto(
    val posts: List<SubscriptionPostDto>,
    val nextCursor: String? = null,
    /** So viele Beiträge ohne Audio und Video sind weggelassen. */
    val hidden: Int = 0,
    /** Bis zu diesem Zeitpunkt reicht das Stück zurück, auch wenn dort nur weggelassene Beiträge stehen. */
    val reachesTo: Long? = null,
    /** Warum das Laden mittendrin aufhörte; [posts] und [nextCursor] gelten trotzdem. */
    val problem: String? = null,
)

// --- Upload und Links (Agenten) -----------------------------------------------------------------

/** Angaben zu einem hochgeladenen Clip; ohne [folder] landet er im Ordner des Creators bzw. "Uploads". */
@Serializable
data class UploadRequest(
    val fileName: String,
    val title: String? = null,
    val creator: String? = null,
    val folder: String? = null,
    val description: String? = null,
    val sourceUrl: String? = null,
    val levels: Map<String, Int>? = null,
)

/** Zeitlich begrenzter Link, der ohne Anmeldung funktioniert. */
@Serializable
data class LinkDto(val url: String, val expiresAt: Long)

/** Zwischenstand eines Uploads in Teilen: so viele Bytes sind angekommen. */
@Serializable
data class UploadProgressDto(val receivedBytes: Long)

/** Link auf den Track; mit [startSeconds] oder [durationSeconds] auf einen MP3-Ausschnitt statt auf die Originaldatei. */
@Serializable
data class MediaLinkRequest(
    val startSeconds: Double? = null,
    val durationSeconds: Double? = null,
    /** Wie im Player: ohne die übersprungenen Teile. */
    val applySkips: Boolean = false,
)

// --- Fehler -------------------------------------------------------------------------------------

@Serializable
data class ErrorDto(val error: String)

// --- Ordner und Zugriff -------------------------------------------------------------------------

@Serializable
data class FolderDto(
    /** Relativ zum Medienordner, z.B. "Gibi ASMR/Roleplays". */
    val path: String,
    val name: String,
    /** Sichtbare Items in diesem Ordner und allen Unterordnern. */
    val itemCount: Int,
    val hasCover: Boolean,
    /** Für Admins: Ordner hat eine Zugriffsbeschränkung. */
    val restricted: Boolean = false,
    /** Ordner ist als Ambiente markiert. */
    val isAmbient: Boolean = false,
)

@Serializable
data class FolderListing(val path: String, val folders: List<FolderDto>, val items: List<ItemDto>)

@Serializable
data class CreateFolderRequest(val path: String)

/** Ein eingeschränkter Ordner (samt Unterordnern) ist nur für diese Gruppen und Benutzer sichtbar. */
@Serializable
data class FolderAccessDto(val path: String, val groups: List<String> = emptyList(), val userIds: List<Long> = emptyList())

/** Alles, was der Admin-Dialog für Zugriffsrechte braucht. */
@Serializable
data class AccessOverviewDto(
    val rules: List<FolderAccessDto>,
    /** Bekannte SSO-Gruppen aller Benutzer. */
    val groups: List<String>,
    val users: List<UserDto>,
    val ssoEnabled: Boolean,
)

// --- Creator ------------------------------------------------------------------------------------

@Serializable
data class CreatorLinkDto(val url: String, val label: String)

@Serializable
data class CreatorDto(
    val name: String,
    val links: List<CreatorLinkDto>,
    val hasAvatar: Boolean,
    /** Als Creator markiert: erscheint in der Creator-Reihe der Übersicht. */
    val isCreator: Boolean = false,
)

@Serializable
data class UpdateCreatorRequest(val links: List<String>)

// --- Übersicht ----------------------------------------------------------------------------------

@Serializable
data class CreatorSummaryDto(val name: String, val itemCount: Int, val hasAvatar: Boolean, val isCreator: Boolean = false)

/** Frei definierte Kategorie; [icon] ist ein Schlüssel aus [CATEGORY_ICONS], [color] ein Hex-Wert. */
@Serializable
data class CategoryDto(
    val id: Long,
    val name: String,
    val icon: String,
    val color: String,
    val itemCount: Int = 0,
    /** Ambiente-Kategorie: erscheint in der Ambiente-Reihe, ihre Sounds werden zur zweiten Spur. */
    val isAmbient: Boolean = false,
    /** Gesetzt, wenn die Kategorie ein eigenes Bild hat; ändert sich mit jedem neuen Bild (Cache). */
    val imageVersion: String? = null,
    /** Ersatzbild ohne eigenes Bild: Cover des ersten Tracks darin (nur Ambiente). */
    val coverItemId: Long? = null,
)

@Serializable
data class CategoryRequest(val name: String, val icon: String, val color: String, val isAmbient: Boolean = false)

/** Zugeordnete Ordner einer Kategorie (für den Admin-Dialog). */
@Serializable
data class CategoryDetailDto(val category: CategoryDto, val folders: List<String>, val itemIds: List<Long>)

@Serializable
data class PlaylistDto(
    val id: Long,
    val name: String,
    val ownerName: String,
    val isMine: Boolean,
    val shared: Boolean,
    val itemCount: Int,
    /** Cover des ersten Tracks, falls vorhanden. */
    val coverItemId: Long?,
    /** Geteilte Playlist eines Kurators. */
    val isCurated: Boolean = false,
    /** Nur für bestimmte Gruppen und Benutzer sichtbar; erfahren nur Besitzer und Admins. */
    val restricted: Boolean = false,
    /** Wer eine eingeschränkte Playlist sieht; nur für Admins. */
    val access: PlaylistAccessDto? = null,
)

/** Eine eingeschränkte Playlist sehen nur diese Gruppen und Benutzer, dazu ihr Besitzer und Admins. */
@Serializable
data class PlaylistAccessDto(val groups: List<String> = emptyList(), val userIds: List<Long> = emptyList())

@Serializable
data class PlaylistDetailDto(val playlist: PlaylistDto, val items: List<ItemDto>)

/** Beim Anlegen ohne [shared] sind Playlists von Kuratoren geteilt, alle anderen privat. */
@Serializable
data class PlaylistRequest(val name: String? = null, val shared: Boolean? = null)

@Serializable
data class HomeDto(
    val creators: List<CreatorSummaryDto>,
    val favorites: List<ItemDto>,
    val playlists: List<PlaylistDto>,
    /** Veraltet (einzelne Ambient-Tracks), nur für ältere App-Versionen. */
    val ambient: List<ItemDto>,
    val categories: List<CategoryDto>,
    /** Ambiente-Kategorien, als Kacheln in der Ambiente-Reihe. */
    val ambientCategories: List<CategoryDto> = emptyList(),
    /** Steigt, sobald sich ein Cover oder Profilbild ändert; gehört an deren URL. 0 bei älteren Servern. */
    val imageVersion: Long = 0,
)

/** Icons, aus denen der Admin für Kategorien wählt (Pfade liegen in der App). */
val CATEGORY_ICONS = listOf(
    "headphones", "music", "mic", "ear", "speaker", "equalizer", "bars", "sine", "pulse", "ripple",
    "leaf", "tree", "water", "cloud", "fire", "bolt", "sun", "moon",
    "star", "heart", "smile", "meditation", "bed", "home", "coffee", "book", "brush",
)

/** Gedämpfte Farben passend zum Nachtdesign. */
val CATEGORY_COLORS = listOf(
    // Gedeckt (ursprüngliche Auswahl)
    "#2F4A48", "#3B5A4C", "#3E4650", "#5A5636", "#4A3B5A", "#5A3B42", "#36485A", "#4F4A40",
    // Kräftiger, aber dunkel genug für weiße Schrift
    "#1F5F5B", "#2E6B3F", "#56702A", "#7A6420", "#8A5A1E", "#8C3F2B", "#8A2F45", "#7A2F6B",
    "#5B3A8C", "#3A4A9A", "#1F5A8A", "#1C6E7A", "#4A5560", "#6B4E3A", "#3A3A3A", "#24303F",
)

/** Admin ändert ein Konto; nur gesetzte Felder werden geändert. */
@Serializable
data class UpdateUserRequest(
    val isAdmin: Boolean? = null,
    val password: String? = null,
    val isCurator: Boolean? = null,
    /** Nur zusammen mit [isCurator]: true teilt alle Playlists des Kontos, false macht alle privat, null lässt sie. */
    val sharePlaylists: Boolean? = null,
)

@Serializable
data class TriggerGroupDto(val name: String, val triggers: List<String>)

/** Auswahllisten für die Weboberfläche. */
@Serializable
data class CatalogDto(val triggers: List<TriggerGroupDto>, val categoryIcons: List<String>, val categoryColors: List<String>)

@Serializable
data class OrderRequest(val ids: List<Long>)

// --- Bewertungsmatrix verwalten (Admin) ---------------------------------------------------------

@Serializable
data class TriggerEntryDto(val id: Long, val name: String, val groupId: Long, val usage: Int)

@Serializable
data class TriggerGroupAdminDto(val id: Long, val name: String, val triggers: List<TriggerEntryDto>)

@Serializable
data class NameRequest(val name: String)

/** Regler anlegen oder ändern; [groupId] verschiebt in eine andere Gruppe. */
@Serializable
data class TriggerRequest(val name: String? = null, val groupId: Long? = null)
