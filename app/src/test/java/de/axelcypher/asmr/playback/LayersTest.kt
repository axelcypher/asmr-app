package de.axelcypher.asmr.playback

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.data.settings.PlaybackSettings
import de.axelcypher.asmr.data.settings.StoredLayer
import de.axelcypher.asmr.ui.player.playingCount
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LayersTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun item(id: Long) = ItemDto(id, "Track $id", null, 60.0, emptyList(), false, false, null, 0)
    private fun layer(id: Long, enabled: Boolean = true, status: TrackStatus = TrackStatus.Playing) =
        LayerState(item(id), 0.5f, enabled, status)

    @Test
    fun `neuer sound nimmt den passenden platz`() {
        assertEquals(0, slotFor(listOf(null, null), 1))
        assertEquals(1, slotFor(listOf(layer(1), null), 2))
        // Liegt er schon auf einer Spur, wird er nicht doppelt gestartet.
        assertEquals(1, slotFor(listOf(null, layer(2)), 2))
        // Alles belegt: erst eine ausgeschaltete Spur, sonst Spur 3.
        assertEquals(0, slotFor(listOf(layer(1, enabled = false), layer(2)), 3))
        assertEquals(1, slotFor(listOf(layer(1), layer(2)), 3))
    }

    @Test
    fun `status sagt, was man hoert`() {
        val playing = PlayerFacts(isPlaying = true, wantsToPlay = true)
        assertEquals(TrackStatus.Playing, trackStatus(playing))
        assertEquals(TrackStatus.Off, trackStatus(playing, enabled = false))
        assertEquals(TrackStatus.Loading, trackStatus(PlayerFacts(isPlaying = false, wantsToPlay = true)))
        assertEquals(TrackStatus.Paused, trackStatus(PlayerFacts(isPlaying = false, wantsToPlay = false)))
        assertEquals(TrackStatus.Ended, trackStatus(PlayerFacts(isPlaying = false, wantsToPlay = true, hasEnded = true)))
        assertEquals(TrackStatus.Error, trackStatus(PlayerFacts(isPlaying = false, wantsToPlay = true, hasError = true)))
    }

    @Test
    fun `gezaehlt werden nur laufende spuren`() {
        val main = PlayerState(current = item(1), status = TrackStatus.Playing)
        assertEquals(3, playingCount(main, listOf(layer(2), layer(3))))
        assertEquals(1, playingCount(main, listOf(layer(2, status = TrackStatus.Loading), null)))
        assertEquals(1, playingCount(main.copy(status = TrackStatus.Ended), listOf(layer(2), null)))
        assertEquals(0, playingCount(PlayerState(), listOf(null, null)))
    }

    @Test
    fun `alte ambient-spur bleibt als spur 2 erhalten`() = runTest {
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.newFile("s.preferences_pb").also { it.delete() } }
        store.edit {
            it[stringPreferencesKey("ambient_item")] = ApiJson.encodeToString(ItemDto.serializer(), item(7))
            it[floatPreferencesKey("ambient_volume")] = 0.3f
        }
        val settings = PlaybackSettings(store)
        assertEquals(listOf(StoredLayer(item(7), 0.3f), null), settings.layers.first())

        settings.saveLayer(1, item(8), 0.9f)
        settings.clearLayer(0)
        assertEquals(listOf(null, StoredLayer(item(8), 0.9f)), settings.layers.first())
    }
}
