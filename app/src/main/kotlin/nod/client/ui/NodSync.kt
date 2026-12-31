package nod.client.ui

import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nod.client.R
import nod.client.data.AppSettings
import nod.client.data.DraftStore
import nod.client.logic.ConnectionState
import nod.client.logic.LiveEvent
import nod.client.logic.LiveState
import nod.client.logic.LiveStream
import nod.client.logic.NotificationRouting
import nod.client.logic.Outbox
import nod.client.logic.SeenLogic
import nod.client.logic.mergeLatestPage
import nod.client.model.AppState
import nod.client.model.ChatMessage
import nod.client.model.MessagePage
import nod.client.net.ApiException
import nod.client.net.NetCall
import nod.client.net.NodApiClient
import nod.client.net.PhoneKey
import nod.client.net.RawMessagePage
import nod.client.net.Tunnels
import nod.client.net.WAY_REFUSED
import nod.client.notify.AlertStore
import nod.client.notify.LatestState
import nod.client.notify.Reads
import nod.client.notify.SignInAlert
import nod.client.notify.Snoozes
import nod.client.ts.NetworkWatch
import nod.client.ts.TailscaleManager
import nod.client.ts.TailscaleStart
import nod.client.ui.NodController.Companion.EVENTS_WAITING
import nod.client.ui.NodController.Companion.FAST_POLL_MS
import nod.client.ui.NodController.Companion.FOCUS
import nod.client.ui.NodController.Companion.KEY_RETRY_MS
import nod.client.ui.NodController.Companion.LIVE_FRAME_MS
import nod.client.ui.NodController.Companion.RELOAD_GAP_MS
import nod.client.ui.NodController.Companion.SETTLE_MS
import nod.client.ui.NodController.Companion.SIGN_IN_POLL_MS
import nod.client.ui.NodController.Companion.SLOW_POLL_MS
import nod.client.ui.NodController.Companion.STREAM_RETRY_MS
import nod.client.ui.NodController.Companion.STREAM_SHORT_MS
import nod.client.widget.NodWidget
import org.json.JSONArray
import org.json.JSONObject

// Staying up to date with Nod: the connection, the event stream, and what an answer changes.

private class Loaded(
    val started: TailscaleStart,
    val state: AppState? = null,
    val page: MessagePage? = null,
    val rawState: JSONObject? = null,
    val rawPage: JSONArray? = null,
    val api: NodApiClient? = null,
    val loginUrl: String = "",
)

/**
 * Keeps the screens current while the app is on screen: the event stream says when
 * something changed, and a slow poll catches what it misses.
 */
suspend fun NodController.stayConnected() = coroutineScope {
    if (sampleMode || settings?.isValid() != true) return@coroutineScope
    launch { listen() }
    var misses = 0
    val moved = AtomicBoolean()
    // From Wi-Fi to mobile data, or out of a tunnel: what was open leads nowhere now.
    val network = NetworkWatch(context) {
        TailscaleManager.networkChanged()
        Tunnels.shared.clear()
        streaming = false
        streamCall?.cancel()
        moved.set(true)
        requestRefresh()
    }
    network.start()
    LatestState.shared.watch(true)
    try {
        while (isActive) {
            urgent.set(false)
            val began = SystemClock.elapsedRealtime()
            refreshNow()
            val connected = connectionState is ConnectionState.Connected
            misses = if (connected || moved.getAndSet(false)) 0 else misses + 1
            val wait = when {
                connected && streaming -> SLOW_POLL_MS
                connected -> FAST_POLL_MS
                connectionState is ConnectionState.NeedsSignIn -> SIGN_IN_POLL_MS
                else -> FAST_POLL_MS shl misses.coerceAtMost(3)
            }
            withTimeoutOrNull(wait) { wakeUps.receive() }
            delay(SETTLE_MS)
            // While Nod works its stream reports a change many times a second. What the owner does goes first (RES-2).
            val rest = began + RELOAD_GAP_MS - SystemClock.elapsedRealtime()
            if (rest > 0) withTimeoutOrNull(rest) { while (!urgent.get()) wakeUps.receive() }
        }
    } finally {
        LatestState.shared.watch(false)
        network.stop()
    }
}

/** The tasks page lists schedules, and so does the chat list when the owner asked for them. */
internal fun NodController.wantsSchedules(): Boolean = route == Route.Tasks || (route == Route.Chats && settings?.homeSchedules == true)

/**
 * Nod's token opens everything and must not stay on the phone. Once Nod has accepted it, the door
 * on the server swaps it for a key of this phone's own. Where that failed, it is asked again after
 * a while, and the connection page says that the phone still holds the token.
 */
