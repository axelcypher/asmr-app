package de.axelcypher.asmr.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.data.api.AsmrClient
import de.axelcypher.asmr.data.settings.PlaybackSettings
import de.axelcypher.asmr.data.settings.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Ein laufender Sleep-Timer: um [endsAt] (Uhrzeit in ms) ist alles still. */
data class SleepTimerState(val endsAt: Long, val fadeMillis: Long, val isFading: Boolean = false)

data class PlayerState(
    val queue: List<ItemDto> = emptyList(),
    val current: ItemDto? = null,
    /** Wiedergabe ist an, auch wenn nur noch Zusatzspuren laufen oder gerade geladen wird. */
    val isPlaying: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val shuffle: Boolean = false,
    /** Zustand der Hauptspur (Spur 1). */
    val status: TrackStatus = TrackStatus.Paused,
)

/**
 * Mehrere Player: die Hauptspur (steckt in der MediaSession, also Lockscreen und Benachrichtigung)
 * und [LAYER_COUNT] Zusatzspuren im Endlos-Loop mit eigener Lautstärke. Die Zusatzspuren folgen
 * Play/Pause der Hauptspur und laufen weiter, wenn sie zu Ende ist. Der Sleep-Timer blendet alle aus.
 *
 * Lebt so lange wie der Prozess; alle Aufrufe auf dem Main-Thread.
 */
