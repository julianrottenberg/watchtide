package nod.client.logic

import nod.client.data.DraftStore
import nod.client.model.AppState
import nod.client.model.ChatMessage

/** Which chats hold an answer the owner has not looked at yet. */
object SeenLogic {
    /** The time of the newest answer per chat. */
    fun latestAnswers(state: AppState): Map<String, String> {
        val latest = LinkedHashMap<String, String>()
        state.messages.lastOrNull { it.isAssistant && it.botId == null && it.createdAt.isNotBlank() }
            ?.let { latest[DraftStore.chatKey(null)] = it.createdAt }
        for (bot in state.bots) {
            if (bot.latestReplyAt.isNotBlank()) latest[DraftStore.chatKey(bot.id)] = bot.latestReplyAt
        }
        return latest
    }

    fun isNew(latest: String?, seen: String?): Boolean {
        val answered = Moments.parse(latest) ?: return false
        val looked = Moments.parse(seen) ?: return true
        return answered.isAfter(looked)
    }

    /** The later time of both for each chat. */
    fun merge(one: Map<String, String>, other: Map<String, String>): Map<String, String> =
        other.entries.fold(one) { all, (key, at) -> look(all, key, at) }

    /** What the server knows, by the keys the app uses. Null when it does not keep it. */
    fun elsewhere(state: AppState): Map<String, String>? =
        state.chatReads?.mapKeys { (chat, _) -> DraftStore.chatKey(chat.takeUnless { it == NotificationLogic.MAIN_CHAT }) }

    /** The chats read further here than the server knows, by helper id, or null for Nod's own chat. */
    fun ahead(state: AppState, seen: Map<String, String>): List<Pair<String?, String>> {
        val there = elsewhere(state) ?: return emptyList()
        return (listOf<String?>(null) + state.bots.map { it.id }).mapNotNull { botId ->
            val key = DraftStore.chatKey(botId)
            seen[key]?.takeIf { isNew(it, there[key]) }?.let { botId to it }
        }
    }

    /** Messages that were read on another device before this one could show them need no notification. */
    fun withoutRead(items: List<PendingNotification>, state: AppState): List<PendingNotification> {
        val there = state.chatReads ?: return items
        return items.filterNot { it.kind == NotificationKind.MESSAGE && Moments.parse(it.at) != null && there[it.chatKey] != null && !isNew(it.at, there[it.chatKey]) }
    }

    /** The first answer after the owner's last look, or null. [messages] are in the order of the chat. */
    fun firstUnread(messages: List<ChatMessage>, seen: String?): ChatMessage? =
        messages.firstOrNull { it.isAssistant && it.id.isNotBlank() && isNew(it.createdAt, seen) }

    /** Never moves backwards, so an old page that loads late changes nothing. */
    fun look(seen: Map<String, String>, key: String, at: String?): Map<String, String> =
        if (at != null && isNew(at, seen[key])) seen + (key to at) else seen
}
