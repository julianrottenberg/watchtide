package nod.client.ui

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nod.client.logic.ConnectionState
import nod.client.logic.LiveState
import nod.client.notify.LiveTask
import nod.client.notify.Reads
import nod.client.notify.SignInAlert

// What goes when the owner signs out, changes the server or clears the stored chats.

/** The chats on the phone go, and with them what is on the screen as long as Nod has not answered. */
internal fun NodController.clearArchive() {
    if (sampleMode) return
    if (storedChatsAt != null) {
        storedChatsAt = null
        appState = null
        pages = emptyMap()
    }
    keeper.clear()
}

/** Another token or server: this phone asks the door for a key again. */
internal fun NodController.connectionReplaced() {
    askedForKeyAt = null
    peerChanged = false
}

internal fun NodController.forgetChats() {
    AttachmentImageCache.clear()
    clearArchive()
    appState = null
    pages = emptyMap()
    live = LiveState()
    activity = emptyList()
}

/** What the owner typed for this Nod and when they last read each chat. */
internal suspend fun NodController.forgetTyped() {
    draftJobs.values.forEach { it.cancel() }
    draftJobs.clear()
    inputs.clear()
    lostFiles.clear()
    dismissedIds = emptySet()
    withContext(diskDispatcher) {
        runCatching { drafts.clearAll() }
        Reads.clear(context)
        reader.places.clear()
        runCatching { outboxStore.save(emptyList()) }
    }
}

internal fun NodController.signedOut() {
    loginUrl = ""
    tagError = null
    nodeRunning = false
    nodeTagged = false
    signInExpiry = ""
    SignInAlert.clear(context)
    connectionState = ConnectionState.NotSetUp
    goTo(listOf(Route.Chats))
}

internal fun NodController.forgetServer() {
    markBeforeClear = null
    storedClear = null
    clearId = null
    clearArchive()
    talk.stop()
    LiveTask.unfollow(context)
    voice.cancelRecording()
    stopReading()
    sounds.forget()
    onlineVoice.forget()
    reader.forgetEngine()
    requestedChat = null
    requestedTask = null
    composerWanted = 0L
    voiceWanted = 0L
    AppShortcuts.clear(context)
    camera.drop()
    shareOut.drop()
    setup.clear()
    val recordings = outbox.mapNotNull { it.recording }
    val copies = uploads.mapNotNull { it.source }
    ioScope.launch {
        recordings.forEach { it.delete() }
        copies.forEach { it.sealed.delete() }
    }
    begunAnswers.clear()
    serverRound++
    helperAsks = emptyMap()
    searchText = ""
    filesText = ""
    appState = null
    pages = emptyMap()
    live = LiveState()
    activity = emptyList()
    outbox = emptyList()
    uploads = emptyList()
    replies.clear()
    work.clear()
    scheduleEditor.clear()
    files = null
    serverInfo = null
    canRecord = false
}
