package de.axelcypher.asmr.playback

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture

/**
 * Hauptspur aus Sicht der MediaSession. Ist sie zu Ende oder defekt, während Zusatzspuren an sind,
 * gilt die Wiedergabe trotzdem als bereit: sonst nähme Android dem Dienst nach einigen Minuten den
 * Vordergrund, und auf dem Lockscreen fehlte der Pause-Knopf.
 */
@OptIn(UnstableApi::class)
class MixSessionPlayer(
    player: Player,
    /** Mindestens eine Zusatzspur ist an. */
    private val hasLayers: () -> Boolean,
    /** Zusatzspuren schweigen gerade für eine andere App (Anruf). */
    private val suppressed: () -> Boolean,
) : ForwardingSimpleBasePlayer(player) {

    /** Nach Änderungen an den Zusatzspuren aufrufen; Änderungen der Hauptspur kommen von selbst an. */
    fun refresh() = invalidateState()

    /** Stopp (Kopfhörer, weggewischte Benachrichtigung) gilt für alle Spuren: sie folgen der Pause. */
    override fun handleStop(): ListenableFuture<*> {
        player.pause()
        return super.handleStop()
    }

    override fun getState(): State {
        val state = super.getState()
        // Defekt nur, solange abgespielt wird: nach einer Pause soll Play die Hauptspur neu laden.
        val replaced = state.playbackState == Player.STATE_ENDED || (state.playerError != null && state.playWhenReady)
        // Ohne Titel lässt Media3 nur "beendet" oder "untätig" zu.
        if (!replaced || player.mediaItemCount == 0 || !hasLayers()) return state
        return state.buildUpon()
            .setPlayerError(null)
            .setPlaybackState(Player.STATE_READY)
            .apply { if (suppressed()) setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) }
            .build()
    }
}
