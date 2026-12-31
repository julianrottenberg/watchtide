package nod.client.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.net.toUri
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.cancel
import nod.client.MainActivity
import nod.client.R
import nod.client.data.NotificationContent
import nod.client.data.SettingsStore
import nod.client.logic.ClipboardText
import nod.client.logic.Moments
import nod.client.logic.NotificationDecision
import nod.client.logic.NotificationKind
import nod.client.logic.NotificationLogic
import nod.client.logic.NotificationRouting
import nod.client.logic.PendingNotification
import nod.client.logic.PostedItem
import nod.client.logic.QuickAction
import nod.client.logic.QuickReplyLogic
import nod.client.logic.SeenState
import nod.client.logic.ShadeAction
import nod.client.logic.VisibleChat

data class NotificationPostResult(val posted: Int, val permissionMissing: Boolean = false)

object NotificationPoster {
    const val PAUSED_ID = 2002

    /** Outside the child id ranges below, so a group summary never shares a child's number. */
    const val SUMMARY_ID = 2_950_000

    /** Approvals and questions are numbered from here up to [SUMMARY_ID]. */
    private const val ASKS_FROM = 2_000_000
    private const val REMEMBERED_PER_CHAT = 64
    private const val MAX_PREVIEW_CHARS = 100
    private const val HELPER_NAME_MAX_CHARS = 40

    fun serviceNotification(context: Context, status: LoopStatus = LoopStatus.Connecting): Notification {
        NotificationChannels.ensure(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(
            context,
            1,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, NotificationChannels.SERVICE)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.getColor(R.color.ic_launcher_background))
            .setContentTitle(context.getString(R.string.notif_service_title))
            .setContentText(LoopStatusText.text(context, status))
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .build()
    }

    internal fun notificationId(kind: NotificationKind, itemId: String): Int {
        val needsYou = kind == NotificationKind.APPROVAL || kind == NotificationKind.QUESTION
        return (if (needsYou) ASKS_FROM else 1_000_000) + (itemId.hashCode() and 0x7fffffff) % 900_000
    }

    /** Another app that reads notifications would read Nod's words too, so the owner has to allow that app first (ACT-5). */
    internal fun allowedContent(
        context: Context,
        chosen: NotificationContent,
        trusted: () -> Set<String> = { trustedReaders(context) },
    ): NotificationContent =
        if (chosen == NotificationContent.FULL_TEXT && strangerReads(context, trusted)) NotificationContent.TYPE_ONLY else chosen

    /** The settings are read only when there is another reader at all. */
    internal fun strangerReads(context: Context, trusted: () -> Set<String> = { trustedReaders(context) }): Boolean =
        OtherListeners.present(context) && OtherListeners.present(context, trusted())

    /** Takes the text out of what is shown when an app reads along that the owner did not allow. */
    fun hideFromStrangers(context: Context) {
        if (strangerReads(context)) takeTextAway(context)
    }

    private fun trustedReaders(context: Context): Set<String> =
        runCatching { SettingsStore(context).load() }.getOrNull()?.trustedReaders.orEmpty()

    fun postTest(context: Context): NotificationPostResult {
        val item = PendingNotification(
            kind = NotificationKind.MESSAGE,
            id = "test-notification",
            chatKey = NotificationLogic.MAIN_CHAT,
            previewText = context.getString(R.string.notify_test_preview),
        )
        // Without buttons: a reply to it would be a real message to Nod.
        return post(context, NotificationDecision(listOf(item), SeenState(initialized = true)), actionsOverride = false)
    }

