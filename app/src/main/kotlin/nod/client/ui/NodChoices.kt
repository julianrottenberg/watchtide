package nod.client.ui

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nod.client.data.AppSettings
import nod.client.data.ChatTextSize
import nod.client.data.ColorChoice
import nod.client.data.LockAfter
import nod.client.data.NotificationContent
import nod.client.data.NotificationMode
import nod.client.data.ThemeChoice
import nod.client.logic.ConnectionState
import nod.client.notify.LiveTask
import nod.client.notify.NotificationPoster
import nod.client.notify.NotificationScheduler
import nod.client.notify.Snoozes

// What the owner chooses in the settings. Each is saved at once.

/** The apps that may read Nod's words along. Whoever loses that also loses what is shown at the moment (ACT-5). */
fun NodController.trustReaders(keys: Set<String>) {
    val current = settings ?: return
    val updated = current.copy(trustedReaders = keys)
    settings = updated
    diskScope.launch {
        if (!keys.containsAll(current.trustedReaders)) runCatching { NotificationPoster.takeTextAway(context) }
        val kept = runCatching { writeSettings(updated) }.isSuccess
        runCatching { NotificationPoster.hideFromStrangers(context) }
        // The page must not claim a choice the next notification would not follow.
        if (!kept) withContext(Dispatchers.Main) { settings = settings?.copy(trustedReaders = current.trustedReaders) }
    }
}

fun NodController.setTagForNod(enabled: Boolean) {
    val current = settings ?: return
    tagError = null
    if (current.tailscaleTag != enabled) saveSoon(current.copy(tailscaleTag = enabled))
}

fun NodController.setTheme(choice: ThemeChoice) {
    val current = settings ?: return
    if (current.theme != choice) saveSoon(current.copy(theme = choice))
}

/** The owner said yes to this camera app. */
fun NodController.setCameraApp(packageName: String) {
    val current = settings ?: return
    if (current.cameraApp != packageName) saveSoon(current.copy(cameraApp = packageName))
}

fun NodController.setColors(choice: ColorChoice) {
    val current = settings ?: return
    if (current.colors != choice) saveSoon(current.copy(colors = choice))
}

fun NodController.setPureBlack(on: Boolean) {
    val current = settings ?: return
    if (current.pureBlack != on) saveSoon(current.copy(pureBlack = on))
}

fun NodController.setChatText(size: ChatTextSize) {
    val current = settings ?: return
    if (current.chatText != size) saveSoon(current.copy(chatText = size))
}

/** What the chat list shows above the chats, and which tabs the bar has. */
fun NodController.setHome(change: (AppSettings) -> AppSettings) {
    val current = settings ?: return
    val updated = change(current)
    if (updated == current) return
    saveSoon(updated)
    // The lock screen's player comes or goes at once, also in the middle of an answer.
    if (updated.aloudGoesOn != current.aloudGoesOn) {
        followReading()
        sounds.follow()
    }
    if (updated.homeSchedules && !current.homeSchedules && work.schedules == null) {
        viewModelScope.launch { if (connectionState is ConnectionState.Connected) work.loadSchedules() }
    }
}

fun NodController.setScreenshotsBlocked(blocked: Boolean) {
    val current = settings ?: return
    if (current.blockScreenshots != blocked) saveSoon(current.copy(blockScreenshots = blocked))
}

fun NodController.setLockAfter(after: LockAfter) {
    val current = settings ?: return
    if (current.lockAfter != after) saveSoon(current.copy(lockAfter = after))
}

fun NodController.setPhotosUnchanged(on: Boolean) {
    val current = settings ?: return
    if (current.photosUnchanged != on) saveSoon(current.copy(photosUnchanged = on))
}

fun NodController.setKeepChats(on: Boolean) {
    val current = settings ?: return
    if (current.keepChats == on) return
    saveSoon(current.copy(keepChats = on))
    if (!on) clearArchive()
}

/** Applies at once, also before the connection is set up. */
fun NodController.saveNotificationPreferences(mode: NotificationMode, content: NotificationContent) {
    val current = settings ?: return
    // Without the constant connection nothing would keep it fresh.
    if (mode != NotificationMode.INSTANT) LiveTask.unfollow(context)
    // Also when the choice cannot be written down.
    diskScope.launch { runCatching { Snoozes.keepWordsIfAllowed(context, content) } }
    saveSoon(current.copy(notificationMode = mode, notificationContent = content)) {
        NotificationScheduler(context).apply(mode)
        // Once more: a check may have kept a new line while the old choice still stood.
        diskScope.launch { runCatching { Snoozes.keepWordsIfAllowed(context, content) } }
        notificationsApplied++
    }
}
