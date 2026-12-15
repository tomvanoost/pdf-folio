package app.pdffolio

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

data class PageSizePt(val width: Float, val height: Float)

/** Thread-safe wrapper around Android's built-in PdfRenderer. */
class PdfDoc private constructor(
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
) : Closeable {
    private val mutex = Mutex()
    private var closed = false
    val pageCount: Int = renderer.pageCount
    val pageSizes: List<PageSizePt> = (0 until pageCount).map { i ->
        val p = renderer.openPage(i)
        try { PageSizePt(p.width.toFloat(), p.height.toFloat()) } finally { p.close() }
    }

    suspend fun render(index: Int, widthPx: Int): Bitmap? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (closed || index !in 0 until pageCount) return@withLock null
            val page = renderer.openPage(index)
            try {
                val w = widthPx.coerceIn(16, 3000)
                val h = (w * page.height.toFloat() / page.width).toInt().coerceAtLeast(16)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            } finally { page.close() }
        }
    }

    override fun close() {
        // Close on a background-safe path: wait for any in-flight render.
        Thread {
            kotlinx.coroutines.runBlocking {
                mutex.withLock {
                    if (!closed) {
                        closed = true
                        runCatching { renderer.close() }
                        runCatching { pfd.close() }
                    }
                }
            }
        }.start()
    }

    companion object {
        fun open(file: File): PdfDoc {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val r = try { PdfRenderer(pfd) } catch (e: Exception) { pfd.close(); throw e }
            return PdfDoc(pfd, r)
        }
    }
}

/** Small first-page thumbnails for the library list. */
object Thumbs {
    private val cache = LruCache<String, Bitmap>(60)
    private val gate = Semaphore(2)

    fun key(f: File) = "${f.absolutePath}:${f.lastModified()}:${f.length()}"
    fun cached(f: File): Bitmap? = cache.get(key(f))

    suspend fun load(f: File, widthPx: Int): Bitmap? {
        cached(f)?.let { return it }
        return gate.withPermit {
            withContext(Dispatchers.IO) {
                runCatching {
                    val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                    pfd.use {
                        PdfRenderer(it).use { r ->
                            if (r.pageCount == 0) return@use null
                            val p = r.openPage(0)
                            try {
                                val h = (widthPx * p.height.toFloat() / p.width).toInt().coerceIn(8, widthPx * 3)
                                val b = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888)
                                b.eraseColor(Color.WHITE)
                                p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                b
                            } finally { p.close() }
                        }
                    }
                }.getOrNull()?.also { cache.put(key(f), it) }
            }
        }
    }
}
