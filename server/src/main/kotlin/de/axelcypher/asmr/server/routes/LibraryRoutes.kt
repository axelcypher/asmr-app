package de.axelcypher.asmr.server.routes

import de.axelcypher.asmr.api.AccessOverviewDto
import de.axelcypher.asmr.api.CreateFolderRequest
import de.axelcypher.asmr.api.FolderAccessDto
import de.axelcypher.asmr.api.FolderDto
import de.axelcypher.asmr.api.FolderListing
import de.axelcypher.asmr.api.UpdateCreatorRequest
import de.axelcypher.asmr.server.ApiException
import de.axelcypher.asmr.server.Services
import de.axelcypher.asmr.server.auth.sha256Hex
import de.axelcypher.asmr.server.currentUser
import de.axelcypher.asmr.server.imports.DownloadException
import de.axelcypher.asmr.server.library.LibraryException
import de.axelcypher.asmr.server.library.StorageException
import de.axelcypher.asmr.server.requireAdmin
import de.axelcypher.asmr.server.viewer
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import de.axelcypher.asmr.server.library.MAX_IMAGE_PIXELS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

fun Route.libraryRoutes(services: Services) {
    route("/folders") {
        // Ein Ordner: direkte Unterordner (mit rekursiver Anzahl) und die Tracks darin.
        get {
            val user = call.currentUser()
            val viewer = call.viewer(services)
            val path = cleanFolder(call.request.queryParameters["path"].orEmpty())
            if (viewer.hiddenFolders.any { path == it || path.startsWith("$it/") }) notFound()

            // Auf dem NAS umbenannt oder verschoben? Dann vor der Antwort neu einlesen.
            if (services.scanner.isStale(path)) services.scanner.scan()
            val all = services.items.inFolder(viewer, path)
            val counts = all.filter { it.folder != path }.groupingBy { childName(path, it.folder) }.eachCount()
            // Admins sehen auch leere Ordner, damit sie Tracks hineinschieben können.
            val empty = if (user.isAdmin) {
                services.scanner.folders().filter { parentOf(it) == path }.map { it.substringAfterLast('/') }
            } else {
                emptyList()
            }
            val restricted = services.folderAccess.rules().map { it.path }.toSet()
            val ambientFolders = services.ambientFolders.list()
            val folders = (counts.keys + empty).distinct().sortedBy(String::lowercase).map { name ->
                val childPath = join(path, name)
                FolderDto(
                    path = childPath,
                    name = name,
                    itemCount = counts[name] ?: 0,
                    hasCover = folderCover(services, childPath) != null,
                    restricted = user.isAdmin && childPath in restricted,
                    isAmbient = childPath in ambientFolders,
                )
            }
            call.respond(FolderListing(path, folders, all.filter { it.folder == path }.withAmbient(ambientFolders)))
        }

        get("/cover") {
            val viewer = call.viewer(services)
            val path = cleanFolder(call.request.queryParameters["path"].orEmpty())
            if (viewer.hiddenFolders.any { path == it || path.startsWith("$it/") }) notFound()
            call.respondFile(services.storedFile(folderCover(services, path) ?: notFound()))
        }

        // Alle Ordner, als Ziel beim Verschieben.
        get("/all") {
            call.requireAdmin()
            call.respond(services.scanner.folders().sortedBy(String::lowercase))
        }

        post {
            call.requireAdmin()
            library { services.scanner.createFolder(call.receive<CreateFolderRequest>().path) }
            call.respond(HttpStatusCode.Created)
        }
    }

    route("/admin/access") {
        get {
            call.requireAdmin()
            val privatePlaylists = services.playlists.privateCounts()
            call.respond(
                AccessOverviewDto(
                    rules = services.folderAccess.rules(),
                    groups = services.users.knownGroups(),
                    users = services.users.list().map { it.toDto(privatePlaylists[it.id] ?: 0) },
                    ssoEnabled = services.sso != null,
                ),
            )
        }

        put {
            call.requireAdmin()
            val rule = call.receive<FolderAccessDto>()
            val typed = cleanFolder(rule.path)
            if (typed.isEmpty()) throw ApiException(HttpStatusCode.BadRequest, "Die oberste Ebene lässt sich nicht einschränken")
            // Ein Tippfehler ließe den gemeinten Ordner offen; Regeln zu verschwundenen Ordnern bleiben änderbar.
            val path = if (services.folderAccess.rules().any { it.path == typed }) typed else existingFolder(services, typed)
            services.folderAccess.set(rule.copy(path = path))
            call.respond(HttpStatusCode.NoContent)
        }

        delete {
            call.requireAdmin()
            val path = cleanFolder(call.request.queryParameters["path"].orEmpty())
            services.folderAccess.remove(path)
            call.respond(HttpStatusCode.NoContent)
        }
    }

    route("/creators/{name}") {
        get { call.respond(services.creators.get(call.creatorName())) }

        put {
            call.requireAdmin()
            val name = call.creatorName()
            services.creators.setLinks(name, call.receive<UpdateCreatorRequest>().links)
            call.respond(services.creators.get(name))
        }

        // Als Creator markieren: nur markierte erscheinen in der Creator-Reihe der App.
        put("/marked") {
            call.requireAdmin()
            val name = call.creatorName()
            services.creators.setCreator(name, true)
            call.respond(services.creators.get(name))
        }

        delete("/marked") {
            call.requireAdmin()
            val name = call.creatorName()
            services.creators.setCreator(name, false)
            call.respond(services.creators.get(name))
        }

        get("/avatar") {
            val avatar = services.creators.avatarPath(call.creatorName()) ?: notFound()
            call.respondFile(services.storedFile(avatar))
        }

        // Bild direkt im Body (z.B. aus der Galerie der App).
        put("/avatar") {
            call.requireAdmin()
            val name = call.creatorName()
            val bytes = call.receive<ByteArray>()
            services.creators.setAvatar(name, saveImage(services, avatarFileName(name), bytes))
            call.respond(services.creators.get(name))
        }

        // Profilbild vom YouTube-Kanal holen (erster YouTube-Link des Creators).
        post("/avatar/fetch") {
            call.requireAdmin()
            val name = call.creatorName()
            val url = services.creators.get(name).links.firstOrNull { it.label == "YouTube" }?.url
                ?: throw ApiException(HttpStatusCode.BadRequest, "Kein YouTube-Link hinterlegt")
            val temp = services.avatarDir.createDirectories().resolve("fetch-${sha256Hex(name).take(12)}.jpg")
            try {
                services.avatarFetcher.fetch(url, temp)
                services.creators.setAvatar(name, saveImage(services, avatarFileName(name), withContext(Dispatchers.IO) { temp.readBytes() }))
            } catch (e: DownloadException) {
                throw ApiException(HttpStatusCode.BadGateway, e.message ?: "Profilbild nicht gefunden")
            } catch (e: IOException) {
                // yt-dlp fehlt oder lässt sich nicht starten.
                throw StorageException(e)
            } finally {
                withContext(Dispatchers.IO) { Files.deleteIfExists(temp) }
            }
            call.respond(services.creators.get(name))
        }
    }
}

