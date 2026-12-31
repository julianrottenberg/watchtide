package nod.client.ui

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nod.client.R
import nod.client.data.VoiceFile
import nod.client.logic.Wav
import nod.client.model.Artifact
import nod.client.notify.Audible
import nod.client.notify.ReadingService
import nod.client.ui.components.BarIcon

/** Hands a player the sound without ever writing it down in the clear. */
private class SoundSource(private val sound: VoiceFile) : MediaDataSource() {
    private val length = sound.length
    override fun getSize(): Long = length
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        try {
            sound.read(position, buffer, offset, size)
        } catch (_: IOException) {
            -1
        }

    override fun close() = Unit
}

/**
 * Plays the sound files of chats, one at a time. A file is fetched on the first tap, lies encrypted on the
 * phone while it is needed and is deleted afterwards. All of it belongs to the main thread.
 */
class SoundPlayer internal constructor(private val nod: NodController, private val context: Context) : Audible {
    /** The file that plays or waits in the middle. */
    var on by mutableStateOf<String?>(null)
        private set

    /** The file that is on its way from Nod. */
    var loading by mutableStateOf<String?>(null)
        private set

    /** The file that could not be played, and why. */
    var failed by mutableStateOf<Pair<String, String>?>(null)
        private set

    override var paused by mutableStateOf(false)
        private set

    /** Where the sound is, as of the last [tick]. */
    override var spot by mutableIntStateOf(0)
        private set
    override var length by mutableIntStateOf(0)
        private set

    private var player: MediaPlayer? = null
    private var file: VoiceFile? = null
    private var fetching: Job? = null

    /** The page with the recording, which has its controls. Every other page shows the bar. */
    var home by mutableStateOf<Route?>(null)
        private set

    /** A voice that is only tried out. It ends with its page. */
    private var sample = false

    /** A jump that is not done yet. Until then the player may still name the old place. */
    private var jumping: Int? = null
    private var interrupted = false
    private var interruptedAt = 0L

    /** Where each file was left, for as long as the app lives. */
    private val places = HashMap<String, Int>()
    private val focus = SoundFocus(context, onSilence = { pause(forAMoment = it) }, onAgain = ::afterInterruption)

    override val name: Int get() = R.string.audio_player
    override val going: Boolean get() = on != null
    override val waiting: Boolean get() = false
    override val rate: Float get() = nod.settings?.aloudSpeed?.rate ?: 1f
    override fun millis(characters: Int): Long = characters.toLong()
    override fun placeAt(millis: Long): Int = millis.toInt()

    /** Where [id] goes on when it is played. */
    fun placeOf(id: String): Int = if (on == id) spot else places[id] ?: 0

    fun toggle(artifact: Artifact) {
        when {
            on == artifact.id -> if (paused) resume() else pause()
            loading != artifact.id -> fetch(artifact)
        }
    }

    private fun fetch(artifact: Artifact) = fetch(artifact.id) { nod.library.downloadSound(artifact, it) }

    /** Lets one of Nod's own voices say a sentence, or ends that. */
    fun tryVoice(voice: String?) {
        val key = voiceKey(voice)
        if (on == key || loading == key) stop() else fetch(key, isSample = true) { nod.library.downloadVoiceSample(voice, it) }
    }

    fun voiceKey(voice: String?): String = "voice:" + voice.orEmpty()

    private fun fetch(id: String, isSample: Boolean = false, download: suspend (VoiceFile) -> Result<Unit>) {
        stop()
        nod.stopReading()
        failed = null
        loading = id
        home = nod.route
        sample = isSample
        fetching = nod.viewModelScope.launch {
            val sound = VoiceFile(File(File(context.cacheDir, "voice"), "play-${UUID.randomUUID()}"))
            // Set where it is made: after a cancellation nothing comes back from there, and it must be given up.
            var opened: MediaPlayer? = null
            var taken = false
            try {
                val problem = download(sound).exceptionOrNull()
                if (problem == null) withContext(Dispatchers.IO) { opened = open(sound) }
                loading = null
                val ready = opened
                if (ready == null) {
                    failed = id to (problem?.message ?: nod.text(R.string.audio_failed))
                } else {
                    taken = true
                    begin(id, sound, ready)
                }
            } finally {
                if (!taken) {
                    opened?.release()
                    sound.delete()
                }
            }
        }
    }

