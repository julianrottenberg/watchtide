package nod.client.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.text.NumberFormat
import kotlinx.coroutines.delay
import nod.client.R
import nod.client.data.ReadingPlaces
import nod.client.data.ReadingSpeed
import nod.client.logic.PlacedPart
import nod.client.logic.SpokenLanguage
import nod.client.logic.SpokenText
import nod.client.logic.Wav
import nod.client.notify.Audible
import nod.client.notify.ReadingService
import nod.client.ui.components.BarIcon

/** A speech service on this phone. [name] is its package. */
data class SpeechService(val name: String, val label: String)

/** What the phone can read with. Only voices that work without the network are in it. */
internal data class SpeechCatalog(val engines: List<SpeechService>, val voices: Map<SpokenLanguage, List<Voice>>)

/** What the owner chose on the settings page. */
data class SpeechChoice(val voices: Map<SpokenLanguage, String> = emptyMap(), val rate: Float = 1f)

data class Reading(val messageId: String, val chatKey: String, val speaker: String)

/** [part] of a sound that lasts [seconds] at normal speed. */
data class Heard(val part: Float, val seconds: Float)

/** The phone's speech service behind a small door, so tests can hold it open. */
internal interface SpeechEngine {
    interface Listener {
        fun onInit(ok: Boolean)
        fun onDone(utteranceId: String)

        /** [notice] is the reason in a string resource, or 0. */
        fun onError(utteranceId: String, notice: Int = 0)

        /** The sound of this part begins. */
        fun onStart(utteranceId: String) = Unit

        /** The engine has come to this character of the part. Not every engine says so. */
        fun onRange(utteranceId: String, start: Int) = Unit
    }

    /** It makes a sound of its own, on the internet or in the app: that needs no voice of the phone, and it can change speed while it plays. */
    val ownSound: Boolean get() = false

    /** The longest text for one part. */
    val maxText: Int get() = TextToSpeech.getMaxSpeechInputLength()

    /** The longest first part: the shorter it is, the sooner something is heard. */
    val firstText: Int get() = maxText

    /** The sound of this text is here or on its way, so reading it again costs nothing. */
    fun holds(text: String): Boolean = false

    /** The part that is handed over next is heard from this character on. */
    fun begin(letter: Int) = Unit

    /** How far the part that is heard has come. Null when the engine cannot tell. */
    fun heard(): Heard? = null

    fun setLanguage(language: SpokenLanguage) = Unit
    fun engines(): List<SpeechService> = emptyList()
    fun setRate(rate: Float) = Unit
    fun voices(): Set<Voice>
    fun defaultVoice(): Voice?
    fun setVoice(voice: Voice): Int
    fun speak(text: String, queueMode: Int, utteranceId: String): Int
    fun stop()

    /** Silent for a while. What was fetched for this answer stays. */
    fun hold() = stop()
    fun shutdown()
}

/** Media, like a podcast: the volume keys and the headphones' buttons work as there. No other app may record it. */
internal fun speechAttributes(): AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
    .build()

