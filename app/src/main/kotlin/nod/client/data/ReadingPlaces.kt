package nod.client.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.MessageDigest
import org.json.JSONObject

/**
 * How far each answer was read aloud, so the owner can go on there later, also after the app was
 * closed. It holds the message's id, a place and a checksum of the text, never the text itself.
 */
class ReadingPlaces internal constructor(private val file: () -> SealedFile?, private val later: (() -> Unit) -> Unit) {
    /** Keeps nothing on the phone. */
    internal constructor() : this({ null }, {})

    private data class Kept(val place: Int, val length: Int, val sum: String)

    /** The one used last stands at the end. */
    private var kept by mutableStateOf<Map<String, Kept>>(emptyMap())

    /** Where to go on, or 0. A text that has changed since begins anew. */
    fun of(messageId: String, text: String): Int =
        kept[messageId]?.takeIf { it.length == text.length && it.place < text.length && it.sum == sumOf(text) }?.place ?: 0

    fun keep(messageId: String, text: String, place: Int) {
        // The first words are heard again sooner than they are searched for.
        if (place < WORTH_KEEPING || place >= text.length) return forget(messageId)
        val next = Kept(place, text.length, sumOf(text))
        if (kept[messageId] == next) return
        change((kept - messageId + (messageId to next)).entries.toList().takeLast(MOST).associate { it.key to it.value })
    }

    fun forget(messageId: String) {
        if (messageId in kept) change(kept - messageId)
    }

    /** Another server or owner. Call it off the main thread. */
    fun clear() {
        kept = emptyMap()
        runCatching { file()?.delete() }
    }

    /** What the phone still knows. Call it off the main thread. */
    fun load() {
        val stored = runCatching {
            val json = JSONObject(file()?.read().orEmpty().ifBlank { "{}" })
            json.keys().asSequence().mapNotNull { id ->
                val entry = json.optJSONArray(id) ?: return@mapNotNull null
                id to Kept(entry.optInt(0), entry.optInt(1), entry.optString(2))
            }.toMap()
        }.getOrDefault(emptyMap())
        kept = stored + kept
    }

    private fun sumOf(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

    private fun change(next: Map<String, Kept>) {
        kept = next
        later {
            runCatching {
                val json = JSONObject()
                for ((id, one) in next) json.put(id, org.json.JSONArray(listOf(one.place, one.length, one.sum)))
                file()?.write(json.toString())
            }
        }
    }

    companion object {
        fun on(context: Context, later: (() -> Unit) -> Unit): ReadingPlaces {
            val file by lazy { SealedFile(context, "aloud.bin") }
            return ReadingPlaces({ file }, later)
        }

        private const val WORTH_KEEPING = 40
        private const val MOST = 30
    }
}
