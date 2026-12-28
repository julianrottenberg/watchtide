package nod.client.notify

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.ZoneId
import kotlin.concurrent.thread
import nod.client.R
import nod.client.data.AppSettings
import nod.client.data.DraftStore
import nod.client.data.SeenStore
import nod.client.data.SettingsStore
import nod.client.logic.DayWords
import nod.client.logic.Moments
import nod.client.logic.NotificationLogic
import nod.client.logic.NotificationRouting
import nod.client.logic.QuickReplyLogic
import nod.client.logic.SeenLogic
import nod.client.logic.ShadeAction
import nod.client.logic.SnoozeLogic
import nod.client.model.AppState
import nod.client.net.ApiException
import nod.client.net.NodApiClient
import nod.client.widget.NodWidget

/**
 * How far the owner has read each chat. One place for the screen, the buttons on notifications and the
 * checks in the background, which also compare it with what the server knows from the other devices.
 */
object Reads {
    /** For the screen, by [DraftStore.chatKey]. */
    var seen by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    private var loaded = false

    /** The chats whose telling did not get through. */
    private val owed = HashSet<String>()

    /** Whether [ReadsJob] has to try again. */
    @get:Synchronized
    val owing: Boolean get() = owed.isNotEmpty()

    /** What needs no sending: the server has it, does not take it, or it was only assumed at the first start. */
    private val settled = HashMap<String, String>()

    /** For tests, which have no key store. */
    internal var storeOf: (Context) -> SeenStore = { SeenStore(it) }

    /** Reads the file again, for a screen that starts. */
    @Synchronized
    fun reload(context: Context): Map<String, String> {
        loaded = false
        seen = emptyMap()
        return load(context)
    }

    @Synchronized
    fun load(context: Context): Map<String, String> {
        if (!loaded) {
            seen = SeenLogic.merge(storeOf(context).load(), seen)
            loaded = true
        }
        return seen
    }

    /** In memory only, and never backwards. True when something changed. */
    @Synchronized
    fun look(more: Map<String, String>): Boolean {
        val next = SeenLogic.merge(seen, more)
        return (next != seen).also { seen = next }
    }

    /** At the first start nothing counts as new, and nobody is told that it was read. */
    @Synchronized
    fun begin(latest: Map<String, String>): Boolean {
        if (seen.isNotEmpty()) return false
        settled += latest
        return look(latest)
    }

    @Synchronized
    fun keep(context: Context) = storeOf(context).save(load(context))

    /** Another server or owner. */
    @Synchronized
    fun clear(context: Context) {
        seen = emptyMap()
        settled.clear()
        owed.clear()
        loaded = true
        runCatching { storeOf(context).save(emptyMap()) }
    }

    /** Takes over what was read elsewhere. Returns the chats, as notifications name them, that hold nothing new any more. */
    @Synchronized
    fun adopt(state: AppState): Set<String> {
        val there = SeenLogic.elsewhere(state) ?: return emptySet()
        val latest = SeenLogic.latestAnswers(state)
        // At the first start the server knows better than an assumption.
        begin(latest - there.keys)
        val before = seen
        if (!look(there)) return emptySet()
        return (listOf<String?>(null) + state.bots.map { it.id }).filter { botId ->
            val key = DraftStore.chatKey(botId)
            seen[key] != before[key] && !SeenLogic.isNew(latest[key], seen[key])
        }.mapTo(HashSet()) { NotificationRouting.chatKeyOf(it) }
    }

    /** Off the main thread: the file, and the notifications of chats that were read elsewhere. */
    fun settle(context: Context, read: Set<String>) {
        runCatching { keep(context) }
        for (chat in read) {
            Snoozes.opened(context, chat)
            NotificationPoster.clearMessages(context, chat)
        }
    }

