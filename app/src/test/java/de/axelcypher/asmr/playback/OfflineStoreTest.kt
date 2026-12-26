package de.axelcypher.asmr.playback

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.SkipDto
import de.axelcypher.asmr.api.SkipsDto
import de.axelcypher.asmr.data.api.AsmrClient
import de.axelcypher.asmr.data.settings.Session
import de.axelcypher.asmr.data.settings.SessionStore
import io.ktor.client.engine.okhttp.OkHttp
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OfflineStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `fertiger download bekommt neue marker und bleibt fertig`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val item = ItemDto(1, "Regen", null, 300.0, emptyList(), false, false, null, 0)
        val request = DownloadRequest.Builder("1", "http://asmr.test/1".toUri())
            .setCustomCacheKey(OfflineStore.cacheKey(1))
            .setData(ApiJson.encodeToString(ItemDto.serializer(), item).toByteArray())
            .build()
        val index = DefaultDownloadIndex(StandaloneDatabaseProvider(context))
        index.putDownload(Download(request, Download.STATE_COMPLETED, 5, 5, 1_000, 0, Download.FAILURE_REASON_NONE))

        val skips = listOf(SkipDto(0.0, 12.5))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/items/skips") { exchange ->
            val body = ApiJson.encodeToString(SkipsDto.serializer(), SkipsDto(mapOf(1L to skips))).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val session = SessionStore(PreferenceDataStoreFactory.create { folder.root.resolve("session.preferences_pb") })
        session.save(Session("http://127.0.0.1:${server.address.port}", "test", "token"))
        val store = OfflineStore(context, AsmrClient(OkHttp.create(), session), { ByteArrayDataSource(ByteArray(0)) })
        try {
            repeat(200) {
                if (store.items.value.isNotEmpty()) return@repeat
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(listOf(item), store.items.value)

            store.refreshSkips()
            assertEquals(skips, store.items.value.single().skips)
            val saved = index.getDownload("1")!!
            assertEquals(Download.STATE_COMPLETED, saved.state)
            assertEquals(OfflineStore.cacheKey(1), saved.request.customCacheKey)
            assertEquals(1_000L, saved.contentLength)
        } finally {
            server.stop(0)
        }
        // Ohne Server bleiben die bekannten Marker.
        assertNull(store.latestSkips(listOf(1)))
        assertEquals(skips, store.items.value.single().skips)
        store.downloadManager.release()
    }
}
