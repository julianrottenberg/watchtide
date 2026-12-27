package nod.client.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.unit.dp
import nod.client.R
import nod.client.data.AppSettings
import nod.client.logic.SpokenLanguage
import nod.client.ui.components.MainButton
import nod.client.ui.components.Panel
import nod.client.ui.components.QuietButton
import nod.client.ui.components.SectionLabel
import nod.client.voice.LocalVoice
import nod.client.voice.VoicePack

/** The voice that is loaded once and then reads on the phone itself. */
@Composable
internal fun LocalVoiceSection(controller: NodController, settings: AppSettings) {
    val setup = controller.localVoice
    LaunchedEffect(Unit) { setup.look() }
    Note(stringResource(R.string.local_private))
    val all = setup.size(VoicePack.size)
    when (setup.installed) {
        null -> Unit
        true -> Chosen(controller, settings, all)
        false -> Panel {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.local_offer, all), style = MaterialTheme.typography.bodyMedium)
                if (setup.loading) {
                    LinearProgressIndicator(progress = { setup.done.toFloat() / VoicePack.size }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.local_loading, setup.size(setup.done), all), style = MaterialTheme.typography.bodySmall)
                    QuietButton(stringResource(R.string.local_stop), onClick = setup::pause, flush = true)
                } else {
                    if (remember { setup.metered }) {
                        Text(stringResource(R.string.local_metered), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    MainButton(
                        text = if (setup.done > 0) stringResource(R.string.local_resume) else stringResource(R.string.local_load, all),
                        onClick = setup::load,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
    Origin()
}

/** Which voice this is, who made it, and where the files come from. Shown before the loading and after it. */
@Composable
private fun Origin() {
    val ask = LocalLinkAsker.current
    SectionLabel(stringResource(R.string.local_origin))
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Fact(R.string.local_origin_model, stringResource(R.string.local_origin_model_text, VoicePack.NAME, VoicePack.MAKER, VoicePack.LICENCE))
            Fact(R.string.local_origin_files, stringResource(R.string.local_origin_files_text, VoicePack.HOST))
            Fact(R.string.local_origin_check, stringResource(R.string.local_origin_check_text))
            Column {
                QuietButton(stringResource(R.string.local_origin_maker_page), onClick = { ask(VoicePack.MAKER_PAGE) }, flush = true)
                QuietButton(stringResource(R.string.local_origin_files_page), onClick = { ask(VoicePack.FILES_PAGE) }, flush = true)
            }
        }
    }
}

@Composable
private fun Fact(@StringRes title: Int, text: String) = Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Chosen(controller: NodController, settings: AppSettings, size: String) {
    var open by remember { mutableStateOf(false) }
    val names = List(LocalVoice.SPEAKERS) { number ->
        if (number < LocalVoice.WOMEN) {
            stringResource(R.string.local_woman, number + 1)
        } else {
            stringResource(R.string.local_man, number + 1 - LocalVoice.WOMEN)
        }
    }
    val german = controller.speaksGerman
    val sample = stringResource(if (german) R.string.aloud_sample_german else R.string.aloud_sample_english)
    val hear = { controller.reader.sample(sample, if (german) SpokenLanguage.GERMAN else SpokenLanguage.ENGLISH) }
    SectionLabel(stringResource(R.string.online_setup))
    Panel(padding = PaddingValues(vertical = 6.dp)) {
        SettingRow(R.drawable.ic_volume_up, stringResource(R.string.local_voice), names.getOrElse(settings.aloudLocalVoice) { names.first() }) { open = true }
    }
    MainButton(stringResource(R.string.online_try), onClick = hear, busy = controller.reader.waiting, modifier = Modifier.fillMaxWidth())
    QuietButton(stringResource(R.string.local_delete, size), onClick = controller.localVoice::delete, color = MaterialTheme.colorScheme.error)
    if (open) {
        ChoiceDialog(
            title = stringResource(R.string.local_voice),
            choices = names.mapIndexed { number, name -> Choice("$number", name, "") },
            chosen = "${settings.aloudLocalVoice}",
            onChoose = { number ->
                controller.chooseLocalVoice(number.toInt())
                hear()
            },
            onClose = {
                open = false
                controller.stopReading()
            },
        )
    }
}
