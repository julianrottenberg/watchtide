package nod.client.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import nod.client.model.CommandRun
import nod.client.model.Spending
import nod.client.model.VaultUses
import nod.client.net.commandRun
import nod.client.net.spending
import nod.client.net.vaultUses

/** What a command printed, or why it is not here. */
data class CommandLog(val run: CommandRun? = null, val error: String? = null)

/**
 * Three things that are only looked at. An older door or an older Nod does not know them. Spending and the
 * uses of the vault are then simply not on their pages; for a command the owner asked, so they are told.
 */
class SetupInsight internal constructor(private val nod: NodController) {
    var spending by mutableStateOf<Spending?>(null)
    var vaultUses by mutableStateOf<VaultUses?>(null)
    var vaultBusy by mutableStateOf(false)
        private set

    /** By the id of the command. A missing entry was not asked for, an empty one is on its way. */
    var commands by mutableStateOf<Map<String, CommandLog>>(emptyMap())

    /** Counts what was thrown away. An answer from before that comes too late. */
    private var round = 0

    internal fun clear() {
        round++
        spending = null
        commands = emptyMap()
        lockVault()
    }

    internal fun lockVault() {
        if (nod.sampleMode) return
        vaultUses = null
        vaultBusy = false
    }

    internal fun loadSpending() {
        if (nod.sampleMode) return
        val mine = round
        nod.viewModelScope.launch {
            val found = nod.guarded { nod.runningApi().spending() }.getOrNull()
            if (mine == round) spending = found
        }
    }

    internal fun loadVaultUses() {
        if (nod.sampleMode) return
        val mine = round
        nod.viewModelScope.launch {
            val found = nod.guarded { nod.runningApi().vaultUses() }.getOrNull()
            if (mine != round || !nod.setup.vaultOpen) return@launch
            vaultUses = found
            // An earlier page that is still on its way belongs to the former list.
            vaultBusy = false
        }
    }

    fun loadEarlierVaultUses() {
        val known = vaultUses ?: return
        val from = known.next ?: return
        if (vaultBusy || nod.sampleMode) return
        vaultBusy = true
        nod.viewModelScope.launch {
            val outcome = nod.guarded { nod.runningApi().vaultUses(from) }
            // Locked or read anew meanwhile.
            if (vaultUses !== known) return@launch
            vaultBusy = false
            outcome.fold(
                onSuccess = { page -> vaultUses = known.copy(entries = (known.entries + page.entries).distinctBy { it.id }, next = page.next) },
                onFailure = { nod.notice = nod.friendly(it) },
            )
        }
    }

    fun loadCommand(id: String) {
        if (nod.sampleMode || commands[id].let { it != null && it.error == null && it.run?.running != true }) return
        val mine = round
        commands = commands + (id to CommandLog())
        nod.viewModelScope.launch {
            val log = nod.guarded { withNewDoor(nod) { nod.runningApi().commandRun(id) } }
                .fold(onSuccess = { CommandLog(run = it) }, onFailure = { CommandLog(error = nod.friendly(it)) })
            // Not when it was closed meanwhile.
            if (mine == round && id in commands) commands = commands + (id to log)
        }
    }

    fun hideCommand(id: String) {
        commands = commands - id
    }

    /** The page is left. What the commands printed goes with it. */
    internal fun forgetCommands() {
        if (!nod.sampleMode) commands = emptyMap()
    }
}