@OptIn(UnstableApi::class)
class PlaybackEngine(
    context: Context,
    private val sessionStore: SessionStore,
    val settings: PlaybackSettings,
    /** Liest heruntergeladene Tracks lokal, alles andere vom Server (mit Session-Token). */
    val dataSourceFactory: DataSource.Factory,
) {
    private val scope: CoroutineScope = MainScope()

    val mainPlayer: ExoPlayer = buildPlayer(context, handleAudioFocus = true)
        .apply { setHandleAudioBecomingNoisy(true) }

    // Kein eigener Audio-Fokus, sonst würden sich die Player gegenseitig pausieren.
    private val layerPlayers: List<ExoPlayer> = List(LAYER_COUNT) {
        buildPlayer(context, handleAudioFocus = false).apply { repeatMode = Player.REPEAT_MODE_ONE }
    }

    /**
     * Großer Puffer (Audio ist klein) überbrückt WLAN-Löcher; die Retry-Policy gibt bei Netzwerkfehlern
     * nicht auf, und [recoverOnError] startet nach einem Fehler trotzdem an derselben Stelle neu.
     */
    private fun buildPlayer(context: Context, handleAudioFocus: Boolean): ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(dataSourceFactory).setLoadErrorHandlingPolicy(PatientLoadErrorPolicy()),
        )
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, 2_500, 5_000)
                .setTargetBufferBytes(TARGET_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build(),
        )
        .setAudioAttributes(audioAttributes(), handleAudioFocus)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setSeekBackIncrementMs(SEEK_STEP_MS)
        .setSeekForwardIncrementMs(SEEK_STEP_MS)
        .build()
        .also(::recoverOnError)

    /** Nach Netzwerkfehlern mit wachsender Pause (bis 30 s) an derselben Stelle neu ansetzen. */
    private fun recoverOnError(player: ExoPlayer) {
        var attempts = 0
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (!isRecoverable(error.errorCode)) return
                attempts++
                scope.launch {
                    delay((attempts * 5_000L).coerceAtMost(30_000L))
                    // Ohne play(): wer inzwischen pausiert hat, will nichts mehr hören.
                    if (player.playerError != null) player.prepare()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) attempts = 0
            }
        })
    }

    private val _player = MutableStateFlow(PlayerState())
    val player: StateFlow<PlayerState> = _player

    /** Zusatzspuren nach Platz; null = Platz ist frei. */
    private val _layers = MutableStateFlow<List<LayerState?>>(List(LAYER_COUNT) { null })
    val layers: StateFlow<List<LayerState?>> = _layers

    private val _sleepTimer = MutableStateFlow<SleepTimerState?>(null)
    val sleepTimer: StateFlow<SleepTimerState?> = _sleepTimer

    private var timerJob: Job? = null

    init {
        mainPlayer.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = syncState()

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = syncLayers()

            // Vorübergehend kein Audio-Fokus (Anruf, Navigation): Zusatzspuren schweigen mit.
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) = syncLayers()
        })
        layerPlayers.forEach { player ->
            player.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = syncState()
            })
        }
        scope.launch {
            val stored = settings.layers.first()
            _layers.update { current ->
                current.mapIndexed { slot, layer ->
                    layer ?: stored.getOrNull(slot)?.let { LayerState(it.item, it.volume, enabled = false) }
                }
            }
        }
    }

    // --- Hauptspur ------------------------------------------------------------------------------

    fun play(queue: List<ItemDto>, startIndex: Int) {
        scope.launch {
            val session = sessionStore.current() ?: return@launch
            mainPlayer.setMediaItems(queue.map { it.toMediaItem(session.serverUrl) }, startIndex, 0L)
            mainPlayer.prepare()
            mainPlayer.play()
            _player.update { it.copy(queue = queue) }
            syncState()
        }
    }

    /**
     * Ambiente-Kachel angetippt: läuft schon etwas, wird der Track zur Zusatzspur (Rückgabe: ihr Platz);
     * sonst spielt er allein im Loop (als Hauptspur, damit Benachrichtigung und Hintergrund-Wiedergabe
     * greifen) und die Rückgabe ist null.
     */
    fun playAmbient(item: ItemDto): Int? {
        if (_player.value.isPlaying) return slotFor(_layers.value, item.id).also { setLayer(it, item) }
        play(listOf(item), 0)
        mainPlayer.repeatMode = Player.REPEAT_MODE_ONE
        return null
    }

    /** Ersetzt einen Track in der Warteschlange (z.B. nach Favorit-Umschalten), ohne die Wiedergabe zu stören. */
    fun updateQueueItem(item: ItemDto) {
        _player.update { state ->
            state.copy(
                queue = state.queue.map { if (it.id == item.id) item else it },
                current = if (state.current?.id == item.id) item else state.current,
            )
        }
    }

    fun togglePlay() {
        if (_player.value.isPlaying) {
            mainPlayer.pause()
        } else {
            if (mainPlayer.playbackState == Player.STATE_ENDED) mainPlayer.seekToDefaultPosition()
            mainPlayer.play()
        }
    }

    fun seekBack() = mainPlayer.seekBack()
    fun seekForward() = mainPlayer.seekForward()
    fun seekTo(positionMs: Long) = mainPlayer.seekTo(positionMs)
    fun next() = mainPlayer.seekToNextMediaItem()
    fun previous() = mainPlayer.seekToPreviousMediaItem()

    /** Aus → alle → einzeln → aus. */
    fun cycleRepeatMode() {
        mainPlayer.repeatMode = when (mainPlayer.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun toggleShuffle() {
        mainPlayer.shuffleModeEnabled = !mainPlayer.shuffleModeEnabled
    }

    val positionMs get() = mainPlayer.currentPosition
    val durationMs get() = mainPlayer.duration.takeIf { it != C.TIME_UNSET }

    // --- Zusatzspuren ---------------------------------------------------------------------------

    /** Legt [item] auf den Platz [slot] und schaltet ihn ein; die Lautstärke des Platzes bleibt. */
    fun setLayer(slot: Int, item: ItemDto) {
        val current = _layers.value[slot]
        val volume = current?.volume ?: DEFAULT_LAYER_VOLUME
        updateLayer(slot) { LayerState(item, volume, enabled = true) }
        scope.launch {
            settings.saveLayer(slot, item, volume)
            if (current?.item?.id != item.id || layerPlayers[slot].mediaItemCount == 0) loadLayer(slot, item)
            syncLayers()
        }
    }

    fun toggleLayer(slot: Int) {
        val layer = _layers.value[slot] ?: return
        updateLayer(slot) { it?.copy(enabled = !it.enabled) }
        scope.launch {
            val player = layerPlayers[slot]
            if (!layer.enabled) {
                if (player.mediaItemCount == 0) loadLayer(slot, layer.item) else if (player.playerError != null) player.prepare()
            }
            syncLayers()
        }
    }

    /** Nur hörbar machen; gespeichert wird mit [saveLayerVolume], wenn der Regler losgelassen ist. */
    fun setLayerVolume(slot: Int, volume: Float) {
        updateLayer(slot) { it?.copy(volume = volume) }
        if (_sleepTimer.value?.isFading != true) layerPlayers[slot].volume = volume
    }

    fun saveLayerVolume(slot: Int) {
        val layer = _layers.value[slot] ?: return
        scope.launch { settings.saveLayer(slot, layer.item, layer.volume) }
    }

    fun clearLayer(slot: Int) {
        updateLayer(slot) { null }
        layerPlayers[slot].stop()
        layerPlayers[slot].clearMediaItems()
        syncState()
        scope.launch { settings.clearLayer(slot) }
    }

    private fun updateLayer(slot: Int, change: (LayerState?) -> LayerState?) =
        _layers.update { layers -> layers.mapIndexed { index, layer -> if (index == slot) change(layer) else layer } }

    private suspend fun loadLayer(slot: Int, item: ItemDto) {
        val session = sessionStore.current() ?: return
        // Inzwischen entfernt oder durch einen anderen Sound ersetzt?
        if (_layers.value[slot]?.item?.id != item.id) return
        layerPlayers[slot].setMediaItem(item.toMediaItem(session.serverUrl))
        layerPlayers[slot].prepare()
    }

    /** Zusatzspuren laufen, solange die Hauptspur abspielen will (auch nach deren Ende). */
    private fun syncLayers() {
        val mainWants = mainPlayer.playWhenReady &&
            mainPlayer.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        layerPlayers.forEachIndexed { slot, player ->
            val layer = _layers.value[slot]
            player.playWhenReady = layer?.enabled == true && mainWants
            if (_sleepTimer.value?.isFading != true) player.volume = layer?.volume ?: 0f
        }
        syncState()
    }

    // --- Sleep-Timer ----------------------------------------------------------------------------

    fun startSleepTimer(duration: Duration) {
        scope.launch {
            val fade = minOf(settings.fadeMinutes.first().minutes, duration)
            schedule(System.currentTimeMillis() + duration.inWholeMilliseconds, fade.inWholeMilliseconds)
        }
    }

    /** Endet mit dem aktuellen Titel (bei Loop auf einzeln: nach dem aktuellen Durchlauf). */
    fun sleepAtEndOfTrack() {
        val remaining = (durationMs ?: return) - positionMs
        if (remaining > 0) startSleepTimer(remaining.milliseconds)
    }

    fun extendSleepTimer(by: Duration = 10.minutes) {
        val timer = _sleepTimer.value ?: return
        restoreVolumes()
        schedule(maxOf(timer.endsAt, System.currentTimeMillis()) + by.inWholeMilliseconds, timer.fadeMillis)
    }

    fun cancelSleepTimer() {
        timerJob?.cancel()
        _sleepTimer.value = null
        restoreVolumes()
    }

    private fun schedule(endsAt: Long, fadeMillis: Long) {
        timerJob?.cancel()
        _sleepTimer.value = SleepTimerState(endsAt, fadeMillis)
        timerJob = scope.launch {
            delay(endsAt - fadeMillis - System.currentTimeMillis())
            _sleepTimer.update { it?.copy(isFading = true) }
            val mainStart = mainPlayer.volume
            val layerStarts = layerPlayers.map { it.volume }
            while (isActive) {
                val left = endsAt - System.currentTimeMillis()
                if (left <= 0) break
                val factor = left.toFloat() / fadeMillis.coerceAtLeast(1)
                mainPlayer.volume = mainStart * factor
                layerPlayers.forEachIndexed { slot, player -> player.volume = layerStarts[slot] * factor }
                delay(FADE_STEP_MS)
            }
            mainPlayer.pause()
            layerPlayers.forEach { it.pause() }
            _sleepTimer.value = null
            restoreVolumes()
        }
    }

    private fun restoreVolumes() {
        mainPlayer.volume = 1f
        layerPlayers.forEachIndexed { slot, player -> player.volume = _layers.value[slot]?.volume ?: 0f }
    }

    // --- Intern ---------------------------------------------------------------------------------

    private fun syncState() {
        _layers.update { layers ->
            layers.mapIndexed { slot, layer -> layer?.copy(status = trackStatus(layerPlayers[slot].facts(), layer.enabled)) }
        }
        val status = trackStatus(mainPlayer.facts())
        val layersActive = _layers.value.any { it?.status == TrackStatus.Playing || it?.status == TrackStatus.Loading }
        val queue = _player.value.queue
        val currentId = mainPlayer.currentMediaItem?.mediaId
        _player.update {
            it.copy(
                current = queue.firstOrNull { item -> item.id.toString() == currentId },
                isPlaying = status == TrackStatus.Playing || status == TrackStatus.Loading || layersActive,
                status = status,
                repeatMode = mainPlayer.repeatMode,
                shuffle = mainPlayer.shuffleModeEnabled,
            )
        }
    }

    private fun Player.facts() = PlayerFacts(
        isPlaying = isPlaying,
        wantsToPlay = playWhenReady && playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE,
        hasEnded = playbackState == Player.STATE_ENDED,
        hasError = playerError != null,
    )

    private fun ItemDto.toMediaItem(serverUrl: String) = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(AsmrClient.audioUrl(serverUrl, id).toUri())
        .setCustomCacheKey(OfflineStore.cacheKey(id))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(creator)
                .setArtworkUri(if (hasCover) AsmrClient.coverUrl(serverUrl, id).toUri() else null)
                .build(),
        )
        .build()

    private companion object {
        const val SEEK_STEP_MS = 15_000L
        const val MIN_BUFFER_MS = 60_000
        const val MAX_BUFFER_MS = 30 * 60_000
        const val TARGET_BUFFER_BYTES = 64 * 1024 * 1024
        const val FADE_STEP_MS = 250L

        fun audioAttributes() = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
    }
}
