package de.axelcypher.asmr.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Audio-Fokus für den Fall, dass die Hauptspur ausfällt: ihr Player gibt den Fokus dann ab, die
 * Zusatzspuren laufen aber weiter und sollen bei Anrufen und anderer Wiedergabe trotzdem schweigen.
 */
class LayerFocus(
    context: Context,
    /** Eine andere App spielt jetzt dauerhaft. */
    private val onLost: () -> Unit,
    private val onSuppressedChanged: () -> Unit,
) {
    private val manager = context.getSystemService(AudioManager::class.java)

    private var held = false

    /** Vorübergehend still (Anruf, Navigation). */
    var suppressed = false
        private set

    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        .setOnAudioFocusChangeListener(::onChange, Handler(Looper.getMainLooper()))
        .build()

    fun hold(needed: Boolean) {
        if (needed == held) return
        held = needed
        if (needed) {
            if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) onLost()
        } else {
            manager.abandonAudioFocusRequest(request)
            suppress(false)
        }
    }

    private fun onChange(change: Int) {
        if (!held) return
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> suppress(false)
            AudioManager.AUDIOFOCUS_LOSS -> onLost()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> suppress(true)
            // Leiser stellen (DUCK) erledigt Android ab Version 8 selbst.
        }
    }

    private fun suppress(value: Boolean) {
        if (suppressed == value) return
        suppressed = value
        onSuppressedChanged()
    }
}
