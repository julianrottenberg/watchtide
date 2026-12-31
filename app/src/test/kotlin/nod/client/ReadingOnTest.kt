package nod.client

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.io.File
import java.util.Locale
import nod.client.data.AppSettings
import nod.client.data.DraftStore
import nod.client.data.ReadingPlaces
import nod.client.data.SealedFile
import nod.client.data.SettingsCodec
import nod.client.model.ChatMessage
import nod.client.model.ModelParser
import nod.client.notify.NotificationChannels
import nod.client.notify.ReadingService
import nod.client.ui.ChatPage
import nod.client.ui.NodController
import nod.client.ui.ReadAloud
import nod.client.ui.Route
import nod.client.ui.SpeechEngine
import nod.client.ui.messageWith
import nod.client.ui.setHome
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/** Reading aloud like a podcast: it pauses, goes on, survives the dark screen and remembers the place. */
@RunWith(RobolectricTestRunner::class)
class ReadingOnTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val audio get() = shadowOf(app.getSystemService(AudioManager::class.java))
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val text = (1..40).joinToString(" ") { "Sentence number $it is written here for Ben." }
    private val engine = Engine()
    private var clock = 0L
    private val notices = mutableListOf<Int>()
    private var service: ServiceController<ReadingService>? = null
    private var controller: NodController? = null

    private class Engine : SpeechEngine {
        lateinit var listener: SpeechEngine.Listener
        val spoken = mutableListOf<Pair<String, String>>()
        var stops = 0
        override fun voices() = setOf(Voice("en-local", Locale.ENGLISH, 300, 300, false, emptySet()))
        override fun defaultVoice(): Voice? = null
        override fun setVoice(voice: Voice): Int = TextToSpeech.SUCCESS
        override fun speak(text: String, queueMode: Int, utteranceId: String): Int {
            spoken += text to utteranceId
            return TextToSpeech.SUCCESS
        }
        override fun stop() {
            stops++
        }
        override fun shutdown() = Unit
    }

    @Before
    fun setUp() {
        ReadingService.reset()
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    @After
    fun tearDown() {
        controller?.reader?.shutdown()
        idle()
        service?.destroy()
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun reader(places: ReadingPlaces = ReadingPlaces()) = ReadAloud(
        context = app,
        onNotice = { notices += it },
        engineFactory = { listener -> engine.also { it.listener = listener } },
        now = { clock },
        places = places,
    )

    private fun begin(reader: ReadAloud, from: Int = 0) {
        reader.start("m1", "nod", "Nod", text, from)
        engine.listener.onInit(true)
        idle()
    }

    /** The voice has come to this place in the text. */
    private fun hear(words: String) {
        val (part, id) = engine.spoken.first { words in it.first }
        engine.listener.onStart(id)
        engine.listener.onRange(id, part.indexOf(words))
        idle()
    }

    @Test
    fun aPauseIsSilentAndGoesOnWithTheSameSentence() {
        val reader = reader()
        begin(reader)
        hear("number 20 is")
        val late = engine.spoken.last().second
        reader.pause()
        assertTrue(reader.paused)
        assertEquals(1, engine.stops)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
        assertEquals(text.indexOf("number 20 is"), reader.spot)
        // What the stopped engine still reports changes nothing.
        engine.listener.onDone(late)
        engine.listener.onError(late)
        idle()
        assertTrue(reader.paused)
        assertTrue(notices.isEmpty())
        engine.spoken.clear()
        reader.resume()
        assertFalse(reader.paused)
        assertEquals(text.substring(text.indexOf("Sentence number 20 ")), engine.spoken.joinToString(" ") { it.first })
    }

    @Test
    fun aCallInterruptsAndReadingGoesOnAfterIt() {
        val reader = reader()
        begin(reader)
        hear("number 7 is")
        val focus = audio.lastAudioFocusRequest.listener
        focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        idle()
        assertTrue(reader.paused)
        focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        idle()
        assertFalse(reader.paused)
        // The owner's own pause stays one.
        reader.pause()
        focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        idle()
        assertTrue(reader.paused)
    }

    @Test
    fun afterALongCallItStaysSilentAlsoWhenTheAlarmIsLate() {
        val places = ReadingPlaces()
        val reader = reader(places)
        begin(reader)
        hear("number 20 is")
        val focus = audio.lastAudioFocusRequest.listener
        focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        idle()
        engine.spoken.clear()
        clock = ReadingService.LONGEST_PAUSE_MS
        focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        idle()
        assertTrue(engine.spoken.isEmpty())
        assertNull(reader.reading)
        assertTrue(places.of("m1", text) > 0)
    }

    @Test
    fun aPauseBeforeTheVoiceIsThereStaysSilent() {
        val reader = reader()
        reader.start("m1", "nod", "Nod", text)
        reader.pause()
        engine.listener.onInit(true)
        idle()
        assertTrue(engine.spoken.isEmpty())
        reader.resume()
        assertTrue(engine.spoken.isNotEmpty())
    }

    @Test
    fun theTimelineMovesDuringAPauseWithoutASound() {
        val reader = reader()
        begin(reader)
        reader.pause()
        engine.spoken.clear()
        reader.jumpNear(text.indexOf("number 30"))
        assertTrue(engine.spoken.isEmpty())
        assertEquals(text.indexOf("Sentence number 30 "), reader.spot)
        reader.resume()
        assertTrue(engine.spoken.first().first.startsWith("Sentence number 30 "))
    }

    @Test
    fun jumpsAreAboutFifteenSecondsBothWays() {
        val reader = reader()
        begin(reader)
        hear("number 20 is")
        val here = reader.also { it.tick() }.spot
        reader.skip(15)
        assertTrue(reader.spot in here + 100..here + 260)
        val there = reader.spot
        reader.skip(-15)
        assertTrue(reader.spot in there - 260..there - 100)
        reader.skip(-10_000)
        assertEquals(0, reader.spot)
    }

    @Test
    fun aFailureInTheMiddleKeepsThePlace() {
        val reader = reader()
        begin(reader)
        hear("number 20 is")
        engine.listener.onError(engine.spoken.last().second, R.string.online_problem_network)
        idle()
        assertTrue(reader.paused)
        assertEquals(listOf(R.string.online_problem_network), notices)
    }

    @Test
    fun whereItStoppedIsKeptAndForgottenAtTheEnd() {
        val places = ReadingPlaces()
        val reader = reader(places)
        begin(reader)
        hear("number 20 is")
        reader.stop()
        assertEquals(text.indexOf("number 20 is"), places.of("m1", text))
        assertEquals("another text begins anew", 0, places.of("m1", "$text More."))
        engine.spoken.clear()
        reader.start("m1", "nod", "Nod", text, places.of("m1", text))
        assertTrue(engine.spoken.first().first.startsWith("number 20 "))
        engine.listener.onDone(engine.spoken.last().second)
        idle()
        assertNull(reader.reading)
        assertEquals(0, places.of("m1", text))
    }

    @Test
    fun anotherTextWithTheSameHashCodeBeginsAnew() {
        val places = ReadingPlaces()
        val one = "One. " + "Aa".repeat(30)
        val other = "One. " + "BB".repeat(30)
        assertEquals(one.hashCode(), other.hashCode())
        places.keep("m1", one, 50)
        assertEquals(50, places.of("m1", one))
        assertEquals(0, places.of("m1", other))
    }

    @Test
    fun placesOutliveTheAppAndHoldNoText() {
        val disk = File(app.noBackupFilesDir, "places-test")
        val file = SealedFile(disk, { it }, { it })
        val first = ReadingPlaces({ file }) { it() }
        first.keep("m1", text, 500)
        repeat(35) { first.keep("n$it", text, 300) }
        assertFalse("Ben" in disk.readText())
        val second = ReadingPlaces({ file }) { it() }.apply { load() }
        assertEquals(300, second.of("n34", text))
        assertEquals("only the newest stay", 0, second.of("m1", text))
        second.clear()
        assertFalse(disk.exists())
        assertEquals(0, second.of("n34", text))
    }

    /** The two ends of a race: the file is read while an answer is already being read aloud. */
    @Test
    fun aPlaceKeptWhileTheFileIsReadIsNotLost() {
        val file = SealedFile(File(app.noBackupFilesDir, "places-race"), { it }, { it })
        ReadingPlaces({ file }) { it() }.keep("old", text, 300)
        val places = ReadingPlaces({ file }) { it() }
        val threads = listOf(Thread { places.load() }) + (0 until 20).map { n -> Thread { places.keep("n$n", text, 200 + n) } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(300, places.of("old", text))
        for (n in 0 until 20) assertEquals(200 + n, places.of("n$n", text))
        val again = ReadingPlaces({ file }) { it() }.apply { load() }
        for (n in 0 until 20) assertEquals("the file holds the last state", 200 + n, again.of("n$n", text))
    }

    @Test
    fun whatWasHeardToTheEndBeforeTheFileIsReadDoesNotComeBack() {
        val file = SealedFile(File(app.noBackupFilesDir, "places-heard"), { it }, { it })
        ReadingPlaces({ file }) { it() }.keep("old", text, 300)
        ReadingPlaces({ file }) { it() }.apply {
            forget("old")
            load()
        }
        assertEquals(0, ReadingPlaces({ file }) { it() }.apply { load() }.of("old", text))
    }

    /** The same without luck: something is kept and written before anybody has read the file. */
    @Test
    fun aPlaceKeptBeforeTheFileIsReadLeavesTheOldOnes() {
        val file = SealedFile(File(app.noBackupFilesDir, "places-early"), { it }, { it })
        ReadingPlaces({ file }) { it() }.apply {
            keep("old", text, 300)
            keep("read", text, 310)
        }
        val waiting = ArrayList<() -> Unit>()
        val places = ReadingPlaces({ file }) { waiting += it }
        places.forget("read")
        places.keep("new", text, 200)
        waiting.forEach { it() }
        places.load()
        val again = ReadingPlaces({ file }) { it() }.apply { load() }
        for (one in listOf(places, again)) {
            assertEquals(300, one.of("old", text))
            assertEquals(200, one.of("new", text))
            assertEquals("forgotten stays forgotten", 0, one.of("read", text))
        }
    }

    @Test
    fun theLockScreenKnowsThePlaceWhenANewPartBegins() {
        val reader = reader()
        begin(reader)
        val second = engine.spoken[1]
        engine.listener.onStart(second.second)
        idle()
        assertEquals(text.indexOf(second.first), reader.spot)
    }

    @Test
    fun theSwitchTakesEffectWhileItReads() {
        val nod = reading()
        val service = startService()
        nod.setHome { it.copy(aloudGoesOn = false) }
        idle()
        assertNotNull("it goes on reading in the app", nod.reading)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    private fun reading(settings: AppSettings = AppSettings()): NodController {
        val made = NodController(app)
        controller = made
        made.sampleMode = true
        made.settings = settings
        made.speechEngines = { listener -> engine.also { it.listener = listener; listener.onInit(true) } }
        made.appState = ModelParser.parseState(JSONObject("""{"threadId":"t1"}"""))
        val message: ChatMessage = ModelParser.parseMessage(JSONObject().put("id", "m1").put("role", "assistant").put("text", text))
        made.pages = mapOf(DraftStore.chatKey(null) to ChatPage(listOf(message), hasMore = false))
        made.open(Route.Chat(null))
        made.readAloud(message, null)
        idle()
        return made
    }

    private fun startService(): ReadingService {
        val asked = shadowOf(app).nextStartedService
        assertEquals(ReadingService::class.java.name, asked.component?.className)
        val built = Robolectric.buildService(ReadingService::class.java, asked).create().startCommand(0, 1)
        service = built
        idle()
        return built.get()
    }

    @Test
    fun aPlayerStandsOnTheLockScreenWithoutNamesOrText() {
        val nod = reading()
        val service = startService()
        assertFalse(shadowOf(service).isStoppedBySelf)
        val shown: Notification = notifications.getNotification(ReadingService.ID)
        assertEquals(NotificationChannels.READING, shown.channelId)
        assertEquals(Notification.VISIBILITY_PUBLIC, shown.visibility)
        assertEquals("Reading aloud", shown.extras.getString(Notification.EXTRA_TITLE))
        assertFalse(shown.extras.keySet().any { "Ben" in shown.extras.get(it).toString() })
        assertEquals(listOf("15 seconds back", "Pause", "15 seconds ahead", "Stop reading"), shown.actions.map { it.title.toString() })
        // Leaving the app changes nothing, the buttons do.
        nod.left()
        assertNotNull(nod.reading)
        service.onStartCommand(shadowOf(shown.actions[1].actionIntent).savedIntent, 0, 2)
        idle()
        assertTrue(nod.reader.paused)
        assertEquals("Go on", notifications.getNotification(ReadingService.ID).actions[1].title.toString())
        service.onStartCommand(shadowOf(shown.actions[3].actionIntent).savedIntent, 0, 3)
        idle()
        assertNull(nod.reading)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun aLongPauseEndsSoALockedPhoneDoesNotGoOnReading() {
        val nod = reading()
        startService()
        hear("number 20 is")
        nod.reader.pause()
        idle()
        val alarm = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.single()
        assertEquals(ReadingService.LONGEST_PAUSE_MS, alarm.triggerAtMs - SystemClock.elapsedRealtime())
        checkNotNull(alarm.onAlarmListener).onAlarm()
        idle()
        assertNull(nod.reading)
        assertTrue("the place is kept", nod.placeIn(checkNotNull(nod.messageWith("m1"))) > 0)
    }

    @Test
    fun withTheSwitchOffThereIsNoPlayer() {
        val nod = reading(AppSettings(aloudGoesOn = false))
        assertNull(shadowOf(app).nextStartedService)
        nod.left()
        assertNull(nod.reading)
    }

    @Test
    fun aServiceWithNothingToReadEndsAtOnce() {
        val built = Robolectric.buildService(ReadingService::class.java, Intent()).create()
        service = built
        assertTrue(shadowOf(built.get()).isStoppedBySelf)
    }

    @Test
    fun theSwitchIsSaved() {
        val off = AppSettings(aloudGoesOn = false)
        assertFalse(checkNotNull(SettingsCodec.decode(SettingsCodec.encode(off))).aloudGoesOn)
    }
}