    /**
     * Tells the server what was read here. A chat put away for later or marked as unread by hand is not
     * told, because the owner has yet to read it. What does not arrive goes with the next check.
     */
    fun send(context: Context, api: NodApiClient, state: AppState) {
        val ahead = SeenLogic.ahead(state, seen)
        synchronized(this) { owed.retainAll(ahead.map { DraftStore.chatKey(it.first) }.toSet()) }
        for ((botId, at) in ahead) {
            val key = DraftStore.chatKey(botId)
            // Asked again for each chat: the owner may put it away while another one is being told.
            if (NotificationRouting.chatKeyOf(botId) in Snoozes.load(context)) {
                synchronized(this) { owed -= key }
                continue
            }
            synchronized(this) {
                if (settled[key] == at) return@synchronized null
                settled.put(key, at).orEmpty()
            } ?: continue
            try {
                api.markChatRead(botId ?: NotificationLogic.MAIN_CHAT, at)
                synchronized(this) { owed -= key }
            } catch (error: Exception) {
                // A door or a Nod without the route will not take it the next time either.
                val refused = (error as? ApiException)?.status in setOf(400, 403, 404)
                synchronized(this) {
                    if (refused) owed -= key else owed += key
                    if (!refused && settled[key] == at) settled.remove(key)
                }
            }
        }
    }

    /** One round in the background, with a fresh answer of the server. */
    fun sync(context: Context, api: NodApiClient, state: AppState) {
        if (state.chatReads == null) return
        val before = load(context)
        val read = adopt(state)
        if (seen != before) settle(context, read)
        send(context, api, state)
    }
}

/**
 * "Read" and the clock on a notification. Only the app's own PendingIntents reach it (APP-1). It works on
 * the phone alone and leaves the network to [ReadsJob].
 */
class ShadeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        thread(name = "shade") {
            try {
                runCatching { act(app, intent) }
            } finally {
                pending?.finish()
            }
        }
    }

    internal fun act(context: Context, intent: Intent) {
        val (action, chat) = QuickReplyLogic.shade(
            intent.dataString,
            intent.getStringExtra(QuickReplyLogic.EXTRA_CHAT_ID),
            intent.getStringExtra(QuickReplyLogic.EXTRA_ITEM_ID),
        ) ?: return
        val settings = Snoozes.settingsOf(context) ?: return
        val newest = NotificationPoster.newestIn(context, chat)
        val at = newest?.at
        // Put away first: a check that runs in between must not tell the server that it was read.
        if (action == ShadeAction.LATER) later(context, chat, settings, newest)
        if (at != null) {
            Reads.load(context)
            Reads.look(mapOf(DraftStore.chatKey(chat.takeUnless { it == NotificationLogic.MAIN_CHAT }) to at))
            runCatching { Reads.keep(context) }
        }
        if (action == ShadeAction.READ) {
            Snoozes.opened(context, chat)
            if (settings.shareReads) ReadsJob.plan(context)
        }
        NotificationPoster.clearMessages(context, chat)
    }

    private fun later(context: Context, chat: String, settings: AppSettings, newest: NotificationPoster.Newest?) {
        val until = SnoozeLogic.at(settings.snoozeTime, Instant.now(), ZoneId.systemDefault())
        val words = newest?.takeIf { Snoozes.mayKeepText(context, settings.notificationContent) }
        Snoozes.set(context, chat, SnoozeLogic.snoozed(until, words?.name.orEmpty(), words?.line.orEmpty()))
        val days = DayWords(
            context.getString(R.string.today),
            context.getString(R.string.yesterday),
            context.getString(R.string.tomorrow),
            DateFormat.is24HourFormat(context),
        )
        val told = context.getString(R.string.snoozed_notice, Moments.full(until.toString(), days))
        context.mainExecutor.execute { Toast.makeText(context, told, Toast.LENGTH_LONG).show() }
    }
}

/** Tells the server once there is a network, also when the app is not running. */
class ReadsJob : JobService() {
    /** The run that counts. One that Android stopped or started anew must not report any more. */
    private var worker: Thread? = null

    @Synchronized
    override fun onStartJob(params: JobParameters): Boolean {
        worker?.interrupt()
        worker = thread(start = false, name = "reads") {
            val ok = runCatching {
                val settings = SettingsStore(this).load()
                settings == null || !settings.isValid() || !settings.shareReads ||
                    (NodPoller.poll(this, settings, NodWidget.round) != null && !Reads.owing)
            }.getOrDefault(false)
            finish(params, ok)
        }.also { it.start() }
        return true
    }

    @Synchronized
    private fun finish(params: JobParameters, ok: Boolean) {
        if (worker !== Thread.currentThread()) return
        worker = null
        runCatching { jobFinished(params, !ok) }
    }

    @Synchronized
    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        worker = null
        return true
    }

    companion object {
        const val JOB_ID = 4202

        fun plan(context: Context) {
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, ReadsJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExpedited(true)
                .build()
            context.getSystemService(JobScheduler::class.java)?.schedule(job)
        }
    }
}
