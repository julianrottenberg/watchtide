package nod.client.ui

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nod.client.R
import nod.client.data.AttachmentFiles
import nod.client.data.DraftStore
import nod.client.data.PhotoSanitizer
import nod.client.data.ShareStaging
import nod.client.data.VoiceFile
import nod.client.logic.ArtifactBrowserLogic
import nod.client.logic.AttachmentLogic
import nod.client.logic.ChatLogic
import nod.client.logic.ConnectionLogic
import nod.client.logic.ConnectionState
import nod.client.logic.EmptyFileException
import nod.client.logic.Outbox
import nod.client.logic.OutgoingMessage
import nod.client.logic.QuestionAnswer
import nod.client.logic.QuickReplyLogic
import nod.client.logic.ShareLogic
import nod.client.logic.StagedFile
import nod.client.logic.UploadedAttachment
import nod.client.model.Artifact
import nod.client.model.ChatMessage
import nod.client.net.ApiException
import nod.client.net.NodApiClient
import nod.client.ui.NodController.Companion.CLEAR
import nod.client.ui.NodController.Companion.DRAFT_PAUSE_MS
import nod.client.ui.NodController.Companion.LONGEST_MESSAGE
import nod.client.ui.NodController.Companion.MOST_WAITING
import nod.client.ui.NodController.Companion.MOST_WAITING_BYTES
import nod.client.ui.NodController.Companion.READ_TIMEOUT_MS
import nod.client.ui.NodController.Companion.RECORDING_READ_TIMEOUT_MS
import nod.client.ui.NodController.Companion.RECORDING_TIMEOUT_MS
import nod.client.ui.NodController.Companion.REPLY_GONE

// Writing: the composer, its files, and messages on their way to Nod.

fun NodController.prepareChat(botId: String?) {
    if (DraftStore.chatKey(botId) !in inputs) viewModelScope.launch { readDraft(botId) }
}

/** Brings the chat's stored draft into its message field, unless the field is already in use. */
internal suspend fun NodController.readDraft(botId: String?) {
    val key = DraftStore.chatKey(botId)
    if (key in inputs) return
    val stored = withContext(diskDispatcher) { runCatching { drafts.load(key) }.getOrDefault("") }
    if (key !in lostFiles) lostNames(key).takeIf { it.isNotEmpty() }?.let { lostFiles[key] = it }
    // A message that is still on its way keeps its draft on the disk. It must not come back here.
    val onItsWay = outbox.any { it.botId == botId && it.text == stored.trim() }
    if (key !in inputs) inputs[key] = if (onItsWay) "" else stored
}

private suspend fun NodController.lostNames(key: String): List<String> {
    if (sampleMode || uploads.any { it.chatKey == key }) return emptyList()
    return withContext(diskDispatcher) { runCatching { drafts.load(filesKey(key)) }.getOrDefault("") }.lines().filter { it.isNotBlank() }
}

fun NodController.forgetLostFiles(botId: String?) {
    val key = DraftStore.chatKey(botId)
    lostFiles.remove(key)
    diskScope.launch { runCatching { drafts.clear(filesKey(key)) } }
}

internal fun NodController.filesKey(key: String) = "files:$key"

fun NodController.type(botId: String?, text: String) {
    val key = DraftStore.chatKey(botId)
    inputs[key] = text
    draftJobs.remove(key)?.cancel()
    draftJobs[key] = diskScope.launch {
        delay(DRAFT_PAUSE_MS)
        // What may be a card's code or number stays in memory only (ACT-9).
        runCatching { drafts.save(key, if (QuickReplyLogic.carriesCardData(text)) "" else text) }
    }
}

/** Adds shared text below what is in that chat's message field right now. [readDraft] comes first. */
internal fun NodController.addToComposer(botId: String?, quote: String) {
    if (quote.isEmpty()) return
    type(botId, ShareLogic.intoField(inputs[DraftStore.chatKey(botId)].orEmpty(), quote))
}

