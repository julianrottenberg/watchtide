package nod.client.notify

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import nod.client.MainActivity
import nod.client.R
import nod.client.ui.speechAttributes

/**
 * What is read aloud or played, as far as a player has to know it. All of it belongs to the main thread.
 * A text is measured in characters, a voice message in thousandths of a second.
 */
interface Audible {
    /** The fixed words a player shows for it. */
    val name: Int

    /** Something is read or paused. */
    val going: Boolean
    val paused: Boolean

    /** The sound is still on its way. */
    val waiting: Boolean
    val rate: Float

    /** The character that is heard now, and how many there are. */
    val spot: Int
    val length: Int

    /** How long so many characters take at normal speed. */
    fun millis(characters: Int): Long

    /** The character that is heard after so much time at normal speed. */
    fun placeAt(millis: Long): Int

    /** [forAMoment]: the sound that interrupts says when it is over. */
    fun pause(forAMoment: Boolean = false)
    fun resume()
    fun stop()
    fun skip(seconds: Int)
    fun jumpNear(place: Int)
}

/**
 * Keeps an answer that is read aloud or a voice message going while the screen is dark or another app is in front, and
 * shows the buttons of a player for it. What other apps and the lock screen see of it are fixed words:
 * never the text, nor who wrote it. The reading itself stays with whoever is [Audible].
 */
