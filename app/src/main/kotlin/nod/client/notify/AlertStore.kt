package nod.client.notify

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import nod.client.logic.SeenCodec
import nod.client.logic.SeenState

/** Bookkeeping only: message ids and approval ids, never message text or tokens. */
class AlertStore(private val context: Context) {
    private val file: File get() = File(context.noBackupFilesDir, "bg/seen.json")

    fun load(): SeenState {
        val target = file
        if (!target.isFile) return SeenState()
        return try {
            SeenCodec.decode(target.readText(Charsets.UTF_8)) ?: SeenState()
        } catch (_: Exception) {
            SeenState()
        }
    }

    fun save(state: SeenState) {
        val dir = file.parentFile ?: return
        if (!dir.exists()) dir.mkdirs()
        val temp = File(dir, "seen.json.tmp")
        temp.writeText(SeenCodec.encode(state), Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.writeText(SeenCodec.encode(state), Charsets.UTF_8)
            temp.delete()
        }
    }

    /** What the checks kept about one server. The next server starts from nothing. */
    fun clear() {
        cleared.incrementAndGet()
        file.delete()
        QuietPrefsStore(context).forget()
        NotificationState.recordLastChecked(context, 0L)
    }

    companion object {
        /** Counts [clear], so that a check which was still asking the old server keeps nothing of it. */
        internal val cleared = AtomicInteger()
    }
}
