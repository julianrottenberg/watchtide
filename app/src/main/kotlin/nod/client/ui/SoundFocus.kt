package nod.client.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * What everything that sounds in this app owes the phone: it asks before it begins, falls silent for a call
 * or when the headphones are pulled out, and says when it is done. All of it belongs to the main thread.
 */
internal class SoundFocus(
    private val context: Context,
    /** The argument is true when the other sound says when it is over. */
    private val onSilence: (forAMoment: Boolean) -> Unit,
    private val onAgain: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val manager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var request: AudioFocusRequest? = null
    private var listening = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        // The short sound of a notification does not end anything.
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> main.post { onSilence(false) }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> main.post { onSilence(true) }
            AudioManager.AUDIOFOCUS_GAIN -> main.post { onAgain() }
        }
    }

    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) main.post { onSilence(false) }
        }
    }

    /** False while something sounds that must not be talked over, such as a call. */
    fun take(): Boolean {
        val audio = manager ?: return true
        if (request != null) return true
        val wanted = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttributes())
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        val outcome = runCatching { audio.requestAudioFocus(wanted) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (outcome != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = wanted
        return true
    }

    fun giveBack() {
        val held = request ?: return
        request = null
        runCatching { manager?.abandonAudioFocusRequest(held) }
    }

    fun watchHeadphones() {
        if (listening) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        ContextCompat.registerReceiver(context, unplugged, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        listening = true
    }

    fun forgetHeadphones() {
        if (!listening) return
        listening = false
        runCatching { context.unregisterReceiver(unplugged) }
    }
}