/**
 * A shared file, a photo or a picked file whose encrypted copy lies ready. It goes to Nod as an attachment of the
 * next message, and the copy stays until Nod has it.
 */
internal fun NodController.uploadStaged(botId: String?, file: StagedFile) {
    val item = PendingUpload(UUID.randomUUID().toString(), DraftStore.chatKey(botId), file.name, source = file)
    uploads = uploads + item
    sendFile(item)
}

/** A file Nod already has goes into the next message as it is. */
fun NodController.attach(botId: String?, artifact: Artifact) {
    val key = DraftStore.chatKey(botId)
    if (uploads.any { it.chatKey == key && it.uploaded?.artifact?.id == artifact.id }) return
    uploads = uploads + PendingUpload(
        localId = UUID.randomUUID().toString(),
        chatKey = key,
        name = artifact.name.ifBlank { ArtifactBrowserLogic.displayTitle(artifact) },
        state = UploadState.READY,
        uploaded = UploadedAttachment(artifact, AttachmentLogic.LIES_IN_NOD),
    )
}

/** From the page of a file: into the chat the owner came from, or Nod's own. */
fun NodController.attachToChat(artifact: Artifact) {
    val botId = stack.filterIsInstance<Route.Chat>().lastOrNull()?.botId
    attach(botId, artifact)
    open(Route.Chat(botId))
}

fun NodController.upload(botId: String?, uri: Uri) {
    val item = PendingUpload(
        localId = UUID.randomUUID().toString(),
        chatKey = DraftStore.chatKey(botId),
        name = AttachmentLogic.nameWithExtension(
            uri.lastPathSegment,
            runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty(),
        ),
    )
    uploads = uploads + item
    viewModelScope.launch {
        copyIn(uri).fold(
            onSuccess = { file ->
                val ready = item.copy(name = file.name, source = file)
                uploads = uploads.map { if (it.localId == item.localId) ready else it }
                if (uploads.any { it.localId == item.localId }) sendFile(ready) else ioScope.launch { file.sealed.delete() }
            },
            onFailure = { uploaded(item.localId, Result.failure(it)) },
        )
    }
}

/** The app that offers the file may be gone at the next try, so the phone keeps a copy of its own until then. */
private suspend fun NodController.copyIn(uri: Uri): Result<StagedFile> = library.fileCall {
    try {
        var sealed: VoiceFile? = null
        val copied = AttachmentFiles.copyToCache(context, uri, ShareStaging.dir(context)) { target ->
            VoiceFile(target).also { sealed = it }.create()
        }
        StagedFile(checkNotNull(sealed), copied.name, copied.mimeType, copied.size)
    } catch (error: IllegalArgumentException) {
        throw NodController.AppException(text(if (error is EmptyFileException) R.string.attachment_empty else R.string.attachment_too_large))
    } catch (_: Exception) {
        throw NodController.AppException(text(R.string.attachment_read_failed))
    }
}

fun NodController.retryUpload(upload: PendingUpload) {
    if (upload.source == null || upload.state != UploadState.FAILED) return
    uploads = uploads.map { if (it.localId == upload.localId) it.copy(state = UploadState.UPLOADING, error = null) else it }
    sendFile(upload)
}

private fun NodController.sendFile(item: PendingUpload) {
    val file = item.source ?: return
    val unchanged = file.cleaned || settings?.photosUnchanged == true
    viewModelScope.launch {
        val outcome = library.fileCall {
            val artifact = if (unchanged || !PhotoSanitizer.cleans(file.sealed::open, file.mimeType)) {
                runningApi().upload(SealedBody(file.sealed), file.name, file.mimeType)
            } else {
                sendCleaned(file)
            }
            file.sealed.delete()
            UploadedAttachment(artifact, System.currentTimeMillis())
        }
        uploaded(item.localId, outcome)
        // Taken out of the message meanwhile.
        if (uploads.none { it.localId == item.localId }) ioScope.launch { file.sealed.delete() }
    }
}

