package de.axelcypher.asmr.server.mcp

import de.axelcypher.asmr.api.AccessOverviewDto
import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.CatalogDto
import de.axelcypher.asmr.api.CategoryDetailDto
import de.axelcypher.asmr.api.CategoryDto
import de.axelcypher.asmr.api.CategoryRequest
import de.axelcypher.asmr.api.ErrorDto
import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.api.ImportJobDto
import de.axelcypher.asmr.api.ImportRequest
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.ItemPage
import de.axelcypher.asmr.api.LinkDto
import de.axelcypher.asmr.api.MediaLinkRequest
import de.axelcypher.asmr.api.NameRequest
import de.axelcypher.asmr.api.OrderRequest
import de.axelcypher.asmr.api.PlaylistAccessDto
import de.axelcypher.asmr.api.PlaylistRequest
import de.axelcypher.asmr.api.SubscriptionPageDto
import de.axelcypher.asmr.api.TriggerRequest
import de.axelcypher.asmr.api.UpdateCreatorRequest
import de.axelcypher.asmr.api.UpdateItemRequest
import de.axelcypher.asmr.api.UpdateUserRequest
import de.axelcypher.asmr.api.UploadRequest
import de.axelcypher.asmr.api.UserDto
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.mcp.Effect.DESTRUCTIVE
import de.axelcypher.asmr.server.mcp.Effect.READ
import de.axelcypher.asmr.server.mcp.Effect.WRITE
import de.axelcypher.asmr.server.routes.cleanFolder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.putJsonArray
import java.util.Base64

private const val DEFAULT_LISTEN_SECONDS = 180.0

/** 600 s sind rund 7 MB MP3 bzw. 10 MB Base64; mehr nehmen viele Clients in einer Antwort nicht an. */
private const val MAX_LISTEN_SECONDS = 600.0
private const val MAX_FRAMES = 8
private const val MAX_IDS = 200
private const val MAX_CHAT_FILE_BYTES = 100L * 1024 * 1024
private const val MAX_IMAGE_BYTES = 15L * 1024 * 1024

/**
 * Alle Tools. Jedes ruft die REST-API dieses Servers mit dem Token des Aufrufers auf: so gelten
 * dieselben Rechte und Prüfungen wie in der Weboberfläche, und die beiden laufen nicht auseinander.
 * Neue Funktionen der Weboberfläche bekommen hier ein Tool.
 */
class McpTools(private val services: Services) {

    val all: List<Tool> = tracks() + media() + imports() + folders() + categories() + matrix() + creators() + playlists() + users()

    // --- Tracks ---------------------------------------------------------------------------------

