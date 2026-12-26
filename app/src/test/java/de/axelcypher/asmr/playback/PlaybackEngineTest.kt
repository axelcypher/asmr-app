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
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.test.utils.FakeRenderer
import androidx.test.core.app.ApplicationProvider
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.SkipDto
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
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

/** Echte Player mit einem WAV aus dem Speicher, ohne Tonausgabe; die Uhr läuft über Robolectric. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlaybackEngineTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var engine: PlaybackEngine

    /** Fehler für die nächsten Zugriffe, danach antwortet der "Server" wieder. */
    private val failures = ConcurrentLinkedQueue<IOException>()

    /** Welche Sekunden der Datei jeder Player zur Ausgabe gebracht hat, die Hauptspur zuerst. */
    private val heard = CopyOnWriteArrayList<MutableSet<Int>>()

    /** Antwort des Servers auf die Frage nach Markern. */
    private var answer: suspend (List<Long>) -> Map<Long, List<SkipDto>>? = { null }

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
                    when {
                        uri.path!!.contains("/$BROKEN/") -> ByteArray(64)
                        uri.path!!.contains("/$VARIABLE/") -> VARIABLE_SOUND
                        else -> SOUND
                    }
                }
            },
            // Ohne Tonausgabe: die Position folgt dann genau der Testuhr.
            renderersFactory = { _, _, _, _, _ -> arrayOf(ListeningRenderer(ConcurrentHashMap.newKeySet<Int>().also(heard::add))) },
            latestSkips = { answer(it) },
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

    @Test
    fun `uebersprungene teile fehlen in laenge, position und ton`() {
        engine.play(listOf(item(1, SkipDto(0.0, 10.0), SkipDto(100.0, 290.0)), item(2)), 0)
        until("läuft") { status()[0] == Playing && engine.durationMs == 100_000L }
        until("hört Sekunde 10") { 10 in heard[0] }
        // Über den Schnitt hinweg: weiter mit Sekunde 290 der Datei, für den Hörer Sekunde 90.
        engine.seekTo(89_000)
        until("hinter dem Schnitt") { engine.positionMs in 90_500..95_000 }
        assertEquals(1L, engine.player.value.current?.id)
        assertEquals(emptyList<Int>(), heard[0].filter { it < 10 || it in 100 until 290 })
        assertTrue("${heard[0]}", heard[0].containsAll(listOf(99, 290)))
        engine.seekBack()
        assertTrue(engine.positionMs in 75_000..81_000)
        engine.seekTo(99_500)
        until("nächster Titel") { engine.player.value.current?.id == 2L && status()[0] == Playing }
        assertEquals(SECONDS * 1_000L, engine.durationMs)
    }

    @Test
    fun `sleep-timer am ende des titels rechnet ohne uebersprungene teile`() {
        engine.play(listOf(item(1, SkipDto(20.0, 300.0))), 0)
        until("läuft") { status()[0] == Playing && engine.durationMs == 20_000L }
        engine.sleepAtEndOfTrack()
        until("Timer läuft") { engine.sleepTimer.value != null }
        assertTrue(engine.sleepTimer.value!!.endsAt - System.currentTimeMillis() <= 20_000)
    }

    @Test
    fun `loop und zusatzspur ueberspringen auch`() {
        engine.play(listOf(item(1, SkipDto(0.0, 298.0))), 0)
        engine.mainPlayer.repeatMode = Player.REPEAT_MODE_ONE
        engine.setLayer(0, item(2, SkipDto(5.0, 299.0)))
        until("beide laufen") { status() == listOf(Playing, Playing, null) }
        repeat(400) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); Thread.sleep(2) }
        until("laufen nach mehreren Runden noch") { status() == listOf(Playing, Playing, null) }
        assertEquals(setOf(298, 299), heard[0].toSet())
        assertEquals(setOf(0, 1, 2, 3, 4, 299), heard[1].toSet())
    }

    @Test
    fun `marker vom server ersetzen alte, ohne antwort gelten die bekannten`() {
        answer = { ids -> ids.associateWith { listOf(SkipDto(100.0, 300.0)) } }
        engine.play(listOf(item(1)), 0)
        until("neue Marker") { engine.durationMs == 100_000L }
        assertEquals(listOf(SkipDto(100.0, 300.0)), engine.player.value.current?.skips)
        engine.setLayer(0, item(2))
        until("auch auf Spur 2") { status()[1] == Playing }
        assertEquals(listOf(SkipDto(100.0, 300.0)), engine.layers.value[0]?.item?.skips)

        answer = { delay(60_000); emptyMap() }
        engine.play(listOf(item(3, SkipDto(0.0, 250.0))), 0)
        until("bekannte Marker") { engine.player.value.current?.id == 3L && engine.durationMs == 50_000L }
    }

    @Test
    fun `geaenderte marker gelten beim wiedereinschalten einer spur`() {
        engine.play(listOf(item(1)), 0)
        engine.setLayer(0, item(2))
        until("laufen") { status() == listOf(Playing, Playing, null) }
        engine.toggleLayer(0)
        until("aus") { status()[1] == Off }
        answer = { ids -> ids.associateWith { listOf(SkipDto(0.0, 200.0)) } }
        heard[1].clear()
        engine.toggleLayer(0)
        until("wieder an") { status()[1] == Playing }
        until("hört Sekunde 200") { 200 in heard[1] }
        assertTrue("${heard[1]}", heard[1].all { it >= 200 })
    }

    @Test
    fun `der zuletzt gestartete titel gewinnt`() {
        answer = { ids -> if (1L in ids) delay(500); emptyMap() }
        engine.play(listOf(item(1)), 0)
        engine.play(listOf(item(2)), 0)
        until("läuft") { status()[0] == Playing }
        idle(); idle()
        assertEquals(2L, engine.player.value.current?.id)
    }

    @Test
    fun `mp3 mit variabler bitrate wird genau geschnitten`() {
        engine.play(listOf(item(VARIABLE, SkipDto(0.0, 41.0), SkipDto(45.0, 200.0), SkipDto(204.0, 290.0))), 0)
        until("läuft") { status()[0] == Playing }
        assertEquals(18_000.0, engine.durationMs!!.toDouble(), 100.0)
        until("zu Ende") { status()[0] == Ended }
        assertEquals((41..44) + (200..203) + (290..299), heard[0].sorted())
        // Auch nach dem Spulen mitten in einen Teil.
        heard[0].clear()
        engine.seekTo(6_500)
        until("spielt wieder") { 203 in heard[0] }
        assertEquals(emptyList<Int>(), heard[0].filter { it < 202 })
    }

    @Test
    fun `xing-tabelle verschwindet, der rest bleibt`() {
        val frame = ByteArray(300)
        ByteBuffer.wrap(frame).put(byteArrayOf(-1, 0xFB.toByte(), 0x50, 0)).also { it.position(36) }
            .put("Xing".toByteArray()).putInt(15).putInt(1000).putInt(2000).put(ByteArray(100) { 9 }).putInt(77).put("LAME3.100".toByteArray())
        removeXingTable(frame, 0, frame.size)
        val rest = ByteBuffer.wrap(frame).also { it.position(40) }
        assertEquals(listOf(11, 1000, 2000, 77), List(4) { rest.getInt() })
        assertEquals("LAME3.100", String(frame, 56, 9))
        assertEquals(0, frame.drop(65).sum())
    }

    @Test
    fun `zu grosse laenge vom server stuerzt nicht ab`() {
        // Der letzte Teil beginnt erst hinter dem echten Ende der Datei.
        engine.play(listOf(item(1, SkipDto(5.0, 300.1)).copy(durationSeconds = 301.0), item(2, SkipDto(5.0, 350.0)).copy(durationSeconds = 400.0)), 0)
        engine.setLayer(0, item(3, SkipDto(2.0, 350.0)).copy(durationSeconds = 400.0))
        until("nächster Titel") { engine.player.value.current?.id == 2L && status()[0] == Playing }
        until("zu Ende") { status()[0] == Ended }
        assertEquals((0..4).toSet(), heard[0].toSet())
        until("Spur 2 läuft im Loop weiter") { status()[1] == Playing }
        assertEquals((0..1).toSet(), heard[1].toSet())
    }

    @Test
    fun `pause kurz nach dem antippen gilt`() {
        engine.play(listOf(item(1)), 0)
        until("läuft") { status()[0] == Playing }
        answer = { delay(500); emptyMap() }
        engine.play(listOf(item(2)), 0)
        engine.togglePlay()
        until("geladen, aber pausiert") { engine.player.value.current?.id == 2L && status()[0] == Paused }
        engine.togglePlay()
        until("läuft auf Wunsch") { status()[0] == Playing }
    }

    @Test
    fun `marker, die nichts uebrig lassen, spielen den ganzen titel`() {
        engine.play(listOf(item(1, SkipDto(0.0, 300.0))), 0)
        until("läuft") { status()[0] == Playing && engine.durationMs == SECONDS * 1_000L }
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

    private fun item(id: Long, vararg skips: SkipDto) =
        ItemDto(id, "Track $id", null, SECONDS.toDouble(), emptyList(), false, false, null, 0, skips = skips.toList())

    private companion object {
        /** Lang genug, dass die schnell laufende Testuhr nicht mitten im Test ans Ende kommt. */
        const val SECONDS = 300
        const val BROKEN = 99L
        const val VARIABLE = 98L
        val SOUND = sound()
        val VARIABLE_SOUND = variableSound()

        /** Jeder Abtastwert ist die Nummer seiner Sekunde. */
        fun sound(): ByteArray {
            val data = SECONDS * 8_000 * 2
            return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(data)
                .apply { repeat(SECONDS * 8_000) { putShort((it / 8_000).toShort()) } }
                .array()
        }

        /**
         * MP3 mit variabler Bitrate, abwechselnd 40 s laut und 40 s Pause, und einer Xing-Tabelle, die von
         * gleichmäßiger Bitrate ausgeht. Jedes Frame (44,1 kHz, Stereo) enthält die Nummer seiner Sekunde.
         */
        fun variableSound(): ByteArray {
            val frames = SECONDS * 44_100 / 1_152
            val body = java.io.ByteArrayOutputStream()
            repeat(frames) { frame ->
                val second = frame * 1_152 / 44_100
                val (rate, size) = if (second / 40 % 2 == 0) 0xB0 to 626 else 0x10 to 104
                body.write(ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).put(byteArrayOf(-1, 0xFB.toByte(), rate.toByte(), 0)).putShort(second.toShort()).array())
            }
            val head = ByteBuffer.allocate(626).put(byteArrayOf(-1, 0xFB.toByte(), 0xB0.toByte(), 0)).also { it.position(36) }
                .put("Xing".toByteArray()).putInt(7).putInt(frames).putInt(626 + body.size())
                .put(ByteArray(100) { (it * 256 / 100).toByte() })
            return head.array() + body.toByteArray()
        }
    }
}

/** Merkt sich, was ausgegeben würde (siehe [PlaybackEngineTest] für den Inhalt des WAV). */
@OptIn(UnstableApi::class)
private class ListeningRenderer(private val heard: MutableSet<Int>) : FakeRenderer(C.TRACK_TYPE_AUDIO) {
    override fun shouldProcessBuffer(bufferTimeUs: Long, playbackPositionUs: Long): Boolean {
        val process = super.shouldProcessBuffer(bufferTimeUs, playbackPositionUs)
        if (process) {
            val data = ReflectionHelpers.getField<DecoderInputBuffer>(this, "buffer").data!!.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            if (data.get(0) == (-1).toByte() && data.get(1) == 0xFB.toByte()) {
                heard += data.getShort(4).toInt()
            } else {
                for (i in 0 until data.position() step 2) heard += data.getShort(i).toInt()
            }
        }
        return process
    }
}
