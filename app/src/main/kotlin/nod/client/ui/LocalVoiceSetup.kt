package nod.client.ui

import android.content.Context
import android.net.ConnectivityManager
import android.os.storage.StorageManager
import android.text.format.Formatter
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nod.client.R
import nod.client.logic.SpeechException
import nod.client.logic.SpeechProblem
import nod.client.logic.SpokenLanguage
import nod.client.net.PackDownload
import nod.client.net.PackException
import nod.client.net.SpeechCall
import nod.client.voice.LocalVoice
import nod.client.voice.VoicePack

/** Loads, keeps and deletes the files of the voice in the app. */
internal class LocalVoiceSetup(private val nod: NodController, private val context: Context) {
    /** For tests: what answers instead of the internet. */
    internal var download = PackDownload(VoicePack.HOST)

    /** Null until somebody looked. */
    var installed by mutableStateOf<Boolean?>(null)
        private set
    var loading by mutableStateOf(false)
        private set

    /** Bytes that are here, also while nothing is loading. */
    var done by mutableLongStateOf(0L)
        private set

    private val directory: File get() = VoicePack.directory(context)
    private var job: Job? = null

    /** One that was paused may still wait for the network, and two must not write the same file. */
    private val files = Mutex()

    /** The network that is in use costs by the megabyte, as far as the phone knows. */
    val metered: Boolean get() = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true

    fun size(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    fun look() {
        if (loading) return
        nod.viewModelScope.launch {
            val (whole, here) = withContext(Dispatchers.IO) { VoicePack.isComplete(directory) to present() }
            installed = whole
            done = here
        }
    }

    private fun present(): Long = VoicePack.files.sumOf { file ->
        File(directory, file.name).length().takeIf { it > 0 } ?: File(directory, file.name + ".part").length()
    }

    fun load() {
        if (loading) return
        loading = true
        job = nod.viewModelScope.launch {
            val problem = files.withLock { withContext(Dispatchers.IO) { runCatching { fetchAll { !isActive } }.exceptionOrNull() } }
            loading = false
            installed = withContext(Dispatchers.IO) { VoicePack.isComplete(directory) }
            when (problem) {
                null -> Unit
                is NoSpace -> nod.notice = nod.text(R.string.local_no_space)
                is PackException -> nod.notice = nod.text(R.string.local_load_wrong)
                else -> nod.notice = nod.text(R.string.local_load_failed)
            }
        }
    }

    private class NoSpace : Exception()

    private fun fetchAll(stopped: () -> Boolean) {
        directory.mkdirs()
        val storage = context.getSystemService(StorageManager::class.java)
        val free = runCatching { storage.getAllocatableBytes(storage.getUuidForPath(directory)) }.getOrNull()
        if (free != null && free < VoicePack.size - present() + SPARE) throw NoSpace()
        var behind = 0L
        for (file in VoicePack.files) {
            download.fetch(VoicePack.url(file), file, directory, stopped) { done = behind + it }
            behind += file.size
        }
    }

    /** What is here stays, and loading goes on from there. */
    fun pause() {
        job?.cancel()
        loading = false
    }

    fun delete() {
        pause()
        nod.reader.forgetEngine()
        installed = false
        done = 0L
        nod.viewModelScope.launch {
            files.withLock { withContext(Dispatchers.IO) { directory.deleteRecursively() } }
            look()
        }
    }

    /** One thread makes the sound, and it is the only one that touches the voice. */
    fun engine(listener: SpeechEngine.Listener, speaker: () -> Int): SpeechEngine {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "voice") }
        val source = LocalSource(directory, speaker) { worker.shutdown() }
        return SoundSpeech(listener, source) { work ->
            try {
                worker.execute(work)
            } catch (_: RejectedExecutionException) {
                // The engine is gone already, and with it whoever waited.
            }
        }
    }

    private companion object {
        /** Android gets slow when nothing is left at all. */
        const val SPARE = 200L * 1024 * 1024
    }
}

/** The voice in the app as a source of sound. The networks are read when they are first needed. */
internal class LocalSource(private val directory: File, private val speaker: () -> Int, private val onClosed: () -> Unit) : SpeechSource {
    private var voice: LocalVoice? = null

    override val maxText: Int get() = LONGEST
    override val firstText: Int get() = FIRST

    override fun warmUp() {
        runCatching { opened() }
    }

    private fun opened(): LocalVoice {
        voice?.let { return it }
        if (!VoicePack.isComplete(directory)) throw SpeechException(SpeechProblem.SETUP)
        return LocalVoice(directory).also { voice = it }
    }

    override fun maker(): (String, SpokenLanguage, SpeechCall) -> ByteArray {
        val who = speaker()
        return { text, language, call ->
            opened().speak(text, language, who) { call.cancelled } ?: throw SpeechException(SpeechProblem.SOUND)
        }
    }

    override fun close() {
        voice?.close()
        voice = null
        onClosed()
    }

    override fun notice(problem: SpeechProblem): Int = if (problem == SpeechProblem.SETUP) R.string.local_missing else R.string.local_failed

    private companion object {
        /** Longer parts lose words. */
        const val LONGEST = 300
        const val FIRST = 120
    }
}
