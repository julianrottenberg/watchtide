package nod.client

import android.Manifest
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import nod.client.data.AppSettings
import nod.client.data.DraftStore
import nod.client.data.ReadingSource
import nod.client.data.ReadingSpeed
import nod.client.logic.SpeechAccount
import nod.client.logic.SpeechProvider
import nod.client.model.ModelParser
import nod.client.net.PackDownload
import nod.client.ui.ChatPage
import nod.client.ui.NodController
import nod.client.ui.Route
import nod.client.ui.Samples
import nod.client.ui.SettingsPage
import nod.client.ui.setHome
import nod.client.voice.VoicePack
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The long-press entry and the bar above the composer while an answer is read aloud. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ReadAloudScreenTest {
    @get:Rule(order = 0)
    val permission = object : ExternalResource() {
        override fun before() =
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    private val controller by lazy { ViewModelProvider(compose.activity)[NodController::class.java] }

    private fun startHelperChat(): HeldSpeech {
        compose.waitForSettings(controller)
        var held: HeldSpeech? = null
        compose.runOnUiThread {
            Samples.chats(controller)
            held = HeldSpeech.install(controller)
            controller.open(Route.Chat("bot-ada"))
        }
        compose.waitForIdle()
        return checkNotNull(held)
    }

    private fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Test
    fun theBarStandsOnEveryPage() {
        startHelperChat()
        compose.onNodeWithText("Draft the plan").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Read aloud").performClick()
        settle()
        for (route in listOf(Route.SearchAll, Route.Page(SettingsPage.ABOUT), Route.Settings, Route.Chats)) {
            compose.runOnUiThread { controller.open(route) }
            compose.waitForIdle()
            compose.onNodeWithText("Ada is reading aloud").assertIsDisplayed()
            compose.onAllNodesWithContentDescription("Stop reading").assertCountEquals(1)
        }
    }

    @Test
    fun theSheetReadsAnAnswerAndTheBarStopsIt() {
        startHelperChat()
        compose.onNodeWithText("Draft the plan").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Read aloud").assertIsDisplayed().performClick()
        settle()
        assertNotNull(controller.reading)
        compose.onNodeWithText("Ada is reading aloud").assertIsDisplayed()
        // One in the bar, one under the answer itself.
        compose.onAllNodesWithContentDescription("Stop reading").assertCountEquals(2)
        compose.onAllNodesWithContentDescription("Stop reading").onLast().performClick()
        compose.waitForIdle()
        assertNull(controller.reading)
        compose.onNodeWithText("Ada is reading aloud").assertDoesNotExist()
    }

    @Test
    fun theButtonUnderTheNewestAnswerReadsItAndStopsIt() {
        val held = startHelperChat()
        compose.onNodeWithContentDescription("Read aloud").performClick()
        settle()
        assertNotNull(controller.reading)
        assertTrue(held.spoken.isNotEmpty())
        compose.onAllNodesWithContentDescription("Stop reading").onFirst().performClick()
        compose.waitForIdle()
        assertNull(controller.reading)
        compose.onNodeWithContentDescription("Read aloud").assertExists()
    }

    @Test
    fun theSettingsPageSetsServiceVoiceAndSpeed() {
        compose.waitForSettings(controller)
        val asked = mutableListOf<String>()
        compose.runOnUiThread {
            Samples.chats(controller)
            controller.setHome { it.copy(aloudGerman = "old-voice") }
            controller.speechEngines = { listener ->
                asked += controller.settings?.aloudEngine.orEmpty()
                HeldSpeech().also { listener.onInit(true) }
            }
            controller.open(Route.Page(SettingsPage.ALOUD))
        }
        settle()
        compose.onNodeWithText("Second service").performScrollTo().performClick()
        settle()
        assertEquals("org.example.second", controller.settings?.aloudEngine)
        assertEquals("another service starts anew", listOf("", "org.example.second"), asked)
        assertEquals("a voice belongs to its service", "", controller.settings?.aloudGerman)
        compose.onNodeWithContentDescription("Speed").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(ReadingSpeed.FAST.ordinal.toFloat()) }
        settle()
        assertEquals(ReadingSpeed.FAST, controller.settings?.aloudSpeed)
        compose.onNodeWithText("German voice").performScrollTo().performClick()
        settle()
        compose.onNodeWithText("de-local").performClick()
        settle()
        assertEquals("de-local", controller.settings?.aloudGerman)
        assertEquals("", controller.settings?.aloudEnglish)
    }

    @Test
    fun theSpeedChangesWhileReading() {
        val held = startHelperChat()
        compose.onNodeWithContentDescription("Read aloud").performClick()
        settle()
        val before = held.spoken.size
        compose.onNodeWithContentDescription("Speed 1×").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("1.6×").performClick()
        settle()
        assertEquals(ReadingSpeed.FASTER, controller.settings?.aloudSpeed)
        assertNotNull(controller.reading)
        assertTrue("it goes on by itself", held.spoken.size > before)
        compose.onNodeWithContentDescription("Speed 1.6×").assertIsDisplayed()
    }

    @Test
    fun anOnlineServiceIsSetUpOnThePage() {
        compose.waitForSettings(controller)
        val asked = mutableListOf<String>()
        compose.runOnUiThread {
            Samples.chats(controller)
            controller.onlineVoice.client = FakeWeb { url, headers, _ ->
                asked += url
                assertTrue("the list is public, the key stays here", headers.isEmpty())
                200 to OPENROUTER_LIST.toByteArray()
            }.client
            controller.open(Route.Page(SettingsPage.ALOUD))
        }
        settle()
        compose.onNodeWithText("A service on the internet").performScrollTo().performClick()
        settle()
        assertEquals(true, controller.settings?.aloudOnline)
        compose.onNodeWithText("Your text goes to OpenRouter").assertExists()
        compose.onNodeWithText("Fish Audio, which runs the model", substring = true).assertExists()
        assertEquals("a model and a voice are chosen", "Ethan", controller.settings?.aloudAccount?.voiceName)
        compose.onNodeWithText("Hear a sample").performScrollTo().assertIsNotEnabled()
        // Robolectric never comes to rest with a text field in a dialog, so the words go in behind it.
        compose.runOnUiThread {
            assertFalse(controller.onlineVoice.setKey("schlüssel"))
            assertTrue(controller.onlineVoice.setKey(" test-key-1 "))
        }
        compose.waitForIdle()
        assertEquals("test-key-1", controller.settings?.aloudAccount?.key)
        compose.onNodeWithText("Saved on this phone, encrypted").assertExists()
        compose.onNodeWithText("Model").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            settle()
            controller.onlineVoice.models.isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithText("Example: Two").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        val account = checkNotNull(controller.settings?.aloudAccount)
        assertEquals("example/two", account.model)
        assertEquals("the phone speaks English", "en-US-Kim:Two", account.voice)
        assertEquals("wav", account.format)
        assertEquals(1, asked.size)
        compose.onNodeWithText("Hear a sample").performScrollTo().assertIsEnabled()
    }

    @Test
    fun aVoiceOfFishAudioIsPulledChosenAndHeard() {
        compose.waitForSettings(controller)
        val id = "a".repeat(32)
        val held = HeldSpeech()
        compose.runOnUiThread {
            Samples.chats(controller)
            // As it was saved before the app knew these voices.
            controller.setHome { it.copy(aloudOnline = true, aloudAccounts = mapOf(SpeechProvider.OPENROUTER to SpeechAccount(key = "test-key-1", model = "fish-audio/s3-pro:free"))) }
            controller.settings = controller.settings?.let(controller.onlineVoice::repaired)
            controller.speechEngines = { listener -> held.also { listener.onInit(true) } }
            controller.onlineVoice.client = FakeWeb { url, headers, _ ->
                assertTrue(url.startsWith("https://api.fish.audio/"))
                assertTrue(headers.isEmpty())
                200 to """{"items":[{"_id":"$id","title":"Kim","tags":["female","calm"]}]}""".toByteArray()
            }.client
            controller.open(Route.Page(SettingsPage.ALOUD))
        }
        settle()
        assertEquals("Ethan", controller.settings?.aloudAccount?.voiceName)
        compose.onNodeWithText("Voice").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            settle()
            controller.onlineVoice.voices.isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithText("Kim").performClick()
        settle()
        assertEquals(id, controller.settings?.aloudAccount?.voice)
        assertEquals("the owner hears it at once", 1, held.spoken.size)
        compose.onNodeWithText("Done").performClick()
        settle()
        compose.onNodeWithText("Kim").assertExists()
    }

    @Test
    fun theVoiceInTheAppIsLoadedFirstAndThenChosen() {
        compose.waitForSettings(controller)
        compose.runOnUiThread { Samples.chats(controller) }
        val held = HeldSpeech.install(controller)
        val directory = VoicePack.directory(compose.activity)
        directory.deleteRecursively()
        compose.runOnUiThread { controller.open(Route.Page(SettingsPage.ALOUD)) }
        settle()
        compose.onNodeWithText("A voice in Watchtide").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            settle()
            controller.localVoice.installed == false
        }
        assertEquals(ReadingSource.LOCAL, controller.settings?.aloudSource)
        compose.onNodeWithText("Load the voice", substring = true).performScrollTo().assertIsDisplayed()
        // What it is, who made it and where it is loaded from, before anything is loaded.
        compose.onNodeWithText("Supertonic 3, a speech model by the company Supertone", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("huggingface.co, a public website", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("See the files").performScrollTo().performClick()
        settle()
        compose.onNodeWithText(VoicePack.FILES_PAGE, substring = true).assertExists()
        compose.onNodeWithText("Copy link").performClick()
        settle()
        // Files of the right length, as if they had been loaded and checked.
        directory.mkdirs()
        for (file in VoicePack.files) RandomAccessFile(File(directory, file.name), "rw").use { it.setLength(file.size) }
        compose.runOnUiThread { controller.localVoice.look() }
        compose.waitUntil(5_000) {
            settle()
            controller.localVoice.installed == true
        }
        compose.onNodeWithText("Where this voice comes from").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Woman 1").performScrollTo().performClick()
        compose.onNodeWithText("Man 2").performScrollTo().performClick()
        settle()
        assertEquals(6, controller.settings?.aloudLocalVoice)
        assertEquals("the owner hears it at once", 1, held.spoken.size)
        compose.onNodeWithText("Done").performClick()
        settle()
        compose.onNodeWithText("Delete the voice from the phone", substring = true).performScrollTo().performClick()
        compose.waitUntil(5_000) {
            settle()
            !directory.exists()
        }
        compose.onNodeWithText("Load the voice", substring = true).assertExists()
    }

    @Test
    fun loadingAgainWaitsForTheOneThatWasPaused() {
        compose.waitForSettings(controller)
        VoicePack.directory(compose.activity).deleteRecursively()
        val asked = AtomicInteger()
        val gate = CountDownLatch(1)
        val setup = controller.localVoice
        setup.download = PackDownload(VoicePack.HOST) {
            asked.incrementAndGet()
            gate.await(5, TimeUnit.SECONDS)
            throw IOException("no network")
        }
        compose.runOnUiThread { setup.load() }
        compose.waitUntil(5_000) { asked.get() == 1 }
        compose.runOnUiThread {
            setup.pause()
            setup.load()
        }
        repeat(5) {
            settle()
            Thread.sleep(20)
        }
        assertEquals("the first still holds the file", 1, asked.get())
        gate.countDown()
        compose.waitUntil(5_000) {
            settle()
            controller.notice != null
        }
        assertFalse(setup.loading)
        assertEquals(2, asked.get())
        assertEquals("Loading broke off. It goes on from there the next time.", controller.notice)
    }

    @Test
    fun anotherServerNeedsItsKeyAgainAndSigningOutForgetsAll() {
        compose.waitForSettings(controller)
        compose.runOnUiThread {
            Samples.chats(controller)
            controller.readWith(ReadingSource.ONLINE)
            val online = controller.onlineVoice
            online.choose(SpeechProvider.OWN)
            assertFalse(online.setAddress("http://speech.example.org"))
            assertTrue(online.setAddress("https://speech.example.org/v1"))
            assertTrue(online.setKey("test-key-1"))
            assertTrue(online.setAddress("https://speech.example.org/v1/"))
            assertEquals("test-key-1", controller.settings?.aloudAccount?.key)
            assertTrue(online.setAddress("https://other.example.org/v1"))
            assertEquals("", controller.settings?.aloudAccount?.key)
            online.choose(SpeechProvider.MISTRAL)
            assertEquals("each service keeps its own", "https://other.example.org/v1", controller.settings?.aloudAccounts?.get(SpeechProvider.OWN)?.address)
            assertEquals("voice_478", controller.settings?.aloudAccount?.voice)
        }
    }

    @Test
    fun aChosenServiceThatIsSilentCanBeLeft() {
        compose.waitForSettings(controller)
        compose.runOnUiThread {
            Samples.chats(controller)
            controller.setHome { it.copy(aloudEngine = "org.example.broken") }
            controller.speechEngines = { listener ->
                HeldSpeech().also { listener.onInit(controller.settings?.aloudEngine.isNullOrEmpty()) }
            }
            controller.open(Route.Page(SettingsPage.ALOUD))
        }
        settle()
        compose.onNodeWithText("The chosen speech service doesn't answer.").assertIsDisplayed()
        compose.onNodeWithText("The phone's choice").performClick()
        settle()
        assertEquals("", controller.settings?.aloudEngine)
        compose.onNodeWithText("German voice").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun whileReadingTheSameEntrySaysStopReading() {
        startHelperChat()
        val message = checkNotNull(controller.pages[DraftStore.chatKey("bot-ada")]?.messages?.firstOrNull { it.isAssistant })
        compose.runOnUiThread { controller.readAloud(message, "bot-ada") }
        settle()
        assertNotNull(controller.reading)
        compose.onNodeWithText("Draft the plan").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Stop reading").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertNull(controller.reading)
    }

    @Test
    fun ownerMessagesApprovalsAndCodesHaveNoReadAloud() {
        compose.waitForSettings(controller)
        compose.runOnUiThread {
            Samples.chats(controller)
            controller.open(Route.Chat(null))
        }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Thanks!"))
        compose.onNodeWithText("Thanks!").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Copy").assertIsDisplayed()
        compose.onNodeWithText("Read aloud").assertDoesNotExist()
        compose.onNodeWithText("Copy").performClick()
        compose.waitForIdle()

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("I wrote the weekly summary for Ben."))
        compose.onNodeWithText("I wrote the weekly summary for Ben.").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Copy").assertIsDisplayed()
        compose.onNodeWithText("Read aloud").assertDoesNotExist()
        compose.onNodeWithText("Copy").performClick()
        compose.waitForIdle()

        val code = ModelParser.parseMessage(
            JSONObject("""{"id":"c1","role":"assistant","createdAt":"2026-01-02T08:00:00Z","text":"482913"}"""),
        )
        compose.runOnUiThread {
            controller.pages = controller.pages + (DraftStore.chatKey(null) to ChatPage(listOf(code), hasMore = false))
        }
        compose.waitForIdle()
        compose.onNodeWithText("482913").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Copy").assertIsDisplayed()
        compose.onNodeWithText("Read aloud").assertDoesNotExist()
    }

    @Test
    fun runningAnswersHaveNoActions() {
        compose.waitForSettings(controller)
        compose.runOnUiThread { Samples.working(controller) }
        compose.waitForIdle()
        compose.onNodeWithText("I found three trains that fit.", substring = true).performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Copy").assertDoesNotExist()
        compose.onNodeWithText("Read aloud").assertDoesNotExist()
    }

    @Test
    fun turningThePhoneKeepsReading() {
        startHelperChat()
        val message = checkNotNull(controller.pages[DraftStore.chatKey("bot-ada")]?.messages?.firstOrNull { it.isAssistant })
        compose.runOnUiThread { controller.readAloud(message, "bot-ada") }
        settle()
        assertNotNull(controller.reading)
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(controller.reading)
        compose.onNodeWithText("Ada is reading aloud").assertIsDisplayed()
    }

    @Test
    fun theBarStandsAboveTheTabsAndLeadsBackToTheChat() {
        startHelperChat()
        val message = checkNotNull(controller.pages[DraftStore.chatKey("bot-ada")]?.messages?.firstOrNull { it.isAssistant })
        compose.runOnUiThread { controller.readAloud(message, "bot-ada") }
        settle()
        assertNotNull(controller.reading)
        compose.runOnUiThread { controller.open(Route.Chats) }
        settle()
        compose.onNodeWithText("Ada is reading aloud").assertIsDisplayed()
        compose.onAllNodesWithText("Chats").onLast().assertIsDisplayed()
        compose.onNodeWithContentDescription("Pause").performClick()
        settle()
        assertTrue(controller.reader.paused)
        compose.onNodeWithContentDescription("Go on").assertIsDisplayed()
        compose.onNodeWithText("Ada is paused").performClick()
        settle()
        assertEquals(Route.Chat("bot-ada"), controller.route)
        compose.onNodeWithContentDescription("Go on").performClick()
        settle()
        assertFalse(controller.reader.paused)
    }

    @Test
    fun playingASoundStopsReading() {
        compose.waitForSettings(controller)
        val message = ModelParser.parseMessage(
            JSONObject(
                """{"id":"a-msg","role":"assistant","createdAt":"2026-01-02T08:00:00Z","text":"Listen to this.",
                 "attachments":[{"id":"11111111-1111-4111-8111-111111111111","name":"notes.ogg","mimeType":"audio/ogg","size":10,
                 "url":"/api/artifacts/11111111-1111-4111-8111-111111111111"}]}""",
            ),
        )
        compose.runOnUiThread {
            Samples.chats(controller)
            HeldSpeech.install(controller)
            controller.testApi = FakeNod().api
            controller.pages = controller.pages + (DraftStore.chatKey(null) to ChatPage(listOf(message), hasMore = false))
            controller.open(Route.Chat(null))
        }
        compose.waitForIdle()
        compose.runOnUiThread { controller.readAloud(message, null) }
        settle()
        assertNotNull(controller.reading)
        compose.onNodeWithContentDescription("Play").performClick()
        compose.waitForIdle()
        assertNull(controller.reading)
    }

    @Test
    fun aTapInTheTextAndTheTimelineGoToAnotherPlace() {
        val held = startHelperChat()
        compose.onNodeWithText("Draft the plan").performClick()
        assertNull("without a reading a tap does nothing", controller.reading)
        compose.onNodeWithContentDescription("Read aloud").performClick()
        settle()
        held.spoken.clear()
        compose.onNodeWithText("Draft the plan").performTouchInput { click() }
        settle()
        assertTrue(held.spoken.first(), held.spoken.first().startsWith("Draft the plan"))
        held.spoken.clear()
        // A link stays a link, and holding still opens the menu.
        compose.onNodeWithText("Draft the plan").performTouchInput { longClick() }
        compose.waitForIdle()
        assertTrue(held.spoken.isEmpty())
        compose.onNodeWithText("Copy").assertIsDisplayed().performClick()
        settle()
        compose.onNodeWithContentDescription("Position in the answer").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        settle()
        assertEquals(1, held.spoken.size)
        assertNotNull(controller.reading)
        compose.onNodeWithText(" left", substring = true).assertIsDisplayed()
    }
}
