package de.axelcypher.asmr.playback

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture

/**
 * Hauptspur aus Sicht der MediaSession. Ist sie zu Ende oder defekt, während Zusatzspuren weiterlaufen, meldet
 * sie sich trotzdem als laufend: sonst nähme Android dem Dienst nach einigen Minuten den Vordergrund
 * und auf dem Lockscreen fehlte der Pause-Knopf.
 */
@OptIn(UnstableApi::class)
class MixSessionPlayer(player: Player, private val layersActive: () -> Boolean) : ForwardingSimpleBasePlayer(player) {

    /** Nach Änderungen an den Zusatzspuren aufrufen; Änderungen der Hauptspur kommen von selbst an. */
    fun refresh() = invalidateState()

    /** Stopp (Kopfhörer, weggewischte Benachrichtigung) gilt für alle Spuren: sie folgen der Pause. */
    override fun handleStop(): ListenableFuture<*> {
        player.pause()
        return super.handleStop()
    }

    override fun getState(): State {
        val state = super.getState()
        val stopped = state.playbackState == Player.STATE_ENDED || state.playerError != null
        if (!stopped || !state.playWhenReady || !layersActive()) return state
        return state.buildUpon().setPlayerError(null).setPlaybackState(Player.STATE_READY).build()
    }
}
