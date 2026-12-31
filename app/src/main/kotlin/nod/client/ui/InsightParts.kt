package nod.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale
import nod.client.R
import nod.client.logic.ClipboardText
import nod.client.logic.DayWords
import nod.client.logic.Moments
import nod.client.model.CommandRun
import nod.client.model.Spending
import nod.client.model.VaultDeed
import nod.client.model.VaultUse
import nod.client.model.VaultUses
import nod.client.ui.components.Panel
import nod.client.ui.components.QuietButton
import nod.client.ui.theme.CodeFont

/** What the money of the last 30 days went to: one bar for each kind of work, and the dearest schedules. */
@Composable
internal fun SpendingPanel(controller: NodController, spending: Spending) {
    if (spending.totalUsd <= 0) return
    val colors = MaterialTheme.colorScheme
    Panel {
        Text(stringResource(R.string.spending_title), style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant)
        Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SpendingBar(stringResource(R.string.spending_chat), spending.chatUsd, spending.totalUsd)
            SpendingBar(stringResource(R.string.spending_schedules), spending.scheduleUsd, spending.totalUsd)
            SpendingBar(stringResource(R.string.spending_background), spending.backgroundUsd, spending.totalUsd)
        }
        Dearest(R.string.spending_dearest, spending.schedules, controller.work.schedules.orEmpty().associate { it.id to it.title })
        Dearest(R.string.spending_tasks, spending.tasks, controller.appState?.tasks.orEmpty().associate { it.id to it.title })
    }
}

/** The three that cost the most. One that is gone has no name any more and is left out. */
@Composable
private fun Dearest(title: Int, costs: Map<String, Double>, titles: Map<String, String>) {
    val colors = MaterialTheme.colorScheme
    val dearest = costs.entries.filter { it.key in titles && it.value >= 0.01 }.sortedByDescending { it.value }.take(3)
    if (dearest.isEmpty()) return
    Text(
        text = stringResource(title),
        style = MaterialTheme.typography.labelMedium,
        color = colors.onSurfaceVariant,
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
    for ((id, usd) in dearest) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(ClipboardText.mark(titles.getValue(id), keepEmoji = true), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(money(usd), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun SpendingBar(name: String, usd: Double, total: Double) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(money(usd), style = MaterialTheme.typography.labelLarge)
        }
        val shape = RoundedCornerShape(4.dp)
        Box(Modifier.fillMaxWidth().height(8.dp).background(colors.surfaceContainerHighest, shape)) {
            val share = (usd / total).toFloat().coerceIn(0f, 1f)
            if (share > 0f) Box(Modifier.fillMaxWidth(share.coerceAtLeast(0.02f)).height(8.dp).background(colors.primary, shape))
        }
    }
}

/** What Nod did with the saved logins and cards. */
@Composable
internal fun VaultUsesPanel(setup: NodSetup, uses: VaultUses) {
    val colors = MaterialTheme.colorScheme
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                text = listOf(
                    pluralStringResource(R.plurals.vault_week_logins, uses.signIns, uses.signIns),
                    pluralStringResource(R.plurals.vault_week_payments, uses.payments, uses.payments),
                    pluralStringResource(R.plurals.vault_week_held, uses.held, uses.held),
                ).joinToString(", ").let { stringResource(R.string.vault_week, it) },
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
            val words = dayWords()
            for (use in uses.entries) VaultUseRow(use, words)
            when {
                setup.insight.vaultBusy -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                uses.next != null -> QuietButton(stringResource(R.string.usage_earlier), onClick = setup.insight::loadEarlierVaultUses, flush = true)
            }
        }
    }
}

