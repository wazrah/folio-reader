package com.folio.reader

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/** Thrown when the PDF needs a password (wrong = a password was given but rejected). */
class PasswordException(val wrong: Boolean) : Exception("password required")

/**
 * Wraps Android's built-in PDF engine (PDFium). Every call into PdfRenderer happens on
 * one dedicated thread, one page open at a time.
 */
class PdfDoc private constructor(
    private val executor: ExecutorService,
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    val pw: FloatArray,
    val ph: FloatArray,
) {
    val pageCount: Int get() = pw.size

    @Volatile
    private var closing = false

    companion object {
        private const val TAG = "PdfDoc"

        fun open(file: File, password: String?, cb: (Result<PdfDoc>) -> Unit) {
            val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "pdf-render") }
            val main = Handler(Looper.getMainLooper())
            ex.execute {
                var pfd: ParcelFileDescriptor? = null
                try {
                    pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    val r = if (password != null) {
                        PdfRenderer(pfd, LoadParams.Builder().setPassword(password).build())
                    } else {
                        PdfRenderer(pfd)
                    }
                    val n = r.pageCount
                    val w = FloatArray(n)
                    val h = FloatArray(n)
                    for (i in 0 until n) {
                        r.openPage(i).use { pg ->
                            w[i] = max(1, pg.width).toFloat()
                            h[i] = max(1, pg.height).toFloat()
                        }
                    }
                    val d = PdfDoc(ex, pfd, r, w, h)
                    main.post { cb(Result.success(d)) }
                } catch (e: SecurityException) {
                    Log.i(TAG, "password needed: $e")
                    try { pfd?.close() } catch (_: Exception) {}
                    ex.shutdown()
                    main.post { cb(Result.failure(PasswordException(password != null))) }
                } catch (e: Throwable) {
                    Log.w(TAG, "open failed", e)
                    try { pfd?.close() } catch (_: Exception) {}
                    ex.shutdown()
                    main.post { cb(Result.failure(e)) }
                }
            }
        }
    }

    /** Queue work on the render thread. Silently dropped once the document is closing. */
    fun submit(task: () -> Unit) {
        if (closing) return
        try {
            executor.execute { if (!closing) task() }
        } catch (_: Exception) {
        }
    }

    /** Render thread only. Fills white first, then draws the page through [m] (page points -> bitmap px). */
    fun render(bmp: Bitmap, page: Int, m: Matrix): Boolean {
        if (closing) return false
        return try {
            bmp.eraseColor(Color.WHITE)
            renderer.openPage(page).use { it.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "render failed p=$page", e)
            false
        }
    }

    /** Render thread only. Whole page at the given pixel width. */
    fun renderWhole(page: Int, width: Int): Bitmap? {
        val h = (width * ph[page] / pw[page]).roundToInt().coerceIn(1, 4 * width)
        val bmp = try { Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888) } catch (e: OutOfMemoryError) { return null }
        val m = Matrix().apply { setScale(width / pw[page], h / ph[page]) }
        return if (render(bmp, page, m)) bmp else null
    }

    /**
     * Render thread only. Finds the white margins of the book.
     *
     * Printed books shift the text block towards the outer edge on alternating pages (the
     * gutter), so even and odd pages are measured separately. Both boxes get the same size
     * (so every page is shown at the same scale) but each is centred on its own text block.
     *
     * Returns 8 floats: normalized l,t,r,b for even-index pages, then for odd-index pages;
     * or null when there is nothing worth trimming.
     */
    fun computeCrop(): FloatArray? {
        val n = pageCount
        if (n == 0) return null
        val boxes = arrayOfNulls<FloatArray>(2)
        for (parity in 0..1) {
            // the cover usually bleeds to the edges, so leave it out
            val idx = (0 until n).filter { it % 2 == parity && (n < 4 || it != 0) }
            val samples = if (idx.size <= 10) idx else (0 until 10).map { idx[it * (idx.size - 1) / 9] }.distinct()
            var l = 1f; var t = 1f; var r = 0f; var b = 0f
            var found = false
            for (i in samples) {
                if (closing) return null
                val box = contentBox(i) ?: continue
                found = true
                l = minOf(l, box[0]); t = minOf(t, box[1]); r = maxOf(r, box[2]); b = maxOf(b, box[3])
            }
            if (found) boxes[parity] = floatArrayOf(l, t, r, b)
        }
        val e = boxes[0] ?: boxes[1] ?: return null
        val o = boxes[1] ?: e
        val pad = 0.02f
        val t = (minOf(e[1], o[1]) - pad).coerceAtLeast(0f)
        val b = (maxOf(e[3], o[3]) + pad).coerceAtMost(1f)
        val w = (maxOf(e[2] - e[0], o[2] - o[0]) + 2 * pad).coerceAtMost(1f)
        if (w > 0.94f && b - t > 0.94f) return null
        if (w < 0.2f || b - t < 0.2f) return null
        fun place(box: FloatArray): Float = ((box[0] + box[2]) / 2f - w / 2f).coerceIn(0f, 1f - w)
        val le = place(e)
        val lo = place(o)
        return floatArrayOf(le, t, le + w, b, lo, t, lo + w, b)
    }

    /** Render thread only. Normalized l,t,r,b of the ink on one page, or null if blank. */
    private fun contentBox(i: Int): FloatArray? {
        val bmp = renderWhole(i, 240) ?: return null
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        var minX = w; var maxX = -1; var minY = h; var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val c = px[row + x]
                val lum = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
                if (lum < 200) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return null
        return floatArrayOf(minX / w.toFloat(), minY / h.toFloat(), (maxX + 1) / w.toFloat(), (maxY + 1) / h.toFloat())
    }

    fun close() {
        if (closing) return
        closing = true
        try {
            executor.execute {
                try { renderer.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        }
        executor.shutdown()
    }
}
