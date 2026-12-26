package nod.client.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nod.client.R
import nod.client.data.NotificationMode
import nod.client.logic.Moments
import nod.client.logic.SnoozeLogic

/** When this chat should come back. */
@Composable
internal fun SnoozeSheet(controller: NodController, botId: String?, onClose: () -> Unit) {
    val now = remember { Instant.now() }
    val zone = ZoneId.systemDefault()
    val words = dayWords()
    val mark = controller.snoozed(botId)
    EntrySheet(onClose) {
        SheetText {
            Text(stringResource(R.string.snooze_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = mark?.let { stringResource(R.string.snooze_until, Moments.full(Instant.ofEpochMilli(it.until).toString(), words)) }
                    ?: stringResource(if (controller.settings?.notificationMode == NotificationMode.OFF) R.string.snooze_text_off else R.string.snooze_text),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for ((choice, at) in SnoozeLogic.choices(now, zone)) {
            val label = when (choice) {
                SnoozeLogic.Choice.HOUR -> stringResource(R.string.snooze_hour)
                SnoozeLogic.Choice.THREE_HOURS -> stringResource(R.string.snooze_three_hours)
                SnoozeLogic.Choice.EVENING -> stringResource(R.string.snooze_evening)
                SnoozeLogic.Choice.MORNING ->
                    stringResource(if (at.atZone(zone).toLocalDate() == LocalDate.now(zone)) R.string.snooze_this_morning else R.string.snooze_tomorrow)
            }
            MenuLine(R.drawable.ic_clock, "$label, ${Moments.time(at, words)}") {
                controller.snooze(botId, at)
                onClose()
            }
        }
        if (mark != null) {
            MenuLine(R.drawable.ic_close, stringResource(R.string.snooze_cancel)) {
                controller.unsnooze(botId)
                onClose()
            }
        }
    }
}