/** Android's TextToSpeech. The app only hands text to the engine the owner chose in phone settings. */
internal class AndroidSpeechEngine(
    context: Context,
    private val listener: SpeechEngine.Listener,
    service: String = "",
) : SpeechEngine {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null

    init {
        val started = TextToSpeech.OnInitListener { status -> main.post { listener.onInit(status == TextToSpeech.SUCCESS) } }
        // Android takes the phone's own choice when that service is gone.
        val speech = TextToSpeech(context.applicationContext, started, service.ifEmpty { null })
        engine = speech
        speech.setAudioAttributes(speechAttributes())
        speech.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (utteranceId != null) listener.onStart(utteranceId)
                }

                override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                    if (utteranceId != null) listener.onRange(utteranceId, start)
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null) listener.onDone(utteranceId)
                }

                @Deprecated("Used by older engines")
                override fun onError(utteranceId: String?) {
                    if (utteranceId != null) listener.onError(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId != null) listener.onError(utteranceId)
                }

                /** Also comes after the app's own stop, whose utterances no longer count. */
                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId != null) listener.onError(utteranceId)
                }
            },
        )
    }

    override fun engines(): List<SpeechService> =
        runCatching { engine?.engines }.getOrNull().orEmpty().map { SpeechService(it.name, it.label.orEmpty().ifBlank { it.name }) }

    override fun setRate(rate: Float) {
        runCatching { engine?.setSpeechRate(rate) }
    }

    override fun voices(): Set<Voice> = runCatching { engine?.voices }.getOrNull().orEmpty()

    override fun defaultVoice(): Voice? = runCatching { engine?.defaultVoice }.getOrNull()

    override fun setVoice(voice: Voice): Int =
        runCatching { engine?.setVoice(voice) }.getOrNull() ?: TextToSpeech.ERROR

    override fun speak(text: String, queueMode: Int, utteranceId: String): Int =
        runCatching { engine?.speak(text, queueMode, Bundle(), utteranceId) }.getOrNull() ?: TextToSpeech.ERROR

    override fun stop() {
        runCatching { engine?.stop() }
    }

    override fun shutdown() {
        val old = engine
        engine = null
        if (old == null) return
        runCatching { old.stop() }
        runCatching { old.shutdown() }
    }
}

/**
 * Reads one answer at a time aloud, through the phone's speech engine, the voice in the app or the
 * online service the owner set up. It keeps audio focus only while reading, uses only local voices of the phone's engine, and
 * lets the engine go after a minute without use.
 */
