package nod.client.ui

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nod.client.R
import nod.client.logic.ConnectionState
import nod.client.model.NodPreferences
import nod.client.model.SpeechInfo
import nod.client.ui.components.Panel
import nod.client.ui.components.QuietButton
import nod.client.ui.components.SectionLabel
import org.json.JSONObject

private val speechWays = listOf(
    "auto" to R.string.nod_speech_auto,
    "voice" to R.string.nod_speech_voice,
    "always" to R.string.nod_speech_always,
    "never" to R.string.nod_speech_never,
)

/** How Nod itself behaves: when it stays quiet, whether it works unasked and when it speaks. */
@Composable
internal fun NodPreferencesScreen(controller: NodController) {
    val behaviour = controller.setup.behaviour
    val connected = controller.connectionState is ConnectionState.Connected
    LaunchedEffect(connected) {
        behaviour.desk.load()
        if (connected) behaviour.loadSpeech()
    }
    SetupFrame(controller, stringResource(R.string.nod_behaviour_title)) { padding ->
        DeskBody(behaviour.desk, Modifier.padding(padding)) { preferences ->
            SetupColumn(PaddingValues()) {
                Behaviour(controller, behaviour, preferences)
                SectionLabel(stringResource(R.string.nod_more))
                Panel(padding = PaddingValues(vertical = 6.dp)) {
                    SettingRow(R.drawable.ic_model, stringResource(R.string.models_title), stringResource(R.string.models_row)) {
                        controller.open(Route.Setup(SetupPage.MODELS))
                    }
                    SettingRow(R.drawable.ic_memory, stringResource(R.string.memory_title), stringResource(R.string.memory_row)) {
                        controller.open(Route.Setup(SetupPage.MEMORY))
                    }
                }
            }
        }
    }
}

@Composable
private fun Behaviour(controller: NodController, behaviour: NodBehaviour, preferences: NodPreferences) {
    fun set(field: String, value: Any) = behaviour.change(JSONObject().put(field, value))
    Panel(padding = PaddingValues(vertical = 6.dp)) {
        SwitchRow(
            R.drawable.ic_clock,
            stringResource(R.string.nod_proactive),
            stringResource(R.string.nod_proactive_text),
            !preferences.proactivePaused,
        ) { on -> set("proactivePaused", !on) }
    }
    Panel(padding = PaddingValues(vertical = 6.dp)) {
        SwitchRow(
            R.drawable.ic_bell,
            stringResource(R.string.nod_quiet),
            stringResource(R.string.nod_quiet_text),
            preferences.quietHoursEnabled,
        ) { on -> set("quietHoursEnabled", on) }
    }
    if (preferences.quietHoursEnabled) {
        QuietTime(preferences.quietStart, R.string.nod_quiet_from) { set("quietStart", it) }
        QuietTime(preferences.quietEnd, R.string.nod_quiet_until) { set("quietEnd", it) }
    }
    ZoneRow(
        value = preferences.timeZone ?: stringResource(R.string.nod_zone_unset),
        enabled = true,
        onClear = { set("timeZone", JSONObject.NULL) },
    ) { set("timeZone", it) }
    SectionLabel(stringResource(R.string.nod_speech))
    Text(
        text = stringResource(R.string.nod_speech_text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Panel(Modifier.selectableGroup(), padding = PaddingValues(vertical = 6.dp)) {
        for ((wire, label) in speechWays) {
            ChoiceRow(stringResource(label), "", preferences.speechReply == wire) { set("speechReply", wire) }
        }
    }
    behaviour.speech?.let { NodsVoice(controller, it, preferences.speechVoice) { id -> set("speechVoice", id ?: JSONObject.NULL) } }
}

/** The voice of the voice messages Nod sends by itself. It comes from the services set up on the server. */
@Composable
private fun NodsVoice(controller: NodController, speech: SpeechInfo, chosen: String?, onChoose: (String?) -> Unit) {
    if (speech.voices.isEmpty()) {
        if (speech.voicesError == null) {
            Text(
                text = stringResource(R.string.nod_voice_none),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Problem(speech.voicesError)
        }
        RefreshVoices(controller.setup.behaviour)
        return
    }
    var open by remember { mutableStateOf(false) }
    val automatic = stringResource(R.string.aloud_automatic)
    val now = speech.voices.firstOrNull { it.id == chosen }
    Panel(padding = PaddingValues(vertical = 6.dp)) {
        SettingRow(R.drawable.ic_mic, stringResource(R.string.nod_voice), now?.let { "${it.name}, ${it.service}" } ?: automatic) { open = true }
        FlowRow(Modifier.padding(horizontal = 8.dp)) {
            TryVoice(controller.sounds, now?.id)
            RefreshVoices(controller.setup.behaviour)
        }
        val spoken = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        controller.sounds.failed?.takeIf { it.first == controller.sounds.voiceKey(now?.id) }?.let { (_, why) -> Problem(why, spoken) }
        speech.voicesError?.let { Problem(it, spoken) }
    }
    if (open) {
        val usual = speech.voices.firstOrNull { it.id == speech.defaultVoice }?.let { "${it.name}, ${it.service}" }.orEmpty()
        ChoiceDialog(
            title = stringResource(R.string.nod_voice),
            choices = listOf(Choice("", automatic, usual)) +
                speech.voices.map { Choice(it.id, "${it.name}, ${it.service}", it.description) },
            chosen = now?.id.orEmpty(),
            onChoose = {
                controller.sounds.stopSample()
                onChoose(it.ifEmpty { null })
            },
            onClose = { open = false },
        )
    }
}

@Composable
private fun Problem(why: String, modifier: Modifier = Modifier) {
    Text(
        text = why,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** Nod's service makes the sentence now, so it happens only on a tap. */
@Composable
private fun TryVoice(sounds: SoundPlayer, voice: String?) {
    val key = sounds.voiceKey(voice)
    val label = when (key) {
        sounds.loading -> R.string.nod_voice_loading
        sounds.on -> R.string.nod_voice_stop
        else -> R.string.nod_voice_try
    }
    QuietButton(stringResource(label), onClick = { sounds.tryVoice(voice) })
}

@Composable
private fun RefreshVoices(behaviour: NodBehaviour) {
    QuietButton(stringResource(R.string.nod_voice_refresh), onClick = behaviour::refreshVoices, enabled = !behaviour.voicesBusy)
}

/** [value] is "22:00", as Nod keeps it. */
@Composable
private fun QuietTime(value: String, label: Int, onPick: (String) -> Unit) {
    val (hour, minute) = value.split(':').map { it.toInt() }
    TimeRow(hour, minute, enabled = true, label = stringResource(label)) { h, m -> onPick("%02d:%02d".format(java.util.Locale.ROOT, h, m)) }
}
