package nod.client.pdf

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import androidx.core.graphics.createBitmap

/**
 * Draws the pages of one PDF. A PDF can come from anybody, so this runs in a process of its own that has no
 * permissions, no network and no way to the app's files (CON-6). It gets the open file and memory to draw
 * into, and answers with three numbers. When nobody needs it any more, or a page takes too long, it ends.
 */
class PdfService : Service() {
    private val watch = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("pdf").apply { start() }
    private val messenger by lazy { Messenger(Handler(thread.looper, ::handle)) }
    private var renderer: PdfRenderer? = null

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        // The next file finds nothing of this one.
        Process.killProcess(Process.myPid())
        return false
    }

    private fun handle(message: Message): Boolean {
        watch.postDelayed({ Process.killProcess(Process.myPid()) }, this, LONGEST_MS)
        val data: Bundle = message.data
        val answer = runCatching {
            when (message.what) {
                OPEN -> open(checkNotNull(data.getParcelable(FILE, ParcelFileDescriptor::class.java)))
                DRAW -> draw(message.arg1, message.arg2, checkNotNull(data.getParcelable(MEMORY, SharedMemory::class.java)))
                else -> null
            }
        }.getOrNull() ?: Message.obtain(null, FAILED)
        watch.removeCallbacksAndMessages(this)
        runCatching { message.replyTo?.send(answer) }
        return true
    }

    private fun open(file: ParcelFileDescriptor): Message {
        val opened = PdfRenderer(file)
        renderer = opened
        return Message.obtain(null, OPEN, opened.pageCount, 0)
    }

    /** Fits the page into the width and into the memory, whatever is smaller. */
    private fun draw(index: Int, width: Int, memory: SharedMemory): Message = memory.use { shared ->
        checkNotNull(renderer).openPage(index).use { page ->
            val size = PdfSizes.fit(page.width, page.height, width, shared.size)
            val bitmap = createBitmap(size.width, size.height)
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val buffer = shared.mapReadWrite()
            try {
                bitmap.copyPixelsToBuffer(buffer)
            } finally {
                SharedMemory.unmap(buffer)
                bitmap.recycle()
            }
            Message.obtain(null, DRAW, size.width, size.height)
        }
    }

    internal companion object {
        const val OPEN = 1
        const val DRAW = 2
        const val FAILED = 3
        const val FILE = "file"
        const val MEMORY = "memory"
        const val LONGEST_MS = 10_000L
        val FORMAT = Bitmap.Config.ARGB_8888
    }
}

/** The size of a drawn page, computed on one side and checked on the other. */
internal data class PdfSize(val width: Int, val height: Int)

internal object PdfSizes {
    const val BYTES_PER_PIXEL = 4
    const val MOST_WIDTH = 2_000

    /** Room for a page twice as high as it is wide. A longer one gets narrower. */
    fun memoryFor(width: Int): Int = width * width * 2 * BYTES_PER_PIXEL

    fun fit(pageWidth: Int, pageHeight: Int, width: Int, memory: Int): PdfSize {
        require(pageWidth > 0 && pageHeight > 0 && width in 1..MOST_WIDTH)
        val shape = pageHeight.toDouble() / pageWidth
        val pixels = memory / BYTES_PER_PIXEL
        val fitting = minOf(width.toDouble(), kotlin.math.sqrt(pixels / shape))
        val wide = fitting.toInt().coerceAtLeast(1)
        return PdfSize(wide, (wide * shape).toInt().coerceIn(1, pixels / wide))
    }

    /** What the other process says is only used when it can be true. */
    fun checked(width: Int, height: Int, memory: Int): PdfSize? =
        PdfSize(width, height).takeIf { width in 1..MOST_WIDTH && height > 0 && width.toLong() * height * BYTES_PER_PIXEL <= memory }
}