/** Gespeichert wird die Schreibweise der Bibliothek: eine Regel für `A//B` träfe sonst keinen Track. */
internal suspend fun existingFolder(services: Services, path: String): String =
    services.scanner.existingFolder(path) ?: throw ApiException(HttpStatusCode.NotFound, "Ordner nicht gefunden: $path")

private fun ApplicationCall.creatorName() =
    parameters["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: throw ApiException(HttpStatusCode.BadRequest, "Name fehlt")

private suspend fun library(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: LibraryException) {
        throw ApiException(HttpStatusCode.BadRequest, e.message ?: "Fehlgeschlagen")
    }
}

/** `cover.*` im Ordner, sonst das Profilbild des gleichnamigen Creators (typisch: ein Ordner pro Creator). */
private suspend fun folderCover(services: Services, path: String): String? =
    services.scanner.folderCover(path)
        ?: path.takeIf { it.isNotEmpty() }?.let { services.creators.avatarPath(it.substringAfterLast('/')) }

private fun avatarFileName(name: String) = "${sha256Hex(name.lowercase()).take(24)}.jpg"

/** Prüft und verkleinert das Bild, speichert es als JPEG im Bilderordner und liefert den gespeicherten Pfad. */
internal suspend fun saveImage(services: Services, fileName: String, bytes: ByteArray): String {
    val jpeg = toJpeg(services, bytes, AVATAR_SIZE)
    withContext(Dispatchers.IO) { services.avatarDir.createDirectories().resolve(fileName).writeBytes(jpeg) }
    services.scanner.imagesChanged()
    return Services.AVATAR_PREFIX + fileName
}

/** Liest JPEG, PNG, GIF, BMP oder WebP und liefert ein JPEG mit höchstens [maxSize] Pixeln Kantenlänge. */
internal suspend fun toJpeg(services: Services, bytes: ByteArray, maxSize: Int): ByteArray =
    imageSlots.withPermit { withContext(Dispatchers.IO) { convert(services, bytes, maxSize) } }

