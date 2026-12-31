package nod.client.ui

import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.launch
import nod.client.R
import nod.client.data.DraftStore
import nod.client.logic.ChatLogic
import nod.client.logic.QuestionAnswer
import nod.client.model.ChatMessage
import nod.client.model.MessageReaction
import nod.client.net.ApiException
import nod.client.net.NodApiClient
import nod.client.ui.NodController.Companion.FOCUS

// Answering Nod's cards and changing the conversation.

fun NodController.answerApproval(message: ChatMessage, approved: Boolean, botId: String?) {
    val approval = message.approval ?: return
    if (!ChatLogic.canAnswer(approval)) return
    answer(message, botId) { api, threadId, seenMessageId, clearedAt ->
        api.sendApprovalAnswer(
            approval = approval,
            approved = approved,
            messageId = message.id,
            threadId = threadId,
            botId = botId,
            seenMessageId = seenMessageId,
            clearedAt = clearedAt,
        )
    }
}

fun NodController.answerQuestion(message: ChatMessage, answer: QuestionAnswer, text: String, botId: String?) {
    if (text.isBlank() || (!answer.custom && answer.choiceIds.isEmpty()) || answer.choiceIds.size > 6) return
    if (answer.custom && ChatLogic.isClear(text)) {
        // Nod would clear the chat instead of taking the answer (ACT-8).
        notice = text(R.string.clear_as_message)
        return
    }
    val interaction = message.interactionId?.takeIf { message.interactionOpen }
    answer(message, botId) { api, threadId, seenMessageId, clearedAt ->
        if (interaction != null && !answer.custom) {
            api.selectInteraction(interaction, answer.choiceIds)
        } else {
            api.sendQuestionAnswer(
                text = text.trim(),
                answer = answer,
                replyToMessageId = message.id,
                threadId = threadId,
                botId = botId,
                seenMessageId = seenMessageId,
                clearedAt = clearedAt,
            )
        }
    }
}

/** Answers a helper's open question with words, from Nod's chat. */
fun NodController.replyToHelper(message: ChatMessage, text: String, botId: String) {
    if (text.isBlank()) return
    if (ChatLogic.isClear(text)) {
        notice = this.text(R.string.clear_only_nod)
        return
    }
    // The same words again after a lost answer are the same message to Nod.
    val clientId = UUID.nameUUIDFromBytes((message.id + "\n" + text.trim()).toByteArray()).toString()
    answer(message, botId) { api, threadId, seenMessageId, clearedAt ->
        api.sendText(
            text = text.trim(),
            threadId = threadId,
            botId = botId,
            seenMessageId = seenMessageId,
            clientMessageId = clientId,
            replyToMessageId = message.id,
            questionAnswer = if (message.answerChoicesPending) QuestionAnswer(custom = true) else null,
            clearedAt = clearedAt,
        )
    }
}

/** Stored chats can be out of date, so nothing in them is answered or stopped before Nod itself has answered. */
internal fun NodController.refusedWhileStored(): Boolean {
    if (storedChatsAt == null) return false
    notice = text(R.string.stored_answer_unavailable)
    return true
}

internal fun NodController.answer(message: ChatMessage, botId: String?, send: (NodApiClient, String?, String?, String?) -> Unit) {
    if (refusedWhileStored()) return
    if (message.id.isBlank() || message.id in answering || sampleMode) return
    answering = answering + message.id
    val threadId = appState?.threadId
    val clearedAt = clearMark()
    // A helper's question in Nod's chat can be newer than what was read of the helper's own chat.
    val seenMessageId = pages[DraftStore.chatKey(message.botId)]?.messages?.takeIf { shown -> shown.any { it.id == message.id } }
        ?.lastOrNull { it.isAssistant }?.id ?: message.id
    viewModelScope.launch {
        val failure = guarded { send(runningApi(), threadId, seenMessageId, clearedAt) }.exceptionOrNull()
        if (failure == null) {
            begunAnswers.remove(message.id)
        } else {
            notice = if (isClosed(failure)) text(R.string.ask_closed) else friendly(failure)
        }
        refreshNow()
        if ((failure as? ApiException)?.status == 409 && botId == null && clearedSince(threadId, clearedAt)) {
            notice = text(R.string.error_chat_cleared)
        }
        refreshFound()
        message.botId?.takeIf { message.id in helperAsks }?.let { loadHelperAsk(it, message.id) }
        answering = answering - message.id
    }
}

/** Sets the owner's reaction. The same one again takes it away. */
fun NodController.react(message: ChatMessage, emoji: String, botId: String?) {
    if (message.id.isBlank() || emoji.isBlank() || refusedWhileStored()) return
    val before = message.reactions
    val next = ChatLogic.nextReaction(before.firstOrNull { it.actor == "user" }?.emoji, emoji)
    setReactions(botId, message.id, before.filterNot { it.actor == "user" } + listOfNotNull(next?.let { MessageReaction(it, "user") }))
    act(onFailure = { setReactions(botId, message.id, before) }) { it.sendReaction(message.id, next) }
}

private fun NodController.setReactions(botId: String?, messageId: String, reactions: List<MessageReaction>) {
    val key = DraftStore.chatKey(botId)
    pages = pages.mapValues { (pageKey, page) ->
        if (pageKey != key && !pageKey.startsWith(FOCUS)) return@mapValues page
        page.copy(messages = page.messages.map { if (it.id == messageId) it.copy(reactions = reactions) else it })
    }
}

fun NodController.stopTurn(botId: String?) {
    val key = DraftStore.chatKey(botId)
    if (key in stopping || refusedWhileStored()) return
    stopping = stopping + key
    act(always = { stopping = stopping - key }) { it.stopTurn(botId = botId) }
}

/** Closes a card. One that Nod already closed counts as dismissed. */
fun NodController.dismiss(message: ChatMessage) {
    if (refusedWhileStored()) return
    act(
        ignore = ::isClosed,
        onSuccess = {
            dismissedIds = dismissedIds + message.id
            stopReadingIfGone()
        },
    ) { api ->
        val interaction = message.interactionId
        if (message.interactionOpen && !interaction.isNullOrBlank()) {
            api.dismissInteraction(interaction)
        } else {
            api.dismissMessage(message.id, botId = message.botId)
        }
    }
}

fun NodController.pass(message: ChatMessage) {
    if (refusedWhileStored()) return
    act { it.passMessage(message.id, botId = message.botId) }
}

/** Nod keeps the old thread in its archive; tasks, files, accounts and memory stay. */
fun NodController.resetConversation() {
    val threadId = appState?.threadId.orEmpty()
    if (threadId.isBlank()) return
    stopReading()
    sounds.forget()
    act(
        onSuccess = {
            dismissedIds = emptySet()
            pages = emptyMap()
            keeper.clearMain()
        },
    ) { it.resetConversation(threadId) }
}

/** Only offered while Nod reports a turn that ran out of context. */
fun NodController.restartContext() {
    val threadId = appState?.threadId.orEmpty()
    val turnId = appState?.chatRecoveryTurnId.orEmpty()
    if (threadId.isBlank() || turnId.isBlank()) return
    act(onSuccess = {
        keeper.clearMain()
        notice = text(R.string.restart_context_done)
    }) { it.restartContext(threadId, turnId) }
}

/** The message that asks the owner to take over Nod's browser. */
fun NodController.isHandoff(message: ChatMessage): Boolean =
    message.id.isNotBlank() && appState?.turns.orEmpty().any { it.handoffMessageId == message.id }
