package nod.client.ui

import android.text.format.DateFormat
import androidx.lifecycle.viewModelScope
import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import nod.client.R
import nod.client.data.DraftStore
import nod.client.data.NotificationContent
import nod.client.data.NotificationMode
import nod.client.logic.ActivityLogic
import nod.client.logic.ChatUiLogic
import nod.client.logic.DayWords
import nod.client.logic.FoundEverywhere
import nod.client.logic.Moments
import nod.client.logic.NotificationRouting
import nod.client.logic.SearchLogic
import nod.client.logic.SeenLogic
import nod.client.logic.Snooze
import nod.client.logic.SnoozeLogic
import nod.client.model.ChatMessage
import nod.client.model.MessagePage
import nod.client.notify.NotificationPoster
import nod.client.notify.Reads
import nod.client.notify.Snoozes
import nod.client.ts.TailscaleStart
import nod.client.ui.NodController.Companion.READS_PAUSE_MS
import nod.client.ui.NodController.Companion.SEARCHES_AT_ONCE
import nod.client.ui.NodController.Companion.focusKey

// Reading a chat: its pages, what is new in it, and finding messages.

/** Who the owner talks to: a helper's own page, or how Nod itself behaves. */
fun NodController.openProfile(botId: String?) {
    val bot = appState?.bots?.firstOrNull { it.id == botId }
    when {
        // The copy on the phone lacks parts of a helper, and saving it would lose them.
        storedChatsAt != null || appState == null -> notice = text(R.string.chat_profile_offline)
        botId == null -> open(Route.Setup(SetupPage.NOD))
        bot != null -> setup.helpers.openHelper(bot)
    }
}

fun NodController.messagesOf(botId: String?, focusMessageId: String? = null): ChatPage? {
    val page = pages[if (focusMessageId != null) focusKey(focusMessageId) else DraftStore.chatKey(botId)] ?: return null
    if (page.messages.none { it.cardAnswer || it.id in dismissedIds }) return page
    return page.copy(messages = page.messages.filterNot { it.cardAnswer || it.id in dismissedIds })
}

fun NodController.isWorking(botId: String?): Boolean {
    val state = appState ?: return false
    // What Nod was doing when the chats were stored says nothing about now.
    if (storedChatsAt != null) return false
    return state.isThinkingFor(botId) || (botId != null && state.bots.any { it.id == botId && it.status == "working" })
}

fun NodController.activityLine(botId: String?): String? = ActivityLogic.lineFor(activity, botId)

/** The time a chat was put away until, as long as it has not come. */
internal fun NodController.snoozed(botId: String?): Snooze? = Snoozes.marks[NotificationRouting.chatKeyOf(botId)]?.takeUnless { it.due }

/** The chat rests until [until] and then counts as unread again, with a notification. */
fun NodController.snooze(botId: String?, until: Instant) {
    val bot = botId?.let { id -> appState?.bots?.firstOrNull { it.id == id } }
    val line = if (bot != null) bot.lastMessageText else messagesOf(null)?.messages?.lastOrNull { it.isAssistant }?.let(ChatUiLogic::messagePreview).orEmpty()
    val chosen = settings?.notificationContent ?: NotificationContent.HIDDEN
    markSeen(botId)
    mark(botId) { key ->
        val words = Snoozes.mayKeepText(context, chosen)
        Snoozes.set(context, key, SnoozeLogic.snoozed(until, if (words) bot?.name.orEmpty() else "", if (words) line else ""))
        NotificationPoster.clearMessages(context, key)
    }
    notice = if (settings?.notificationMode == NotificationMode.OFF) {
        text(R.string.snoozed_off)
    } else if (hasNotificationPermission(context)) {
        val words = DayWords(text(R.string.today), text(R.string.yesterday), text(R.string.tomorrow), DateFormat.is24HourFormat(context))
        context.getString(R.string.snoozed_notice, Moments.full(until.toString(), words))
    } else {
        text(R.string.snoozed_no_permission)
    }
}