    private fun open(sound: VoiceFile): MediaPlayer? {
        val next = MediaPlayer()
        return try {
            next.setAudioAttributes(speechAttributes())
            next.setDataSource(SoundSource(sound))
            next.prepare()
            next
        } catch (_: Exception) {
            next.release()
            null
        }
    }

    private fun begin(id: String, sound: VoiceFile, ready: MediaPlayer) {
        player = ready
        file = sound
        on = id
        length = ready.duration.coerceAtLeast(0)
        val from = places[id]?.takeIf { it < length } ?: 0
        ready.setOnSeekCompleteListener { if (player === ready) jumping = null }
        if (from > 0) seek(ready, from)
        spot = from
        ready.setOnCompletionListener {
            if (player === ready) {
                places.remove(id)
                stop(keepPlace = false)
            }
        }
        paused = true
        resume()
    }

    /** Goes on where it fell silent. */
    override fun resume() {
        val current = player ?: return
        if (!paused) return
        interrupted = false
        // What was read aloud meanwhile ends, and the microphone does not hear this.
        nod.stopReading()
        nod.voice.makeRoomForSound()
        focus.giveBack()
        if (!focus.take()) {
            nod.notice = nod.text(R.string.audio_failed)
            return follow()
        }
        focus.watchHeadphones()
        paused = false
        runCatching { current.start() }
        rateChanged()
        follow()
    }

    override fun pause(forAMoment: Boolean) {
        // A file that is still on its way must not start later, over something else or in the dark.
        if (!forAMoment) stopFetching()
        val current = player ?: return
        if (paused) {
            if (!forAMoment) {
                interrupted = false
                focus.giveBack()
            }
            return
        }
        runCatching { current.pause() }
        tick()
        paused = true
        interrupted = forAMoment
        interruptedAt = SystemClock.elapsedRealtime()
        if (!forAMoment) focus.giveBack()
        focus.forgetHeadphones()
        follow()
    }

    private fun afterInterruption() {
        if (!interrupted) return
        if (SystemClock.elapsedRealtime() - interruptedAt >= ReadingService.LONGEST_PAUSE_MS) stop() else resume()
    }

    override fun stop() = stop(keepPlace = !sample)

    /** Another page. What plays goes on there, but nothing begins to sound that was asked for on the page before. */
    internal fun pageChanged() {
        if (sample) stop() else stopFetching()
    }

    /** Another voice was chosen, so the old one falls silent. */
    fun stopSample() {
        if (sample) stop()
    }

    internal fun appLeft() {
        if (sample) stop() else if (nod.settings?.aloudGoesOn == false) pause()
    }

    internal fun needsBarOn(route: Route): Boolean {
        val from = home
        val shown = from == route || (from is Route.Chat && route is Route.Chat && from.botId == route.botId && from.messageId == route.messageId)
        return on != null && !sample && !shown
    }

    /** Back to the recording. */
    fun show() {
        home?.let(nod::open)
    }

    /** Another server or a chat that began anew. */
    fun forget() {
        stop(keepPlace = false)
        places.clear()
        failed = null
    }

    private fun stop(keepPlace: Boolean) {
        stopFetching()
        val id = on ?: return
        tick()
        if (keepPlace) places[id] = spot
        player?.release()
        player = null
        jumping = null
        file?.delete()
        file = null
        on = null
        paused = false
        interrupted = false
        focus.giveBack()
        focus.forgetHeadphones()
        follow()
    }

    private fun stopFetching() {
        fetching?.cancel(CancellationException("another sound"))
        fetching = null
        loading = null
    }

    override fun skip(seconds: Int) = jumpNear((position() + seconds * 1000).coerceIn(0, length))

    override fun jumpNear(place: Int) {
        val current = player ?: return
        val target = place.coerceIn(0, length)
        seek(current, target)
        spot = target
        follow()
    }