    fun post(
        context: Context,
        decision: NotificationDecision,
        contentOverride: NotificationContent? = null,
        actionsOverride: Boolean? = null,
        quiet: Boolean = false,
    ): NotificationPostResult {
        if (decision.items.isEmpty()) return NotificationPostResult(0)
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return NotificationPostResult(0, permissionMissing = true)
        }
        NotificationChannels.ensure(context)
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return NotificationPostResult(0)
        val saved = if (contentOverride != null && actionsOverride != null) null else runCatching { SettingsStore(context).load() }.getOrNull()
        val chosen = contentOverride
            ?: saved?.notificationContent
            ?: NotificationContent.HIDDEN
        val content = allowedContent(context, chosen)
        val withActions = actionsOverride ?: saved?.notificationActions ?: true
        var posted = 0
        var refused = false
        val touched = LinkedHashMap<String, String>()
        for (item in decision.items) {
            val tag = tagFor(context, item.chatKey)
            touched[tag] = item.chatKey
            // The owner has this chat open and sees the message there.
            if (item.chatKey == VisibleChat.current()) continue
            val needsYou = item.kind == NotificationKind.APPROVAL || item.kind == NotificationKind.QUESTION
            val channel = when {
                needsYou -> NotificationChannels.APPROVALS
                quiet -> NotificationChannels.MESSAGES_QUIET
                else -> NotificationChannels.MESSAGES
            }
            val titleRes = when (item.kind) {
                NotificationKind.APPROVAL -> R.string.notif_approval_title
                NotificationKind.QUESTION -> R.string.notif_question_title
                NotificationKind.MESSAGE -> R.string.notif_message_title
                NotificationKind.REMINDER -> R.string.notif_reminder_title
            }
            val notificationId = notificationId(item.kind, item.id)
            val intent = Intent(context, NotificationRouterActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                data = QuickReplyLogic.tapUri(notificationId, item.chatKey, item.id).toUri()
                putExtra(NotificationRouting.EXTRA_CHAT_ID, item.chatKey)
            }
            val pending = PendingIntent.getActivity(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val genericText = context.getString(R.string.notif_generic_text)
            val kindTitle = context.getString(titleRes)
            // ACT-5: helper names come from Nod's model and appear only in FULL_TEXT, marked and cut.
            val title = if (content == NotificationContent.FULL_TEXT &&
                item.helperName.isNotBlank() &&
                item.chatKey != NotificationLogic.MAIN_CHAT
            ) {
                context.getString(
                    when {
                        needsYou -> R.string.notif_helper_asks
                        item.kind == NotificationKind.REMINDER -> R.string.notif_reminder_helper
                        else -> R.string.notif_helper_title
                    },
                    ClipboardText.mark(item.helperName).take(HELPER_NAME_MAX_CHARS),
                )
            } else {
                kindTitle
            }
            val builder = Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(context.getColor(R.color.ic_launcher_background))
                .setContentTitle(title)
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setGroup(tag)
                .setLocalOnly(true)
            if (item.at.isNotBlank()) builder.addExtras(Bundle().apply { putString(EXTRA_AT, item.at) })
            if (content == NotificationContent.FULL_TEXT) builder.addExtras(wordsOf(item))
            when (content) {
                NotificationContent.HIDDEN -> builder.setContentText(genericText)
                // Kind only already says the kind in the title; repeating it as body adds nothing (L10).
                NotificationContent.TYPE_ONLY -> Unit
                NotificationContent.FULL_TEXT -> {
                    val preview = ClipboardText.mark(item.previewText.take(MAX_PREVIEW_CHARS), keepEmoji = true)
                    builder.setContentText(if (preview.isBlank()) kindTitle else preview)
                }
            }
            if (content == NotificationContent.HIDDEN) {
                builder.setVisibility(Notification.VISIBILITY_SECRET)
            } else {
                // On a lock screen that hides sensitive content only the public version shows. Android's own
                // setting decides that, as the owner's choice of the text says.
                builder.setVisibility(Notification.VISIBILITY_PRIVATE)
                val publicBuilder = Notification.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setColor(context.getColor(R.color.ic_launcher_background))
                    .setContentTitle(kindTitle)
                    .setContentText(genericText)
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .setGroup(tag)
                    .setLocalOnly(true)
                    .setVisibility(Notification.VISIBILITY_SECRET)
                builder.setPublicVersion(publicBuilder.build())
            }
            // Only the private version has buttons, so the lock screen never shows them (ACT-6).
            if (withActions) {
                for (action in actionsFor(context, notificationId, item)) builder.addAction(action)
            }
            try {
                manager.notify(tag, notificationId, builder.build())
                val ids = shown.getOrPut(tag) { ConcurrentHashMap.newKeySet() }
                // Android lists the older ones by now, so clearing finds them without this list.
                if (ids.size >= REMEMBERED_PER_CHAT) ids.clear()
                ids += notificationId
                // The chat may have opened while this was on its way. Its clearing may have run before it.
                if (VisibleChat.current() == item.chatKey) manager.cancel(tag, notificationId)
                posted++
            } catch (_: SecurityException) {
                // Permission was revoked between the check and notify.
                refused = true
            }
        }
        // A reader may have been let in between the check and the post.
        if (posted > 0 && content == NotificationContent.FULL_TEXT && allowedContent(context, content) != content) takeTextAway(context)
        for ((tag, chatKey) in touched) reconcileGroup(context, manager, tag, chatKey)
        if (posted > 0 && content == NotificationContent.HIDDEN) LockedHint.show(context)
        return NotificationPostResult(posted, permissionMissing = refused)
    }