fun NodController.unsnooze(botId: String?) = mark(botId) { Snoozes.set(context, it, null) }

/** No dot and no message in the shade. An approval or a question stays there until it is answered. */
fun NodController.markRead(botId: String?) {
    markSeen(botId)
    mark(botId) { key ->
        Snoozes.opened(context, key)
        NotificationPoster.clearMessages(context, key)
    }
}

fun NodController.markUnread(botId: String?) = mark(botId) { Snoozes.set(context, it, SnoozeLogic.unread) }

/** Off the main thread, because the file and the notifications need the key store. */
internal fun NodController.mark(botId: String?, change: (String) -> Unit) {
    val key = NotificationRouting.chatKeyOf(botId)
    diskScope.launch { runCatching { change(key) } }
}

internal fun NodController.chatOpened(chatKey: String) {
    Snoozes.opened(context, chatKey)
    viewModelScope.launch { tellReads() }
}

fun NodController.hasNews(botId: String?): Boolean {
    // One that was put away counts as read until its time has come, whatever arrives.
    Snoozes.marks[NotificationRouting.chatKeyOf(botId)]?.let { return it.due }
    if (storedChatsAt != null) return false
    val state = appState ?: return false
    val key = DraftStore.chatKey(botId)
    return SeenLogic.isNew(SeenLogic.latestAnswers(state)[key], seen[key])
}

internal fun NodController.latestAnswerAt(key: String): String? = appState?.let { SeenLogic.latestAnswers(it)[key] }

internal fun NodController.seenIn(key: String): String? = seen[key]

/** The owner has read as far as this answer. */
fun NodController.markSeenUpTo(botId: String?, message: ChatMessage) {
    if (storedChatsAt != null) return
    val next = SeenLogic.look(seen, DraftStore.chatKey(botId), message.createdAt)
    if (next != seen) rememberSeen(next)
}

/** The owner sees the end of this chat. */
fun NodController.markSeen(botId: String?) {
    if (storedChatsAt != null) return
    val state = appState ?: return
    val key = DraftStore.chatKey(botId)
    val newest = pages[key]?.messages?.lastOrNull { it.isAssistant }?.createdAt
    var next = SeenLogic.look(seen, key, newest)
    next = SeenLogic.look(next, key, SeenLogic.latestAnswers(state)[key])
    if (next != seen) rememberSeen(next)
}

private fun NodController.rememberSeen(next: Map<String, String>) {
    Reads.look(next)
    if (!sampleMode) diskScope.launch { runCatching { Reads.keep(context) } }
    tellReads()
}

/** Tells the server how far the owner has read, a moment later so that scrolling through a chat is one message. */
internal fun NodController.tellReads() {
    val state = appState ?: return
    if (!sharesReads || storedChatsAt != null || SeenLogic.ahead(state, seen).isEmpty()) return
    readsJob?.cancel()
    readsJob = viewModelScope.launch {
        delay(READS_PAUSE_MS)
        guarded {
            val current = settings?.takeIf { it.isValid() && it.shareReads } ?: return@guarded
            val started = node.start(context, current) as? TailscaleStart.Running ?: return@guarded
            Reads.send(context, apiFor(current, started), appState ?: return@guarded)
        }
    }
}

/** A message that is on one of the pages read so far. */
fun NodController.messageWith(id: String): ChatMessage? = pages.values.firstNotNullOfOrNull { page -> page.messages.firstOrNull { it.id == id } }