private suspend fun convert(services: Services, bytes: ByteArray, maxSize: Int): ByteArray {
    // Java kennt kein WebP, viele Webseiten liefern aber nur das.
    val isWebp = bytes.size > 12 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP"
    val readable = if (isWebp) webpToPng(services, bytes) else bytes
    val image = readable?.let { readImage(it, maxSize) } ?: throw ApiException(HttpStatusCode.BadRequest, "Kein lesbares Bild (JPEG, PNG oder WebP, höchstens 50 Megapixel)")
    val turn = if (isWebp) Turn.NONE else jpegTurn(bytes)
    val scale = minOf(1.0, maxSize.toDouble() / maxOf(image.width, image.height))
    val width = (image.width * scale).toInt().coerceAtLeast(1)
    val height = (image.height * scale).toInt().coerceAtLeast(1)
    // JPEG kennt keine Transparenz: auf RGB zeichnen.
    val rgb = if (turn.quarters % 2 == 0) BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    else BufferedImage(height, width, BufferedImage.TYPE_INT_RGB)
    rgb.createGraphics().apply {
        setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        translate(rgb.width / 2.0, rgb.height / 2.0)
        rotate(turn.quarters * Math.PI / 2)
        if (turn.mirrored) scale(-1.0, 1.0)
        translate(-width / 2.0, -height / 2.0)
        drawImage(image, 0, 0, width, height, java.awt.Color.BLACK, null)
        dispose()
    }
    return ByteArrayOutputStream().also { ImageIO.write(rgb, "jpg", it) }.toByteArray()
}

/** Vierteldrehungen im Uhrzeigersinn, nach dem Spiegeln an der Senkrechten. */
private class Turn(val quarters: Int, val mirrored: Boolean) {
    companion object {
        val NONE = Turn(0, false)
    }
}

/** Handys speichern Hochkantfotos quer und vermerken die Drehung nur in den EXIF-Daten, die ImageIO nicht beachtet. */
private fun jpegTurn(bytes: ByteArray): Turn = when (runCatching { exifOrientation(bytes) }.getOrNull()) {
    2 -> Turn(0, true)
    3 -> Turn(2, false)
    4 -> Turn(2, true)
    5 -> Turn(3, true)
    6 -> Turn(1, false)
    7 -> Turn(1, true)
    8 -> Turn(3, false)
    else -> Turn.NONE
}

private fun exifOrientation(bytes: ByteArray): Int? {
    val data = ByteBuffer.wrap(bytes)
    if (data.getShort(0) != 0xFFD8.toShort()) return null
    var segment = 2
    while (true) {
        val marker = data.getShort(segment).toInt() and 0xFFFF
        if (marker !in 0xFFE0..0xFFEF && marker != 0xFFFE) return null
        if (marker == 0xFFE1 && String(bytes, segment + 4, 4, Charsets.ISO_8859_1) == "Exif") break
        segment += 2 + (data.getShort(segment + 2).toInt() and 0xFFFF)
    }
    val tiff = segment + 10
    data.order(if (bytes[tiff] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
    val directory = tiff + data.getInt(tiff + 4)
    return (0 until data.getShort(directory)).map { directory + 2 + it * 12 }
        .firstOrNull { data.getShort(it) == 0x0112.toShort() }
        ?.let { data.getShort(it + 8).toInt() }
}

private suspend fun webpToPng(services: Services, bytes: ByteArray): ByteArray? {
    val temp = Files.createTempFile("asmr-image", ".webp")
    try {
        temp.writeBytes(bytes)
        return services.extractor.webpToPng(temp)
    } finally {
        Files.deleteIfExists(temp)
    }
}

/** null, wenn es kein Bild ist; prüft die Maße vor dem Entpacken und überspringt Pixel, die [maxSize] nicht braucht. */
private fun readImage(bytes: ByteArray, maxSize: Int): BufferedImage? = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
    val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
    try {
        reader.input = stream
        val pixels = runCatching { reader.getWidth(0).toLong() * reader.getHeight(0) }.getOrNull() ?: return null
        if (pixels > MAX_IMAGE_PIXELS) throw ApiException(HttpStatusCode.BadRequest, "Bild zu groß (höchstens 50 Megapixel)")
        val step = (maxOf(reader.getWidth(0), reader.getHeight(0)) / (maxSize * 3 / 2)).coerceAtLeast(1)
        val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
        runCatching { reader.read(0, param) }.getOrNull()
    } finally {
        reader.dispose()
    }
}

/** Ein entpacktes Bild kann über 100 MB belegen. */
private val imageSlots = Semaphore(2)
private const val AVATAR_SIZE = 512

internal fun cleanFolder(path: String) =
    path.replace('\\', '/').trim().split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")

private fun parentOf(path: String) = path.substringBeforeLast('/', missingDelimiterValue = "")

private fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

/** Erster Pfadteil von [folder] unterhalb von [parent]. */
private fun childName(parent: String, folder: String): String =
    (if (parent.isEmpty()) folder else folder.removePrefix("$parent/")).substringBefore('/')