private suspend fun NodController.swapToken(used: AppSettings, api: NodApiClient) {
    val now = SystemClock.elapsedRealtime()
    if (PhoneKey.isKey(used.token) || askedForKeyAt?.let { now - it < KEY_RETRY_MS } == true) return
    askedForKeyAt = now
    val key = guarded { api.pair(Build.MODEL) }.getOrNull() ?: return
    val current = settings ?: return
    if (current.serverUrl != used.serverUrl || current.token != used.token) return
    // In memory first, so that another setting changed meanwhile is saved with the key.
    val updated = current.copy(token = key)
    settings = updated
    val kept = write(updated)
    if (kept) {
        PhoneKey.retire(used.token)
    } else {
        settings?.takeIf { it.token == key }?.let { saveSoon(it.copy(token = used.token)) }
        guarded { api.giveBack(key) }
    }
}

internal suspend fun NodController.refreshOnce() {
    if (connection.pending) return connection.continueSignIn()
    val current = settings ?: return
    if (!current.isValid()) {
        connectionState = ConnectionState.NotSetUp
        return
    }
    if (appState == null && connectionState == ConnectionState.NotSetUp) connectionState = ConnectionState.Connecting
    val botId = (stack.lastOrNull { it is Route.Chat && it.messageId == null } as? Route.Chat)?.botId
    val sentBefore = delivered.toSet()
    val cleared = AlertStore.cleared.get()
    val outcome = guarded {
        when (val started = node.start(context, current)) {
            is TailscaleStart.Running -> {
                val api = apiFor(current, started)
                val state = api.stateWithRaw()
                val page = botId?.let { helperPage(api, it) }
                Loaded(
                    started = started,
                    state = state.state,
                    page = page?.page,
                    rawState = state.json,
                    rawPage = page?.messages,
                    api = api,
                )
            }
            is TailscaleStart.NeedsLogin ->
                Loaded(started, loginUrl = started.loginUrl.ifEmpty { node.loginUrl() })
            is TailscaleStart.Failed -> Loaded(started)
        }
    }
    if (settings?.serverUrl != current.serverUrl || settings?.token != current.token) return
    val loaded = outcome.getOrElse {
        peerChanged = isRefused(it) && guarded { node.peerChanged() }.getOrDefault(false)
        connectionState = ConnectionState.Failed(if (peerChanged) text(R.string.error_peer_changed) else friendly(it))
        unread.refreshFailed()
        // Nothing gets through. The sign-in to Tailscale may have run out, which the node knows.
        if (!peerChanged && (it as? ApiException)?.status in setOf(null, 0)) {
            (guarded { node.recheck(context, current) }.getOrNull() as? TailscaleStart.NeedsLogin)?.let { asks -> showSignIn(asks) }
        }
        return
    }
    peerChanged = false
    applyStartState(loaded.started)
    when (val started = loaded.started) {
        is TailscaleStart.Running -> {
            pin(started)
            val state = loaded.state ?: return
            LatestState.shared.put(state, cleared)
            show(state, botId, loaded.page, sentBefore)
            loaded.rawState?.let { raw ->
                val archivePages = if (botId != null && loaded.rawPage != null) {
                    mapOf(DraftStore.chatKey(botId) to loaded.rawPage)
                } else {
                    emptyMap()
                }
                keeper.queue(raw, archivePages)
                loaded.api?.let { api -> keeper.fetchHelpers(api, state.bots.filter { it.id != botId }) }
            }
            loginUrl = ""
            connectionState = ConnectionState.Connected
            if (!canRecord) loadSpeech()
            loaded.api?.let(setup.update::check)
            loaded.api?.let { swapToken(current, it) }
        }
        is TailscaleStart.NeedsLogin -> {
            loginUrl = loaded.loginUrl
            connectionState = ConnectionState.NeedsSignIn
            unread.refreshFailed()
        }
        is TailscaleStart.Failed -> {
            unread.refreshFailed()
            loginUrl = ""
            connectionState = ConnectionState.Failed(startMessage(started))
        }
    }
}

/** A helper that was deleted meanwhile must not make the whole refresh fail. */
internal fun NodController.helperPage(api: NodApiClient, botId: String): RawMessagePage? = try {
    api.messagesWithRaw(botId = botId)
} catch (error: ApiException) {
    if (error.status == 404) null else throw error
}

