package de.axelcypher.asmr.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.SkipDto
import de.axelcypher.asmr.data.api.AsmrClient
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/** Stand eines Downloads für die Oberfläche. */
data class OfflineState(val downloaded: Boolean, val percent: Int)

/**
 * Heruntergeladene Tracks für die Wiedergabe ohne Server. Audio liegt im Media3-Cache (abgelegt unter
 * dem Schlüssel `item-<id>`, unabhängig von der Server-URL), das Cover als Datei daneben; die
 * Track-Daten selbst stecken im Download, damit die Offline-Liste ohne Server auskommt.
 */
@OptIn(UnstableApi::class)
class OfflineStore(
    private val context: Context,
    private val client: AsmrClient,
    /** Hängt das Session-Token an; dieselbe Factory nutzt der Player. */
    upstream: DataSource.Factory,
) {
    private val databaseProvider = StandaloneDatabaseProvider(context)

    /** Dieselbe Tabelle, in der auch der [downloadManager] seine Downloads führt. */
    private val index = DefaultDownloadIndex(databaseProvider)

    // Downloads werden nie automatisch verdrängt; gelöscht wird nur auf Wunsch.
    private val cache = SimpleCache(File(context.filesDir, "offline-audio"), NoOpCacheEvictor(), databaseProvider)
    private val coverDir = File(context.filesDir, "offline-covers").apply { mkdirs() }

    val downloadManager = DownloadManager(context, databaseProvider, cache, upstream, Executors.newFixedThreadPool(2))
        .apply { maxParallelDownloads = 2 }

    /** Liest zuerst aus den Downloads, sonst vom Server; gestreamtes Audio wird nicht zwischengespeichert. */
    val playbackDataSourceFactory: DataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(upstream)
        .setCacheWriteDataSinkFactory(null)

    private val _states = MutableStateFlow<Map<Long, OfflineState>>(emptyMap())
    val states: StateFlow<Map<Long, OfflineState>> = _states

    private val _items = MutableStateFlow<List<ItemDto>>(emptyList())

    /** Vollständig heruntergeladene Tracks, alphabetisch. */
    val items: StateFlow<List<ItemDto>> = _items

    init {
        downloadManager.addListener(object : DownloadManager.Listener {
            override fun onInitialized(downloadManager: DownloadManager) = refresh()
            override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) =
                refresh()
            override fun onDownloadRemoved(manager: DownloadManager, download: Download) = refresh()
        })
        downloadManager.resumeDownloads()
    }

    /** Startet den Download von Audio (im Hintergrund-Dienst) und Cover. */
    suspend fun download(item: ItemDto, serverUrl: String) {
        if (item.hasCover) {
            runCatching {
                val bytes = client.httpClient.get(AsmrClient.coverUrl(serverUrl, item.id)).readRawBytes()
                withContext(Dispatchers.IO) { coverFile(item.id).writeBytes(bytes) }
            }
        }
        val request = DownloadRequest.Builder(item.id.toString(), AsmrClient.audioUrl(serverUrl, item.id).toUri())
            .setCustomCacheKey(cacheKey(item.id))
            .setData(ApiJson.encodeToString(ItemDto.serializer(), item).toByteArray())
            .build()
        DownloadService.sendAddDownload(context, AsmrDownloadService::class.java, request, false)
    }

    /**
     * Holt für [ids] die aktuellen Marker und merkt sie sich bei den Downloads, damit sie auch ohne Server
     * gelten. null, wenn der Server nicht antwortet.
     */
    suspend fun latestSkips(ids: List<Long>): Map<Long, List<SkipDto>>? {
        val latest = try {
            // Lange Playlists passen sonst nicht in eine Adresse.
            ids.distinct().chunked(SKIPS_PER_REQUEST).map { client.skips(it) }.fold(emptyMap<Long, List<SkipDto>>()) { all, part -> all + part }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        updateDownloads(latest)
        return latest
    }

    /** Marker aller Downloads auffrischen, solange der Server erreichbar ist. */
    suspend fun refreshSkips() {
        val ids = _states.value.keys.toList()
        if (ids.isNotEmpty()) latestSkips(ids)
    }

    private suspend fun updateDownloads(latest: Map<Long, List<SkipDto>>) {
        val changed = _items.value.mapNotNull { item ->
            latest[item.id]?.takeIf { it != item.skips }?.let { item.copy(skips = it) }
        }
        if (changed.isEmpty()) return
        withContext(Dispatchers.IO) {
            changed.forEach { item ->
                val download = index.getDownload(item.id.toString())?.takeIf { it.state == Download.STATE_COMPLETED } ?: return@forEach
                // Direkt in den Index: über den DownloadManager finge der fertige Download noch einmal an.
                index.putDownload(download.withItem(item))
            }
        }
        refresh()
    }

    private fun Download.withItem(item: ItemDto): Download {
        val updated = DownloadRequest.Builder(request.id, request.uri)
            .setMimeType(request.mimeType)
            .setCustomCacheKey(request.customCacheKey)
            .setStreamKeys(request.streamKeys)
            .setKeySetId(request.keySetId)
            .setData(ApiJson.encodeToString(ItemDto.serializer(), item).toByteArray())
            .build()
        return Download(updated, state, startTimeMs, System.currentTimeMillis(), contentLength, stopReason, failureReason)
    }

    fun remove(itemId: Long) {
        DownloadService.sendRemoveDownload(context, AsmrDownloadService::class.java, itemId.toString(), false)
        coverFile(itemId).delete()
    }

    /** Lokales Cover eines heruntergeladenen Tracks, sonst null. */
    fun coverFile(itemId: Long): File = File(coverDir, "$itemId.jpg")

    fun localCover(itemId: Long): File? = coverFile(itemId).takeIf { it.isFile }

    private fun refresh() {
        val downloads = buildList {
            downloadManager.downloadIndex.getDownloads().use { cursor ->
                while (cursor.moveToNext()) add(cursor.download)
            }
        }
        _states.value = downloads.associate { download ->
            download.request.id.toLong() to OfflineState(
                downloaded = download.state == Download.STATE_COMPLETED,
                percent = download.percentDownloaded.takeIf { it >= 0 }?.toInt() ?: 0,
            )
        }
        _items.value = downloads.filter { it.state == Download.STATE_COMPLETED }
            .mapNotNull { runCatching { ApiJson.decodeFromString<ItemDto>(String(it.request.data)) }.getOrNull() }
            .sortedBy { it.title.lowercase() }
    }

    companion object {
        private const val SKIPS_PER_REQUEST = 200

        fun cacheKey(itemId: Long) = "item-$itemId"
    }
}
