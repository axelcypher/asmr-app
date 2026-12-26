package de.axelcypher.asmr.playback

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.test.utils.FakeRenderer
import androidx.test.core.app.ApplicationProvider
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.data.settings.PlaybackSettings
import de.axelcypher.asmr.data.settings.Session
import de.axelcypher.asmr.data.settings.SessionStore
import de.axelcypher.asmr.playback.TrackStatus.Ended
import de.axelcypher.asmr.playback.TrackStatus.Error
import de.axelcypher.asmr.playback.TrackStatus.Off
import de.axelcypher.asmr.playback.TrackStatus.Paused
import de.axelcypher.asmr.playback.TrackStatus.Playing
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Echte Player mit einem stillen WAV aus dem Speicher, ohne Tonausgabe; die Uhr läuft über Robolectric. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlaybackEngineTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var engine: PlaybackEngine

    /** Fehler für die nächsten Zugriffe, danach antwortet der "Server" wieder. */
    private val failures = ConcurrentLinkedQueue<IOException>()

    @Before
    fun start() {
        val session = SessionStore(PreferenceDataStoreFactory.create { folder.root.resolve("session.preferences_pb") })
        runBlocking { session.save(Session("http://asmr.test", "test", "token")) }
        val settings = PlaybackSettings(PreferenceDataStoreFactory.create { folder.root.resolve("settings.preferences_pb") })
        engine = PlaybackEngine(
            ApplicationProvider.getApplicationContext<Context>(), session, settings,
            dataSourceFactory = {
                ByteArrayDataSource { uri ->
                    failures.poll()?.let { throw it }
                    if (uri.path!!.contains("/$BROKEN/")) ByteArray(64) else SILENCE
                }
            },
            // Ohne Tonausgabe: die Position folgt dann genau der Testuhr.
            renderersFactory = { _, _, _, _, _ -> arrayOf(FakeRenderer(C.TRACK_TYPE_AUDIO)) },
        )
    }

    @After
    fun stop() = engine.release()

    @Test
    fun `drei spuren folgen play und pause`() {
        startThree()
        engine.togglePlay()
        until("alle pausiert") { status() == listOf(Paused, Paused, Paused) }
        engine.togglePlay()
        until("alle laufen") { status() == listOf(Playing, Playing, Playing) }

        engine.toggleLayer(0)
        until("Spur 2 aus") { status() == listOf(Playing, Off, Playing) }
        engine.toggleLayer(0)
        until("Spur 2 wieder an") { status() == listOf(Playing, Playing, Playing) }

        engine.clearLayer(1)
        assertNull(engine.layers.value[1])
    }

    @Test
    fun `nach dem ende der hauptspur laufen zusatzspuren weiter und lassen sich pausieren`() {
        startThree()
        engine.seekTo((SECONDS - 1) * 1_000L)
        until("Hauptspur zu Ende") { status() == listOf(Ended, Playing, Playing) }
        // Lockscreen und Vordergrund-Dienst müssen das als laufend sehen.
        until("Session läuft") { engine.sessionPlayer.isPlaying }

        engine.sessionPlayer.pause()
        until("Zusatzspuren pausiert") { status() == listOf(Ended, Paused, Paused) }
        assertFalse(engine.player.value.isPlaying)
        // Weiter geht es nur mit den Zusatzspuren, die Hauptspur fängt nicht von vorne an.
        engine.sessionPlayer.play()
        until("Zusatzspuren wieder da") { status() == listOf(Ended, Playing, Playing) }
        engine.togglePlay()
        engine.togglePlay()
        until("ebenso in der App") { status() == listOf(Ended, Playing, Playing) }
    }

    @Test
    fun `derselbe sound laeuft nie doppelt`() {
        startThree()
        engine.setLayer(0, item(3))
        assertEquals(listOf(3L, null), engine.layers.value.map { it?.item?.id })
    }

    @Test
    fun `sleep-timer blendet alles aus und stellt lautstaerken wieder her`() {
        startThree()
        engine.setMainVolume(0.8f)
        engine.startSleepTimer(3.seconds)
        until("blendet aus") { engine.sleepTimer.value?.isFading == true && engine.mainPlayer.volume < 0.7f }
        until("still") { engine.sleepTimer.value == null && status() == listOf(Paused, Paused, Paused) }
        assertEquals(0.8f, engine.mainPlayer.volume)
    }

    @Test
    fun `nach dem sleep-timer startet play auch eine beendete hauptspur wieder`() {
        startThree()
        engine.seekTo((SECONDS - 1) * 1_000L)
        until("Hauptspur zu Ende") { status() == listOf(Ended, Playing, Playing) }
        engine.startSleepTimer(1.seconds)
        until("still") { engine.sleepTimer.value == null && status() == listOf(Paused, Paused, Paused) }
        engine.togglePlay()
        until("alle laufen") { status() == listOf(Playing, Playing, Playing) }
    }

    @Test
    fun `loop eines ambiente-sounds gilt nicht fuer den naechsten titel`() {
        assertNull(engine.playAmbient(item(5)))
        until("Ambiente läuft") { status()[0] == Playing }
        assertEquals(Player.REPEAT_MODE_ONE, engine.mainPlayer.repeatMode)
        engine.play(listOf(item(1), item(2)), 0)
        assertEquals(Player.REPEAT_MODE_OFF, engine.mainPlayer.repeatMode)
    }

    @Test
    fun `play ohne titel laesst nichts haengen`() {
        engine.togglePlay()
        engine.sessionPlayer.play()
        idle()
        assertFalse(engine.player.value.isPlaying)
        assertNull(engine.playAmbient(item(5)))
        until("Ambiente ist Hauptspur") { status() == listOf(Playing, null, null) }
    }

    @Test
    fun `defekte hauptspur laesst zusatzspuren und session weiterlaufen`() {
        startThree()
        engine.play(listOf(item(BROKEN)), 0)
        until("Hauptspur defekt") { status() == listOf(Error, Playing, Playing) }
        until("Session läuft") { engine.sessionPlayer.isPlaying }
        engine.togglePlay()
        until("alles still") { status().drop(1) == listOf(Paused, Paused) && !engine.player.value.isPlaying }
    }

    @Test
    fun `spur beim ausblenden dazugelegt ist hoerbar und danach wieder normal laut`() {
        engine.play(listOf(item(1)), 0)
        until("läuft") { status()[0] == Playing }
        engine.startSleepTimer(20.seconds)
        until("blendet aus") { engine.sleepTimer.value?.isFading == true }
        engine.setLayer(0, item(2))
        until("Spur 2 läuft") { status()[1] == Playing }
        assertTrue(engine.layerVolume(0) > 0f)
        engine.extendSleepTimer()
        assertEquals(DEFAULT_LAYER_VOLUME, engine.layerVolume(0))
    }

    @Test
    fun `stopp haelt alles an und play startet wieder`() {
        startThree()
        engine.sessionPlayer.stop()
        until("alles still") { status() == listOf(Paused, Paused, Paused) }
        assertFalse(engine.player.value.isPlaying)
        engine.togglePlay()
        until("alle laufen") { status() == listOf(Playing, Playing, Playing) }
    }

    @Test
    fun `anruf laesst zusatzspuren auch bei defekter hauptspur schweigen`() {
        startThree()
        engine.play(listOf(item(BROKEN)), 0)
        until("Hauptspur defekt") { status() == listOf(Error, Playing, Playing) }
        val audio = shadowOf(ApplicationProvider.getApplicationContext<Context>().getSystemService(AudioManager::class.java))
        val listener = ReflectionHelpers.callInstanceMethod<AudioManager.OnAudioFocusChangeListener>(
            audio.lastAudioFocusRequest.audioFocusRequest, "getOnAudioFocusChangeListener",
        )
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        until("still") { status().drop(1) == listOf(Paused, Paused) }
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        until("wieder da") { status().drop(1) == listOf(Playing, Playing) }
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        until("dauerhaft still") { status().drop(1) == listOf(Paused, Paused) }
    }

    @Test
    fun `defekter titel wird uebersprungen`() {
        engine.play(listOf(item(BROKEN), item(2)), 0)
        until("nächster Titel läuft") { engine.player.value.current?.id == 2L && status()[0] == Playing }
    }

    @Test
    fun `spur wartet nicht, wenn play schon vor dem ersten titel kam`() {
        engine.setLayer(0, item(2))
        engine.sessionPlayer.play()
        idle()
        engine.play(listOf(item(1)), 0)
        until("beide laufen") { status() == listOf(Playing, Playing, null) }
    }

    @Test
    fun `play der session ohne hauptspur stuerzt mit zusatzspur nicht ab`() {
        engine.setLayer(0, item(2))
        idle()
        playLikeHeadset()
        assertFalse(engine.sessionPlayer.isPlaying)
    }

    @Test
    fun `zusatzspur nach play der session ohne hauptspur stuerzt nicht ab`() {
        playLikeHeadset()
        engine.setLayer(0, item(2))
        idle()
        engine.play(listOf(item(1)), 0)
        until("beide laufen") { status() == listOf(Playing, Playing, null) }
    }

    /** Wie eine MediaSession bei der Play-Taste: erst vorbereiten, dann starten. */
    private fun playLikeHeadset() {
        engine.sessionPlayer.prepare()
        engine.sessionPlayer.play()
        idle()
        assertEquals(Player.STATE_ENDED, engine.sessionPlayer.playbackState)
    }

    @Test
    fun `beendete hauptspur laesst sich neben zusatzspuren neu starten`() {
        startThree()
        engine.seekTo((SECONDS - 1) * 1_000L)
        until("Hauptspur zu Ende") { status() == listOf(Ended, Playing, Playing) }
        engine.previous()
        until("von vorne") { status() == listOf(Playing, Playing, Playing) }

        engine.seekTo((SECONDS - 1) * 1_000L)
        until("wieder zu Ende") { status() == listOf(Ended, Playing, Playing) }
        assertNull(engine.playAmbient(item(1)))
        until("Kachel startet sie neu") { status() == listOf(Playing, Playing, Playing) }
    }

    @Test
    fun `als hauptspur gestarteter sound laeuft nicht zugleich als zusatzspur`() {
        startThree()
        engine.play(listOf(item(3)), 0)
        until("Spur 3 aus") { status() == listOf(Playing, Playing, Off) }
        assertTrue(engine.runsAsMain(item(3)))
    }

    @Test
    fun `kurzer ausfall beendet keine spur`() {
        repeat(2) { failures += notFound() }
        failures += IOException("WLAN weg")
        startThree()
    }

    @Test
    fun `dauerhaft abgelehnte spur versucht es langsam weiter`() {
        repeat(12) { failures += notFound() }
        engine.play(listOf(item(1)), 0)
        until("als defekt gezeigt") { status()[0] == Error }
        until("nach einer Minute wieder da") { status()[0] == Playing }
    }

    private fun notFound() = HttpDataSource.InvalidResponseCodeException(
        404, "Not Found", null, emptyMap(), DataSpec(Uri.parse("http://asmr.test")), ByteArray(0),
    )

    private fun idle() = repeat(20) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        Thread.sleep(5)
    }

    private fun startThree() {
        engine.play(listOf(item(1)), 0)
        engine.setLayer(0, item(2))
        engine.setLayer(1, item(3))
        until("drei Spuren laufen") { status() == listOf(Playing, Playing, Playing) }
        assertTrue(engine.player.value.isPlaying)
    }

    private fun status() = listOf(engine.player.value.status) + engine.layers.value.map { it?.status }

    /** Lässt die Uhr in kleinen Schritten laufen; die Player-Threads brauchen dazwischen echte Zeit. */
    private fun until(what: String, condition: () -> Boolean) {
        repeat(4_000) {
            if (condition()) return
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Thread.sleep(5)
        }
        fail("$what: ${status()}, Timer ${engine.sleepTimer.value}")
    }

    private fun item(id: Long) = ItemDto(id, "Track $id", null, SECONDS.toDouble(), emptyList(), false, false, null, 0)

    private companion object {
        /** Lang genug, dass die schnell laufende Testuhr nicht mitten im Test ans Ende kommt. */
        const val SECONDS = 300
        const val BROKEN = 99L
        val SILENCE = silence()

        fun silence(): ByteArray {
            val data = SECONDS * 8_000 * 2
            return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(data).array()
        }
    }
}
