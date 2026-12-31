package nod.client.notify

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nod.client.net.NetCall

/**
 * How the service learns of changes during one connection. It has the event stream open as long as the app
 * is away. While the app is on the screen, the app has one of its own, and its answers are enough for both.
 *
 * [networks] counts the changes of the network. All of this belongs to the network that was there at [network].
 */
internal class Listening(
    private val app: LatestState,
    private val networks: StateFlow<Int>,
    private val network: Int,
    private val onStream: (NetCall) -> Unit,
    /** How long the app may take for its first answer before the service asks by itself. */
    private val patience: Long = 5_000,
    /** The app asks once a minute even when nothing happens. After a longer silence it has no connection. */
    private val silence: Long = 90_000,
    private val stream: (keepGoing: () -> Boolean, onRefresh: () -> Unit) -> Unit,
) {
    /** Ends when the stream does or the network has changed, and fails as the stream does. */
    suspend fun run(onAnswer: (KnownState) -> Unit, look: () -> Unit, onRefresh: () -> Unit) {
        while (currentCoroutineContext().isActive && networks.value == network) {
            if (app.watching.value) {
                followApp(onAnswer, look)
                continue
            }
            // GET /api/events has no replay. Reload state after every connect or reconnect.
            look()
            listenUntilApp(onRefresh)
            if (!app.watching.value) break
        }
    }

    private suspend fun followApp(onAnswer: (KnownState) -> Unit, look: () -> Unit) = coroutineScope {
        val answers = launch {
            var last: KnownState? = null
            var wait = patience
            while (true) {
                val next = withTimeoutOrNull(wait) { app.answers.first { it != null && it !== last } }
                // An app without a connection says nothing, and then nobody would have looked.
                if (next == null) look() else onAnswer(next)
                last = next ?: last
                wait = silence
            }
        }
        combine(app.watching, networks) { watching, now -> !watching || now != network }.first { it }
        answers.cancel()
    }

    /** What the takeover by the app does to the stream is no failure. */
    private suspend fun listenUntilApp(onRefresh: () -> Unit) = coroutineScope {
        val call = NetCall().also(onStream)
        if (networks.value != network) return@coroutineScope
        val takeover = launch {
            app.watching.first { it }
            call.cancel()
        }
        try {
            withContext(NetCall.current.asContextElement(call)) {
                stream({ isActive && !app.watching.value }, onRefresh)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!app.watching.value) throw error
        } finally {
            takeover.cancel()
        }
    }
}