/** Only while a shared picture is cleaned and sent does it lie readable in the app's cache, as a picked one does. */
private fun NodController.sendCleaned(file: StagedFile): Artifact {
    val plain = File(AttachmentFiles.cacheDir(context), UUID.randomUUID().toString())
    val temp = File(plain.parentFile, UUID.randomUUID().toString())
    try {
        file.sealed.open().use { from -> plain.outputStream().use(from::copyTo) }
        val prepared = PhotoSanitizer.prepare(plain, temp, file.name, file.mimeType)
            ?: throw NodController.AppException(text(R.string.photo_clean_failed))
        return runningApi().upload(prepared.file, prepared.name, prepared.mimeType)
    } finally {
        temp.delete()
        plain.delete()
    }
}

private fun NodController.uploaded(localId: String, outcome: Result<UploadedAttachment>) {
    uploads = uploads.map { shown ->
        if (shown.localId != localId) return@map shown
        outcome.fold(
            onSuccess = {
                shown.copy(
                    name = it.artifact.name.ifBlank { shown.name },
                    state = UploadState.READY,
                    uploaded = it,
                    source = null,
                )
            },
            onFailure = { shown.copy(state = UploadState.FAILED, error = it.message) },
        )
    }
}

fun NodController.removeUpload(localId: String) {
    val gone = uploads.firstOrNull { it.localId == localId } ?: return
    uploads = uploads - gone
    // One that is being sent right now is deleted when that is over.
    if (gone.state != UploadState.UPLOADING) gone.source?.let { file -> ioScope.launch { file.sealed.delete() } }
}

fun NodController.reply(botId: String?, target: ReplyTarget?) {
    val key = DraftStore.chatKey(botId)
    if (target == null) replies.remove(key) else replies[key] = target
}

fun NodController.canSend(botId: String?): Boolean {
    val key = DraftStore.chatKey(botId)
    val mine = uploads.filter { it.chatKey == key }
    return mine.none { it.state == UploadState.UPLOADING } &&
        (inputs[key].orEmpty().isNotBlank() || mine.any { it.uploaded != null })
}

/** The message shows at once. Sending goes on in the background, one after the other. */
fun NodController.send(botId: String?) {
    if (!canSend(botId)) return
    val key = DraftStore.chatKey(botId)
    val words = inputs[key].orEmpty()
    if (ChatLogic.isClear(words)) {
        // Only Nod's own chat can be cleared like this. In a helper's Nod refuses the words.
        if (botId == null) clearAsked = true else notice = text(R.string.clear_only_nod)
        return
    }
    if (words.length > LONGEST_MESSAGE) {
        notice = text(R.string.message_too_long)
        return
    }
    if (refusedFullOutbox()) return
    val ready = uploads.filter { it.chatKey == key && it.uploaded != null }
    val reply = replies.remove(key)
    val message = OutgoingMessage(
        clientId = ChatLogic.newClientMessageId(),
        botId = botId,
        text = inputs[key].orEmpty().trim(),
        createdAt = Instant.now().toString(),
        attachments = ready.mapNotNull { it.uploaded },
        replyToMessageId = reply?.messageId,
        replyQuote = reply?.quote,
    )
    inputs[key] = ""
    uploads = uploads - ready.toSet()
    if (key in lostFiles) forgetLostFiles(botId)
    enqueue(message)
}

internal fun NodController.clearMark(): String? =
    if (storedChatsAt != null) storedClear else appState?.chatClearedAt?.takeIf { it != markBeforeClear }

