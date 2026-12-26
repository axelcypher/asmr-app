package de.axelcypher.asmr.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.SkipDto
import de.axelcypher.asmr.data.api.AsmrClient
import de.axelcypher.asmr.data.settings.PlaybackSettings
import de.axelcypher.asmr.data.settings.SessionStore
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
    /** Lautstärke der Hauptspur, zum Abmischen gegen die Zusatzspuren. */
    val volume: Float = 1f,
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
    private val renderersFactory: RenderersFactory = DefaultRenderersFactory(context),
    /** Aktuelle Marker vom Server; null, wenn er nicht antwortet. */
    private val latestSkips: suspend (List<Long>) -> Map<Long, List<SkipDto>>? = { null },
) {
    private val scope: CoroutineScope = MainScope()

    private val sourceFactory = DefaultMediaSourceFactory(dataSourceFactory).setLoadErrorHandlingPolicy(PatientLoadErrorPolicy())

    /** Für einen beschnittenen Track; seine Teile teilen sich den Index der Datei. */
    private fun trimmedFactory() =
        DefaultMediaSourceFactory(dataSourceFactory, ExactSeekExtractors()).setLoadErrorHandlingPolicy(PatientLoadErrorPolicy())

    val mainPlayer: ExoPlayer = buildPlayer(context, handleAudioFocus = true, TARGET_BUFFER_BYTES)
        .apply { setHandleAudioBecomingNoisy(true) }

    // Kein eigener Audio-Fokus, sonst würden sich die Player gegenseitig pausieren.
    private val layerPlayers: List<ExoPlayer> = List(LAYER_COUNT) {
        buildPlayer(context, handleAudioFocus = false, LAYER_BUFFER_BYTES).apply { repeatMode = Player.REPEAT_MODE_ONE }
    }

    /**
     * Großer Puffer (Audio ist klein) überbrückt WLAN-Löcher; die Retry-Policy gibt bei Netzwerkfehlern
     * nicht auf, und [recoverOnError] startet nach einem Fehler trotzdem an derselben Stelle neu.
     */
    private fun buildPlayer(context: Context, handleAudioFocus: Boolean, bufferBytes: Int): ExoPlayer = ExoPlayer.Builder(context, renderersFactory)
        .setMediaSourceFactory(sourceFactory)
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, 2_500, 5_000)
                .setTargetBufferBytes(bufferBytes)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build(),
        )
        .setAudioAttributes(audioAttributes(), handleAudioFocus)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setSeekBackIncrementMs(SEEK_STEP_MS)
        .setSeekForwardIncrementMs(SEEK_STEP_MS)
        .build()
        .also(::recoverOnError)

    /**
     * Nach Netzwerkfehlern mit wachsender Pause (bis 30 s) an derselben Stelle neu ansetzen; ein
     * kaputter oder gelöschter Titel hält die Warteschlange nicht auf.
     */
    private fun recoverOnError(player: ExoPlayer) {
        var attempts = 0
        var skipped = 0
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // Vom Server dauerhaft abgelehnt, z.B. gelöscht; kann aber auch an einem Neustart liegen.
                val refused = isRefused(error.errorCode)
                if (refused || !isRecoverable(error.errorCode)) {
                    // Höchstens eine Runde, falls (bei Loop: Alle) gar nichts abspielbar ist.
                    if (player.hasNextMediaItem() && player.repeatMode != Player.REPEAT_MODE_ONE && ++skipped < player.mediaItemCount) {
                        player.seekToNextMediaItem()
                        player.prepare()
                        return
                    }
                    if (!refused) return
                }
                attempts++
                scope.launch {
                    delay(if (refused) REFUSED_RETRY_MS else (attempts * 5_000L).coerceAtMost(30_000L))
                    // Während eines Anrufs bekäme die Hauptspur keinen Audio-Fokus und alles bliebe danach still.
                    while (focus.suppressed) delay(FOCUS_POLL_MS)
                    // Wer inzwischen pausiert oder die Spur ausgeschaltet hat, will nichts mehr laden;
                    // das nächste Play setzt dann neu an.
                    if (player.playerError != null && player.playWhenReady) player.prepare()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    attempts = 0
                    skipped = 0
                }
            }
        })
    }

    /** Für die MediaSession: gilt als laufend, solange noch eine Zusatzspur spielt. */
    val sessionPlayer = MixSessionPlayer(mainPlayer, ::hasLayers) { focus.suppressed }

    private val focus = LayerFocus(
        context,
        // Übernimmt gerade die eigene Hauptspur wieder, ist das kein Verlust.
        onLost = { if (mainPlayer.playbackState == Player.STATE_IDLE) mainPlayer.pause() },
        onSuppressedChanged = ::syncLayers,
    )

    /** Loop-Einstellung, bevor [playAmbient] auf Endlos gestellt hat; gilt wieder ab dem nächsten Titel. */
    private var repeatBeforeAmbient: Int? = null

    private val _player = MutableStateFlow(PlayerState())
    val player: StateFlow<PlayerState> = _player

    /** Zusatzspuren nach Platz; null = Platz ist frei. */
    private val _layers = MutableStateFlow<List<LayerState?>>(List(LAYER_COUNT) { null })
    val layers: StateFlow<List<LayerState?>> = _layers

    private val _sleepTimer = MutableStateFlow<SleepTimerState?>(null)
    val sleepTimer: StateFlow<SleepTimerState?> = _sleepTimer

    private var timerJob: Job? = null
    private var playJob: Job? = null

    /** Pausiert, während [play] noch nach den Markern fragte: dann bleibt es dabei. */
    private var pausedWhileLoading = false

    /** Was im Player der Zusatzspur steckt, mit den Markern von damals; null = nichts. */
    private val loadedLayers = arrayOfNulls<ItemDto>(LAYER_COUNT)

    /** 1 = normal, sinkt beim Ausblenden des Sleep-Timers auf 0. */
    private var fadeFactor = 1f

    init {
        mainPlayer.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = syncState()

            // Neu gestartet, liegt aber noch als Zusatzspur bereit: sonst liefe der Sound doppelt.
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
                _layers.value.forEachIndexed { slot, layer ->
                    if (layer?.enabled == true && layer.item.id.toString() == mediaItem?.mediaId) toggleLayer(slot)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                pausedWhileLoading = !playWhenReady
                syncLayers()
            }

            // Vorübergehend kein Audio-Fokus (Anruf, Navigation): Zusatzspuren schweigen mit.
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) = syncLayers()
        })
        layerPlayers.forEach { player ->
            player.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = syncState()
            })
        }
        scope.launch {
            _player.update { it.copy(volume = settings.mainVolume.first()) }
            restoreVolumes()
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
        repeatBeforeAmbient?.let { mainPlayer.repeatMode = it }
        repeatBeforeAmbient = null
        // Wer schnell weitertippt, will nur den letzten Titel.
        playJob?.cancel()
        pausedWhileLoading = false
        playJob = scope.launch {
            val session = sessionStore.current() ?: return@launch
            val current = withLatestSkips(queue)
            mainPlayer.setMediaSources(current.map { it.toMediaSource(session.serverUrl) }, startIndex, 0L)
            mainPlayer.prepare()
            if (!pausedWhileLoading) mainPlayer.play()
            _player.update { it.copy(queue = current) }
            syncLayers()
        }
    }

    /**
     * Ambiente-Kachel angetippt: läuft schon etwas, wird der Track zur Zusatzspur (Rückgabe: ihr Platz);
     * sonst spielt er allein im Loop (als Hauptspur, damit Benachrichtigung und Hintergrund-Wiedergabe
     * greifen) und die Rückgabe ist null.
     */
    fun playAmbient(item: ItemDto): Int? {
        if (runsAsMain(item)) return null
        val finished = _player.value.current?.id == item.id
        if (_player.value.isPlaying && !finished) return slotFor(_layers.value, item.id).also { setLayer(it, item) }
        play(listOf(item), 0)
        repeatBeforeAmbient = mainPlayer.repeatMode
        mainPlayer.repeatMode = Player.REPEAT_MODE_ONE
        return null
    }

    /** Ob [item] gerade die Hauptspur ist (auch pausiert); als Zusatzspur liefe er dann doppelt. */
    fun runsAsMain(item: ItemDto) =
        _player.value.run { current?.id == item.id && status != TrackStatus.Ended && status != TrackStatus.Error }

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
        } else if (mainPlayer.mediaItemCount > 0) {
            // Laufen nach dem Ende nur noch Zusatzspuren, geht es auch nur mit ihnen weiter.
            if (mainPlayer.playbackState == Player.STATE_ENDED && !hasLayers()) mainPlayer.seekToDefaultPosition()
            // Nach Fehler oder Stopp (Kopfhörer, weggewischte Benachrichtigung) neu laden.
            if (mainPlayer.playbackState == Player.STATE_IDLE) mainPlayer.prepare()
            mainPlayer.play()
        }
    }

    fun seekBack() = mainPlayer.seekBack()
    fun seekForward() = mainPlayer.seekForward()
    fun seekTo(positionMs: Long) = mainPlayer.seekTo(positionMs)
    fun next() = mainPlayer.seekToNextMediaItem()

    /** Ist der Titel zu Ende, fängt er wieder von vorne an, sonst geht es zum vorherigen. */
    fun previous() =
        if (mainPlayer.playbackState == Player.STATE_ENDED) mainPlayer.seekToDefaultPosition() else mainPlayer.seekToPreviousMediaItem()

    /** Aus → alle → einzeln → aus. */
    fun cycleRepeatMode() {
        repeatBeforeAmbient = null
        mainPlayer.repeatMode = when (mainPlayer.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun toggleShuffle() {
        mainPlayer.shuffleModeEnabled = !mainPlayer.shuffleModeEnabled
    }

    /** Hörbar sofort; gespeichert wird mit [saveMainVolume], wenn der Regler losgelassen ist. */
    fun setMainVolume(volume: Float) {
        _player.update { it.copy(volume = volume) }
        applyVolumes()
    }

    fun saveMainVolume() {
        scope.launch { settings.saveMainVolume(_player.value.volume) }
    }

    /** Ob gerade etwas laufen soll; sonst wartet eine neue Zusatzspur auf Play. */
    val wantsToPlay get() = mainPlayer.playWhenReady && mainPlayer.mediaItemCount > 0

    val positionMs get() = mainPlayer.currentPosition
    val durationMs get() = mainPlayer.duration.takeIf { it != C.TIME_UNSET }

    // --- Zusatzspuren ---------------------------------------------------------------------------

    /**
     * Legt [item] auf den Platz [slot] und schaltet ihn ein; ohne Angabe bleibt die Lautstärke des
     * Platzes. Liegt der Sound schon auf einem anderen Platz, zieht er um (sonst liefe er doppelt).
     */
    fun setLayer(slot: Int, item: ItemDto, volume: Float = _layers.value[slot]?.volume ?: DEFAULT_LAYER_VOLUME) {
        _layers.value.forEachIndexed { other, layer -> if (other != slot && layer?.item?.id == item.id) clearLayer(other) }
        updateLayer(slot) { LayerState(item, volume, enabled = true) }
        scope.launch {
            settings.saveLayer(slot, item, volume)
            loadLayer(slot, item)
            syncLayers()
        }
    }

    fun toggleLayer(slot: Int) {
        val layer = _layers.value[slot] ?: return
        updateLayer(slot) { it?.copy(enabled = !it.enabled) }
        scope.launch {
            if (!layer.enabled) loadLayer(slot, layer.item)
            syncLayers()
        }
    }

    /** Nur hörbar machen; gespeichert wird mit [saveLayerVolume], wenn der Regler losgelassen ist. */
    fun setLayerVolume(slot: Int, volume: Float) {
        updateLayer(slot) { it?.copy(volume = volume) }
        applyVolumes()
    }

    fun saveLayerVolume(slot: Int) {
        val layer = _layers.value[slot] ?: return
        scope.launch { settings.saveLayer(slot, layer.item, layer.volume) }
    }

    fun clearLayer(slot: Int) {
        updateLayer(slot) { null }
        layerPlayers[slot].stop()
        layerPlayers[slot].clearMediaItems()
        loadedLayers[slot] = null
        syncState()
        scope.launch { settings.clearLayer(slot) }
    }

    /** Tatsächliche Lautstärke samt Ausblenden, für Tests. */
    internal fun layerVolume(slot: Int) = layerPlayers[slot].volume

    private fun updateLayer(slot: Int, change: (LayerState?) -> LayerState?) =
        _layers.update { layers -> layers.mapIndexed { index, layer -> if (index == slot) change(layer) else layer } }

    /** Lädt [item] in den Player des Platzes; steckt er dort schon mit denselben Markern, bleibt alles, wie es ist. */
    private suspend fun loadLayer(slot: Int, item: ItemDto) {
        val session = sessionStore.current() ?: return
        val current = withLatestSkips(listOf(item)).single()
        // Inzwischen entfernt oder durch einen anderen Sound ersetzt?
        val layer = _layers.value[slot]?.takeIf { it.item.id == item.id } ?: return
        updateLayer(slot) { it?.copy(item = it.item.copy(skips = current.skips)) }
        val loaded = loadedLayers[slot]
        if (loaded?.id != current.id || loaded.skips != current.skips) {
            loadedLayers[slot] = current
            layerPlayers[slot].setMediaSource(current.toMediaSource(session.serverUrl))
            layerPlayers[slot].prepare()
        }
        // Zuletzt, denn währenddessen kann der Platz schon wieder frei werden.
        if (current.skips != layer.item.skips) settings.saveLayer(slot, current, layer.volume)
    }

    /**
     * Marker können sich geändert haben, seit die Liste geladen oder der Track heruntergeladen wurde.
     * Antwortet der Server nicht sofort, gelten die bekannten.
     */
    private suspend fun withLatestSkips(items: List<ItemDto>): List<ItemDto> {
        val latest = withTimeoutOrNull(SKIPS_TIMEOUT_MS) { latestSkips(items.map { it.id }) } ?: return items
        return items.map { item -> latest[item.id]?.let { item.copy(skips = it) } ?: item }
    }

    /** Zusatzspuren laufen, solange die Hauptspur abspielen will (auch nach deren Ende). */
    private fun syncLayers() {
        val mainWants = wantsToPlay && !focus.suppressed &&
            mainPlayer.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        layerPlayers.forEachIndexed { slot, player ->
            val layer = _layers.value[slot]
            val enabled = layer?.enabled == true
            // Aus: Puffer freigeben. Wieder an (oder nach einem Fehler neu gewählt): neu laden.
            if (!enabled && player.playbackState != Player.STATE_IDLE) player.stop()
            if (enabled && player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
            player.playWhenReady = enabled && mainWants
        }
        applyVolumes()
        syncState()
    }

    // --- Sleep-Timer ----------------------------------------------------------------------------

    fun startSleepTimer(duration: Duration) {
        // Läuft gerade das Ausblenden, fängt der neue Timer wieder mit voller Lautstärke an.
        if (_sleepTimer.value != null) cancelSleepTimer()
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
            while (isActive) {
                val left = endsAt - System.currentTimeMillis()
                if (left <= 0) break
                fadeFactor = (left.toFloat() / fadeMillis.coerceAtLeast(1)).coerceIn(0f, 1f)
                applyVolumes()
                delay(FADE_STEP_MS)
            }
            mainPlayer.pause()
            layerPlayers.forEach { it.pause() }
            // Beim nächsten Play beginnt ein beendeter Titel von vorne, nicht nur die Zusatzspuren.
            if (mainPlayer.playbackState == Player.STATE_ENDED) mainPlayer.seekToDefaultPosition()
            _sleepTimer.value = null
            restoreVolumes()
        }
    }

    private fun restoreVolumes() {
        fadeFactor = 1f
        applyVolumes()
    }

    /** Eingestellte Lautstärken mal Ausblenden; so gilt beides auch für Spuren, die währenddessen dazukommen. */
    private fun applyVolumes() {
        mainPlayer.volume = _player.value.volume * fadeFactor
        layerPlayers.forEachIndexed { slot, player -> player.volume = (_layers.value[slot]?.volume ?: 0f) * fadeFactor }
    }

    /** Nur für Tests; in der App lebt die Engine so lange wie der Prozess. */
    internal fun release() {
        scope.cancel()
        focus.hold(false)
        (layerPlayers + mainPlayer).forEach { it.release() }
    }

    // --- Intern ---------------------------------------------------------------------------------

    private fun syncState() {
        _layers.update { layers ->
            layers.mapIndexed { slot, layer -> layer?.copy(status = trackStatus(layerPlayers[slot].facts(), layer.enabled)) }
        }
        val status = trackStatus(mainPlayer.facts())
        val queue = _player.value.queue
        val currentId = mainPlayer.currentMediaItem?.mediaId
        _player.update {
            it.copy(
                current = queue.firstOrNull { item -> item.id.toString() == currentId },
                isPlaying = status == TrackStatus.Playing || status == TrackStatus.Loading || layersActive(),
                status = status,
                repeatMode = mainPlayer.repeatMode,
                shuffle = mainPlayer.shuffleModeEnabled,
            )
        }
        focus.hold(wantsToPlay && mainPlayer.playbackState == Player.STATE_IDLE && _layers.value.any { it?.enabled == true })
        sessionPlayer.refresh()
    }

    /** Eine Zusatzspur ist an und spielbar, auch wenn sie gerade mit pausiert oder bei einem Anruf schweigt. */
    private fun hasLayers() = _layers.value.any { it?.enabled == true && it.status != TrackStatus.Error }

    private fun layersActive() =
        _layers.value.any { it?.status == TrackStatus.Playing || it?.status == TrackStatus.Loading }

    private fun Player.facts() = PlayerFacts(
        isPlaying = isPlaying,
        wantsToPlay = playWhenReady && mediaItemCount > 0 && playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE,
        hasEnded = playbackState == Player.STATE_ENDED,
        // Netzfehler lösen sich von selbst (recoverOnError) und gelten so lange als "lädt". Lehnt der Server
        // den Titel ab, ist er wohl gelöscht: als defekt zeigen, auch wenn es langsam weiter versucht wird.
        hasError = playerError?.let { isRefused(it.errorCode) || !isRecoverable(it.errorCode) } == true,
    )

    private fun ItemDto.toMediaSource(serverUrl: String) =
        toMediaItem(serverUrl).let { if (skips.isEmpty()) sourceFactory.createMediaSource(it) else trimmedFactory().trimmed(it, this) }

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
        /** Ohne nächsten Titel zum Ausweichen: langsam weiter probieren. */
        const val REFUSED_RETRY_MS = 60_000L
        const val FOCUS_POLL_MS = 1_000L
        const val SKIPS_TIMEOUT_MS = 1_000L
        const val SEEK_STEP_MS = 15_000L
        const val MIN_BUFFER_MS = 60_000
        const val MAX_BUFFER_MS = 30 * 60_000
        const val TARGET_BUFFER_BYTES = 64 * 1024 * 1024
        // Weniger als die Hauptspur (einige Minuten), damit drei Player zusammen nicht zu groß werden.
        const val LAYER_BUFFER_BYTES = 16 * 1024 * 1024
        const val FADE_STEP_MS = 250L

        fun audioAttributes() = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
    }
}
