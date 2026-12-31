package nod.client

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nod.client.model.AppState
import nod.client.model.ModelParser
import nod.client.notify.AlertStore
import nod.client.notify.KnownState
import nod.client.net.NetCall
import nod.client.notify.LatestState
import nod.client.notify.Listening
import nod.client.notify.NodPoller
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The service takes the app's answer only when it is as good as one of its own. */
@RunWith(RobolectricTestRunner::class)
class LatestStateTest {
    private val latest = LatestState()
    private val state: AppState = ModelParser.parseState(JSONObject("""{"threadId":"t1"}"""))

    @Test
    fun onlyAnAppOnTheScreenPassesItsAnswersOn() {
        latest.put(state, cleared = 1)
        assertNull("the app is closed", latest.answers.value)
        latest.watch(true)
        latest.put(state, cleared = 1)
        assertSame(state, latest.answers.value?.state)
        latest.watch(false)
        assertNull("nothing stays behind", latest.answers.value)
    }

    /** Stands in for Nod's event stream: it stays open until its call ends, and fails then, as a socket does. */
    private inner class Service(patience: Long = 60_000, silence: Long = 60_000, val networks: MutableStateFlow<Int> = MutableStateFlow(0)) {
        val seen = LinkedBlockingQueue<String>()
        private val calls = LinkedBlockingQueue<NetCall>()
        @Volatile var fails = false
        val listening = Listening(latest, networks, 0, onStream = { calls += it }, patience = patience, silence = silence) { keepGoing, onRefresh ->
            seen += "stream"
            if (fails) throw IOException("no way")
            onRefresh()
            while (keepGoing()) Thread.sleep(5)
            throw IOException("closed")
        }

        fun CoroutineScope.start() = async {
            runCatching {
                listening.run(onAnswer = { seen += "answer" }, look = { seen += "look" }, onRefresh = { seen += "refresh" })
            }
        }

        fun next(): String? = seen.poll(5, TimeUnit.SECONDS)
    }

    @Test
    fun theServiceHasNoStreamOfItsOwnWhileTheAppIsOpen() = runBlocking(Dispatchers.IO) {
        val service = Service()
        val run = with(service) { start() }
        assertEquals(listOf("look", "stream", "refresh"), List(3) { service.next() })
        latest.watch(true)
        latest.put(state, cleared = 1)
        assertEquals("the end of its stream is no failure", "answer", service.next())
        latest.put(state, cleared = 1)
        assertEquals("answer", service.next())
        assertNull(service.seen.poll(200, TimeUnit.MILLISECONDS))
        latest.watch(false)
        assertEquals("it asks for what it may have missed", listOf("look", "stream", "refresh"), List(3) { service.next() })
        run.cancel()
        latest.watch(true)
    }

    /** The service may start while the app is open, as when the owner turns the notifications on. */
    @Test
    fun aServiceThatStartsLaterDoesNotWaitForAChange() = runBlocking(Dispatchers.IO) {
        latest.watch(true)
        val alone = Service(patience = 50)
        val first = with(alone) { start() }
        assertEquals("the app has no connection", "look", alone.next())
        first.cancel()
        latest.put(state, cleared = 1)
        val late = Service()
        val second = with(late) { start() }
        assertEquals("what the app was told before is enough", "answer", late.next())
        second.cancel()
        val silent = Service(silence = 50)
        val third = with(silent) { start() }
        assertEquals(listOf("answer", "look"), List(2) { silent.next() })
        latest.put(state, cleared = 1)
        assertTrue("the app is back", generateSequence { silent.next() }.take(20).any { it == "answer" })
        third.cancel()
    }

    @Test
    fun aNewNetworkEndsTheRoundAndALostStreamFails() = runBlocking(Dispatchers.IO) {
        latest.watch(true)
        val service = Service()
        val run = with(service) { start() }
        service.networks.value = 1
        assertTrue(withTimeout(5_000) { run.await() }.isSuccess)
        assertNull(service.seen.poll())
        latest.watch(false)
        val lost = Service().apply { fails = true }
        assertTrue(withTimeout(5_000) { with(lost) { start() }.await() }.isFailure)
    }

    @Test
    fun aCheckWithAKnownStateAsksNothing() {
        val app = RuntimeEnvironment.getApplication()
        val nod = FakeNod()
        val cleared = AlertStore.cleared.get()
        assertNotNull(NodPoller.poll(app, nod.api, 0, known = KnownState(state, cleared)))
        assertEquals(0, nod.requests.size)
        assertNull("the owner signed out meanwhile", NodPoller.poll(app, nod.api, 0, known = KnownState(state, cleared - 1)))
        assertEquals(0, nod.requests.size)
    }
}