/** It goes out now or not at all: a stored "/clear" could wipe a later conversation. */
fun NodController.clearChat() {
    clearAsked = false
    if (refusedWhileStored()) return
    val key = DraftStore.chatKey(null)
    val threadId = appState?.threadId
    val id = clearId ?: ChatLogic.newClientMessageId().also { clearId = it }
    type(null, "")
    if (sampleMode) return
    markBeforeClear = appState?.chatClearedAt
    viewModelScope.launch {
        // After what the owner sent before it, never past it.
        val failure = sendLock.withLock { guarded { runningApi().sendText(CLEAR, threadId = threadId, clientMessageId = id) } }.exceptionOrNull()
        if (failure == null) {
            clearId = null
            // What it would have replied to is behind the cut.
            replies.remove(key)
        } else {
            markBeforeClear = null
            if (inputs[key].isNullOrBlank()) type(null, CLEAR)
            notice = friendly(failure)
        }
        refreshNow()
    }
}

/** ACT-10's limits for what waits on the phone: how many, and how much sound. */
internal fun NodController.refusedFullOutbox(): Boolean {
    val full = outbox.size >= MOST_WAITING || outbox.sumOf { it.recording?.voice?.length ?: 0L } >= MOST_WAITING_BYTES
    if (full) notice = text(R.string.outbox_full)
    return full
}

fun NodController.explainMicrophone() {
    notice = text(R.string.voice_permission)
}

fun NodController.explainCamera() {
    camera.drop()
    notice = text(R.string.camera_missing)
}

/** Asks Nod to go on after a failed turn, the same way its web chat does. */
fun NodController.retryTurn(message: ChatMessage, botId: String?) {
    if (refusedWhileStored() || refusedFullOutbox()) return
    enqueue(
        OutgoingMessage(
            clientId = ChatLogic.newClientMessageId(),
            botId = botId,
            text = "Continue",
            displayText = text(R.string.retry_turn_continue),
            createdAt = Instant.now().toString(),
            replyToMessageId = message.id,
        ),
    )
}

fun NodController.resend(message: OutgoingMessage) = sendAgain(listOf(message))

/** Nod may still be busy with the first try of a recording and refuses its number. The owner sends it as another one. */
fun NodController.resendAsNew(message: OutgoingMessage) {
    val fresh = message.copy(clientId = ChatLogic.newClientMessageId(), conflict = false)
    outbox = outbox.map { if (it.clientId == message.clientId) fresh else it }
    resend(fresh)
}

private fun NodController.newestAnswer(botId: String?): String? =
    pages[DraftStore.chatKey(botId)]?.messages.orEmpty().lastOrNull { it.isAssistant }?.id

/** Everything this chat could not send, in the order it was written. */
fun NodController.sendWaiting(botId: String?) = sendAgain(Outbox.forChat(outbox, botId).filter { it.failed })

private fun NodController.sendAgain(messages: List<OutgoingMessage>) {
    // Whether something happened since can only be seen in what Nod says now.
    if (refusedWhileStored()) return
    val look = messages.firstNotNullOfOrNull {
        val shown = pages[DraftStore.chatKey(it.botId)]?.messages.orEmpty()
        Outbox.secondLook(it, shown, appState?.threadId, Instant.ofEpochMilli(clock()), appState?.chatClearedAt.orEmpty())
    }
    val asked = StillSend(messages, look ?: return sendAll(messages))
    stillSend = asked
}

fun NodController.sendAnyway(asked: StillSend) {
    stillSend = null
    val now = appState?.threadId
    // The owner has now seen what is there, and sends the words as a message, not as the answer to a question (ACT-10).
    sendAll(
        asked.messages.map {
            val sent = it.copy(threadId = now, clearedAt = clearMark(), writtenUnder = null, seenMessageId = newestAnswer(it.botId), answers = false)
            // Nod would hand a reply to the question it names, also without the mark of an answer.
            val target = pages[DraftStore.chatKey(it.botId)]?.messages.orEmpty().firstOrNull { shown -> shown.id == it.replyToMessageId }
            val plain = it.answers || target == null || target.isQuestion || target.approval?.isPending == true
            if (plain) sent.copy(replyToMessageId = null, replyQuote = null) else sent
        },
    )
}