    private fun seek(current: MediaPlayer, target: Int) {
        jumping = target
        runCatching { current.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST) }.onFailure { jumping = null }
    }

    fun rateChanged() {
        if (player == null) return
        tick()
        // Setting a speed starts a paused player.
        if (!paused) runCatching { player?.playbackParams = PlaybackParams().setSpeed(rate).setPitch(1f) }
        // The player on the lock screen counts on by itself, at the speed it was told.
        follow()
    }

    /** Looks where the sound is. The screen asks a few times a second. */
    fun tick() {
        if (player != null) spot = position()
    }

    private fun position(): Int = jumping ?: runCatching { player?.currentPosition }.getOrNull() ?: spot

    /** The player on the lock screen, as for an answer that is read aloud. */
    internal fun follow() = ReadingService.follow(context, this, going && !sample && nod.settings?.aloudGoesOn != false)
}

/** Keeps the place in the sound up to date while something shows it. */
@Composable
private fun SoundClock(sounds: SoundPlayer, playing: Boolean) {
    LaunchedEffect(playing) {
        while (playing) {
            sounds.tick()
            delay(TICK_MS)
        }
    }
}

/** The controls of a recording on every page but its own. */
@Composable
internal fun SoundBar(controller: NodController, modifier: Modifier = Modifier) {
    val sounds = controller.sounds
    SoundClock(sounds, !sounds.paused)
    var aim by remember { mutableLongStateOf(NOWHERE) }
    val place = if (aim != NOWHERE) aim else sounds.spot.toLong()
    val length = sounds.length.toLong()
    val label = stringResource(R.string.audio_position)
    Column(modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painter = painterResource(R.drawable.ic_volume_up),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(R.string.audio_player),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier
                    .weight(1f)
                    .clip(MaterialTheme.shapes.small)
                    .clickable(onClickLabel = stringResource(R.string.audio_show), onClick = sounds::show)
                    .padding(horizontal = 8.dp, vertical = 12.dp),
            )
            SpeedButton(controller)
            if (sounds.paused) {
                BarIcon(R.drawable.ic_play, stringResource(R.string.audio_play), sounds::resume)
            } else {
                BarIcon(R.drawable.ic_pause, stringResource(R.string.audio_pause), onClick = { sounds.pause() })
            }
            BarIcon(R.drawable.ic_stop, stringResource(R.string.audio_stop), sounds::stop)
        }
        Row(Modifier.padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Slider(
                value = if (length > 0) (place.toFloat() / length).coerceIn(0f, 1f) else 0f,
                onValueChange = { part -> aim = (part * length).toLong() },
                onValueChangeFinished = {
                    if (aim != NOWHERE) sounds.jumpNear(aim.toInt())
                    aim = NOWHERE
                },
                modifier = Modifier.weight(1f).semantics { contentDescription = label },
            )
            Text(
                text = "${Wav.clock(place)} / ${Wav.clock(length)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Plays a sound file from a chat. */
@Composable
internal fun AudioPlayer(controller: NodController, artifact: Artifact, modifier: Modifier = Modifier) {
    val sounds = controller.sounds
    val mine = sounds.on == artifact.id
    val playing = mine && !sounds.paused
    val loading = sounds.loading == artifact.id
    val length = if (mine) sounds.length.toLong() else 0L
    var aim by remember(artifact.id) { mutableLongStateOf(NOWHERE) }
    val position = if (aim != NOWHERE) aim else sounds.placeOf(artifact.id).toLong()
    val error = sounds.failed?.takeIf { it.first == artifact.id }?.second

    SoundClock(sounds, playing)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val label = stringResource(if (playing) R.string.audio_pause else R.string.audio_play)
            FilledIconButton(
                onClick = { sounds.toggle(artifact) },
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.size(48.dp).semantics { contentDescription = label },
            ) {
                if (loading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play), contentDescription = null)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val seekLabel = stringResource(R.string.audio_position)
                Slider(
                    value = if (length > 0) (position.toFloat() / length).coerceIn(0f, 1f) else 0f,
                    onValueChange = { part -> aim = (part * length).toLong() },
                    onValueChangeFinished = {
                        if (aim != NOWHERE) sounds.jumpNear(aim.toInt())
                        aim = NOWHERE
                    },
                    enabled = length > 0,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = seekLabel },
                )
                Text(
                    text = error ?: if (length > 0) "${Wav.clock(position)} / ${Wav.clock(length)}" else fileLine(artifact),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
            SpeedButton(controller)
        }
    }
}

private const val NOWHERE = -1L
private const val TICK_MS = 100L