@Composable
private fun VaultUseRow(use: VaultUse, words: DayWords) {
    val colors = MaterialTheme.colorScheme
    val stopped = use.deed == VaultDeed.HELD || use.deed == VaultDeed.UNCERTAIN
    Row(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(
            painter = painterResource(if (use.card) R.drawable.ic_card else R.drawable.ic_key),
            contentDescription = null,
            tint = if (stopped) colors.error else colors.primary,
            modifier = Modifier.padding(top = 2.dp).size(18.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(deedOf(use), style = MaterialTheme.typography.bodyMedium)
            Text(
                text = listOf(Moments.full(use.at, words), use.task).filter { it.isNotBlank() }.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            val reason = reasonOf(use.because, use.quote)
            if (reason.isNotBlank()) Text(reason, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun deedOf(use: VaultUse): String {
    val where = use.host.ifBlank { stringResource(R.string.vault_some_site) }
    val amount = amountOf(use, LocalConfiguration.current.locales[0])
    return when (use.deed) {
        VaultDeed.SIGN_IN -> stringResource(R.string.vault_use_login, where)
        VaultDeed.SESSION -> stringResource(R.string.vault_use_session, where)
        VaultDeed.CODE -> stringResource(R.string.vault_use_code, where)
        VaultDeed.CARD -> if (amount == null) stringResource(R.string.vault_use_card, where) else stringResource(R.string.vault_use_card_amount, amount, where)
        VaultDeed.UNCERTAIN -> stringResource(R.string.vault_use_uncertain, where)
        VaultDeed.PERMISSION -> if (use.card) stringResource(R.string.vault_use_card_rule) else stringResource(R.string.vault_use_rule, where)
        VaultDeed.REVEAL -> if (use.card) stringResource(R.string.vault_use_card_seen) else stringResource(R.string.vault_use_seen, where)
        VaultDeed.HELD -> stringResource(if (use.card) R.string.vault_use_not_paid else R.string.vault_use_not_signed_in, where)
        VaultDeed.ASKED -> stringResource(if (use.card) R.string.vault_use_asked_pay else R.string.vault_use_asked_login, where)
    }
}

/** "12,50 €". Null when Nod named no amount, or a currency nobody knows. */
internal fun amountOf(use: VaultUse, locale: Locale): String? {
    val minor = use.amount ?: return null
    val currency = runCatching { Currency.getInstance(use.currency) }.getOrNull() ?: return null
    val digits = currency.defaultFractionDigits.coerceAtLeast(0)
    val format = NumberFormat.getCurrencyInstance(locale)
    format.currency = currency
    format.minimumFractionDigits = digits
    format.maximumFractionDigits = digits
    return format.format(BigDecimal.valueOf(minor, digits))
}

/** The way to what a command printed, and the print itself. */
@Composable
internal fun CommandOutput(insight: SetupInsight, id: String) {
    val colors = MaterialTheme.colorScheme
    val log = insight.commands[id]
    when {
        log == null -> QuietButton(stringResource(R.string.command_show), onClick = { insight.loadCommand(id) }, flush = true)
        log.error != null -> {
            Text(log.error, style = MaterialTheme.typography.bodySmall, color = colors.error)
            QuietButton(stringResource(R.string.retry), onClick = { insight.loadCommand(id) }, flush = true)
        }
        log.run == null -> CircularProgressIndicator(Modifier.padding(vertical = 8.dp).size(20.dp), strokeWidth = 2.dp)
        else -> {
            CommandPrint(log.run)
            Row {
                if (log.run.running) QuietButton(stringResource(R.string.command_again), onClick = { insight.loadCommand(id) }, flush = true)
                QuietButton(stringResource(R.string.command_hide), onClick = { insight.hideCommand(id) }, flush = true)
            }
        }
    }
}

@Composable
private fun CommandPrint(run: CommandRun) {
    val colors = MaterialTheme.colorScheme
    val state = when {
        run.running -> stringResource(R.string.command_running)
        run.exitCode != null && run.exitCode != 0 -> stringResource(R.string.command_exit, run.exitCode)
        run.failed -> stringResource(R.string.actions_step_failed)
        else -> ""
    }
    if (state.isNotBlank()) Text(state, style = MaterialTheme.typography.labelMedium, color = if (run.running) colors.onSurfaceVariant else colors.error)
    // The end of a long print says how it went. Other programs wrote it, so nothing hidden stays hidden (CON-2).
    val shown = remember(run.output) { ClipboardText.mark(run.output.trimEnd().takeLast(MOST_SHOWN)) }
    SensitiveSelection {
        Box(
            Modifier
                .padding(vertical = 6.dp)
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .background(colors.surfaceContainerHighest, MaterialTheme.shapes.small)
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(12.dp),
            contentAlignment = Alignment.TopStart,
        ) {
            Text(
                text = shown.ifBlank { stringResource(R.string.command_silent) },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = if (shown.isBlank()) FontFamily.Default else CodeFont,
                softWrap = false,
            )
        }
    }
}

private const val MOST_SHOWN = 20_000