internal fun NodController.show(state: AppState, botId: String?, page: MessagePage?, sentBefore: Set<String>) {
    liveAnswered = true
    answersSeen++
    storedChatsAt = null
    if (appState != null && appState?.threadId != state.threadId) {
        // A new conversation. Nothing of the old one can be continued or answered.
        pages = emptyMap()
        live = LiveState()
        replies.clear()
    }
    // Named now. From here on a mark that looks like the old one is a real one again, as after a reset.
    if (markBeforeClear != state.chatClearedAt) markBeforeClear = null
    val next = pages.toMutableMap()
    next.merge(null, state.messages, state.hasEarlierMessages)
    if (botId != null && page != null) next.merge(botId, page.messages, page.hasMore)
    val stored = state.messages + page?.messages.orEmpty()
    val byId = stored.associateBy { it.id }
    // A search result shows the same messages, so a card answered there closes there too.
    for ((key, found) in next.toMap()) {
        if (key.startsWith(FOCUS)) next[key] = found.copy(messages = found.messages.map { byId[it.id] ?: it })
    }
    pages = next
    appState = state
    activity = state.activity
    live = LiveStream.settle(live, stored, state.turns, state.chatClearedAt)
    outbox = Outbox.settle(outbox, stored).filterNot { it.clientId in sentBefore }
    delivered -= sentBefore
    if (seenLoaded) {
        val before = seen
        val read = if (sharesReads) Reads.adopt(state) else emptySet()
        Reads.begin(SeenLogic.latestAnswers(state))
        if (!sampleMode && seen != before) diskScope.launch { Reads.settle(context, read) }
        tellReads()
    }
    unread.refreshed()
    stopReadingIfGone()
    val here = state.bots.mapTo(mutableSetOf(NotificationRouting.chatKeyOf(null))) { NotificationRouting.chatKeyOf(it.id) }
    if (!here.containsAll(Snoozes.marks.keys)) diskScope.launch { Snoozes.keepOnly(context, here) }
    val widgetRound = NodWidget.round
    if (!sampleMode) ioScope.launch { NodWidget.update(context, state, round = widgetRound) }
}

/** Reads the event stream while the app is on screen and reconnects when it ends. */
private suspend fun NodController.listen() {
    var short = 0
    while (true) {
        snapshotFlow { connectionState is ConnectionState.Connected }.first { it }
        val began = SystemClock.elapsedRealtime()
        val call = NetCall().also { streamCall = it }
        val wanted = AtomicBoolean(true)
        // A full channel holds the reader back, so a flood waits on the wire and not in memory.
        val events = Channel<LiveEvent>(EVENTS_WAITING)
        // The read blocks, so it runs on its own: leaving the app must not wait for it.
        val reader = ioScope.launch(NetCall.current.asContextElement(call)) {
            try {
                runningApi().streamEvents({ wanted.get() }) { events.trySendBlocking(LiveStream.parse(it)) }
            } catch (_: Exception) {
                // The poll below keeps the screens current until the next try.
            } finally {
                events.close()
            }
        }
        try {
            live = LiveStream.resume(live)
            for (event in events) {
                streaming = true
                var next = applyEvent(live, event)
                while (true) next = applyEvent(next, events.tryReceive().getOrNull() ?: break)
                live = next
                delay(LIVE_FRAME_MS)
            }
        } finally {
            streaming = false
            wanted.set(false)
            events.cancel()
            call.cancel()
            reader.cancel()
        }
        // A stream that ends at once again and again is asked for less often.
        short = if (SystemClock.elapsedRealtime() - began < STREAM_SHORT_MS) short + 1 else 0
        delay(STREAM_RETRY_MS shl (short - 1).coerceIn(0, 4))
    }
}

private fun NodController.applyEvent(state: LiveState, event: LiveEvent): LiveState = when (event) {
    LiveEvent.Refresh -> state.also { wakeUps.trySend(Unit) }
    is LiveEvent.Working -> state.also { activity = event.items }
    is LiveEvent.Delta -> LiveStream.apply(state, event, appState?.threadId.orEmpty())
    LiveEvent.Other -> state
}

private fun NodController.isRefused(error: Throwable): Boolean = (error as? ApiException)?.code == WAY_REFUSED

internal suspend fun NodController.showSignIn(started: TailscaleStart.NeedsLogin) {
    loginUrl = started.loginUrl.ifEmpty { withContext(Dispatchers.IO) { node.loginUrl() } }
    nodeRunning = false
    connectionState = ConnectionState.NeedsSignIn
}

internal suspend fun NodController.pin(started: TailscaleStart.Running) {
    val peer = started.peerStableId ?: return
    val current = settings ?: return
    if (current.tailscalePeerId.isNotBlank()) return
    if (withContext(Dispatchers.IO) { node.pin(peer) }) save(current.copy(tailscalePeerId = peer))
}

internal fun NodController.applyStartState(started: TailscaleStart) {
    val running = started as? TailscaleStart.Running
    nodeRunning = running != null
    nodeTagged = running?.tagged == true
    signInExpiry = running?.keyExpiry.orEmpty()
    if (running != null) SignInAlert.running(context, signInExpiry)
    tagError = (started as? TailscaleStart.Failed)?.takeIf { it.tagRefused }?.message
}

private fun MutableMap<String, ChatPage>.merge(botId: String?, messages: List<ChatMessage>, hasMore: Boolean) {
    val key = DraftStore.chatKey(botId)
    val shown = this[key]
    val merged = mergeLatestPage(shown?.messages.orEmpty(), shown?.hasMore ?: hasMore, messages, hasMore)
    this[key] = ChatPage(merged.messages, merged.hasMore)
}
