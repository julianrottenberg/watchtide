package nod.client.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import nod.client.R

object NotificationChannels {
    const val SERVICE = "nod_service"
    const val MESSAGES = "nod_messages"
    const val MESSAGES_QUIET = "nod_messages_quiet"
    const val APPROVALS = "nod_approvals"
    const val SUMMARIES = "nod_summaries"
    const val LOCKED = "nod_locked"
    const val READING = "nod_reading"
    const val LIVE = "nod_live"

    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                SERVICE,
                context.getString(R.string.channel_service),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                MESSAGES,
                context.getString(R.string.channel_messages),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET }
        )
        // Android keeps a channel's importance after creation, so quiet hours need their own low channel.
        manager.createNotificationChannel(
            NotificationChannel(
                MESSAGES_QUIET,
                context.getString(R.string.channel_messages_quiet),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                APPROVALS,
                context.getString(R.string.channel_approvals),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                SUMMARIES,
                context.getString(R.string.channel_summaries),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                LOCKED,
                context.getString(R.string.channel_locked),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC }
        )
        // It says only that something is read, so it may stand on the lock screen like any player.
        manager.createNotificationChannel(
            NotificationChannel(
                READING,
                context.getString(R.string.channel_reading),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                LIVE,
                context.getString(R.string.channel_live),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET }
        )
    }
}
