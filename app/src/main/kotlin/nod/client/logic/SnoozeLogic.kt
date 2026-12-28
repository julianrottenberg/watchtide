package nod.client.logic

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import nod.client.data.SnoozeTime
import org.json.JSONObject

/**
 * A chat the owner put away until [until] (milliseconds). Once that time has come it is [due] and counts
 * as unread until the chat is opened. A chat marked as unread by hand is due from the start.
 */
data class Snooze(
    val until: Long,
    val due: Boolean = false,
    /** For the reminder, and only while notifications may show text. Both go once it is due. */
    val name: String = "",
    val line: String = "",
)

object SnoozeLogic {
    enum class Choice { HOUR, THREE_HOURS, EVENING, MORNING }

    private const val EVENING_HOUR = 18
    private const val MORNING_HOUR = 8

    /** Before this hour the night is not over, so "in the morning" is the same day. */
    private const val NIGHT_ENDS = 5
    private const val LINE_LENGTH = 100
    private const val NAME_LENGTH = 40

    fun choices(now: Instant, zone: ZoneId): List<Pair<Choice, Instant>> {
        val here = now.atZone(zone)
        fun at(day: ZonedDateTime, hour: Int) = day.toLocalDate().atTime(hour, 0).atZone(zone).toInstant()
        return buildList {
            add(Choice.HOUR to now.plus(1, ChronoUnit.HOURS))
            add(Choice.THREE_HOURS to now.plus(3, ChronoUnit.HOURS))
            // Closer than an hour it says nothing the first entry does not.
            at(here, EVENING_HOUR).let { if (ChronoUnit.MINUTES.between(now, it) > 60) add(Choice.EVENING to it) }
            add(Choice.MORNING to at(if (here.hour < NIGHT_ENDS) here else here.plusDays(1), MORNING_HOUR))
        }
    }

    /** The time the clock on a notification stands for. "This evening" is tomorrow's once today's is less than an hour away. */
    fun at(time: SnoozeTime, now: Instant, zone: ZoneId): Instant {
        val offered = choices(now, zone).toMap()
        return when (time) {
            SnoozeTime.QUARTER -> now.plus(15, ChronoUnit.MINUTES)
            SnoozeTime.HALF -> now.plus(30, ChronoUnit.MINUTES)
            SnoozeTime.HOUR -> offered.getValue(Choice.HOUR)
            SnoozeTime.THREE_HOURS -> offered.getValue(Choice.THREE_HOURS)
            SnoozeTime.EVENING -> offered[Choice.EVENING]
                ?: now.atZone(zone).toLocalDate().plusDays(1).atTime(EVENING_HOUR, 0).atZone(zone).toInstant()
            SnoozeTime.MORNING -> offered.getValue(Choice.MORNING)
        }
    }

    fun snoozed(until: Instant, name: String, line: String): Snooze =
        Snooze(until.toEpochMilli(), name = name.take(NAME_LENGTH), line = line.take(LINE_LENGTH))

    val unread = Snooze(0L, due = true)

    /** A newer line takes the place of the old one, as long as notifications may show text at all. */
    fun withLine(one: Snooze, line: String?, mayKeep: Boolean): Snooze =
        if (line.isNullOrBlank() || !mayKeep) one else one.copy(line = line.take(LINE_LENGTH))

    fun waiting(all: Map<String, Snooze>, now: Long): Map<String, Snooze> = all.filterValues { !it.due && it.until <= now }

    fun rung(all: Map<String, Snooze>, keys: Set<String>): Map<String, Snooze> =
        all.mapValues { (key, one) -> if (key in keys) Snooze(one.until, due = true) else one }

    /** When the phone has to wake the app next, or null. */
    fun next(all: Map<String, Snooze>): Long? = all.values.filterNot { it.due }.minOfOrNull { it.until }

    fun encode(all: Map<String, Snooze>): String {
        val json = JSONObject()
        for ((key, one) in all) json.put(key, JSONObject().put("until", one.until).put("due", one.due).put("name", one.name).put("line", one.line))
        return json.toString()
    }

    fun decode(text: String?): Map<String, Snooze> = runCatching {
        val json = JSONObject(text.orEmpty().ifBlank { "{}" })
        json.keys().asSequence().toList().mapNotNull { key ->
            json.optJSONObject(key)?.let { key to Snooze(it.optLong("until"), it.optBoolean("due"), it.optString("name"), it.optString("line")) }
        }.toMap()
    }.getOrDefault(emptyMap())
}
