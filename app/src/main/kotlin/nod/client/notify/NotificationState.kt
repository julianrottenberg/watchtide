package nod.client.notify

import android.content.Context
import androidx.core.content.edit
import java.security.SecureRandom
import java.util.Base64

/** Whether instant alerts are paused after a timeout or a boot, never settings values. */
object NotificationState {
    private const val PREFS = "nod_notifications"
    private const val KEY_INSTANT_PAUSED = "instant_paused"
    private const val KEY_TAG_SALT = "tag_salt"
    private const val KEY_LOOP_STATE = "loop_state"
    private const val KEY_LOOP_SINCE = "loop_unreachable_since"
    private const val KEY_LAST_CHECKED = "last_checked_at"
    private const val KEY_SIGN_IN_ALERT = "sign_in_alert"
    private const val KEY_HELD_BACK = "held_back"
    private val saltLock = Any()

    /** An approval or question arrived while Android allowed no notifications, and was not shown yet. */
    fun isHeldBack(context: Context): Boolean = prefs(context).getBoolean(KEY_HELD_BACK, false)

    fun setHeldBack(context: Context, held: Boolean) {
        if (held != isHeldBack(context)) prefs(context).edit { putBoolean(KEY_HELD_BACK, held) }
    }

    /** Which sign-in alert was posted last, or empty. */
    fun signInAlert(context: Context): String = prefs(context).getString(KEY_SIGN_IN_ALERT, "").orEmpty()

    fun setSignInAlert(context: Context, state: String) = prefs(context).edit { putString(KEY_SIGN_IN_ALERT, state) }

    /** A random value of this install, so the tags on notifications mean nothing outside the app. */
    fun tagSalt(context: Context): ByteArray {
        synchronized(saltLock) {
            val prefs = prefs(context)
            val kept = runCatching { prefs.getString(KEY_TAG_SALT, null) }.getOrNull()
                ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            if (kept != null && kept.size == SALT_BYTES) return kept
            val fresh = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
            prefs.edit(commit = true) { putString(KEY_TAG_SALT, Base64.getEncoder().encodeToString(fresh)) }
            return fresh
        }
    }

    private const val SALT_BYTES = 32

    fun isInstantPaused(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTANT_PAUSED, false)

    fun setInstantPaused(context: Context, paused: Boolean) {
        prefs(context).edit { putBoolean(KEY_INSTANT_PAUSED, paused) }
    }

    /** The last status the running loop reported, so settings show the same truth as the notification. */
    fun loopStatus(context: Context): LoopStatus {
        val prefs = prefs(context)
        return when (prefs.getString(KEY_LOOP_STATE, null)) {
            "connected" -> LoopStatus.Connected
            "unreachable" -> LoopStatus.NotReachable(prefs.getLong(KEY_LOOP_SINCE, 0L))
            "login" -> LoopStatus.NeedsTailscaleLogin
            else -> LoopStatus.Connecting
        }
    }

    fun saveLoopStatus(context: Context, status: LoopStatus) {
        prefs(context).edit {
            when (status) {
                LoopStatus.Connecting -> putString(KEY_LOOP_STATE, "connecting")
                LoopStatus.Connected -> putString(KEY_LOOP_STATE, "connected")
                is LoopStatus.NotReachable -> {
                    putString(KEY_LOOP_STATE, "unreachable")
                    putLong(KEY_LOOP_SINCE, status.sinceMillis)
                }
                LoopStatus.NeedsTailscaleLogin -> putString(KEY_LOOP_STATE, "login")
            }
        }
    }

    fun lastCheckedAt(context: Context): Long = prefs(context).getLong(KEY_LAST_CHECKED, 0L)

    fun recordLastChecked(context: Context, atMillis: Long) {
        prefs(context).edit { putLong(KEY_LAST_CHECKED, atMillis) }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