    /**
     * Reply on a message; Approve and Decline on an approval. Each only opens the quick reply window,
     * which asks again, and Android asks for the unlock first (ACT-6, APP-2). Read and Later act at once.
     * Helper asks are QUESTION items here because /api/state's bots and tasks carry no approval id:
     * they get no buttons and their tap opens the helper's chat, where the card is whole.
     */
    private fun actionsFor(context: Context, notificationId: Int, item: PendingNotification): List<Notification.Action> =
        when (item.kind) {
            NotificationKind.MESSAGE -> listOf(
                quickAction(context, notificationId, item, QuickAction.REPLY, R.string.reply, R.drawable.ic_reply),
                shadeAction(context, notificationId, item, ShadeAction.READ),
                shadeAction(context, notificationId, item, ShadeAction.LATER),
            )
            NotificationKind.APPROVAL -> listOf(
                quickAction(context, notificationId, item, QuickAction.APPROVE, R.string.notif_action_approve, R.drawable.ic_check),
                quickAction(context, notificationId, item, QuickAction.DECLINE, R.string.notif_action_decline, R.drawable.ic_close),
            )
            // A question has choices. They are read in the full chat.
            NotificationKind.QUESTION -> emptyList()
            // It says that a chat is waiting, not what a reply would answer.
            NotificationKind.REMINDER -> ShadeAction.entries.map { shadeAction(context, notificationId, item, it) }
        }

