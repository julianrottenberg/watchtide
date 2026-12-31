package nod.client.notify

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import java.time.Instant
import nod.client.data.AppSettings
import nod.client.data.NotificationMode
import nod.client.data.SettingsStore
import nod.client.logic.NotificationDecision
import nod.client.logic.NotificationKind
import nod.client.logic.NotificationLogic
import nod.client.logic.QuietHours
import nod.client.logic.SeenLogic
import nod.client.net.NodApiClient
import nod.client.net.TlsProxyTransport
import nod.client.net.preferences
import nod.client.ts.TailscaleManager
import nod.client.ts.TailscaleStart
import nod.client.widget.NodWidget

/** One poll against /api/state; returns the decision or null when unreachable/invalid. */
object NodPoller {
    private val lock = Any()

    /** [widgetRound] is [NodWidget.round] from before [settings] were read. */
    fun poll(context: Context, settings: AppSettings, widgetRound: Int): NotificationDecision? {
        // Without the constant connection nothing else notices a new reader, and it must not wait for the server.
        runCatching { NotificationPoster.hideFromStrangers(context) }
        if (!settings.isValid()) return null
        // An alarm can be lost, for example when the owner stopped the app.
        runCatching {
            Snoozes.ring(context)
            Snoozes.keepWordsIfAllowed(context, settings.notificationContent)
        }
        val host = settings.serverHost ?: return null
        val started = TailscaleManager.ensureStarted(context, settings)
        val alerts = settings.notificationMode != NotificationMode.OFF
        if (started !is TailscaleStart.Running) {
            if (alerts && started is TailscaleStart.NeedsLogin) SignInAlert.needed(context)
            NodWidget.redraw(context)
            return null
        }
        if (alerts) SignInAlert.running(context, started.keyExpiry)
        val transport = TlsProxyTransport(host, started.proxyPort, started.credential)
        val api = NodApiClient(transport, settings.token)
        return poll(context, api, settings, widgetRound)
    }

    /** The owner's own switch decides whether Nod's quiet hours count. */
    internal fun poll(
        context: Context,
        api: NodApiClient,
        settings: AppSettings,
        widgetRound: Int,
        nowMillis: Long = System.currentTimeMillis(),
        known: KnownState? = null,
    ): NotificationDecision? = poll(context, api, widgetRound, settings.notificationQuietHours, nowMillis, settings.shareReads, known)

    /**
     * [respectQuietHours] is false on the raw-api overload for callers that do not load app settings
     * (the widget's helper); the settings overload passes the owner's "Nod's quiet hours" switch.
     */
    fun poll(
        context: Context,
        api: NodApiClient,
        widgetRound: Int,
        respectQuietHours: Boolean = false,
        nowMillis: Long = System.currentTimeMillis(),
        shareReads: Boolean = false,
        known: KnownState? = null,
    ): NotificationDecision? = synchronized(lock) {
        val cleared = AlertStore.cleared.get()
        // The app's answer is from the server that was set up when it was handed over.
        if (known != null && known.cleared != cleared) return null
        // Without the constant connection nothing else notices a new reader, and it must not wait for the server.
        runCatching { NotificationPoster.hideFromStrangers(context) }
        val state = try {
            known?.state ?: api.state()
        } catch (_: Exception) {
            NodWidget.redraw(context)
            return null
        }
        if (cleared != AlertStore.cleared.get()) return null
        NotificationState.recordLastChecked(context, nowMillis)
        val store = AlertStore(context)
        val decision = NotificationLogic.decide(store.load(), state)
            .let { if (shareReads) it.copy(items = SeenLogic.withoutRead(it.items, state)) else it }
        NodWidget.update(context, state, round = widgetRound)
        runCatching { LiveTask.update(context, state.tasks) }
        val quiet = if (respectQuietHours && decision.items.any { it.kind == NotificationKind.MESSAGE }) {
            runCatching {
                val prefs = QuietPrefsStore(context).preferences(nowMillis) { api.preferences() }
                prefs != null && QuietHours.isQuiet(prefs, Instant.ofEpochMilli(nowMillis))
            }.getOrDefault(false)
        } else {
            false
        }
        // Written down only after it was posted: better twice than never.
        val posted = runCatching { NotificationPoster.post(context, Snoozes.withoutResting(context, decision), quiet = quiet) }.getOrNull()
        if (cleared != AlertStore.cleared.get()) {
            // Signed out while this was being shown, maybe after the shade had been emptied.
            runCatching { context.getSystemService(NotificationManager::class.java)?.cancelAll() }
            return null
        }
        if (posted != null) {
            // What needs the owner is shown once notifications are allowed again. Messages from back then are not.
            val next = if (posted.permissionMissing) NotificationLogic.stillToShow(decision) else decision.next
            runCatching { store.save(next) }
            NotificationState.setHeldBack(context, posted.permissionMissing && next != decision.next)
        }
        LockedHint.clearWhenUnlocked(context)
        // Only after a full, successful /api/state answer. Failed polls never touch the shade.
        runCatching { NotificationPoster.withdraw(context, decision.withdraw) }
        if (shareReads) runCatching { Reads.sync(context, api, state) }
        decision
    }
}

/** Shows what waited for the permission as soon as the app is back in front, not only with the next check. */
object HeldBackAlerts {
    fun showIfAllowed(context: Context, poll: (Context) -> Unit = ::check): Thread? {
        val allowed = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed || !NotificationState.isHeldBack(context)) return null
        val app = context.applicationContext
        return Thread { runCatching { poll(app) } }.also { it.start() }
    }

    private fun check(context: Context) {
        val settings = SettingsStore(context).load() ?: return
        if (settings.notificationMode != NotificationMode.OFF) NodPoller.poll(context, settings, NodWidget.round)
    }
}
