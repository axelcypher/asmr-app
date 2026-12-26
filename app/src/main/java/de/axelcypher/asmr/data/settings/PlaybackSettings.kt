package de.axelcypher.asmr.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import de.axelcypher.asmr.api.ApiJson
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.playback.DEFAULT_LAYER_VOLUME
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class StoredLayer(val item: ItemDto, val volume: Float)

enum class UpdateChannel { STABLE, NIGHTLY }

/** Einstellungen, die beim nächsten Einschlafen wieder da sein sollen. */
class PlaybackSettings(private val dataStore: DataStore<Preferences>) {

    /** Zusatzspuren nach Platz (Spur 2, Spur 3); null = nichts gespeichert. */
    val layers: Flow<List<StoredLayer?>> = dataStore.data.map { prefs ->
        LAYER_KEYS.map { keys ->
            val item = prefs[keys.item]?.let { runCatching { ApiJson.decodeFromString<ItemDto>(it) }.getOrNull() }
            item?.let { StoredLayer(it, prefs[keys.volume] ?: DEFAULT_LAYER_VOLUME) }
        }
    }

    val mainVolume: Flow<Float> = dataStore.data.map { it[MAIN_VOLUME] ?: 1f }

    val fadeMinutes: Flow<Int> = dataStore.data.map { it[FADE_MINUTES] ?: DEFAULT_FADE_MINUTES }

    val updateChannel: Flow<UpdateChannel> = dataStore.data.map { prefs ->
        prefs[UPDATE_CHANNEL]?.let { runCatching { UpdateChannel.valueOf(it) }.getOrNull() } ?: UpdateChannel.STABLE
    }

    suspend fun saveLayer(slot: Int, item: ItemDto, volume: Float) {
        dataStore.edit {
            it[LAYER_KEYS[slot].item] = ApiJson.encodeToString(ItemDto.serializer(), item)
            it[LAYER_KEYS[slot].volume] = volume
        }
    }

    suspend fun clearLayer(slot: Int) {
        dataStore.edit { it.remove(LAYER_KEYS[slot].item) }
    }

    suspend fun saveMainVolume(volume: Float) {
        dataStore.edit { it[MAIN_VOLUME] = volume }
    }

    suspend fun setFadeMinutes(minutes: Int) {
        dataStore.edit { it[FADE_MINUTES] = minutes }
    }

    suspend fun setUpdateChannel(channel: UpdateChannel) {
        dataStore.edit { it[UPDATE_CHANNEL] = channel.name }
    }

    private class LayerKeys(prefix: String) {
        val item = stringPreferencesKey("${prefix}_item")
        val volume = floatPreferencesKey("${prefix}_volume")
    }

    private companion object {
        const val DEFAULT_FADE_MINUTES = 3

        // Spur 2 behält die Schlüssel aus der Zeit mit nur einer Ambient-Spur.
        val LAYER_KEYS = listOf("ambient", "layer3").map(::LayerKeys)
        val MAIN_VOLUME = floatPreferencesKey("main_volume")
        val FADE_MINUTES = intPreferencesKey("fade_minutes")
        val UPDATE_CHANNEL = stringPreferencesKey("update_channel")
    }
}