internal class ReadAloud(
    private val context: Context,
    private val onNotice: (Int) -> Unit,
    private val appLanguage: () -> SpokenLanguage = { appLanguageOf(context) },
    private val engineFactory: (SpeechEngine.Listener) -> SpeechEngine = { AndroidSpeechEngine(context, it) },
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    private val choice: () -> SpeechChoice = { SpeechChoice() },
    internal val places: ReadingPlaces = ReadingPlaces(),
) : Audible {
    /** Told whenever something begins, pauses, moves or ends. */
    var changed: () -> Unit = {}

    /** Null until the speech service has said what it has. */
    var catalog by mutableStateOf<SpeechCatalog?>(null)
        private set
    private var looking = false

    var reading by mutableStateOf<Reading?>(null)
        private set

    /** The message that was read to its end last. Null when somebody or something stopped it. */
    internal var finished: String? = null
        private set

    /** The online service is still making the first words. */
    override var waiting by mutableStateOf(false)
        private set

    /** Silent, and ready to go on from the same place. */
    override var paused by mutableStateOf(false)
        private set

    /** Another sound asked for a moment of silence, such as a call. Reading goes on by itself afterwards. */
    private var interrupted = false
    private var interruptedAt = 0L

    override val going: Boolean get() = reading != null
    override val length: Int get() = spoken.length
    override val rate: Float get() = choice().rate

    internal val engineRunning: Boolean get() = engine != null

    private data class Request(val text: String, val language: SpokenLanguage, val from: Int = 0)

    private val main = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var engine: SpeechEngine? = null
    private var ready = false
    private var generation = 0
    private var session = 0
    private var pending: Request? = null

    /** All that is read, from its first word, and the parts it goes in. */
    var spoken by mutableStateOf("")
        private set
    private var parts = emptyList<PlacedPart>()

    /** The part that is being read, and how far. */
    private var at = 0
    private var letter = 0

    /** When the engine said that it is at [letter], and where and when it began this part. Null while it is silent. */
    private var letterSince: Long? = null
    private var begun: Pair<Int, Long>? = null

    /** Characters a second at normal speed. A usual voice first, then what this one was heard to do. */
    private var pace = USUAL_PACE

    /** The character of [spoken] that is heard now, as of the last [tick]. */
    override var spot by mutableIntStateOf(0)
        private set

    /** Where the owner's finger is on the timeline. */
    var aim by mutableStateOf<Int?>(null)
    private var focusRequest: AudioFocusRequest? = null
    private var noisyRegistered = false
    private var idleAt = 0L

    private val idleRunnable = Runnable { releaseIfIdle() }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        // The short sound of a notification does not end the reading.
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> onMain { pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> onMain { pause(forAMoment = true) }
            AudioManager.AUDIOFOCUS_GAIN -> onMain { afterInterruption() }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onMain { pause() }
        }
    }

    /** [from] is the character of [text] that is heard first. */
    fun start(messageId: String, chatKey: String, speaker: String, text: String, from: Int = 0) {
        if (text.isBlank()) return
        halt()
        finished = null
        cancelIdle()
        val language = SpokenLanguage.of(text) ?: appLanguage()
        val request = Request(text, language, from.coerceIn(0, text.length))
        spoken = text
        spot = request.from
        // The engine may need a second to start. The bar is there from the tap on, so leaving stops it too.
        reading = Reading(messageId, chatKey, speaker)
        if (engine == null) createEngine()
        if (ready) speak(request) else pending = request
        changed()
    }

    /** Falls silent and keeps the place. [forAMoment]: the sound that interrupts says when it is over. */
    override fun pause(forAMoment: Boolean) {
        val current = reading ?: return
        // A sample is too short to go on with, and nothing shows that it waits.
        if (current.chatKey == SAMPLE) return stop()
        if (paused) {
            // The interruption stays for good, or the owner wants silence after it, too.
            if (!forAMoment) {
                interrupted = false
                releaseFocus()
            }
            return
        }
        if (parts.isNotEmpty()) moveTo(place())
        paused = true
        interrupted = forAMoment
        interruptedAt = now()
        waiting = false
        session++
        if (ready) runCatching { engine?.hold() }
        if (!forAMoment) releaseFocus()
        unregisterNoisy()
        tick()
        keepPlace()
        changed()
    }

    /** After a long call nobody expects a voice any more. The service's own alarm can be late on a sleeping phone. */
    private fun afterInterruption() {
        if (!interrupted) return
        if (now() - interruptedAt >= ReadingService.LONGEST_PAUSE_MS) stop() else resume()
    }

    /** Goes on at the beginning of the sentence in which it fell silent. */
    override fun resume() {
        if (!paused || reading == null) return
        interrupted = false
        val request = pending
        if (request != null || parts.isEmpty()) {
            // The engine has not started yet. It speaks as soon as it is there.
            paused = false
            if (ready && request != null) {
                pending = null
                speak(request)
            }
            return changed()
        }
        val current = engine ?: return stop()
        releaseFocus()
        if (!requestFocus()) return onNotice(R.string.aloud_failed)
        paused = false
        registerNoisy()
        current.setRate(choice().rate)
        goTo(current, SpokenText.sentenceStart(spoken, place()))
        tick()
        changed()
    }

    /** About so many seconds of reading further on, or back when negative. */
    override fun skip(seconds: Int) {
        if (reading == null || parts.isEmpty()) return
        jumpNear((place() + seconds * pace * choice().rate).toInt().coerceIn(0, spoken.length))
    }

    /** The parts stay as they are, only the place in them changes. */
    private fun moveTo(place: Int) {
        at = parts.indexOfLast { it.start <= place }.coerceAtLeast(0)
        letter = (place - parts[at].start).coerceIn(0, parts[at].text.length)
        letterSince = null
        begun = null
    }

    /** So the owner can go on here later. A reading that was never heard changes nothing. */
    private fun keepPlace() {
        val current = reading ?: return
        if (current.chatKey == SAMPLE || parts.isEmpty()) return
        places.keep(current.messageId, spoken, place())
    }

    /** Asks the speech service for its voices, for the settings page. */
    fun look() {
        cancelIdle()
        if (ready) return fill()
        looking = true
        catalog = null
        if (engine == null) createEngine()
    }

    /** Another speech service was chosen. The next reading starts it. */
    fun forgetEngine() {
        destroyEngine()
        catalog = null
        pace = USUAL_PACE
    }

    /** One sentence, so the owner hears what they chose. */
    fun sample(text: String, language: SpokenLanguage) {
        halt()
        cancelIdle()
        val request = Request(text, language)
        reading = Reading("", SAMPLE, "")
        if (engine == null) createEngine()
        if (ready) speak(request) else pending = request
    }

    private fun fill() {
        looking = false
        val current = engine ?: return
        catalog = SpeechCatalog(
            engines = current.engines(),
            voices = SpokenLanguage.entries.associateWith { language -> localVoices(current, language).sortedBy { it.name } },
        )
        if (reading == null) scheduleIdle()
    }

    override fun stop() {
        if (reading == null) return
        halt()
        scheduleIdle()
    }

    fun shutdown() {
        destroyEngine()
    }

    /** Shuts the engine down once it has been unused for a minute. */
    internal fun releaseIfIdle() {
        if (reading != null || engine == null || now() < idleAt) return
        destroyEngine()
    }

    private fun createEngine() {
        val createdGeneration = ++generation
        ready = false
        val created = engineFactory(
            object : SpeechEngine.Listener {
                override fun onInit(ok: Boolean) = onMain { handleInit(createdGeneration, ok) }

                override fun onDone(utteranceId: String) = onMain { handleDone(createdGeneration, utteranceId) }

                override fun onError(utteranceId: String, notice: Int) = onMain { handleError(createdGeneration, utteranceId, notice) }

                override fun onStart(utteranceId: String) = onMain { handleStart(createdGeneration, utteranceId) }

                override fun onRange(utteranceId: String, start: Int) = onMain { handlePlace(createdGeneration, utteranceId, start) }
            },
        )
        engine = created
    }

    private fun handleInit(gen: Int, ok: Boolean) {
        if (gen != generation) return
        if (!ok) {
            // Nobody waits for a voice any more when the owner has left meanwhile.
            if (pending != null) onNotice(R.string.aloud_no_engine)
            if (looking) catalog = SpeechCatalog(emptyList(), emptyMap())
            looking = false
            destroyEngine()
            return
        }
        ready = true
        if (looking) fill()
        if (paused) return
        val request = pending ?: return
        pending = null
        speak(request)
        changed()
    }

    private fun handleDone(gen: Int, utteranceId: String) {
        val index = partOf(gen, utteranceId) ?: return
        listen(parts[index].text.length)
        begun = null
        letterSince = null
        if (index < parts.lastIndex) {
            at = index + 1
            letter = 0
            return
        }
        finished = reading?.messageId?.also { places.forget(it) }
        reading = null
        forgetPlace()
        waiting = false
        releaseFocus()
        unregisterNoisy()
        scheduleIdle()
        changed()
    }

    private fun handleError(gen: Int, utteranceId: String, notice: Int) {
        if (partOf(gen, utteranceId) == null) return
        val words = if (notice == 0) R.string.aloud_failed else notice
        // In the middle of an answer the owner can try again from there, such as after a hole in the network.
        if (place() == 0) return abort(words)
        pause()
        onNotice(words)
    }

    private fun handleStart(gen: Int, utteranceId: String) {
        val index = partOf(gen, utteranceId) ?: return
        // A sound can begin in the middle of its part.
        handlePlace(gen, utteranceId, if (index == at && engine?.ownSound == true) letter else 0)
        keepPlace()
        changed()
    }

    private fun handlePlace(gen: Int, utteranceId: String, start: Int) {
        at = partOf(gen, utteranceId) ?: return
        letter = start
        waiting = false
        letterSince = now()
        if (start == 0 || begun == null) begun = start to now() else listen(start)
    }

    /** Learns how fast this voice is, from a part that has come from its beginning to [letter]. */
    private fun listen(letter: Int) {
        val (from, since) = begun ?: return
        val seconds = (now() - since) / 1000f * choice().rate
        if (engine?.ownSound == true || letter - from < ENOUGH_TO_TELL || seconds <= 0f) return
        pace = ((letter - from) / seconds).coerceIn(SLOWEST_PACE, FASTEST_PACE)
    }

    /** Looks where the reading is. The screen asks a few times a second. */
    fun tick() {
        spot = place()
    }

    private fun place(): Int {
        val part = parts.getOrNull(at) ?: return pending?.from ?: 0
        val length = part.text.length
        val heard = engine?.takeIf { it.ownSound }?.heard()
        if (heard != null) {
            if (heard.seconds > 0f && length >= ENOUGH_TO_TELL) pace = (length / heard.seconds).coerceIn(SLOWEST_PACE, FASTEST_PACE)
            return part.start + (length * heard.part).toInt().coerceIn(0, length)
        }
        // Between two words the engine names, and with one that names none, time tells.
        val since = letterSince?.takeIf { engine?.ownSound == false }
        val further = if (since == null) 0f else (now() - since) / 1000f * choice().rate * pace
        return part.start + (letter + further.toInt()).coerceIn(0, length)
    }

    /** How long it takes from this character to the end, at the speed that is set. An estimate. */
    fun millisLeft(from: Int): Long =
        (millis((spoken.length - from).coerceAtLeast(0)) / choice().rate).toLong()

    /** How long so many characters take at normal speed. An estimate, too. */
    override fun millis(characters: Int): Long = (characters / pace * 1000).toLong()

    /** The character that is heard after so much time at normal speed. */
    override fun placeAt(millis: Long): Int = (millis / 1000f * pace).toInt().coerceIn(0, spoken.length)

    /** The owner let go of the timeline there. A sentence is easier to follow from its beginning. */
    override fun jumpNear(place: Int) {
        val here = place()
        val sentence = SpokenText.sentenceStart(spoken, place)
        val target = if (place > here && sentence <= here) SpokenText.wordStart(spoken, place) else sentence
        // Never against the direction of the finger. Inside one word there is nowhere to go.
        if (place > here && target <= here) aim = null else jump(target)
    }

    /** Goes on from this character of [spoken]. */
    fun jump(place: Int) {
        aim = null
        val current = engine ?: return
        if (!ready || reading == null || parts.isEmpty()) return
        if (paused) {
            moveTo(place)
            keepPlace()
        } else {
            goTo(current, place)
        }
        tick()
        changed()
    }

    private fun goTo(current: SpeechEngine, place: Int) {
        var index = parts.indexOfLast { it.start <= place }.coerceAtLeast(0)
        var inside = (place - parts[index].start).coerceAtLeast(0)
        if (parts[index].text.drop(inside).isBlank()) {
            if (index == parts.lastIndex) return stop()
            index++
            inside = 0
        }
        val part = parts[index]
        if (current.ownSound && current.holds(part.text)) {
            current.begin(inside)
        } else if (inside > 0) {
            // A part that is not there yet is asked for only from here on.
            val rest = part.text.substring(inside)
            val pieces = if (current.ownSound) SpokenText.partsShortFirst(rest, current.firstText, current.maxText) else listOf(rest)
            val split = listOf(PlacedPart(part.start, part.text.substring(0, inside))) + SpokenText.placed(spoken, pieces, part.start + inside)
            parts = parts.take(index) + split + parts.drop(index + 1)
            index++
            inside = 0
        }
        // The parts handed over so far no longer count, and neither does the end of the stopped one.
        session++
        waiting = current.ownSound
        say(current, index, inside)
    }

    /** Null for a part of an earlier reading. */
    private fun partOf(gen: Int, utteranceId: String): Int? {
        if (gen != generation || reading == null) return null
        return utteranceId.removePrefix("nod-read-$session-").toIntOrNull()?.takeIf { it in parts.indices }
    }

    /** The owner chose another speed. What is being read goes on from the same word. */
    fun rateChanged() {
        val current = engine ?: return
        if (!ready) return
        current.setRate(choice().rate)
        if (reading != null && !paused && !current.ownSound && parts.isNotEmpty()) goTo(current, parts[at].start + letter)
        changed()
    }

    private fun speak(request: Request) {
        val current = engine ?: return
        current.setLanguage(request.language)
        if (!current.ownSound && !chooseVoice(current, request.language)) return abort(R.string.aloud_no_voice)
        current.setRate(choice().rate)
        val pieces = if (current.ownSound) {
            SpokenText.partsShortFirst(request.text, current.firstText, current.maxText)
        } else {
            SpokenText.parts(request.text, minOf(current.maxText, LONGEST_LOCAL))
        }
        // Something that must not be talked over, such as a call.
        if (pieces.isEmpty() || !requestFocus()) return abort(R.string.aloud_failed)
        registerNoisy()
        waiting = current.ownSound
        spoken = request.text
        parts = SpokenText.placed(request.text, pieces)
        if (request.from > 0) goTo(current, request.from) else say(current, 0, 0)
        tick()
    }

    /** Hands over the parts from [first] on. */
    private fun say(current: SpeechEngine, first: Int, inside: Int) {
        at = first
        letter = inside
        letterSince = null
        begun = null
        for (index in first..parts.lastIndex) {
            val utteranceId = "nod-read-$session-$index"
            val mode = if (index == first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val outcome = runCatching { current.speak(parts[index].text, mode, utteranceId) }.getOrDefault(TextToSpeech.ERROR)
            if (outcome != TextToSpeech.SUCCESS) return abort(R.string.aloud_failed)
        }
    }

    private fun localVoices(current: SpeechEngine, language: SpokenLanguage): List<Voice> {
        val default = runCatching { current.defaultVoice() }.getOrNull()
        val all = runCatching { current.voices() }.getOrDefault(emptySet()) + listOfNotNull(default)
        return all.filter { voice ->
            voice.locale.language.equals(language.tag, ignoreCase = true) &&
                !voice.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty()
        }.distinct()
    }

    private fun chooseVoice(current: SpeechEngine, language: SpokenLanguage): Boolean {
        val default = runCatching { current.defaultVoice() }.getOrNull()
        val chosen = choice().voices[language]
        val local = localVoices(current, language)
        if (local.isEmpty()) return false
        // The owner's own choice first, then a voice of their country, then the common one, then the best.
        val region = context.resources.configuration.locales[0].country
        val ordered = local.sortedWith(
            compareBy(
                { it.name != chosen },
                { it != default },
                { it.locale.country != region },
                { it.locale.country != language.region },
                { -it.quality },
                { it.name },
            ),
        )
        return ordered.any { voice ->
            runCatching { current.setVoice(voice) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS
        }
    }

    private fun abort(notice: Int) {
        halt()
        onNotice(notice)
        scheduleIdle()
    }

    private fun halt() {
        keepPlace()
        paused = false
        interrupted = false
        session++
        pending = null
        forgetPlace()
        waiting = false
        if (ready) runCatching { engine?.stop() }
        reading = null
        releaseFocus()
        unregisterNoisy()
        changed()
    }

    private fun forgetPlace() {
        parts = emptyList()
        spoken = ""
        spot = 0
        aim = null
        letterSince = null
        begun = null
    }

    private fun destroyEngine() {
        cancelIdle()
        keepPlace()
        paused = false
        interrupted = false
        generation++
        session++
        ready = false
        pending = null
        forgetPlace()
        waiting = false
        reading = null
        releaseFocus()
        unregisterNoisy()
        val old = engine
        engine = null
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.shutdown() }
        }
        changed()
    }

    private fun scheduleIdle() {
        if (engine == null) return
        idleAt = now() + IDLE_MS
        main.removeCallbacks(idleRunnable)
        main.postDelayed(idleRunnable, IDLE_MS)
    }

    private fun cancelIdle() {
        main.removeCallbacks(idleRunnable)
    }

    private fun requestFocus(): Boolean {
        val manager = audioManager ?: return true
        if (focusRequest != null) return true
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttributes())
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        val outcome = runCatching { manager.requestAudioFocus(request) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (outcome != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        focusRequest = request
        return true
    }

    private fun releaseFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager?.abandonAudioFocusRequest(request) }
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        ContextCompat.registerReceiver(context, noisyReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        noisyRegistered = true
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        noisyRegistered = false
        runCatching { context.unregisterReceiver(noisyReceiver) }
    }

    private fun onMain(block: () -> Unit) {
        main.post(block)
    }

    internal companion object {
        const val SAMPLE = "sample"
        private const val IDLE_MS = 60_000L
        private const val USUAL_PACE = 14f
        private const val SLOWEST_PACE = 5f
        private const val FASTEST_PACE = 40f

        /** After this many characters the pauses no longer weigh much. */
        private const val ENOUGH_TO_TELL = 40

        /** Short parts, so another speed goes on near the same word even with an engine that never says where it is. */
        private const val LONGEST_LOCAL = 600

        private fun appLanguageOf(context: Context): SpokenLanguage {
            val code = context.resources.configuration.locales[0].language
            return if (code.equals("de", ignoreCase = true)) SpokenLanguage.GERMAN else SpokenLanguage.ENGLISH
        }
    }
}