private fun NodController.sendAll(messages: List<OutgoingMessage>) {
    if (sampleMode) return
    viewModelScope.launch {
        for (message in messages) {
            if (outbox.none { it.clientId == message.clientId && it.failed }) continue
            outbox = outbox.map { if (it.clientId == message.clientId) message.copy(error = null) else it }
            sendLock.withLock { deliver(message) }
            // They belong together in their order, so the first one that fails stops the rest.
            if (outbox.any { it.clientId == message.clientId && it.failed }) break
        }
    }
}

/** Takes a message that could not be sent back into the composer, in front of what is there. */
fun NodController.discard(message: OutgoingMessage) {
    if (outbox.none { it.clientId == message.clientId }) return
    outbox = outbox.filterNot { it.clientId == message.clientId }
    message.recording?.let { recording -> ioScope.launch { recording.delete() } }
    val key = DraftStore.chatKey(message.botId)
    val typed = inputs[key].orEmpty()
    if (message.text.isNotBlank()) {
        type(message.botId, if (typed.isBlank()) message.text else message.text + "\n\n" + typed)
    }
    uploads = uploads + message.attachments.map {
        PendingUpload(UUID.randomUUID().toString(), key, it.artifact.name, UploadState.READY, it)
    }
    val replyTo = message.replyToMessageId
    if (replyTo != null && message.recording == null && key !in replies) {
        replies[key] = ReplyTarget(replyTo, message.replyQuote.orEmpty())
    }
}

internal fun NodController.enqueue(message: OutgoingMessage) {
    // What the owner saw and answered stays as it was now, however often the message is tried (ACT-10).
    val answers = storedChatsAt == null && message.text.isNotBlank() && message.recording == null &&
        pages[DraftStore.chatKey(message.botId)]?.messages.orEmpty().any { it.id == message.replyToMessageId && it.answerChoicesPending }
    outbox = outbox.filterNot { it.clientId == message.clientId } +
        message.copy(threadId = appState?.threadId, clearedAt = clearMark(), writtenUnder = storedChatsAt, seenMessageId = newestAnswer(message.botId), answers = answers)
    if (sampleMode) return
    viewModelScope.launch { sendLock.withLock { deliver(message) } }
}

private suspend fun NodController.deliver(queued: OutgoingMessage) {
    var message = outbox.firstOrNull { it.clientId == queued.clientId } ?: return
    if (message.botId == null && message.clearedAt == null) message = marked(message) ?: return
    // A conversation that was reset elsewhere has a new id. Then the owner is asked again before the next try.
    val failure = attempt(message).exceptionOrNull()?.takeUnless { arrivedAnyway(message, it) }
    if (failure == null) {
        delivered += message.clientId
        message.recording?.let { withContext(Dispatchers.IO) { it.delete() } }
        forgetDraft(message)
    } else {
        val words = friendly(failure)
        // What it replied to is gone. The next try goes out without it.
        val unanswerable = failure is ApiException && REPLY_GONE in failure.message.orEmpty()
        outbox = outbox.map {
            when {
                it.clientId != message.clientId -> it
                unanswerable -> it.copy(error = words, replyToMessageId = null, replyQuote = null)
                else -> it.copy(error = words, conflict = it.recording != null && (failure as? ApiException)?.status == 409)
            }
        }
    }
    refreshNow()
    // Nod refuses with the same number when the chat was cleared since. Its state tells the two apart.
    if ((failure as? ApiException)?.status == 409 && message.botId == null && clearedSince(message.threadId, message.clearedAt)) {
        outbox = outbox.map {
            if (it.clientId == message.clientId) it.copy(error = text(R.string.error_chat_cleared), conflict = false) else it
        }
    }
}

/**
 * Without a clear mark Nod would take the words into whatever chat it has by now. So Nod is asked first,
 * and where it does not answer, or cleared the chat since, the message waits for the owner (ACT-10).
 */