class ReadingService : Service() {
    private var session: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var hint: AudioTrack? = null
    private var pausedAt: Long? = null
    private val tooLong = AlarmManager.OnAlarmListener { reader?.takeIf { it.paused }?.stop() }

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensure(this)
        val player = MediaSession(this, "reading")
        player.setCallback(Buttons(), Handler(Looper.getMainLooper()))
        session = player
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:reading")
            .apply { setReferenceCounted(false) }
        // Android ends an app whose service does not do this at once, also when there is nothing to show any more.
        val allowed = runCatching {
            startForeground(ID, notification(player), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }.isSuccess
        running = this
        starting = false
        if (allowed) show() else end()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            PLAY -> play()
            PAUSE -> reader?.pause()
            BACK -> reader?.skip(-STEP_SECONDS)
            AHEAD -> reader?.skip(STEP_SECONDS)
            STOP -> reader?.stop()
        }
        return START_NOT_STICKY
    }

    /** Whoever holds the locked phone could press this, so it ends some time after the owner paused. */
    private fun play() {
        val since = pausedAt
        val current = reader ?: return
        if (since != null && SystemClock.elapsedRealtime() - since >= LONGEST_PAUSE_MS) current.stop() else current.resume()
    }

    private fun show() {
        val current = reader
        val player = session
        if (player == null || current?.going != true) return end()
        val paused = current.paused
        player.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, getString(current.name))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.app_name))
                .putLong(MediaMetadata.METADATA_KEY_DURATION, current.millis(current.length))
                .build(),
        )
        player.setPlaybackState(stateOf(current))
        if (!player.isActive) player.isActive = true
        getSystemService(NotificationManager::class.java).notify(ID, notification(player))
        val alarms = getSystemService(AlarmManager::class.java)
        if (paused) {
            wakeLock?.release()
            if (pausedAt == null) {
                val now = SystemClock.elapsedRealtime()
                pausedAt = now
                alarms.set(AlarmManager.ELAPSED_REALTIME, now + LONGEST_PAUSE_MS, "reading", tooLong, Handler(Looper.getMainLooper()))
            }
        } else {
            if (pausedAt != null) alarms.cancel(tooLong)
            pausedAt = null
            // Between two parts nothing sounds, and the phone would fall asleep. Each part renews this.
            wakeLock?.acquire(LONGEST_PART_MS)
            if (hint == null) hint = silence()
        }
    }

    private fun stateOf(current: Audible): PlaybackState {
        val state = when {
            current.paused -> PlaybackState.STATE_PAUSED
            current.waiting -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PLAYING
        }
        return PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD,
            )
            .setState(state, current.millis(current.spot), if (state == PlaybackState.STATE_PLAYING) current.rate else 0f)
            .addCustomAction(BACK, getString(R.string.aloud_back), R.drawable.ic_back_15)
            .addCustomAction(AHEAD, getString(R.string.aloud_ahead), R.drawable.ic_ahead_15)
            .addCustomAction(STOP, getString(R.string.aloud_stop), R.drawable.ic_stop)
            .build()
    }

    private fun notification(player: MediaSession): Notification {
        val open = PendingIntent.getActivity(
            this,
            ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val paused = reader?.paused == true
        return Notification.Builder(this, NotificationChannels.READING)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.ic_launcher_background))
            .setContentTitle(getString(reader?.name ?: R.string.aloud_player))
            .setContentText(getString(R.string.app_name))
            .setContentIntent(open)
            .setDeleteIntent(button(STOP))
            .setOngoing(!paused)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(action(R.drawable.ic_back_15, R.string.aloud_back, BACK))
            .addAction(if (paused) action(R.drawable.ic_play, R.string.aloud_go_on, PLAY) else action(R.drawable.ic_pause, R.string.aloud_pause, PAUSE))
            .addAction(action(R.drawable.ic_ahead_15, R.string.aloud_ahead, AHEAD))
            .addAction(action(R.drawable.ic_stop, R.string.aloud_stop, STOP))
            .setStyle(Notification.MediaStyle().setMediaSession(player.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun action(icon: Int, words: Int, name: String): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(words), button(name)).build()

    private fun button(name: String): PendingIntent = PendingIntent.getService(
        this,
        ID,
        Intent(this, ReadingService::class.java).setAction(name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * Android gives the headphones' buttons to the app that made a sound last. The phone's voice sounds in
     * another app, so a tenth of a second of silence says whose reading it is.
     */
    private fun silence(): AudioTrack? = runCatching {
        val quiet = ByteArray(SILENCE_BYTES)
        AudioTrack.Builder()
            .setAudioAttributes(speechAttributes())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SILENCE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(quiet.size)
            .build()
            .apply {
                write(quiet, 0, quiet.size)
                play()
            }
    }.getOrNull()

    private fun end() {
        if (running === this) running = null
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun release() {
        getSystemService(AlarmManager::class.java).cancel(tooLong)
        pausedAt = null
        wakeLock?.release()
        hint?.release()
        hint = null
        session?.release()
        session = null
    }

    override fun onDestroy() {
        if (running === this) running = null
        release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** The lock screen, the headphones, a watch or a car. */
    private inner class Buttons : MediaSession.Callback() {
        override fun onPlay() = play()
        override fun onPause() {
            reader?.pause()
        }
        override fun onStop() {
            reader?.stop()
        }
        override fun onRewind() {
            reader?.skip(-STEP_SECONDS)
        }
        override fun onFastForward() {
            reader?.skip(STEP_SECONDS)
        }
        override fun onSeekTo(pos: Long) {
            reader?.let { it.jumpNear(it.placeAt(pos)) }
            // Also when the finger let go where nothing changes: the bar goes back to the real place.
            show()
        }
        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                BACK -> onRewind()
                AHEAD -> onFastForward()
                STOP -> onStop()
            }
        }

        /** Two or three presses on headphones mean the next or the previous piece. There is only one, so they jump in it. */
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val key = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            val jump = when (key?.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> STEP_SECONDS
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -STEP_SECONDS
                else -> return super.onMediaButtonEvent(mediaButtonIntent)
            }
            if (key.action == KeyEvent.ACTION_DOWN) reader?.skip(jump)
            return true
        }
    }

    internal companion object {
        const val ID = 2004
        private const val PLAY = "nod.reading.PLAY"
        private const val PAUSE = "nod.reading.PAUSE"
        private const val BACK = "nod.reading.BACK"
        private const val AHEAD = "nod.reading.AHEAD"
        private const val STOP = "nod.reading.STOP"
        private const val STEP_SECONDS = 15
        const val LONGEST_PAUSE_MS = 10 * 60_000L
        private const val LONGEST_PART_MS = 10 * 60_000L
        private const val SILENCE_RATE = 8_000
        private const val SILENCE_BYTES = SILENCE_RATE / 10 * 2

        /** All on the main thread. */
        private var reader: Audible? = null
        private var running: ReadingService? = null
        private var starting = false
        private val main = Handler(Looper.getMainLooper())

        /** Tells the service how [current] is doing. [wanted]: it goes on without the screen. */
        fun follow(context: Context, current: Audible, wanted: Boolean) {
            if (!wanted && reader !== current) return
            reader = current.takeIf { wanted }
            // One reading ends and the next begins in the same moment. Only what comes out of it counts.
            main.removeCallbacksAndMessages(this)
            main.postDelayed({ settle(context.applicationContext) }, this, 0L)
        }

        /** For tests, which share these fields and never start the service that was asked for. */
        internal fun reset() {
            main.removeCallbacksAndMessages(this)
            reader = null
            running = null
            starting = false
        }

        private fun settle(context: Context) {
            val service = running
            if (service != null) return service.show()
            if (reader?.going != true || starting) return
            // Refused from the background. The reading goes on for as long as Android lets the app live.
            starting = runCatching { context.startForegroundService(Intent(context, ReadingService::class.java)) }.isSuccess
        }
    }
}