/** The messages around a search result. */
suspend fun NodController.loadAround(botId: String?, messageId: String) {
    if (sampleMode) {
        pages[DraftStore.chatKey(botId)]?.let { pages = pages + (focusKey(messageId) to it) }
        return
    }
    guarded { runningApi().messagesAround(messageId, botId) }.fold(
        onSuccess = { pages = pages + (focusKey(messageId) to ChatPage(it.messages, hasMore = false)) },
        onFailure = {
            val words = friendly(it)
            if (pages[focusKey(messageId)]?.messages.isNullOrEmpty()) {
                pages = pages + (focusKey(messageId) to ChatPage(emptyList(), hasMore = false, error = words))
            } else {
                notice = words
            }
        },
    )
}

/** Reads the question of a helper that works for Nod's chat. An older reading stays until the new one is here. */
suspend fun NodController.loadHelperAsk(botId: String, messageId: String) {
    if (sampleMode) {
        val message = pages[DraftStore.chatKey(botId)]?.messages?.firstOrNull { it.id == messageId }
        helperAsks = helperAsks + (messageId to HelperAsk(message))
        return
    }
    val mine = serverRound
    val outcome = guarded { runningApi().messageAt(messageId, botId) }
    if (mine != serverRound) return
    val next = outcome.fold(
        onSuccess = { HelperAsk(it, if (it == null) text(R.string.helper_question_gone) else null) },
        onFailure = { HelperAsk(helperAsks[messageId]?.message, friendly(it)) },
    )
    helperAsks = helperAsks + (messageId to next)
}

fun NodController.retryAround(botId: String?, messageId: String) {
    pages = pages - focusKey(messageId)
    viewModelScope.launch { loadAround(botId, messageId) }
}

/** After an answer on a search result, whose messages the normal refresh may not cover. */
internal suspend fun NodController.refreshFound() {
    val chat = route as? Route.Chat ?: return
    if (chat.messageId != null) loadAround(chat.botId, chat.messageId)
}

/** True when older messages are on their way. [quiet] when the owner did not ask for them. */
fun NodController.loadOlder(botId: String?, quiet: Boolean = false): Boolean {
    if (storedChatsAt != null) return false
    if (loadingOlder) return true
    val key = DraftStore.chatKey(botId)
    val page = pages[key] ?: return false
    val oldest = page.messages.firstOrNull() ?: return false
    if (sampleMode || !page.hasMore) return false
    loadingOlder = true
    viewModelScope.launch {
        val outcome = guarded {
            runningApi().messages(
                botId = botId,
                before = oldest.createdAt.takeIf { it.isNotBlank() },
                beforeId = oldest.id.takeIf { it.isNotBlank() },
                threadId = if (botId == null) appState?.threadId else null,
            )
        }
        outcome.fold(
            onSuccess = { older ->
                val shown = pages[key] ?: page
                val known = shown.messages.mapTo(HashSet()) { it.id }
                val added = older.messages.filter { it.id.isBlank() || it.id !in known }
                pages = pages + (key to ChatPage(added + shown.messages, older.hasMore && added.isNotEmpty()))
            },
            onFailure = { if (!quiet) notice = friendly(it) },
        )
        loadingOlder = false
        unread.olderLoaded(outcome.isSuccess)
    }
    return true
}

suspend fun NodController.searchMessages(query: String, botId: String?): Result<MessagePage> {
    if (sampleMode || storedChatsAt != null) {
        val all = pages[DraftStore.chatKey(botId)]?.messages.orEmpty()
        return Result.success(MessagePage(all.filter { ChatUiLogic.matchesSearch(it, query) }, hasMore = false))
    }
    return guarded { runningApi().searchMessages(query, botId) }.worded()
}

/** Looks in Nod's chat and in every helper's, a few at a time. */
suspend fun NodController.searchEverywhere(query: String): Result<FoundEverywhere> = coroutineScope {
    val chats = listOf<String?>(null) + appState?.bots.orEmpty().map { it.id }
    val few = Semaphore(SEARCHES_AT_ONCE)
    val answers = chats.map { bot -> async { bot to few.withPermit { searchMessages(query, bot) } } }.awaitAll()
    SearchLogic.merge(answers)
}
