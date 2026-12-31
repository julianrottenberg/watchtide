package nod.client.pdf

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.Os
import androidx.core.graphics.createBitmap
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A PDF while it is looked at. It lies in memory only, never on the disk (DAT-1). */
class PdfFile {
    internal val descriptor: FileDescriptor = Os.memfd_create("pdf", 0)

    /** Writes from the start. Closing the stream leaves the memory open. */
    fun create(): OutputStream {
        clear()
        return object : FileOutputStream(descriptor) {
            override fun close() = Unit
        }
    }

    fun clear() {
        Os.ftruncate(descriptor, 0)
        Os.lseek(descriptor, 0, android.system.OsConstants.SEEK_SET)
    }

    fun close() {
        runCatching { Os.close(descriptor) }
    }
}

/** The app's side of [PdfService]: hands over the file, and turns what comes back into pictures. */
class PdfPages(private val context: Context) {
    private val turns = Mutex()
    private var service: Messenger? = null
    private var waiting: CompletableDeferred<Message?>? = null
    private val name = "p" + UUID.randomUUID().toString().replace("-", "")
    private var bound = false
    private val connected = CompletableDeferred<Unit>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            // Android starts a process that died once more, but the new one knows no file.
            if (connected.isCompleted) return
            service = Messenger(binder)
            connected.complete(Unit)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            waiting?.complete(null)
        }
    }

    /** How many pages it has, or null when it cannot be shown. */
    suspend fun open(file: PdfFile): Int? {
        bound = runCatching {
            // A name of its own is a process of its own, so two files that are open at once never meet.
            context.bindIsolatedService(Intent(context, PdfService::class.java), Context.BIND_AUTO_CREATE, name, context.mainExecutor, connection)
        }.getOrDefault(false)
        if (!bound) return null
        withTimeoutOrNull(START_MS) { connected.await() } ?: return null
        val copy = withContext(Dispatchers.IO) { runCatching { ParcelFileDescriptor.dup(file.descriptor) }.getOrNull() } ?: return null
        val answer = copy.use { ask(PdfService.OPEN, 0, 0, Bundle().apply { putParcelable(PdfService.FILE, it) }) }
        return answer?.arg1?.takeIf { it > 0 }
    }

    suspend fun page(index: Int, wantedWidth: Int): Bitmap? {
        val width = wantedWidth.coerceIn(1, PdfSizes.MOST_WIDTH)
        val memory = runCatching { SharedMemory.create("page", PdfSizes.memoryFor(width)) }.getOrNull() ?: return null
        return memory.use { shared ->
            val answer = ask(PdfService.DRAW, index, width, Bundle().apply { putParcelable(PdfService.MEMORY, shared) }) ?: return null
            val size = PdfSizes.checked(answer.arg1, answer.arg2, shared.size) ?: return null
            withContext(Dispatchers.Default) {
                val buffer = shared.mapReadOnly()
                try {
                    createBitmap(size.width, size.height, PdfService.FORMAT).also { it.copyPixelsFromBuffer(buffer) }
                } finally {
                    SharedMemory.unmap(buffer)
                }
            }
        }
    }

    private suspend fun ask(what: Int, first: Int, second: Int, data: Bundle): Message? = turns.withLock {
        withContext(Dispatchers.Main.immediate) {
            val target = service ?: return@withContext null
            val answer = CompletableDeferred<Message?>().also { waiting = it }
            val question = Message.obtain(null, what, first, second).also {
                it.data = data
                // Every question has its own way back. A late answer to a page that was left ends nowhere.
                it.replyTo = Messenger(
                    Handler(Looper.getMainLooper()) { reply ->
                        answer.complete(Message.obtain(reply))
                        true
                    },
                )
            }
            if (runCatching { target.send(question) }.isFailure) return@withContext null
            try {
                withTimeoutOrNull(PdfService.LONGEST_MS + 1_000) { answer.await() }?.takeIf { it.what == what }
            } finally {
                waiting = null
            }
        }
    }

    fun close() {
        service = null
        waiting?.complete(null)
        if (!bound) return
        bound = false
        runCatching { context.unbindService(connection) }
    }

    private companion object {
        const val START_MS = 5_000L
    }
}