private suspend fun NodController.marked(message: OutgoingMessage): OutgoingMessage? {
    val before = answersSeen
    refreshNow()
    // It may have arrived with an earlier try.
    if (outbox.none { it.clientId == message.clientId }) return null
    val mark = if (answersSeen > before) appState?.chatClearedAt else null
    val cleared = Outbox.clearedAfter(mark, message.writtenUnder)
    val next = when {
        mark == null -> message.copy(error = (connectionState as? ConnectionState.Failed)?.reason ?: text(R.string.error_unreachable))
        // The mark of a chat that is gone, so the next try asks as well.
        cleared -> message.copy(clearedAt = "", error = text(R.string.error_chat_cleared))
        else -> message.copy(clearedAt = mark)
    }
    if (mark != null) markBeforeClear = null
    outbox = outbox.map { if (it.clientId == message.clientId) next else it }
    return next.takeUnless { it.failed }
}

/** The same conversation with another clear mark than [mark]. A reset one has a new id, and that is something else. */
internal fun NodController.clearedSince(threadId: String?, mark: String?): Boolean =
    mark != null && storedChatsAt == null && appState?.threadId == threadId && appState?.chatClearedAt != mark

/** Nod may have the message although its answer got lost on the way (RES-1). */
private suspend fun NodController.arrivedAnyway(message: OutgoingMessage, failure: Throwable): Boolean {
    val refused = failure is ApiException && failure.status in 400..499 && failure.status != 409
    if (refused || failure is NodController.AppException) return false
    return guarded { runningApi().messagesAround(message.clientId, message.botId).messages.any { it.id == message.clientId } }
        .getOrDefault(false)
}

private suspend fun NodController.attempt(message: OutgoingMessage): Result<Unit> {
    val known = message.threadId ?: appState?.threadId
    val recording = message.recording
    return guarded(if (recording != null) RECORDING_TIMEOUT_MS else ConnectionLogic.TIMEOUT_MS) {
        val api = runningApi(if (recording != null) RECORDING_READ_TIMEOUT_MS else READ_TIMEOUT_MS)
        val threadId = known?.takeIf { it.isNotBlank() } ?: api.state().threadId
        if (recording != null) {
            val payload = ChatLogic.recordingPayload(
                threadId = threadId,
                botId = message.botId,
                seenMessageId = message.seenMessageId,
                clientMessageId = message.clientId,
                replyToMessageId = message.replyToMessageId,
                replyQuote = message.replyQuote,
            )
            api.sendRecording(recording, ChatLogic.markClear(payload, message.clearedAt))
        } else {
            renewUploads(api, message.attachments)
            api.sendText(
                text = message.text,
                threadId = threadId,
                botId = message.botId,
                seenMessageId = message.seenMessageId,
                clientMessageId = message.clientId,
                replyToMessageId = message.replyToMessageId,
                replyQuote = message.replyQuote,
                displayText = message.displayText,
                attachmentIds = message.attachments.map { it.artifact.id },
                questionAnswer = if (message.answers) QuestionAnswer(custom = true) else null,
                clearedAt = message.clearedAt,
            )
        }
    }.map { }
}

private fun NodController.renewUploads(api: NodApiClient, attachments: List<UploadedAttachment>) {
    val now = System.currentTimeMillis()
    val due = attachments.filter { AttachmentLogic.needsRenewal(it.uploadedAtMs, now) }.map { it.artifact.id }
    if (due.isEmpty()) return
    val renewed = runCatching { api.renewUploads(due).mapTo(HashSet()) { it.id } }.getOrDefault(HashSet())
    if (!renewed.containsAll(due)) throw NodController.AppException(text(R.string.attachment_reattach))
}

private suspend fun NodController.forgetDraft(message: OutgoingMessage) {
    if (message.text.isBlank()) return
    val key = DraftStore.chatKey(message.botId)
    if (inputs[key].isNullOrBlank()) draftJobs.remove(key)?.cancel()
    withContext(diskDispatcher) {
        runCatching { if (drafts.load(key).trim() == message.text) drafts.clear(key) }
    }
}
