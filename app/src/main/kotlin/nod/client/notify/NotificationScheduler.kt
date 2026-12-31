package nod.client.notify

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.cancel
import nod.client.data.AppSettings
import nod.client.data.NotificationMode
import nod.client.data.SettingsStore
import nod.client.logic.NotificationPolicy

class NotificationScheduler(
    private val context: Context,
    private val loadSettings: () -> AppSettings? = { SettingsStore(context).load() },
) {
    fun applySaved(): Boolean {
        val settings = loadSettings() ?: return false
        if (!settings.isValid()) return false
        apply(settings.notificationMode)
        return true
    }

    fun apply(mode: NotificationMode) {
        val jobs = context.getSystemService(JobScheduler::class.java)
        jobs?.cancel(JOB_ID)
        when (mode) {
            NotificationMode.INSTANT -> {
                val started = runCatching {
                    context.startForegroundService(Intent(context, NotificationService::class.java))
                }.isSuccess
                NotificationState.setInstantPaused(context, !started)
                // Every 15 minutes the job looks whether the service still runs (RES-10). Where Android refused
                // it, the job's own checks stand in until the app is opened.
                schedulePeriodic(jobs)
                if (!started) NotificationPoster.postPaused(context)
            }
            NotificationMode.EVERY_15_MINUTES -> {
                context.stopService(Intent(context, NotificationService::class.java))
                resumed()
                schedulePeriodic(jobs)
            }
            NotificationMode.OFF -> {
                context.stopService(Intent(context, NotificationService::class.java))
                resumed()
            }
        }
    }

    /** Android refused to let the service run. The 15-minute checks stand in until the app is opened. */
    fun applyAfterRefusal() {
        NotificationState.setInstantPaused(context, true)
        schedulePeriodic(context.getSystemService(JobScheduler::class.java))
    }

    /** The watchdog. False when the service neither runs nor starts, so the caller has to check by itself. */
    fun keepInstant(): Boolean {
        if (NotificationService.alive) return true
        val started = runCatching {
            context.startForegroundService(Intent(context, NotificationService::class.java))
        }.isSuccess
        if (started) NotificationState.setInstantPaused(context, false)
        if (!started && !NotificationState.isInstantPaused(context)) {
            NotificationState.setInstantPaused(context, true)
            NotificationPoster.postPaused(context)
        }
        return started
    }

    private fun schedulePeriodic(jobs: JobScheduler?) {
        jobs?.cancel(JOB_ID)
        val info = JobInfo.Builder(JOB_ID, ComponentName(context, NotificationJobService::class.java))
            .setPeriodic(NotificationPolicy.POLL_INTERVAL_MILLIS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        jobs?.schedule(info)
    }

    fun cancel() {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        context.stopService(Intent(context, NotificationService::class.java))
        resumed()
    }

    private fun resumed() {
        NotificationState.setInstantPaused(context, false)
        NotificationPoster.cancelPaused(context)
    }

    companion object {
        const val JOB_ID = 4201
    }
}