    /** Android shows only the label of a button, so both are words. */
    private fun shadeAction(context: Context, notificationId: Int, item: PendingNotification, action: ShadeAction): Notification.Action {
        val intent = Intent(context, ShadeReceiver::class.java).apply {
            data = QuickReplyLogic.shadeUri(notificationId, item.chatKey, item.id, action).toUri()
            putExtra(QuickReplyLogic.EXTRA_CHAT_ID, item.chatKey)
            putExtra(QuickReplyLogic.EXTRA_ITEM_ID, item.id)
        }
        val pending = PendingIntent.getBroadcast(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val (label, icon) = when (action) {
            ShadeAction.READ -> R.string.swipe_read to R.drawable.ic_check
            ShadeAction.LATER -> R.string.swipe_later to R.drawable.ic_clock
        }
        return Notification.Action.Builder(Icon.createWithResource(context, icon), context.getString(label), pending)
            .setAuthenticationRequired(true)
            .setContextual(false)
            .build()
    }

    /** Name and line for a reminder. They lie on the notification that shows them, and go with its text. */
    private fun wordsOf(item: PendingNotification) = Bundle().apply {
        putString(EXTRA_NAME, item.helperName.take(HELPER_NAME_MAX_CHARS))
        putString(EXTRA_LINE, item.previewText.take(MAX_PREVIEW_CHARS))
    }

    /** What the newest message or reminder of a chat in the shade says about itself: when it was written, and its words while they show. */
    internal class Newest(val at: String?, val name: String, val line: String)

    internal fun newestIn(context: Context, chatKey: String): Newest? {
        val tag = tagFor(context, chatKey)
        val active = runCatching { context.getSystemService(NotificationManager::class.java).activeNotifications }.getOrNull().orEmpty()
        val newest = active.filter { it.tag == tag && it.id < ASKS_FROM && it.id != SUMMARY_ID }.map { it.notification.extras }
            .maxByOrNull { Moments.parse(it.getString(EXTRA_AT))?.toInstant() ?: Instant.EPOCH } ?: return null
        return Newest(newest.getString(EXTRA_AT), newest.getString(EXTRA_NAME).orEmpty(), newest.getString(EXTRA_LINE).orEmpty())
    }

    private fun quickAction(
        context: Context,
        notificationId: Int,
        item: PendingNotification,
        action: QuickAction,
        @StringRes label: Int,
        @DrawableRes icon: Int,
    ): Notification.Action {
        val intent = Intent(context, QuickReplyActivity::class.java).apply {
            data = QuickReplyLogic.dataUri(notificationId, item.chatKey, item.id, action).toUri()
            putExtra(QuickReplyLogic.EXTRA_CHAT_ID, item.chatKey)
            putExtra(QuickReplyLogic.EXTRA_ITEM_ID, item.id)
        }
        val pending = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(Icon.createWithResource(context, icon), context.getString(label), pending)
            .setAuthenticationRequired(true)
            .setContextual(false)
            .build()
    }

    fun postPaused(context: Context): Boolean {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        NotificationChannels.ensure(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(
            context,
            2,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, NotificationChannels.SERVICE)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.getColor(R.color.ic_launcher_background))
            .setContentTitle(context.getString(R.string.notif_service_title))
            .setContentText(context.getString(R.string.notif_paused_text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .build()
        return try {
            manager.notify(PAUSED_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private const val EXTRA_AT = "nod.at"
    private const val EXTRA_NAME = "nod.name"
    private const val EXTRA_LINE = "nod.line"

    fun ensureChannels(context: Context) = NotificationChannels.ensure(context)

    /** Notifications this process posted, by tag. Android may not list a fresh one yet. */
    private val shown = ConcurrentHashMap<String, MutableSet<Int>>()

    /**
     * Cancels posted approvals/questions that a successful poll found no longer open (M11).
     * Uses the deterministic tag and number plus AlertStore's persisted list, never RAM alone,
     * so a process restart before the laptop answer still withdraws.
     */
    fun withdraw(context: Context, items: List<PostedItem>) {
        if (items.isEmpty()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val byTag = LinkedHashMap<String, Pair<String, MutableList<PostedItem>>>()
        for (item in items) {
            val tag = tagFor(context, item.chatKey)
            val entry = byTag.getOrPut(tag) { Pair(item.chatKey, mutableListOf()) }
            entry.second += item
        }
        for ((tag, pair) in byTag) {
            val (chatKey, list) = pair
            val gone = list.mapTo(HashSet()) { notificationId(it.kind, it.id) }
            for (id in gone) {
                manager.cancel(tag, id)
                shown[tag]?.remove(id)
            }
            reconcileGroup(context, manager, tag, chatKey, gone)
        }
    }

    /** Takes Nod's words out of what is already shown, when another app starts to read notifications. */
    fun takeTextAway(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val active = runCatching { manager.activeNotifications }.getOrNull() ?: return
        for (each in active) {
            // Only what may carry words has a public version, and that one says the kind.
            val plain = each.notification.publicVersion ?: continue
            val same = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT).all {
                "${each.notification.extras.getCharSequence(it)}" == "${plain.extras.getCharSequence(it)}"
            }
            if (same) continue
            val bare = Notification.Builder.recoverBuilder(context, each.notification)
                .setContentTitle(plain.extras.getCharSequence(Notification.EXTRA_TITLE))
                .setContentText(plain.extras.getCharSequence(Notification.EXTRA_TEXT))
                .setOnlyAlertOnce(true)
                .build()
            // After the build: the recovered builder puts back what is removed from it before.
            listOf(EXTRA_NAME, EXTRA_LINE).forEach(bare.extras::remove)
            runCatching { manager.notify(each.tag, each.id, bare) }
        }
    }

    fun cancelPaused(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(PAUSED_ID)
    }

    /** Takes away what was posted for a chat, once the owner has it open. */
    fun clearChat(context: Context, chatKey: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val tag = tagFor(context, chatKey)
        shown.remove(tag)?.forEach { manager.cancel(tag, it) }
        manager.cancel(tag, SUMMARY_ID)
        val active = runCatching { manager.activeNotifications }.getOrNull() ?: return
        for (each in active) {
            if (each.tag == tag) manager.cancel(each.tag, each.id)
        }
    }

    /**
     * Takes away the messages of a chat the owner marked as read or put away without opening it. What
     * needs an answer stays, because nothing would show it a second time.
     */
    fun clearMessages(context: Context, chatKey: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val tag = tagFor(context, chatKey)
        val active = runCatching { manager.activeNotifications }.getOrNull().orEmpty().filter { it.tag == tag }.map { it.id }
        val gone = (shown[tag].orEmpty() + active).filterTo(HashSet()) { it < ASKS_FROM }
        gone.forEach { manager.cancel(tag, it) }
        shown[tag]?.removeAll(gone)
        reconcileGroup(context, manager, tag, chatKey, gone)
    }

    /**
     * Puts up a silent, content-free group summary once the chat has two or more children, and removes
     * it with the last child, not before: Android takes the children along when a summary is cancelled.
     * Read from Android's active list, not from process memory, so withdrawing after a restart sees the
     * real children. That list may still hold what was cancelled a moment ago, so [gone] is left out.
     */
    private fun reconcileGroup(context: Context, manager: NotificationManager, tag: String, chatKey: String, gone: Set<Int> = emptySet()) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            val active = runCatching { manager.activeNotifications }.getOrNull() ?: return
            var children = 0
            var summaryPresent = false
            for (each in active) {
                if (each.tag != tag) continue
                if (each.id == SUMMARY_ID) summaryPresent = true else if (each.id !in gone) children++
            }
            if (children >= 2) {
                if (!summaryPresent) manager.notify(tag, SUMMARY_ID, groupSummaryNotification(context, chatKey))
            } else if (children == 0) {
                manager.cancel(tag, SUMMARY_ID)
            }
        } catch (_: SecurityException) {
            // Permission revoked between check and notify/cancel.
        }
    }

    private fun groupSummaryNotification(context: Context, chatKey: String): Notification {
        val tag = tagFor(context, chatKey)
        val intent = Intent(context, NotificationRouterActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            data = QuickReplyLogic.tapUri(SUMMARY_ID, chatKey, "group-summary").toUri()
            putExtra(NotificationRouting.EXTRA_CHAT_ID, chatKey)
        }
        val pending = PendingIntent.getActivity(
            context,
            SUMMARY_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, NotificationChannels.SUMMARIES)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.getColor(R.color.ic_launcher_background))
            .setContentTitle(context.getString(R.string.notif_group_title))
            .setContentText(context.getString(R.string.notif_generic_text))
            .setContentIntent(pending)
            .setGroup(tag)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .build()
    }

    /**
     * Groups a chat's notifications. Apps that may read notifications see the tag, so it is
     * keyed with this install's own random value: it neither names the chat nor can be matched to one.
     */
    internal fun tagFor(context: Context, chatKey: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(NotificationState.tagSalt(context), "HmacSHA256"))
        val digest = mac.doFinal(chatKey.toByteArray(Charsets.UTF_8))
        return "chat-" + digest.take(8).joinToString("") { "%02x".format(it) }
    }
}
