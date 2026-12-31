package nod.client.model

import nod.client.logic.ClipboardText
import org.json.JSONObject

/** What Nod spent in the last 30 days, by what it was for. */
data class Spending(
    val chatUsd: Double,
    val scheduleUsd: Double,
    val backgroundUsd: Double,
    val schedules: Map<String, Double>,
    val tasks: Map<String, Double> = emptyMap(),
) {
    val totalUsd: Double get() = chatUsd + scheduleUsd + backgroundUsd
}

enum class VaultDeed { SIGN_IN, SESSION, CODE, HELD, ASKED, CARD, UNCERTAIN, PERMISSION, REVEAL }

/** One time that Nod used a saved login or card, or stopped before it. */
data class VaultUse(
    val id: String,
    val at: String,
    val deed: VaultDeed,
    val host: String,
    val card: Boolean,
    /** In the smallest unit of [currency]. */
    val amount: Long?,
    val currency: String,
    val task: String,
    val because: String,
    val quote: String,
)

data class VaultUses(val signIns: Int, val payments: Int, val held: Int, val entries: List<VaultUse>, val next: UsageCursor?)

/** A command Nod ran on its computer, with what it printed. */
data class CommandRun(val command: String, val output: String, val exitCode: Int?, val running: Boolean, val failed: Boolean)

/** The answers of the three pages that only look: spending by kind, uses of the vault, one command. */
object InsightParser {
    fun spending(json: JSONObject): Spending {
        val sums = HashMap<String, Double>()
        fun add(kind: String, usage: JSONObject) {
            sums[kind] = (sums[kind] ?: 0.0) + cost(usage)
        }
        json.optJSONObject("lanes")?.let { lanes -> for (kind in lanes.keys()) lanes.optJSONObject(kind)?.let { add(kind, it) } }
        // Work with a model of its own is listed apart, and belongs to its kind all the same.
        val own = json.optJSONArray("own")
        for (index in 0 until (own?.length() ?: 0)) own?.optJSONObject(index)?.let { add(it.optString("kind"), it) }
        return Spending(
            chatUsd = sums["chat"] ?: 0.0,
            scheduleUsd = sums["schedule"] ?: 0.0,
            backgroundUsd = sums["background"] ?: 0.0,
            schedules = costs(json.optJSONObject("schedules")),
            tasks = costs(json.optJSONObject("tasks")),
        )
    }

    private fun costs(byId: JSONObject?): Map<String, Double> =
        byId?.keys()?.asSequence()?.mapNotNull { id -> byId.optJSONObject(id)?.let { id to cost(it) } }?.toMap().orEmpty()

    private fun cost(usage: JSONObject): Double =
        listOf("agentUsd", "otherUsd").sumOf { key -> usage.optDouble(key, 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0 }

    fun vaultUses(json: JSONObject): VaultUses {
        val week = json.optJSONObject("week") ?: JSONObject()
        val entries = json.optJSONArray("entries")
        val next = json.optJSONObject("next")
        return VaultUses(
            signIns = week.optInt("signIns"),
            payments = week.optInt("payments"),
            held = week.optInt("held"),
            entries = (0 until (entries?.length() ?: 0)).mapNotNull { index -> entries?.optJSONObject(index)?.let(::vaultUse) },
            next = next?.let { UsageCursor(it.optString("at"), it.optString("id")) }?.takeIf { it.at.isNotBlank() && it.id.isNotBlank() },
        )
    }

    private fun vaultUse(json: JSONObject): VaultUse? {
        val deed = VaultDeed.entries.firstOrNull { it.name.equals(json.optString("action"), ignoreCase = true) } ?: return null
        val amount = json.optJSONObject("amount")
        val because = json.optJSONObject("because")
        return VaultUse(
            id = json.optString("id").ifBlank { return null },
            at = json.optString("at"),
            deed = deed,
            host = ClipboardText.stripInvisible(json.optString("origin")).substringAfter("://").substringBefore('/').removePrefix("www."),
            card = json.optString("itemKind") == "card",
            amount = amount?.optLong("minor", -1)?.takeIf { it >= 0 },
            currency = amount?.optString("currency").orEmpty(),
            task = ClipboardText.mark(json.optString("task"), keepEmoji = true),
            because = because?.let { if (it.optBoolean("whole", false)) "asked" else it.optString("kind") }.orEmpty(),
            quote = ClipboardText.mark(because?.optString("text").orEmpty(), keepEmoji = true),
        )
    }

    fun command(json: JSONObject): CommandRun {
        val command = json.optJSONObject("command") ?: JSONObject()
        val state = command.optString("state")
        return CommandRun(
            command = command.optString("command"),
            output = command.optString("output"),
            exitCode = if (command.isNull("exitCode")) null else command.optInt("exitCode"),
            running = state == "running",
            failed = state == "failed" || state == "interrupted",
        )
    }
}
