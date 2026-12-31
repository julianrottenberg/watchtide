package nod.client.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * How far each answer was read aloud, so the owner can go on there later, also after the app was
 * closed. It holds the message's id, a place and a checksum of the text, never the text itself.
 */
class ReadingPlaces internal constructor(private val file: () -> SealedFile?, private val later: (() -> Unit) -> Unit) {
    /** Keeps nothing on the phone. */
    internal constructor() : this({ null }, {})

    private data class Kept(val place: Int, val length: Int, val sum: String)

    /** The places change on the main thread and beside it, and none of the changes may be lost. */
    private val lock = Any()

    /** For the file. Whoever holds it may take [lock] as well, never the other way round. */
    private val writing = Any()
    private var loaded = false

    /** Forgotten before the file was read, where they may still stand. */
    private val gone = HashSet<String>()

    /** The one used last stands at the end. */
    private var kept by mutableStateOf<Map<String, Kept>>(emptyMap())

    /** Where to go on, or 0. A text that has changed since begins anew. */
    fun of(messageId: String, text: String): Int =
        kept[messageId]?.takeIf { it.length == text.length && it.place < text.length && it.sum == sumOf(text) }?.place ?: 0

    fun keep(messageId: String, text: String, place: Int) {
        // The first words are heard again sooner than they are searched for.
        if (place < WORTH_KEEPING || place >= text.length) return forget(messageId)
        val next = Kept(place, text.length, sumOf(text))
        change { if (it[messageId] == next) it else (it - messageId + (messageId to next)).entries.toList().takeLast(MOST).associate { one -> one.key to one.value } }
    }

    fun forget(messageId: String) {
        synchronized(lock) { if (!loaded) gone += messageId }
        change { if (messageId in it) it - messageId else it }
    }

    /** Another server or owner. Call it off the main thread. */
    fun clear() {
        synchronized(writing) {
            synchronized(lock) {
                kept = emptyMap()
                loaded = true
                gone.clear()
            }
            runCatching { file()?.delete() }
        }
    }

    /** What the phone still knows. Call it off the main thread. */
    fun load() = synchronized(writing) { read() }

    private fun read() {
        val stored = runCatching {
            val json = JSONObject(file()?.read().orEmpty().ifBlank { "{}" })
            json.keys().asSequence().mapNotNull { id ->
                val entry = json.optJSONArray(id) ?: return@mapNotNull null
                id to Kept(entry.optInt(0), entry.optInt(1), entry.optString(2))
            }.toMap()
        }.getOrDefault(emptyMap())
        val stale = synchronized(lock) {
            val finished = gone.any { it in stored }
            kept = (stored - kept.keys - gone + kept).entries.toList().takeLast(MOST).associate { it.key to it.value }
            loaded = true
            gone.clear()
            finished
        }
        // What was forgotten meanwhile would come back with the next start.
        if (stale) runCatching { write(synchronized(lock) { kept }) }
    }

    private fun sumOf(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

    private fun change(how: (Map<String, Kept>) -> Map<String, Kept>) {
        synchronized(lock) {
            val next = how(kept)
            if (next == kept) return
            kept = next
        }
        // Whoever writes last writes what holds by then, so an older state never lands on top.
        later {
            synchronized(writing) {
                // Soon after the start the file still has places that nobody has read.
                if (!loaded) read()
                runCatching { write(synchronized(lock) { kept }) }
            }
        }
    }

    private fun write(all: Map<String, Kept>) {
        if (all.isEmpty()) {
            file()?.delete()
            return
        }
        val json = JSONObject()
        for ((id, one) in all) json.put(id, JSONArray(listOf(one.place, one.length, one.sum)))
        file()?.write(json.toString())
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
