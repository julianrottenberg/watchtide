package nod.client.notify

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.concurrent.thread
import nod.client.data.AppSettings
import nod.client.data.NotificationContent
import nod.client.data.NotificationMode
import nod.client.data.SealedFile
import nod.client.data.SettingsStore
import nod.client.logic.NotificationDecision
import nod.client.logic.NotificationKind
import nod.client.logic.PendingNotification
import nod.client.logic.SeenState
import nod.client.logic.Snooze
import nod.client.logic.SnoozeLogic
import nod.client.logic.VisibleChat

/**
 * The chats the owner put away for later, and those marked as unread by hand. One place for the screen,
 * the alarm and the checks in the background. Everything but [marks] reads or writes a file.
 */
object Snoozes {
    /** For the screen. */
    var marks by mutableStateOf<Map<String, Snooze>>(emptyMap())
        private set

    private var loaded = false

    /** For tests, which have no key store. */
    internal var fileOf: (Context) -> SealedFile = { SealedFile(it, "snooze.bin") }
    internal var settingsOf: (Context) -> AppSettings? = { SettingsStore(it).load() }

    @Synchronized
    fun load(context: Context): Map<String, Snooze> {
        if (!loaded) {
            marks = SnoozeLogic.decode(fileOf(context).read())
            loaded = true
        }
        return marks
    }

    @Synchronized
    fun set(context: Context, chatKey: String, mark: Snooze?) {
        val now = load(context)
        store(context, if (mark == null) now - chatKey else now + (chatKey to mark))
    }

    /** The owner has the chat open. One that is still put away stays so. */
    @Synchronized
    fun opened(context: Context, chatKey: String) {
        if (load(context)[chatKey]?.due == true) set(context, chatKey, null)
    }

    /** Chats that are gone take their reminder with them. */
    @Synchronized
    fun keepOnly(context: Context, chatKeys: Set<String>) {
        val now = load(context)
        if (!chatKeys.containsAll(now.keys)) store(context, now.filterKeys { it in chatKeys })
    }

    /** Another server or owner. */
    @Synchronized
    fun clear(context: Context) {
        marks = emptyMap()
        loaded = true
        // Emptied first: a file that cannot be deleted must not bring its reminders back.
        runCatching { fileOf(context).write(SnoozeLogic.encode(emptyMap())) }
        runCatching { fileOf(context).delete() }
        plan(context)
    }

    /** Shows the reminders whose time has come, and asks to be woken for the next one. */
    @Synchronized
    fun ring(context: Context, now: Long = System.currentTimeMillis()) {
        val waiting = SnoozeLogic.waiting(load(context), now)
        if (waiting.isEmpty()) return plan(context)
        val open = VisibleChat.current()
        // Written down first: a reminder that comes twice is worse than the dot alone.
        store(context, SnoozeLogic.rung(marks, waiting.keys) - setOfNotNull(open?.takeIf { it in waiting }))
        // The owner wants no notifications, or it cannot be read whether they do. The chat is unread again all the same.
        val mode = settings(context)?.notificationMode
        if (mode == null || mode == NotificationMode.OFF) return
        val items = (waiting - setOfNotNull(open)).map { (key, one) ->
            PendingNotification(NotificationKind.REMINDER, "reminder-$key-${one.until}", key, previewText = one.line, helperName = one.name)
        }
        runCatching { NotificationPoster.post(context, NotificationDecision(items, SeenState(initialized = true))) }
    }

    /**
     * What Nod writes in a chat that was put away waits for the reminder, which then shows the newest
     * line. What needs the owner still comes at once.
     */
    @Synchronized
    fun withoutResting(context: Context, decision: NotificationDecision): NotificationDecision {
        val now = load(context)
        val (resting, others) = decision.items.partition { it.kind == NotificationKind.MESSAGE && now[it.chatKey]?.due == false }
        if (resting.isEmpty()) return decision
        val newest = resting.associate { it.chatKey to it.previewText }
        val may = mayKeepText(context, settings(context)?.notificationContent ?: NotificationContent.HIDDEN)
        val next = now.mapValues { (key, one) -> SnoozeLogic.withLine(one, newest[key], may) }
        if (next != now) store(context, next)
        return decision.copy(items = others)
    }

    /** Names and lines kept for a reminder go as soon as notifications may no longer show them. */
    fun keepWordsIfAllowed(context: Context, chosen: NotificationContent) {
        if (load(context).values.none { it.name.isNotEmpty() || it.line.isNotEmpty() } || mayKeepText(context, chosen)) return
        synchronized(this) { store(context, load(context).mapValues { (_, one) -> one.copy(name = "", line = "") }) }
    }

    private fun settings(context: Context): AppSettings? = runCatching { settingsOf(context) }.getOrNull()

    private fun store(context: Context, next: Map<String, Snooze>) {
        marks = next
        runCatching { fileOf(context).write(SnoozeLogic.encode(next)) }
        plan(context)
    }

    /**
     * Not to the minute: that would need a permission of its own. One alarm comes within ten minutes, but
     * waits while the phone sleeps deeply. The other wakes it then, and may take up to an hour. Whichever
     * is second finds nothing left to do.
     */
    private fun plan(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        fun intent(request: Int) = PendingIntent.getBroadcast(
            context,
            request,
            Intent(context, SnoozeReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val next = SnoozeLogic.next(marks)
        if (next == null) {
            alarms.cancel(intent(ASLEEP))
            alarms.cancel(intent(AWAKE))
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, intent(ASLEEP))
            alarms.setWindow(AlarmManager.RTC_WAKEUP, next, WINDOW_MS, intent(AWAKE))
        }
    }

    private const val ASLEEP = 0
    private const val AWAKE = 1

    /** The shortest one Android grants. */
    private const val WINDOW_MS = 600_000L

    /** What a reminder may say later. Only the text the owner lets notifications show is kept for it. */
    fun mayKeepText(context: Context, chosen: NotificationContent): Boolean =
        NotificationPoster.allowedContent(context, chosen) == NotificationContent.FULL_TEXT
}

/** The alarm of a snoozed chat. Only the app's own PendingIntent reaches it (APP-1). */
class SnoozeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = ringSoon(context, goAsync())

    companion object {
        /** Reading the file needs the key store, which is no work for the main thread. */
        internal fun ringSoon(context: Context, pending: PendingResult?) {
            thread(name = "snooze") {
                try {
                    Snoozes.ring(context.applicationContext)
                } finally {
                    pending?.finish()
                }
            }
        }
    }
}
