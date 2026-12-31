package nod.client.notify

import android.app.job.JobParameters
import android.app.job.JobService
import androidx.annotation.VisibleForTesting
import nod.client.data.NotificationMode
import nod.client.data.SettingsStore
import nod.client.logic.NotificationPolicy
import nod.client.widget.NodWidget

class NotificationJobService : JobService() {
    companion object {
        @VisibleForTesting
        @Volatile
        internal var testPoll: (() -> Boolean)? = null
    }

    private class RunningJob {
        @Volatile var stopped = false
        @Volatile var worker: Thread? = null
    }

    private val lock = Any()
    private var active: RunningJob? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val run = RunningJob()
        val previous = synchronized(lock) {
            val old = active
            active = run
            old
        }
        previous?.let {
            it.stopped = true
            it.worker?.interrupt()
        }
        val thread = Thread {
            val ok = runJobWork()
            // Never call jobFinished after onStopJob or for a replaced run: Android drops stale calls.
            synchronized(lock) {
                val isCurrent = active === run
                if (isCurrent) active = null
                if (isCurrent && !run.stopped) {
                    runCatching { jobFinished(params, !ok) }
                }
            }
        }
        run.worker = thread
        thread.start()
        return true
    }

    private fun runJobWork(): Boolean {
        testPoll?.let { override ->
            return runCatching { override() }.getOrDefault(false)
        }
        return try {
            val settings = SettingsStore(this).load()
            if (settings?.notificationMode == NotificationMode.INSTANT && NotificationScheduler(this).keepInstant()) {
                true
            } else if (settings != null && NotificationPolicy.checksInJob(settings.notificationMode)) {
                NodPoller.poll(this, settings, NodWidget.round) != null
            } else {
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val toStop = synchronized(lock) {
            val current = active
            active = null
            current?.stopped = true
            current
        }
        toStop?.worker?.interrupt()
        return true
    }
}
