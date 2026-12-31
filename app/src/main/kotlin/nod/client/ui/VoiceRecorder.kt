package nod.client.ui

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import nod.client.data.Recording
import nod.client.data.VoiceFile
import nod.client.logic.Wav
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Writes the microphone to a file until it is told to stop. A paused recording can go on. */
class VoiceRecorder(private val voice: VoiceFile) {
    var millis by mutableLongStateOf(0L)
        private set
    var loudness by mutableFloatStateOf(0f)
        private set
    var running by mutableStateOf(false)
        private set
    /** The longest message Nod takes. */
    val full: Boolean get() = written >= Wav.MAX_DATA_BYTES
    private val wanted = AtomicBoolean(false)

    @Volatile
    private var written = 0L
    private var worker: Thread? = null

    /** The screen has asked for the microphone before. Without it, this returns false. */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        // After a pause the last words are still being written.
        worker?.join(3_000)
        if (worker?.isAlive == true || written >= Wav.MAX_DATA_BYTES) return false
        val least = AudioRecord.getMinBufferSize(Wav.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (least <= 0) return false
        val input = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                Wav.RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(least * 2, Wav.RATE),
            )
        } catch (_: RuntimeException) {
            return false
        }
        if (input.state != AudioRecord.STATE_INITIALIZED) {
            input.release()
            return false
        }
        wanted.set(true)
        running = true
        worker = thread(name = "voice") { write(input) }
        return true
    }

    private fun write(input: AudioRecord) {
        try {
            (if (written == 0L) voice.create() else voice.append(written)).use { out ->
                val buffer = ByteArray(Wav.RATE / 10 * 2)
                input.startRecording()
                while (wanted.get() && written < Wav.MAX_DATA_BYTES) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), Wav.MAX_DATA_BYTES - written).toInt())
                    if (count <= 0) break
                    out.write(buffer, 0, count)
                    written += count
                    millis = Wav.millisOf(written)
                    loudness = Wav.peak(buffer, count)
                }
            }
        } catch (_: Exception) {
            // The microphone went away or the storage is full. What was said until then stays.
        } finally {
            runCatching { input.stop() }
            input.release()
            loudness = 0f
            running = false
        }
    }

    /** Ends the recording and waits until the file is complete. Not for the main thread. */
    fun finish(): Recording? {
        wanted.set(false)
        worker?.join(3_000)
        val complete = Recording(voice, minOf(written, voice.length) / 2 * 2)
        return if (complete.millis >= SHORTEST_MS) complete else null.also { voice.delete() }
    }

    /** The app left the screen. What was said so far can still be sent. */
    fun pause() = wanted.set(false)

    private companion object {
        /** Anything shorter was a slip of the finger. */
        const val SHORTEST_MS = 600L
    }
}