    private fun tracks() = listOf(
        Tool(
            "list_items", "Tracks suchen und filtern, seitenweise. Ohne Filter alle. hasOwnCover false: Der Track hat kein eigenes Cover, hasCover zählt auch Bilder von Ordner, Video und Creator.", READ,
            listOf(
                text("search", "Text in Titel oder Creator"),
                textList("tags", "Nur Tracks mit allen diesen Triggern"),
                text("creator", "Genauer Name des Creators"),
                integer("categoryId", "Nur Tracks dieser Kategorie"),
                flag("favorites", "Nur Favoriten des eigenen Kontos"),
                flag("ambient", "Nur Ambiente"),
                flag("untagged", "Nur Tracks ohne Trigger"),
                flag("unrated", "Nur Tracks, deren Trigger noch niemand bestätigt hat. Bewertete fallen heraus, daher immer Seite 0 abrufen"),
                number("minDuration", "Mindestlänge in Sekunden, ohne übersprungene Teile"),
                number("maxDuration", "Höchstlänge in Sekunden, ohne übersprungene Teile"),
                text("sort", "Reihenfolge, Standard TITLE; ADDED zeigt die neuesten zuerst", values = listOf("TITLE", "ADDED", "RANDOM")),
                integer("page", "Seite ab 0"),
                integer("pageSize", "Einträge je Seite, 1 bis 200, Standard 60"),
            ),
        ) { a, caller ->
            val query = buildList {
                a.string("search")?.let { add("q" to it) }
                a.strings("tags")?.forEach { add("tag" to it) }
                a.string("creator")?.let { add("creator" to it) }
                a.long("categoryId")?.let { add("category" to it) }
                a.boolean("favorites")?.let { add("favorites" to it) }
                a.boolean("ambient")?.let { add("ambient" to it) }
                a.boolean("untagged")?.let { add("untagged" to it) }
                a.boolean("unrated")?.let { add("unrated" to it) }
                a.double("minDuration")?.let { add("minDuration" to it) }
                a.double("maxDuration")?.let { add("maxDuration" to it) }
                a.string("sort")?.let { add("sort" to it) }
                a.long("page")?.let { add("page" to it) }
                a.long("pageSize")?.let { add("pageSize" to it) }
            }
            json(get(caller, "/items", *query.toTypedArray()))
        },
        Tool(
            "get_item", "Ein Track mit Beschreibung, Triggern samt Stärke, Ordner, Quelle, Länge der Datei und übersprungenen Teilen (skips).", READ,
            listOf(integer("itemId", "ID des Tracks", required = true)),
        ) { a, caller -> json(get(caller, "/items/${a.requireLong("itemId")}")) },
        Tool(
            "update_item",
            "Titel, Creator, Beschreibung, Ordner oder die komplette Trigger-Matrix eines Tracks ändern. Nur angegebene Felder ändern sich. Einzelne Trigger setzt set_triggers, übersprungene Teile set_item_skips.",
            WRITE,
            listOf(
                integer("itemId", "ID des Tracks", required = true),
                text("title", "Neuer Titel"),
                text("creator", "Neuer Creator, leer entfernt ihn"),
                text("description", "Was in dem Track vorkommt, leer entfernt den Text"),
                levelMap("levels", "Ersetzt ALLE Trigger des Tracks: Name zu Stärke 0 bis 10"),
                text("folder", "Verschiebt die Datei in diesen Ordner, leer heißt oberste Ebene"),
            ),
        ) { a, caller ->
            val (levels, hint) = a.levels("levels")?.let { catalogLevels(caller, it) } ?: (null to null)
            val request = UpdateItemRequest(a.string("title"), a.string("creator"), levels, a.string("folder"), a.string("description"))
            json(send(caller, HttpMethod.Patch, "/items/${a.requireLong("itemId")}", encode(request))) + listOfNotNull(hint?.let(::textContent))
        },
        Tool(
            "set_triggers",
            "Trigger bei einem oder mehreren Tracks setzen; nicht genannte Trigger bleiben. Stärke 0 entfernt einen Trigger. " +
                "Markiert die Tracks als bewertet; leeres levels bestätigt die vorhandenen Trigger.",
            WRITE,
            listOf(
                integerList("itemIds", "IDs der Tracks", required = true),
                levelMap("levels", "Name zu Stärke, z.B. {\"Whispering\": 8, \"Tapping\": 0}", required = true),
            ),
        ) { a, caller ->
            val (levels, hint) = catalogLevels(caller, a.levels("levels")!!)
            val body = encode(UpdateItemRequest(levelChanges = levels))
            forEachId(a.ids("itemIds"), hint) { send(caller, HttpMethod.Patch, "/items/$it", body) }
        },
        Tool(
            "set_item_skips",
            "Track beschneiden, ohne die Datei zu ändern: Der Player überspringt diese Teile (Intro, Outro, lange Pausen). " +
                "Ersetzt ALLE bisherigen Teile, also vorhandene (get_item, skips) mit angeben; eine leere Liste spielt wieder alles. " +
                "Zeiten in Sekunden der unveränderten Datei, wie bei listen_item. Überlappende Teile werden zusammengelegt, ein Ende hinter dem Track auf dessen Länge gekürzt; höchstens 100 Teile. Das Ergebnis mit listen_item und applySkips anhören.",
            WRITE,
            listOf(
                integer("itemId", "ID des Tracks", required = true),
                skipList("skips", "Zu überspringende Teile, z.B. [{\"startSeconds\": 0, \"endSeconds\": 12.5}]", required = true),
            ),
        ) { a, caller ->
            json(send(caller, HttpMethod.Patch, "/items/${a.requireLong("itemId")}", encode(UpdateItemRequest(skips = a.skips("skips")))))
        },
        Tool(
            "find_pauses",
            "Stille Stellen eines Tracks finden, als Vorschlag für set_item_skips; ändert nichts. Liest die ganze Datei, das kann bei langen Tracks Minuten dauern. " +
                "ASMR ist oft leise: vor dem Überspringen mit listen_item prüfen, ob dort wirklich nichts ist, und an beiden Rändern etwa eine halbe Sekunde stehen lassen. Mehr als 100 Funde: minSeconds erhöhen.",
            READ,
            listOf(
                integer("itemId", "ID des Tracks", required = true),
                number("minSeconds", "Mindestlänge einer Pause in Sekunden, 0.5 bis 3600, Standard 5"),
                number("thresholdDb", "Was als still gilt, in dB von -90 bis -10, Standard -45. Näher an 0 findet mehr"),
            ),
        ) { a, caller ->
            val query = listOf("minSeconds", "thresholdDb").mapNotNull { name -> a.double(name)?.let { name to it } }
            json(get(caller, "/items/${a.requireLong("itemId")}/pauses", *query.toTypedArray()))
        },
        Tool(
            "move_items", "Einen oder mehrere Tracks in einen Ordner verschieben (auch auf dem NAS).", WRITE,
            listOf(
                integerList("itemIds", "IDs der Tracks", required = true),
                text("folder", "Zielordner, leer heißt oberste Ebene", required = true),
            ),
        ) { a, caller ->
            val body = encode(UpdateItemRequest(folder = a.requireString("folder")))
            forEachId(a.ids("itemIds")) { send(caller, HttpMethod.Patch, "/items/$it", body) }
        },
        Tool(
            "set_items_ambient", "Tracks als Ambiente (Hintergrundspur) markieren oder die Markierung entfernen.", WRITE,
            listOf(
                integerList("itemIds", "IDs der Tracks", required = true),
                flag("ambient", "true markiert, false entfernt", required = true),
            ),
        ) { a, caller -> forEachId(a.ids("itemIds")) { toggle(caller, a.requireBoolean("ambient"), "/items/$it/ambient") } },
        Tool(
            "set_favorite", "Track zu den Favoriten des eigenen Kontos hinzufügen oder daraus entfernen.", WRITE,
            listOf(integer("itemId", "ID des Tracks", required = true), flag("favorite", "true oder false", required = true)),
        ) { a, caller -> done(toggle(caller, a.requireBoolean("favorite"), "/items/${a.requireLong("itemId")}/favorite")) },
        Tool(
            "delete_item", "Track mit Datei, eigenem Bild und Metadaten endgültig vom NAS löschen.", DESTRUCTIVE,
            listOf(integer("itemId", "ID des Tracks", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/items/${a.requireLong("itemId")}")) },
        Tool("list_tags", "Verwendete Trigger mit Anzahl der Tracks.", READ, emptyList()) { _, caller -> json(get(caller, "/tags")) },
        Tool(
            "get_catalog", "Alle vorgesehenen Trigger nach Gruppen, dazu erlaubte Icons und Farben für Kategorien.", READ, emptyList(),
        ) { _, caller -> json(get(caller, "/catalog")) },
        Tool(
            "scan_library", "Medienordner auf dem NAS jetzt nach neuen, verschobenen und gelöschten Dateien durchsuchen (läuft im Hintergrund).",
            WRITE, emptyList(),
        ) { _, caller -> done(send(caller, HttpMethod.Post, "/library/scan"), "Scan gestartet, läuft im Hintergrund") },
    )

    // --- Anhören, ansehen, hochladen ------------------------------------------------------------

    private fun media() = listOf(
        Tool(
            "listen_item",
            "Ausschnitt eines Tracks als Audio (MP3, Stereo) zum direkten Anhören. Für lange Tracks mehrere Stellen anhören. Zeiten gelten in der ganzen Datei; übersprungene Teile (skips) sind mit zu hören, außer mit applySkips. " +
                "Kommt kein Ton an: create_media_link mit startSeconds und durationSeconds.",
            READ,
            listOf(
                integer("itemId", "ID des Tracks", required = true),
                number("startSeconds", "Beginn in Sekunden, Standard 0"),
                number("durationSeconds", "Länge in Sekunden, Standard 180, höchstens 600"),
                flag("applySkips", "true lässt übersprungene Teile weg wie der Player; zum Prüfen eines Schnitts kurz davor beginnen"),
            ),
        ) { a, caller ->
            val id = a.requireLong("itemId")
            val start = a.double("startSeconds") ?: 0.0
            val duration = a.double("durationSeconds") ?: DEFAULT_LISTEN_SECONDS
            if (duration <= 0 || duration > MAX_LISTEN_SECONDS) {
                throw ToolException("durationSeconds muss zwischen 0 und ${MAX_LISTEN_SECONDS.toInt()} liegen")
            }
            val applySkips = a.boolean("applySkips") ?: false
            val length = ApiJson.decodeFromString<ItemDto>(get(caller, "/items/$id").bodyAsText()).durationSeconds
            val audio = get(caller, "/items/$id/clip", "start" to start, "duration" to duration, "applySkips" to applySkips).bodyAsBytes()
            listOf(
                textContent(
                    if (applySkips) "Track $id ab Sekunde $start wie im Player, bis zu $duration Sekunden ohne die übersprungenen Teile" else "Track $id, Sekunde $start bis ${minOf(start + duration, length ?: Double.MAX_VALUE)}" +
                        (length?.let { " von $it" } ?: ""),
                ),
                mediaContent("audio", base64(audio), "audio/mpeg"),
            )
        },
        Tool(
            "view_item_frames", "Einzelbilder eines Video-Tracks (mp4, mkv, webm, mov, m4v). Importe über import_urls sind reine Audiodateien ohne Bild.", READ,
            listOf(
                integer("itemId", "ID des Tracks", required = true),
                numberList("atSeconds", "Zeitpunkte in Sekunden, höchstens $MAX_FRAMES", required = true),
            ),
        ) { a, caller ->
            val times = a.doubles("atSeconds")!!
            if (times.isEmpty() || times.size > MAX_FRAMES) throw ToolException("atSeconds braucht 1 bis $MAX_FRAMES Zeitpunkte")
            val errors = mutableListOf<String>()
            val frames = times.flatMap { at ->
                try {
                    val image = get(caller, "/items/${a.requireLong("itemId")}/frame", "at" to at).bodyAsBytes()
                    listOf(textContent("Sekunde $at"), mediaContent("image", base64(image), "image/jpeg"))
                } catch (e: ToolException) {
                    errors += "Sekunde $at: ${e.message}"
                    emptyList()
                }
            }
            if (frames.isEmpty()) throw ToolException(errors.joinToString("\n"))
            frames + errors.map(::textContent)
        },
        Tool(
            "create_media_link",
            "Link zum Streamen oder Herunterladen ohne Anmeldung, eine Stunde gültig. Ohne Zeitangaben die Originaldatei (mit Range-Requests), sonst ein MP3-Ausschnitt. " +
                "Zum Analysieren den Ausschnitt nehmen: Originale können lang sein oder ein Format haben, das Audio-Modelle nicht lesen (flac, opus, mkv).",
            READ,
            listOf(
                integer("itemId", "ID des Tracks", required = true),
                number("startSeconds", "Beginn des Ausschnitts in Sekunden"),
                number("durationSeconds", "Länge des Ausschnitts in Sekunden, höchstens 1200"),
                flag("applySkips", "true lässt übersprungene Teile weg wie der Player (liefert immer einen MP3-Ausschnitt)"),
            ),
        ) { a, caller ->
            val request = MediaLinkRequest(a.double("startSeconds"), a.double("durationSeconds"), a.boolean("applySkips") ?: false)
            json(send(caller, HttpMethod.Post, "/items/${a.requireLong("itemId")}/link", encode(request)))
        },
        Tool(
            "get_image", "Bild ansehen: Cover eines Tracks oder Ordners, Bild einer Kategorie, Profilbild eines Creators.", READ,
            listOf(
                text("kind", "Wovon das Bild ist", required = true, values = listOf("item", "folder", "category", "creator")),
                text("key", "ID des Tracks bzw. der Kategorie, Pfad des Ordners oder Name des Creators", required = true),
            ),
        ) { a, caller ->
            val key = a.requireString("key")
            val response = when (a.requireString("kind")) {
                "item" -> get(caller, "/items/${segment(key)}/cover")
                "folder" -> get(caller, "/folders/cover", "path" to key)
                "category" -> get(caller, "/categories/${segment(key)}/image")
                "creator" -> get(caller, "/creators/${segment(key)}/avatar")
                else -> throw ToolException("kind muss item, folder, category oder creator sein")
            }
            val type = response.contentType()?.withoutParameters()?.toString() ?: "image/jpeg"
            listOf(mediaContent("image", base64(response.bodyAsBytes()), type))
        },
        Tool(
            "set_item_cover",
            "Eigenes Cover eines Tracks setzen oder ersetzen; das Bild liegt danach neben der Datei auf dem NAS. Quelle ist genau eines: imageUrl, imageBase64, image oder atSeconds.",
            DESTRUCTIVE,
            listOf(integer("itemId", "ID des Tracks", required = true)) + imageParams() +
                number("atSeconds", "Nur Video-Tracks: das Einzelbild an dieser Sekunde nehmen"),
            meta = IMAGE_META,
        ) { a, caller ->
            val path = "/items/${a.requireLong("itemId")}"
            val image = a.image(caller, "atSeconds") ?: get(caller, "$path/frame", "at" to a.double("atSeconds")!!).bodyAsBytes()
            json(send(caller, HttpMethod.Put, "$path/cover", image))
        },
        Tool(
            "remove_item_cover",
            "Eigenes Cover eines Tracks löschen. Danach gilt das Bild des Ordners, bei Videos ein Vorschaubild, sonst das Profilbild des Creators.",
            DESTRUCTIVE,
            listOf(integer("itemId", "ID des Tracks", required = true)),
        ) { a, caller -> json(send(caller, HttpMethod.Delete, "/items/${a.requireLong("itemId")}/cover")) },
        Tool(
            "upload_clip",
            "Eigenen Clip (Audio oder Video) in die Bibliothek legen, als Base64 (bis etwa 30 MB) oder als Datei aus dem Chat (bis 100 MB). Größere Dateien über create_upload_link.",
            WRITE,
            uploadParams() + listOf(
                text("dataBase64", "Inhalt der Datei als Base64"),
                chatFile("file", "Datei aus dem Chat statt dataBase64"),
            ),
            meta = FILE_META,
        ) { a, caller ->
            // Über einen eigenen Upload-Link: so gehen alle Angaben (auch Trigger) denselben Weg, und Rechte
            // und Name sind geprüft, bevor die Datei geladen wird.
            val link = ApiJson.decodeFromString<LinkDto>(
                send(caller, HttpMethod.Post, "/uploads/link", encode(a.uploadRequest(caller))).bodyAsText(),
            )
            val uploadToken = link.url.substringAfterLast('/')
            try {
                val bytes = fileBytes(a, "dataBase64", "file", MAX_CHAT_FILE_BYTES) ?: throw ToolException("dataBase64 oder file angeben")
                json(send(caller, HttpMethod.Put, "/uploads/$uploadToken", bytes))
            } finally {
                // Den Link kennt sonst niemand: nach einem Fehler würde er nur Platz belegen.
                withContext(NonCancellable + Dispatchers.IO) { services.links.removeUpload(uploadToken) }
            }
        },
        Tool(
            "create_upload_link",
            "Link für eine Datei beliebiger Größe, 6 Stunden gültig, ohne Anmeldung: Inhalt per HTTP PUT in den Body, Antwort ist der neue Track. " +
                "Über 90 MB in Teilen nacheinander senden: ?offset=<bisher gesendete Bytes>&complete=false, der letzte Teil nur mit offset. Jeder Teil braucht Content-Length.",
            WRITE, uploadParams(),
        ) { a, caller -> json(send(caller, HttpMethod.Post, "/uploads/link", encode(a.uploadRequest(caller)))) },
    )

    private fun uploadParams() = listOf(
        text("fileName", "Dateiname mit Endung, z.B. regen.mp3", required = true),
        text("title", "Titel, sonst aus Datei oder Dateiname"),
        text("creator", "Creator"),
        text("folder", "Zielordner; ohne Angabe der Ordner des Creators, sonst Uploads"),
        text("description", "Was in dem Clip vorkommt"),
        text("sourceUrl", "Woher der Clip stammt"),
        levelMap("levels", "Trigger mit Stärke; ohne Angabe aus Titel und Beschreibung erkannt"),
    )

    private suspend fun Arguments.uploadRequest(caller: Caller) = UploadRequest(
        fileName = requireString("fileName"), title = string("title"), creator = string("creator"), folder = string("folder"),
        description = string("description"), sourceUrl = string("sourceUrl"),
        levels = levels("levels")?.let { catalogLevels(caller, it).first },
    )

    // --- Importe --------------------------------------------------------------------------------

    private fun imports() = listOf(
        Tool(
            "import_urls",
            "Clips über den Downloader (YouTube, Patreon, Fansly und viele andere Seiten) in die Bibliothek laden. Ein Beitrag bei Patreon oder Fansly kann mehrere Tracks ergeben; Abo-Inhalte brauchen eine verbundene Anmeldung (list_source_accounts). Läuft im Hintergrund nacheinander; Stand mit get_import.",
            WRITE,
            listOf(textList("urls", "http(s)-Adressen einzelner Clips, höchstens 50", required = true)),
        ) { a, caller ->
            val urls = a.strings("urls")!!
            if (urls.isEmpty() || urls.size > 50) throw ToolException("urls braucht 1 bis 50 Adressen")
            val lines = urls.map { url ->
                try {
                    val job = ApiJson.decodeFromString<ImportJobDto>(
                        send(caller, HttpMethod.Post, "/imports", encode(ImportRequest(url))).bodyAsText(),
                    )
                    "Import ${job.id} (${job.status}): $url"
                } catch (e: ToolException) {
                    "FEHLER bei $url: ${e.message}"
                }
            }
            if (lines.all { it.startsWith("FEHLER") }) throw ToolException(lines.joinToString("\n"))
            listOf(textContent(lines.joinToString("\n")))
        },
        Tool("list_imports", "Die letzten 50 Importe mit Status und Fehlern.", READ, emptyList()) { _, caller -> json(get(caller, "/imports")) },
        Tool(
            "get_import", "Status eines Imports; bei DONE steht in itemId der (erste) Track, auch wenn es ihn schon gab, und in error ein Hinweis, falls Clips des Beitrags fehlen.", READ,
            listOf(integer("importId", "ID des Imports", required = true)),
        ) { a, caller -> json(get(caller, "/imports/${a.requireLong("importId")}")) },
        Tool(
            "list_source_accounts",
            "Ob der Server bei Patreon und Fansly angemeldet ist und ob eine Anmeldung abgelaufen ist. Verbinden kann nur der Benutzer in der App oder der Weboberfläche; nie nach Cookie oder Token fragen.",
            READ, emptyList(),
        ) { _, caller -> json(get(caller, "/sources")) },
        Tool(
            "list_subscription_posts",
            "Neue Beiträge der abonnierten Creator bei Patreon oder Fansly, neueste zuerst, nur mit Audio oder Video. itemId heißt schon importiert, locked nicht freigeschaltet. Importieren mit import_urls und der url. Fragt jedes Mal die Seite selbst, deshalb nur bei Bedarf aufrufen.",
            READ,
            listOf(
                text("provider", "Seite", required = true, values = listOf("PATREON", "FANSLY")),
                text("creatorId", "nur dieser Creator (creatorId eines Beitrags)"),
                text("cursor", "nextCursor der vorigen Antwort, für ältere Beiträge"),
            ),
        ) { a, caller ->
            val query = listOfNotNull(a.string("creatorId")?.let { "creator" to it }, a.string("cursor")?.let { "cursor" to it })
            val page = ApiJson.decodeFromString<SubscriptionPageDto>(
                get(caller, "/sources/${a.requireString("provider")}/posts", *query.toTypedArray()).bodyAsText(),
            )
            // Bildadressen sind lang und helfen Agenten nicht.
            listOf(textContent(encode(page.copy(posts = page.posts.map { it.copy(imageUrl = null, creatorImageUrl = null) }))))
        },
        Tool(
            "disconnect_source_account", "Gespeicherte Anmeldung bei Patreon oder Fansly vom Server löschen.", DESTRUCTIVE,
            listOf(text("provider", "Seite", required = true, values = listOf("PATREON", "FANSLY"))),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/sources/${a.requireString("provider")}")) },
    )

    // --- Ordner und Zugriff ---------------------------------------------------------------------

    private fun folders() = listOf(
        Tool(
            "list_folder", "Unterordner und Tracks eines Ordners.", READ,
            listOf(text("path", "Pfad, leer heißt oberste Ebene")),
        ) { a, caller -> json(get(caller, "/folders", "path" to a.string("path").orEmpty())) },
        Tool("list_all_folders", "Alle Ordnerpfade der Bibliothek.", READ, emptyList()) { _, caller -> json(get(caller, "/folders/all")) },
        Tool(
            "create_folder", "Ordner anlegen, auch verschachtelt.", WRITE,
            listOf(text("path", "Pfad, z.B. Creator/Roleplays", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Post, "/folders", encode(de.axelcypher.asmr.api.CreateFolderRequest(a.requireString("path"))))) },
        Tool(
            "set_folder_ambient", "Alle Tracks eines Ordners als Ambiente führen oder das aufheben.", WRITE,
            listOf(text("path", "Pfad des Ordners", required = true), flag("ambient", "true oder false", required = true)),
        ) { a, caller -> done(toggle(caller, a.requireBoolean("ambient"), "/folders/ambient", "path" to a.requireString("path"))) },
        Tool(
            "get_access", "Zugriffsregeln der Ordner, dazu bekannte SSO-Gruppen und Benutzer.", READ, emptyList(),
        ) { _, caller -> json(get(caller, "/admin/access")) },
        Tool(
            "set_folder_access",
            "Ordner samt Unterordnern auf SSO-Gruppen und Benutzer einschränken; ersetzt die bisherige Regel. Admins sehen immer alles; ohne Gruppen und Benutzer sehen ihn nur Admins.",
            DESTRUCTIVE,
            listOf(
                text("path", "Pfad des Ordners", required = true),
                textList("groups", "SSO-Gruppen mit Zugriff"),
                integerList("userIds", "IDs der Benutzer mit Zugriff"),
            ),
        ) { a, caller ->
            val rule = FolderAccessDto(a.requireString("path"), a.strings("groups").orEmpty(), a.longs("userIds").orEmpty())
            val access = ApiJson.decodeFromString<AccessOverviewDto>(get(caller, "/admin/access").bodyAsText())
            val unknown = rule.userIds - access.users.map { it.id }.toSet()
            if (unknown.isNotEmpty()) throw ToolException("Benutzer nicht gefunden: ${unknown.joinToString()}")
            val hint = (rule.groups - access.groups.toSet()).takeIf { it.isNotEmpty() }
                ?.let { " Noch bei keinem Benutzer gesehen (Tippfehler?): ${it.joinToString()}." }.orEmpty()
            val allowed = (rule.groups.map { "Gruppe $it" } + access.users.filter { it.id in rule.userIds }.map { it.username })
            done(
                send(caller, HttpMethod.Put, "/admin/access", encode(rule)),
                "${rule.path} sehen jetzt nur noch: ${(listOf("Admins") + allowed).joinToString()}.$hint",
            )
        },
        Tool(
            "remove_folder_access", "Einschränkung eines Ordners aufheben: danach sehen ihn alle Benutzer.", DESTRUCTIVE,
            listOf(text("path", "Pfad des Ordners", required = true)),
        ) { a, caller ->
            val path = a.requireString("path")
            val rules = ApiJson.decodeFromString<AccessOverviewDto>(get(caller, "/admin/access").bodyAsText()).rules
            if (rules.none { it.path == cleanFolder(path) }) {
                throw ToolException("Keine Regel für $path; eingeschränkt sind: ${rules.joinToString { it.path }.ifEmpty { "keine Ordner" }}")
            }
            done(send(caller, HttpMethod.Delete, "/admin/access", null, "path" to path))
        },
    )

    // --- Kategorien und Ambiente ----------------------------------------------------------------

    private fun categories() = listOf(
        Tool("list_categories", "Alle Kategorien und Ambiente-Kategorien.", READ, emptyList()) { _, caller -> json(get(caller, "/categories")) },
        Tool(
            "get_category", "Kategorie mit zugeordneten Ordnern und einzeln zugeordneten Tracks.", READ,
            listOf(integer("categoryId", "ID der Kategorie", required = true)),
        ) { a, caller -> json(get(caller, "/categories/${a.requireLong("categoryId")}")) },
        Tool(
            "create_category", "Kategorie anlegen. Icons und Farben stehen in get_catalog.", WRITE,
            listOf(
                text("name", "Name", required = true),
                text("icon", "Schlüssel aus get_catalog", required = true),
                text("color", "Farbe als #RRGGBB", required = true),
                flag("isAmbient", "true für die Ambiente-Reihe, Standard false"),
            ),
        ) { a, caller ->
            val request = CategoryRequest(
                a.requireString("name"), a.requireString("icon"), a.requireString("color"), a.boolean("isAmbient") ?: false,
            )
            json(send(caller, HttpMethod.Post, "/categories", encode(request)))
        },
        Tool(
            "update_category", "Name, Icon, Farbe oder Art einer Kategorie ändern; nicht Angegebenes bleibt.", WRITE,
            listOf(
                integer("categoryId", "ID der Kategorie", required = true),
                text("name", "Neuer Name"),
                text("icon", "Schlüssel aus get_catalog"),
                text("color", "Farbe als #RRGGBB"),
                flag("isAmbient", "true für die Ambiente-Reihe"),
            ),
        ) { a, caller ->
            val path = "/categories/${a.requireLong("categoryId")}"
            val old: CategoryDto = ApiJson.decodeFromString<CategoryDetailDto>(get(caller, path).bodyAsText()).category
            val request = CategoryRequest(
                a.string("name") ?: old.name, a.string("icon") ?: old.icon, a.string("color") ?: old.color,
                a.boolean("isAmbient") ?: old.isAmbient,
            )
            done(send(caller, HttpMethod.Patch, path, encode(request)))
        },
        Tool(
            "delete_category", "Kategorie löschen; die Tracks bleiben.", DESTRUCTIVE,
            listOf(integer("categoryId", "ID der Kategorie", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/categories/${a.requireLong("categoryId")}")) },
        Tool(
            "reorder_categories", "Reihenfolge der Kategorien in der App; nicht genannte behalten ihren Platz.", WRITE,
            listOf(integerList("categoryIds", "IDs in neuer Reihenfolge", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Put, "/categories/order", encode(OrderRequest(a.longs("categoryIds")!!)))) },
        Tool(
            "set_category_items", "Tracks einer Kategorie zuordnen oder daraus entfernen.", WRITE,
            listOf(
                integer("categoryId", "ID der Kategorie", required = true),
                integerList("itemIds", "IDs der Tracks", required = true),
                flag("member", "true ordnet zu, false entfernt", required = true),
            ),
        ) { a, caller ->
            val category = a.requireLong("categoryId")
            forEachId(a.ids("itemIds")) {
                // Die Route prüft nur die Kategorie; ein unbekannter Track soll hier als solcher auffallen.
                get(caller, "/items/$it")
                toggle(caller, a.requireBoolean("member"), "/categories/$category/items/$it")
            }
        },
        Tool(
            "set_category_folder", "Ordner samt Unterordnern einer Kategorie zuordnen oder daraus entfernen.", WRITE,
            listOf(
                integer("categoryId", "ID der Kategorie", required = true),
                text("path", "Pfad des Ordners", required = true),
                flag("member", "true ordnet zu, false entfernt", required = true),
            ),
        ) { a, caller ->
            done(toggle(caller, a.requireBoolean("member"), "/categories/${a.requireLong("categoryId")}/folders", "path" to a.requireString("path")))
        },
        Tool(
            "set_category_image", "Eigenes Bild einer Kategorie setzen (JPEG, PNG oder WebP).", WRITE,
            listOf(integer("categoryId", "ID der Kategorie", required = true)) + imageParams(), meta = IMAGE_META,
        ) { a, caller -> done(send(caller, HttpMethod.Put, "/categories/${a.requireLong("categoryId")}/image", a.image(caller))) },
        Tool(
            "remove_category_image", "Eigenes Bild einer Kategorie entfernen.", DESTRUCTIVE,
            listOf(integer("categoryId", "ID der Kategorie", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/categories/${a.requireLong("categoryId")}/image")) },
    )

    // --- Bewertungsmatrix -----------------------------------------------------------------------

    private fun matrix() = listOf(
        Tool(
            "get_trigger_matrix", "Gruppen und Trigger der Bewertungsmatrix mit IDs und Anzahl der Tracks.", READ, emptyList(),
        ) { _, caller -> json(get(caller, "/admin/triggers")) },
        Tool(
            "create_trigger_group", "Gruppe in der Bewertungsmatrix anlegen.", WRITE,
            listOf(text("name", "Name der Gruppe", required = true)),
        ) { a, caller -> json(send(caller, HttpMethod.Post, "/admin/triggers/groups", encode(NameRequest(a.requireString("name"))))) },
        Tool(
            "rename_trigger_group", "Gruppe umbenennen.", WRITE,
            listOf(integer("groupId", "ID der Gruppe", required = true), text("name", "Neuer Name", required = true)),
        ) { a, caller ->
            done(send(caller, HttpMethod.Patch, "/admin/triggers/groups/${a.requireLong("groupId")}", encode(NameRequest(a.requireString("name")))))
        },
        Tool(
            "delete_trigger_group", "Gruppe mit ihren Triggern aus der Matrix löschen; die Werte an den Tracks bleiben.", DESTRUCTIVE,
            listOf(integer("groupId", "ID der Gruppe", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/admin/triggers/groups/${a.requireLong("groupId")}")) },
        Tool(
            "reorder_trigger_groups", "Reihenfolge der Gruppen festlegen.", WRITE,
            listOf(integerList("groupIds", "Alle Gruppen-IDs in neuer Reihenfolge", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Put, "/admin/triggers/groups/order", encode(OrderRequest(a.longs("groupIds")!!)))) },
        Tool(
            "create_trigger", "Neuen Trigger in der Matrix anlegen.", WRITE,
            listOf(integer("groupId", "ID der Gruppe", required = true), text("name", "Name", required = true)),
        ) { a, caller ->
            json(send(caller, HttpMethod.Post, "/admin/triggers", encode(TriggerRequest(a.requireString("name"), a.requireLong("groupId")))))
        },
        Tool(
            "update_trigger", "Trigger umbenennen (gilt dann in allen Tracks) oder in eine andere Gruppe verschieben.", WRITE,
            listOf(
                integer("triggerId", "ID des Triggers", required = true),
                text("name", "Neuer Name"),
                integer("groupId", "ID der neuen Gruppe"),
            ),
        ) { a, caller ->
            val request = TriggerRequest(a.string("name"), a.long("groupId"))
            done(send(caller, HttpMethod.Patch, "/admin/triggers/${a.requireLong("triggerId")}", encode(request)))
        },
        Tool(
            "delete_trigger", "Trigger aus der Matrix löschen.", DESTRUCTIVE,
            listOf(
                integer("triggerId", "ID des Triggers", required = true),
                flag("purge", "true entfernt die Werte auch aus allen Tracks, sonst bleiben sie dort als eigener Trigger"),
            ),
        ) { a, caller ->
            done(send(caller, HttpMethod.Delete, "/admin/triggers/${a.requireLong("triggerId")}", null, "purge" to (a.boolean("purge") ?: false)))
        },
        Tool(
            "reorder_triggers", "Reihenfolge der Trigger einer Gruppe festlegen.", WRITE,
            listOf(integerList("triggerIds", "Alle Trigger-IDs der Gruppe in neuer Reihenfolge", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Put, "/admin/triggers/order", encode(OrderRequest(a.longs("triggerIds")!!)))) },
    )

    // --- Creator --------------------------------------------------------------------------------

    private fun creators() = listOf(
        Tool("list_creators", "Alle Creator mit Anzahl der Tracks.", READ, emptyList()) { _, caller -> json(get(caller, "/creators")) },
        Tool(
            "get_creator", "Links, Profilbild und Markierung eines Creators.", READ,
            listOf(text("name", "Name des Creators", required = true)),
        ) { a, caller -> json(get(caller, "/creators/${segment(a.requireString("name"))}")) },
        Tool(
            "set_creator_links", "Links eines Creators ersetzen (YouTube, Patreon, Fansly …).", WRITE,
            listOf(text("name", "Name des Creators", required = true), textList("links", "Alle Adressen, leer entfernt sie", required = true)),
        ) { a, caller ->
            json(send(caller, HttpMethod.Put, "/creators/${segment(a.requireString("name"))}", encode(UpdateCreatorRequest(a.strings("links")!!))))
        },
        Tool(
            "mark_creator", "Creator in der ASMRtists-Reihe der App zeigen oder daraus entfernen.", WRITE,
            listOf(text("name", "Name des Creators", required = true), flag("marked", "true oder false", required = true)),
        ) { a, caller -> json(toggle(caller, a.requireBoolean("marked"), "/creators/${segment(a.requireString("name"))}/marked")) },
        Tool(
            "set_creator_avatar", "Profilbild eines Creators setzen (JPEG, PNG oder WebP).", WRITE,
            listOf(text("name", "Name des Creators", required = true)) + imageParams(), meta = IMAGE_META,
        ) { a, caller -> json(send(caller, HttpMethod.Put, "/creators/${segment(a.requireString("name"))}/avatar", a.image(caller))) },
        Tool(
            "fetch_creator_avatar", "Profilbild vom hinterlegten YouTube-Kanal holen.", WRITE,
            listOf(text("name", "Name des Creators", required = true)),
        ) { a, caller -> json(send(caller, HttpMethod.Post, "/creators/${segment(a.requireString("name"))}/avatar/fetch")) },
    )

    // --- Playlists ------------------------------------------------------------------------------

    private fun playlists() = listOf(
        Tool("list_playlists", "Eigene und geteilte Playlists. isCurated: Playlist eines Kurators, in der App als kuratiert gekennzeichnet. access zeigt Admins, wer eine eingeschränkte Playlist sieht.", READ, emptyList()) { _, caller -> json(get(caller, "/playlists")) },
        Tool(
            "get_playlist", "Playlist mit ihren Tracks.", READ,
            listOf(integer("playlistId", "ID der Playlist", required = true)),
        ) { a, caller -> json(get(caller, "/playlists/${a.requireLong("playlistId")}")) },
        Tool(
            "create_playlist", "Playlist anlegen. Sie gehört dem eigenen Konto; andere sehen sie nur mit shared. Ist das Konto Kurator, erscheint sie bei allen, gekennzeichnet als kuratiert.", WRITE,
            listOf(text("name", "Name", required = true), flag("shared", "Für alle Benutzer sichtbar, Standard: true bei Kuratoren, sonst false")),
        ) { a, caller ->
            val request = PlaylistRequest(a.requireString("name"), a.boolean("shared"))
            val created = send(caller, HttpMethod.Post, "/playlists", encode(request)).bodyAsText()
            json(get(caller, "/playlists/${ApiJson.decodeFromString<de.axelcypher.asmr.api.PlaylistDto>(created).id}"))
        },
        Tool(
            "update_playlist", "Eigene Playlist umbenennen oder teilen.", WRITE,
            listOf(
                integer("playlistId", "ID der Playlist", required = true),
                text("name", "Neuer Name"),
                flag("shared", "Für alle Benutzer sichtbar"),
            ),
        ) { a, caller ->
            val request = PlaylistRequest(a.string("name"), a.boolean("shared"))
            done(send(caller, HttpMethod.Patch, "/playlists/${a.requireLong("playlistId")}", encode(request)))
        },
        Tool(
            "set_playlist_items", "Tracks an eine eigene Playlist anhängen oder daraus entfernen.", WRITE,
            listOf(
                integer("playlistId", "ID der Playlist", required = true),
                integerList("itemIds", "IDs der Tracks", required = true),
                flag("member", "true fügt hinzu, false entfernt", required = true),
            ),
        ) { a, caller ->
            forEachId(a.ids("itemIds")) { toggle(caller, a.requireBoolean("member"), "/playlists/${a.requireLong("playlistId")}/items/$it") }
        },
        Tool(
            "delete_playlist", "Eigene Playlist löschen; die Tracks bleiben.", DESTRUCTIVE,
            listOf(integer("playlistId", "ID der Playlist", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/playlists/${a.requireLong("playlistId")}")) },
        Tool(
            "set_playlist_access",
            "Geteilte (z.B. kuratierte) Playlist auf SSO-Gruppen und Benutzer einschränken; ersetzt die bisherige Regel. Besitzer und Admins sehen sie immer; ohne Gruppen und Benutzer nur diese. Die Tracks selbst bleiben in der Bibliothek sichtbar, dafür gibt es set_folder_access.",
            DESTRUCTIVE,
            listOf(
                integer("playlistId", "ID der Playlist", required = true),
                textList("groups", "SSO-Gruppen mit Zugriff"),
                integerList("userIds", "IDs der Benutzer mit Zugriff"),
            ),
        ) { a, caller ->
            val access = PlaylistAccessDto(a.strings("groups").orEmpty(), a.longs("userIds").orEmpty())
            val known = ApiJson.decodeFromString<AccessOverviewDto>(get(caller, "/admin/access").bodyAsText()).groups
            val unseen = access.groups.filter { group -> known.none { it.equals(group.trim(), ignoreCase = true) } }
            val hint = if (unseen.isEmpty()) "" else " Noch bei keinem Benutzer gesehen (Tippfehler?): ${unseen.joinToString()}."
            done(
                send(caller, HttpMethod.Put, "/playlists/${a.requireLong("playlistId")}/access", encode(access)),
                "Playlist eingeschränkt.$hint",
            )
        },
        Tool(
            "remove_playlist_access", "Einschränkung einer Playlist aufheben: danach sehen sie alle Benutzer.", DESTRUCTIVE,
            listOf(integer("playlistId", "ID der Playlist", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/playlists/${a.requireLong("playlistId")}/access")) },
    )

    // --- Benutzer -------------------------------------------------------------------------------

    private fun users() = listOf(
        Tool("get_me", "Konto, mit dem dieser Zugang arbeitet.", READ, emptyList()) { _, caller -> json(get(caller, "/me")) },
        Tool("list_users", "Alle Benutzer mit Rolle und SSO-Gruppen.", READ, emptyList()) { _, caller -> json(get(caller, "/users")) },
        Tool(
            "create_user", "Benutzer mit Passwort anlegen.", DESTRUCTIVE,
            listOf(
                text("username", "Benutzername", required = true),
                text("password", "Passwort, mindestens 10 Zeichen", required = true),
                flag("isAdmin", "Admin-Rechte, Standard false"),
            ),
        ) { a, caller ->
            val request = de.axelcypher.asmr.api.CreateUserRequest(
                a.requireString("username"), a.requireString("password"), a.boolean("isAdmin") ?: false,
            )
            json(send(caller, HttpMethod.Post, "/users", encode(request)))
        },
        Tool(
            "update_user", "Admin- oder Kurator-Rolle eines Benutzers ändern oder sein Passwort neu setzen. Neue Playlists eines Kurators sind für alle sichtbar; bisher private bleiben privat, außer mit sharePlaylists (Anzahl: privatePlaylists). Ohne Kurator-Rolle bleiben geteilte Playlists geteilt, außer mit sharePlaylists false.", DESTRUCTIVE,
            listOf(
                integer("userId", "ID des Benutzers", required = true),
                flag("isAdmin", "Admin-Rechte"),
                text("password", "Neues Passwort, mindestens 10 Zeichen"),
                flag("isCurator", "Kurator: seine geteilten Playlists erscheinen bei allen, gekennzeichnet als kuratiert"),
                flag("sharePlaylists", "Nur mit isCurator: true macht alle Playlists des Kontos für alle sichtbar, false alle privat; ohne Angabe bleiben sie, wie sie sind"),
            ),
        ) { a, caller ->
            val request = UpdateUserRequest(
                a.boolean("isAdmin"), a.string("password"), a.boolean("isCurator"), a.boolean("sharePlaylists"),
            )
            json(send(caller, HttpMethod.Patch, "/users/${a.requireLong("userId")}", encode(request)))
        },
        Tool(
            "delete_user", "Benutzer mit seinen Favoriten und Playlists löschen.", DESTRUCTIVE,
            listOf(integer("userId", "ID des Benutzers", required = true)),
        ) { a, caller -> done(send(caller, HttpMethod.Delete, "/users/${a.requireLong("userId")}")) },
    )

    // --- Aufrufe der eigenen API ----------------------------------------------------------------

    private suspend fun get(caller: Caller, path: String, vararg query: Pair<String, Any>) =
        send(caller, HttpMethod.Get, path, null, *query)

    /** PUT zum Setzen, DELETE zum Entfernen, wie es alle Zuordnungen der API machen. */
    private suspend fun toggle(caller: Caller, on: Boolean, path: String, vararg query: Pair<String, Any>) =
        send(caller, if (on) HttpMethod.Put else HttpMethod.Delete, path, null, *query)

    /** [body] ist JSON-Text oder ein Dateiinhalt. Ein Fehler der API wird zum Fehler des Tools. */
    private suspend fun send(
        caller: Caller,
        method: HttpMethod,
        path: String,
        body: Any? = null,
        vararg query: Pair<String, Any>,
    ): HttpResponse {
        val queryString = query.joinToString("&") { (name, value) -> "$name=${value.toString().encodeURLParameter()}" }
        val response = services.selfClient().request {
            url("/api$path" + if (queryString.isEmpty()) "" else "?$queryString")
            this.method = method
            bearerAuth(caller.token)
            header(HttpHeaders.XForwardedProto, caller.scheme)
            header(HttpHeaders.XForwardedHost, caller.host)
            when (body) {
                null -> Unit
                is ByteArray -> {
                    contentType(ContentType.Application.OctetStream)
                    setBody(body)
                }
                else -> {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
        }
        if (response.status.isSuccess()) return response
        val message = runCatching { ApiJson.decodeFromString<ErrorDto>(response.bodyAsText()).error }.getOrNull()
        throw ToolException(message ?: "Fehler ${response.status.value}")
    }

    private inline fun <reified T> encode(value: T): String = ApiJson.encodeToString(value)

    private suspend fun json(response: HttpResponse) = listOf(textContent(response.bodyAsText()))

    @Suppress("UNUSED_PARAMETER")
    private fun done(response: HttpResponse, text: String = "Erledigt") = listOf(textContent(text))

    /** Schreibweise des Katalogs übernehmen; eigene Trigger sind erlaubt, werden aber als Hinweis genannt. */
    private suspend fun catalogLevels(caller: Caller, levels: Map<String, Int>): Pair<Map<String, Int>, String?> {
        val names = ApiJson.decodeFromString<CatalogDto>(get(caller, "/catalog").bodyAsText())
            .triggers.flatMap { it.triggers }.associateBy { it.lowercase() }
        val clean = levels.mapKeys { it.key.trim() }.filterKeys { it.isNotEmpty() }
        val unknown = clean.filter { (name, level) -> level > 0 && name.lowercase() !in names }.keys
        val hint = "Nicht im Katalog, als eigener Trigger eingetragen (Tippfehler?): ${unknown.joinToString()}"
        return clean.mapKeys { names[it.key.lowercase()] ?: it.key } to hint.takeIf { unknown.isNotEmpty() }
    }

    /** Für Tools, die vor dem Aufruf der API schon Arbeit machen, z.B. eine Datei laden. */
    private suspend fun requireAdmin(caller: Caller) {
        if (!ApiJson.decodeFromString<UserDto>(get(caller, "/me").bodyAsText()).isAdmin) throw ToolException("Nur für Admins")
    }

    private fun Arguments.ids(name: String): List<Long> = longs(name)!!.distinct().also {
        if (it.isEmpty() || it.size > MAX_IDS) throw ToolException("$name braucht 1 bis $MAX_IDS IDs")
    }

    /** Macht nach einem Fehler weiter und sagt genau, welche IDs nicht geklappt haben. */
    private suspend fun forEachId(ids: List<Long>, hint: String? = null, action: suspend (Long) -> Unit): List<JsonObject> {
        val failed = ids.mapNotNull { id ->
            try {
                action(id)
                null
            } catch (e: ToolException) {
                "$id: ${e.message}"
            }
        }
        val summary = "${ids.size - failed.size} von ${ids.size} erledigt"
        if (failed.isEmpty()) return listOfNotNull(summary, hint).map(::textContent)
        throw ToolException(listOfNotNull("$summary. Fehlgeschlagen:", *failed.toTypedArray(), hint).joinToString("\n"))
    }

    // --- Dateien aus Argumenten -----------------------------------------------------------------

    private fun imageParams() = listOf(
        text("imageUrl", "Öffentliche https-Adresse der Bilddatei selbst (nicht der Webseite); Weiterleitungen folgt der Server nicht"),
        text("imageBase64", "Bild als Base64 statt imageUrl"),
        chatFile("image", "Bild aus dem Chat statt imageUrl"),
    )

    private suspend fun Arguments.image(caller: Caller): ByteArray = image(caller, other = null)!!

    /** null, wenn das Bild stattdessen aus dem Parameter [other] kommt. */
    private suspend fun Arguments.image(caller: Caller, other: String?): ByteArray? {
        requireAdmin(caller)
        val sources = listOfNotNull("imageUrl", "imageBase64", "image", other)
        if (sources.count { raw(it) != null } != 1) throw ToolException("Genau eines angeben: ${sources.joinToString()}")
        string("imageUrl")?.let { return services.chatFiles.fetch(it, MAX_IMAGE_BYTES) }
        return fileBytes(this, "imageBase64", "image", MAX_IMAGE_BYTES)
    }

    private suspend fun fileBytes(arguments: Arguments, base64Name: String, fileName: String, maxBytes: Long): ByteArray? {
        arguments.string(base64Name)?.let { encoded ->
            return runCatching { Base64.getMimeDecoder().decode(encoded.substringAfter("base64,")) }.getOrNull()
                ?: throw ToolException("$base64Name ist kein gültiges Base64")
        }
        val file = arguments.raw(fileName) ?: return null
        val address = ((file as? JsonObject)?.get("download_url") as? JsonPrimitive)?.contentOrNull
            ?: throw ToolException("$fileName braucht download_url")
        return services.chatFiles.fetch(address, maxBytes)
    }

    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun segment(value: String) = value.encodeURLPathPart()

    private companion object {
        val FILE_META = fileMeta("file")
        val IMAGE_META = fileMeta("image")

        /** Damit ChatGPT eine Datei aus dem Chat in diesen Parameter einsetzt. */
        fun fileMeta(name: String) = buildJsonObject { putJsonArray("openai/fileParams") { add(name) } }
    }
}
