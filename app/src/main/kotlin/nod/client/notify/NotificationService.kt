package nod.client.notify

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.asContextElement
import nod.client.data.AppSettings
import nod.client.data.NotificationMode
import nod.client.data.SettingsStore
import nod.client.logic.NotificationPolicy
import nod.client.net.NetCall
import nod.client.net.NodApiClient
import nod.client.net.TlsProxyTransport
import nod.client.net.Tunnels
import nod.client.ts.NetworkWatch
import nod.client.ts.TailscaleManager
import nod.client.ts.TailscaleStart
import nod.client.widget.NodWidget

class NotificationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private val statusMachine = LoopStatusMachine()
    private val reconnect = ReconnectControl()
    private var networkWatch: NetworkWatch? = null
    @Volatile private var session: NetCall? = null

    /** The open event stream. It ends before the session does when the app comes to the front. */
    @Volatile private var stream: NetCall? = null

    /** Counts the changes of the network. What began before one is given up. */
    private val networks = MutableStateFlow(0)
    private val listeners = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            scope.launch { NotificationPoster.hideFromStrangers(this@NotificationService) }
        }
    }
    private val unlocked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = LockedHint.clear(context)
    }
    private val reporter by lazy {
        LoopStatusReporter(initial = LoopStatus.Connecting) { status ->
            NotificationState.saveLoopStatus(this, status)
            runCatching {
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(FOREGROUND_ID, NotificationPoster.serviceNotification(this, status))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        NotificationPoster.ensureChannels(this)
        contentResolver.registerContentObserver(OtherListeners.setting, false, listeners)
        registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_PRESENT))
        networkWatch = NetworkWatch(this, onAvailable = ::networkChanged).also { it.start() }
    }

    /** What was open leads through the old network. Without this it would hang until its time limit. */
    private fun networkChanged() {
        reconnect.networkAvailable()
        Tunnels.shared.clear()
        networks.update { it + 1 }
        session?.cancel()
        stream?.cancel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires a foreground service to show a persistent notification.
        // This one stays low importance and carries no message content.
        val allowed = runCatching {
            startForeground(
                FOREGROUND_ID,
                NotificationPoster.serviceNotification(this, statusMachine.status),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        }.isSuccess
        if (!allowed) {
            stopSelf()
            NotificationScheduler(this).applyAfterRefusal()
            NotificationPoster.postPaused(this)
            return START_NOT_STICKY
        }
        NotificationPoster.cancelPaused(this)
        if (loop?.isActive == true) return START_STICKY
        loop = scope.launch { runLoop() }
        return START_STICKY
    }

    private suspend fun runLoop() {
        val store = SettingsStore(this)
        while (scope.isActive) {
            val settings = store.load() ?: break
            if (!settings.isValid() || settings.notificationMode != NotificationMode.INSTANT) break
            val host = settings.serverHost ?: break
            when (val started = TailscaleManager.recheck(this, settings)) {
                is TailscaleStart.NeedsLogin -> {
                    SignInAlert.needed(this)
                    statusMachine.needsLogin()
                    reporter.report(statusMachine.status)
                    val wait = NotificationPolicy.reconnectDelayMillis(reconnect.attempt.get())
                    reconnect.attempt.set((reconnect.attempt.get() + 1).coerceAtMost(MAX_ATTEMPT))
                    reconnect.awaitBackoff(wait)
                }
                is TailscaleStart.Failed -> {
                    statusMachine.failure(System.currentTimeMillis())
                    reporter.report(statusMachine.status)
                    val wait = NotificationPolicy.reconnectDelayMillis(reconnect.attempt.get())
                    reconnect.attempt.set((reconnect.attempt.get() + 1).coerceAtMost(MAX_ATTEMPT))
                    reconnect.awaitBackoff(wait)
                }
                is TailscaleStart.Running -> {
                    val call = NetCall().also { session = it }
                    try {
                        withContext(NetCall.current.asContextElement(call)) {
                            runSession(api = apiFor(host, settings, started), settings = settings, keyExpiry = started.keyExpiry)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        statusMachine.failure(System.currentTimeMillis())
                        reporter.report(statusMachine.status)
                    }
                }
            }
        }
        stopSelf()
    }

    private fun apiFor(host: String, settings: AppSettings, started: TailscaleStart.Running): NodApiClient =
        NodApiClient(TlsProxyTransport(host, started.proxyPort, started.credential), settings.token)

    /**
     * One Tailscale session: one immediate poll on connect, then coalesced polls driven by SSE refresh.
     * While the app is on the screen it has a stream of its own and asks after every change. Then this one
     * is closed, and the service looks at the app's answers.
     */
    private suspend fun runSession(api: NodApiClient, settings: AppSettings, keyExpiry: String) {
        val lastPoll = AtomicLong()
        val network = networks.value
        fun poll(round: Int, known: KnownState? = null): Boolean {
            lastPoll.set(SystemClock.elapsedRealtime())
            SignInAlert.running(this, keyExpiry)
            // The owner may have changed the quiet hours' switch since this connection began.
            val now = runCatching { SettingsStore(this).load() }.getOrNull() ?: settings
            return NodPoller.poll(this, api, now, round, known = known) != null
        }
        val coalescer = PollCoalescer(
            pauseMillis = POLL_COALESCE_PAUSE_MILLIS,
            pauseNow = { if (getSystemService(PowerManager::class.java).isInteractive) POLL_COALESCE_PAUSE_MILLIS else SCREEN_OFF_PAUSE_MILLIS },
            poll = { round ->
                val ok = poll(round)
                if (ok) statusMachine.connected() else statusMachine.failure(System.currentTimeMillis())
                reporter.report(statusMachine.status)
            },
        )
        try {
            coroutineScope {
                val consumer = launch { coalescer.run() }
                // A frame lost on the way would otherwise stay lost until the next one (RES-7).
                val catchUp = launch {
                    pollWhenQuiet(CATCH_UP_MILLIS, { SystemClock.elapsedRealtime() - lastPoll.get() }) { coalescer.trigger(NodWidget.round) }
                }
                try {
                    fun looked(ok: Boolean) {
                        if (ok) {
                            reconnect.attempt.set(0)
                            statusMachine.connected()
                        } else {
                            statusMachine.failure(System.currentTimeMillis())
                        }
                        reporter.report(statusMachine.status)
                    }
                    val listening = Listening(LatestState.shared, networks, network, onStream = { stream = it }) { keepGoing, onRefresh ->
                        api.streamEvents(keepGoing) { event -> if (event.optString("type", "") == "refresh") onRefresh() }
                    }
                    listening.run(
                        // An answer from before a sign-out is no sign of trouble.
                        onAnswer = { if (poll(NodWidget.round, it)) looked(true) },
                        look = { looked(poll(NodWidget.round)) },
                        onRefresh = {
                            statusMachine.connected()
                            reporter.report(statusMachine.status)
                            coalescer.trigger(NodWidget.round)
                        },
                    )
                    // A cleanly closed stream is reconnected below; the next poll tells whether Nod answers.
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Reconnect with bounded backoff. Never log a token or message body.
                    statusMachine.failure(System.currentTimeMillis())
                    reporter.report(statusMachine.status)
                } finally {
                    coalescer.close()
                    consumer.cancel()
                    catchUp.cancel()
                }
            }
        } finally {
            coalescer.close()
        }
        val wait = NotificationPolicy.reconnectDelayMillis(reconnect.attempt.get())
        reconnect.attempt.set((reconnect.attempt.get() + 1).coerceAtMost(MAX_ATTEMPT))
        reconnect.awaitBackoff(wait)
    }

    override fun onDestroy() {
        alive = false
        contentResolver.unregisterContentObserver(listeners)
        unregisterReceiver(unlocked)
        networkWatch?.stop()
        networkWatch = null
        NotificationState.saveLoopStatus(this, LoopStatus.Connecting)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val FOREGROUND_ID = 2001

        /** Whether the service runs in this process. After the process ended, nothing runs. */
        @Volatile
        internal var alive = false
        private const val POLL_COALESCE_PAUSE_MILLIS = 1_000L
        private const val SCREEN_OFF_PAUSE_MILLIS = 10_000L
        private const val CATCH_UP_MILLIS = 5 * 60_000L
        private const val MAX_ATTEMPT = 30
    }
}