/** The small bar above the composer and the tabs that names the speaker, pauses the reading and ends it. */
@Composable
internal fun ReadingBar(controller: NodController, reading: Reading, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 6.dp)) {
        ReadingLine(controller, reading)
        ReadingTimeline(controller.reader, Modifier.padding(end = 10.dp))
    }
}

/** Keeps the place in the text up to date while something shows it. */
@Composable
internal fun ReadingClock(reader: ReadAloud) {
    LaunchedEffect(reader) {
        while (true) {
            reader.tick()
            delay(TICK_MS)
        }
    }
}

private const val TICK_MS = 250L

/** Shows how far the reading is and how long it still takes. Dragging goes to another place. */
@Composable
private fun ReadingTimeline(reader: ReadAloud, modifier: Modifier = Modifier) {
    ReadingClock(reader)
    val length = reader.spoken.length
    val place = reader.aim ?: reader.spot
    val left = stringResource(R.string.aloud_left, Wav.clock(reader.millisLeft(place)))
    val label = stringResource(R.string.aloud_place)
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Slider(
            value = if (length > 0) (place.toFloat() / length).coerceIn(0f, 1f) else 0f,
            onValueChange = { reader.aim = (it * length).toInt() },
            onValueChangeFinished = { reader.aim?.let(reader::jumpNear) },
            modifier = Modifier.weight(1f).semantics {
                contentDescription = label
                stateDescription = left
            },
        )
        Text(left, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ReadingLine(controller: NodController, reading: Reading) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (controller.reader.waiting) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_volume_up),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = stringResource(if (controller.reader.paused) R.string.aloud_paused else R.string.aloud_from, reading.speaker),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clip(MaterialTheme.shapes.small)
                .clickable(onClickLabel = stringResource(R.string.aloud_show), onClick = controller::showReading)
                .padding(horizontal = 8.dp, vertical = 12.dp),
        )
        SpeedButton(controller)
        if (controller.reader.paused) {
            BarIcon(R.drawable.ic_play, stringResource(R.string.aloud_go_on), controller.reader::resume)
        } else {
            BarIcon(R.drawable.ic_pause, stringResource(R.string.aloud_pause), onClick = { controller.reader.pause() })
        }
        BarIcon(R.drawable.ic_stop, stringResource(R.string.aloud_stop), controller::stopReading)
    }
}

/** Shows the speed and changes it, for answers read aloud and for sound files alike. */
@Composable
internal fun SpeedButton(controller: NodController, modifier: Modifier = Modifier) {
    val speed = controller.settings?.aloudSpeed ?: return
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.aloud_speed_now, speedText(speed))
    Box(modifier) {
        TextButton(
            onClick = { open = true },
            contentPadding = PaddingValues(horizontal = 6.dp),
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = label },
        ) { Text(speedText(speed), style = MaterialTheme.typography.labelLarge) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (choice in ReadingSpeed.entries) {
                DropdownMenuItem(
                    text = { Text(speedText(choice)) },
                    trailingIcon = { if (choice == speed) Icon(painterResource(R.drawable.ic_check), contentDescription = null) },
                    onClick = {
                        open = false
                        controller.setSpeed(choice)
                    },
                    modifier = Modifier.semantics { selected = choice == speed },
                )
            }
        }
    }
}

/** "1.2×", with the comma of the phone's language. */
@Composable
internal fun speedText(speed: ReadingSpeed): String =
    NumberFormat.getInstance(LocalConfiguration.current.locales[0]).apply { maximumFractionDigits = 1 }.format(speed.rate.toDouble()) + "×"
