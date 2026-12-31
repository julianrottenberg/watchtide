package nod.client

import android.Manifest
import android.media.AudioManager
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.io.File
import java.time.Instant
import java.util.UUID
import nod.client.data.AppSettings
import nod.client.data.ChatArchive
import nod.client.logic.SpokenLanguage
import nod.client.model.Artifact
import nod.client.notify.ReadingService
import nod.client.ui.AudioPlayer
import nod.client.ui.HeardBar
import nod.client.ui.NodController
import nod.client.ui.Route
import nod.client.ui.hearSample
import nod.client.ui.heardOn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowMediaPlayer

/** Two voice messages in one chat. */
@RunWith(RobolectricTestRunner::class)
class AudioPlayerTest {
    @get:Rule(order = 0)
    val permission = object : ExternalResource() {
        override fun before() =
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    private val directory = File(System.getProperty("java.io.tmpdir"), "audio-${UUID.randomUUID()}").apply { mkdirs() }

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun count(label: Int): Int =
        compose.onAllNodesWithContentDescription(compose.activity.getString(label)).fetchSemanticsNodes().size

    @Test
    fun theSecondVoiceMessagePausesTheFirst() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
        val nod = FakeNod()
        val sounds = listOf("a1111111-1111-4111-8111-111111111111", "b1111111-1111-4111-8111-111111111111").map {
            nod.on("GET /api/artifacts/$it", "sound")
            Artifact(it, "voice.wav", "audio/wav", 5, "/api/artifacts/$it")
        }
        val archive = ChatArchive(directory = directory, wrapKey = { it }, unwrapKey = { it }, eraseKey = {}, isLocked = { false }, now = Instant::now)
        val controller = NodController.forTest(
            compose.activity.application,
            AppSettings(serverUrl = "https://nod.example.ts.net", token = "synthetic-test-token"),
            archive,
            nod.api,
        )
        compose.runOnUiThread {
            compose.activity.setContent { MaterialTheme { Column { sounds.forEach { AudioPlayer(controller, it) } } } }
        }
        val play = compose.onAllNodesWithContentDescription(compose.activity.getString(R.string.audio_play))
        play[0].performClick()
        compose.waitUntil(5_000) { count(R.string.audio_pause) == 1 }
        // Only the second one still offers to play.
        play[0].performClick()
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            nod.requests.size >= 2 && controller.sounds.on == sounds[1].id
        }
        compose.waitUntil(5_000) {
            val nodes = compose.onAllNodesWithContentDescription(compose.activity.getString(R.string.audio_pause)).fetchSemanticsNodes()
            val waiting = compose.onAllNodesWithContentDescription(compose.activity.getString(R.string.audio_play)).fetchSemanticsNodes()
            nodes.size == 1 && waiting.size == 1 && waiting.single().positionInRoot.y < nodes.single().positionInRoot.y
        }
        assertEquals(1, count(R.string.audio_pause))
        compose.runOnUiThread { controller.sounds.pause() }
        compose.waitUntil(5_000) { count(R.string.audio_pause) == 0 }
        compose.runOnUiThread {
            // The place of a file outlives the next file, and goes with the server.
            controller.sounds.jumpNear(30_000)
            controller.sounds.stop()
            assertEquals(30_000, controller.sounds.placeOf(sounds[1].id))
            controller.sounds.forget()
            assertEquals(0, controller.sounds.placeOf(sounds[1].id))
        }
    }

    @Test
    fun aVoiceMessageBehavesLikeReadingAloud() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
        ReadingService.reset()
        val app = compose.activity.application
        val nod = FakeNod().apply { on("GET /api/artifacts/${sound.id}", "sound") }
        val archive = ChatArchive(directory = directory, wrapKey = { it }, unwrapKey = { it }, eraseKey = {}, isLocked = { false }, now = Instant::now)
        val settings = AppSettings(serverUrl = "https://nod.example.ts.net", token = "synthetic-test-token")
        val controller = NodController.forTest(app, settings, archive, nod.api)
        compose.runOnUiThread { controller.sounds.toggle(sound) }
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            controller.sounds.on == sound.id
        }
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        compose.runOnUiThread {
            assertEquals(ReadingService::class.java.name, shadowOf(app).nextStartedService.component?.className)
            // A call: it falls silent and goes on after it.
            val focus = audio.lastAudioFocusRequest.listener
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.sounds.paused)
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(controller.sounds.paused)
            // Leaving the app changes nothing while the switch is on.
            controller.left()
            assertFalse(controller.sounds.paused)
            controller.settings = settings.copy(aloudGoesOn = false)
            controller.left()
            assertTrue(controller.sounds.paused)
            controller.sounds.forget()
            assertNull(controller.sounds.on)
        }
    }

    @Test
    fun aFileThatIsStillOnItsWayDoesNotStartAfterAPause() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
        val nod = FakeNod().apply { on("GET /api/artifacts/${sound.id}", "sound") }
        val archive = ChatArchive(directory = directory, wrapKey = { it }, unwrapKey = { it }, eraseKey = {}, isLocked = { false }, now = Instant::now)
        val settings = AppSettings(serverUrl = "https://nod.example.ts.net", token = "synthetic-test-token", aloudGoesOn = false)
        val controller = NodController.forTest(compose.activity.application, settings, archive, nod.api)
        compose.runOnUiThread {
            controller.sounds.toggle(sound)
            assertEquals(sound.id, controller.sounds.loading)
            controller.left()
            assertNull(controller.sounds.loading)
        }
        Thread.sleep(500)
        compose.waitForIdle()
        assertNull(controller.sounds.on)
        assertNull(controller.sounds.failed)
    }

    private fun controllerWith(nod: FakeNod) = NodController.forTest(
        compose.activity.application,
        AppSettings(serverUrl = "https://nod.example.ts.net", token = "synthetic-test-token"),
        ChatArchive(directory = directory, wrapKey = { it }, unwrapKey = { it }, eraseKey = {}, isLocked = { false }, now = Instant::now),
        nod.api,
    )

    @Test
    fun aRecordingGoesOnAcrossPagesWithABar() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
        val controller = controllerWith(FakeNod().apply { on("GET /api/artifacts/${sound.id}", "sound") })
        compose.runOnUiThread {
            controller.open(Route.Chat(null))
            controller.sounds.toggle(sound)
        }
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            controller.sounds.on == sound.id
        }
        compose.runOnUiThread {
            assertFalse("its own page has the controls", heardOn(controller, controller.route))
            controller.open(Route.Settings)
            assertEquals(sound.id, controller.sounds.on)
            assertFalse(controller.sounds.paused)
            assertTrue(heardOn(controller, controller.route))
            compose.activity.setContent { MaterialTheme { HeardBar(controller, Route.Settings) } }
        }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.audio_pause)).performClick()
        compose.runOnIdle { assertTrue(controller.sounds.paused) }
        // The lock screen hears of a new speed while it is paused, and nothing starts to play.
        compose.runOnIdle {
            controller.sounds.rateChanged()
            assertTrue(controller.sounds.paused)
        }
        compose.onNodeWithText(compose.activity.getString(R.string.audio_player)).performClick()
        compose.runOnIdle { assertEquals(Route.Chat(null), controller.route) }
        compose.runOnUiThread {
            controller.sounds.resume()
            controller.hearSample("Hello.", SpokenLanguage.ENGLISH)
            assertTrue("one at a time", controller.sounds.paused)
            assertTrue("its bar stays", heardOn(controller, Route.Settings))
            controller.stopReading()
            controller.sounds.stop()
        }
        compose.runOnIdle { assertFalse(heardOn(controller, Route.Settings)) }
    }

    @Test
    fun aVoiceIsTriedOutOnItsPageOnly() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(4_000, 0) }
        val nod = FakeNod().apply { on("POST /api/speech/preview", "sound") }
        val controller = controllerWith(nod)
        compose.runOnUiThread { controller.sounds.tryVoice("kokoro:one") }
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            controller.sounds.on != null
        }
        assertEquals("kokoro:one", nod.sent("POST /api/speech/preview").first().getString("voice"))
        compose.runOnUiThread {
            assertFalse("no bar for a sample", heardOn(controller, Route.Settings))
            controller.sounds.stopSample()
            assertNull("another voice was chosen", controller.sounds.on)
            controller.sounds.tryVoice("kokoro:one")
        }
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            controller.sounds.on != null
        }
        compose.runOnUiThread {
            controller.open(Route.Settings)
            assertNull(controller.sounds.on)
        }
    }

    private companion object {
        val sound = Artifact("c1111111-1111-4111-8111-111111111111", "voice.wav", "audio/wav", 5, "/api/artifacts/c1111111-1111-4111-8111-111111111111")
    }
}
