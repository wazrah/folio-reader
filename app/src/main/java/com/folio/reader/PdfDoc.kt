package com.folio.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.models.selection.PageSelection
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Text picked on one page: character range [start, stop) in the page's text (-1 when only
 * [PdfDoc.locate] can tell), the text itself,
 * and the boxes it covers as l,t,r,b quadruples normalized to the whole page (0..1), in reading
 * order. [startRtl] / [stopRtl]: the text at that end runs right to left (Arabic), so the end
 * sits on the right edge of its box instead of the left (or the left instead of the right).
 */
class TextSel(
    val page: Int,
    val start: Int,
    val stop: Int,
    val text: String,
    val rects: FloatArray,
    val startRtl: Boolean = false,
    val stopRtl: Boolean = false,
)

/** The page can't be read: newer Androids open it all the same, without a size, and draw nothing. */
val PdfRenderer.Page.damaged get() = width <= 0 || height <= 0

/** Thrown when the PDF needs a password (wrong = a password was given but rejected). */
class PasswordException(val wrong: Boolean) : Exception("password required")

/** The sizes of a book's pages, kept from the first time it is opened. */
object Sizes {
    fun file(c: Context, id: String) = File(File(c.filesDir, "flow").apply { mkdirs() }, "$id.sizes")

    /** Fills [w] and [h] from [from]; false when it isn't about [pdf] as it is now. */
    fun load(from: File, pdf: File, w: FloatArray, h: FloatArray): Boolean = try {
        from.exists() && DataInputStream(from.inputStream().buffered()).use { s ->
            val same = s.readLong() == pdf.length() && s.readLong() == pdf.lastModified() && s.readInt() == w.size
            if (same) for (i in w.indices) { w[i] = s.readFloat(); h[i] = s.readFloat() }
            // (1 by 1 is what a damaged page was put down as before 1.9.13)
            same && w.all { it >= 1f } && h.all { it >= 1f } && w.indices.none { w[it] == 1f && h[it] == 1f }
        }
    } catch (e: Exception) {
        false
    }

    /**
     * Fills [w] and [h] with what [read] says of each page. A damaged page doesn't keep the others
     * from being read: it takes the size of the page before it (or of the first good one). Throws
     * only when no page can be read at all.
     */
    fun read(w: FloatArray, h: FloatArray, read: (Int) -> Pair<Int, Int>) {
        var good = -1
        var wrong: Exception? = null
        for (i in w.indices) {
            try {
                val (pw, ph) = read(i)
                // newer Androids give a page they can't read no size, instead of refusing it
                if (pw <= 0 || ph <= 0) throw IllegalStateException("no size")
                w[i] = pw.toFloat()
                h[i] = ph.toFloat()
                if (good < 0) for (k in 0 until i) { w[k] = w[i]; h[k] = h[i] }
                good = i
            } catch (e: Exception) {
                if (wrong == null) Log.w("Sizes", "page $i can't be read", e)
                wrong = e
                if (good >= 0) { w[i] = w[good]; h[i] = h[good] }
            }
        }
        if (good < 0) wrong?.let { throw it }
    }

    fun save(to: File, pdf: File, w: FloatArray, h: FloatArray) {
        val tmp = File(to.path + ".tmp")
        try {
            DataOutputStream(tmp.outputStream().buffered()).use { s ->
                s.writeLong(pdf.length()); s.writeLong(pdf.lastModified()); s.writeInt(w.size)
                for (i in w.indices) { s.writeFloat(w[i]); s.writeFloat(h[i]) }
            }
            if (!tmp.renameTo(to)) tmp.delete()
        } catch (e: Exception) {
            tmp.delete()
        }
    }
}

/**
 * Wraps Android's built-in PDF engine (PDFium). Every call into PdfRenderer happens on
 * one dedicated thread, one page open at a time.
 */
class PdfDoc private constructor(
    private val executor: ExecutorService,
    private var pfd: ParcelFileDescriptor,
    private var renderer: PdfRenderer,
    val pw: FloatArray,
    val ph: FloatArray,
) {
    val pageCount: Int get() = pw.size

    /** The book is being closed: what is read from it now may be incomplete. */
    @Volatile
    var closed = false
        private set

    /** Render thread only: a task of [keep] is running, which is finished also while the book closes. */
    private var keeping = false
    private val closing get() = closed && !keeping

    /** The copy of the file to read text from ([PlainPdf]), being made; null once it is in use, or not needed. */
    private var plain: FutureTask<File?>? = null
    private var password: String? = null

    /** The text of the page last asked for. */
    private var lastText: Pair<Int, PageText>? = null

    /** Some of the book's text, when [open] was asked for it (to tell an Arabic book); null otherwise. */
    var textSample: String? = null
        private set

    companion object {
        private const val TAG = "PdfDoc"

        /**
         * Any thread. Draws the first page of [file] at 360 px wide into [out] (JPEG), for the
         * library, without opening a reader. False when it can't: a locked PDF gets its cover
         * the first time it is opened with its password.
         */
        fun drawCover(file: File, out: File): Boolean {
            val tmp = File(out.path + ".tmp")
            return try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { r ->
                        if (r.pageCount == 0) return false
                        r.openPage(0).use { pg ->
                            val w = 360
                            val h = (w.toLong() * max(1, pg.height) / max(1, pg.width)).toInt().coerceIn(1, 4 * w)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            pg.render(bmp, null, Matrix().apply { setScale(w / max(1, pg.width).toFloat(), h / max(1, pg.height).toFloat()) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            java.io.FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                            bmp.recycle()
                        }
                    }
                }
                tmp.renameTo(out) || run { tmp.delete(); false }
            } catch (e: Throwable) {
                // a password, or a file PDFium can't read
                tmp.delete()
                false
            }
        }

        private fun renderer(pfd: ParcelFileDescriptor, password: String?) =
            if (password != null) PdfRenderer(pfd, LoadParams.Builder().setPassword(password).build()) else PdfRenderer(pfd)

        /** How many letters the engine finds on a few pages of [r] spread through the file. */
        fun letters(r: PdfRenderer): Int {
            val n = r.pageCount
            return (0..5).map { it * (n - 1) / 5 }.distinct().sumOf { i ->
                // a damaged page has none
                try { r.openPage(i).use { pg -> pg.textContents.sumOf { t -> t.text?.count { it.isLetterOrDigit() } ?: 0 } } } catch (e: IllegalStateException) { 0 }
            }
        }

        /** Where [PlainPdf]'s copies are kept. */
        fun plainDir(c: Context) = File(c.cacheDir, "plain")

        /**
         * [sampleText]: also read some of the book's text into [textSample]. [plainDir]: where a
         * copy to read the text from may be kept. [sizes]: where the sizes of its pages are.
         */
        fun open(file: File, password: String?, plainDir: File, sizes: File, sampleText: Boolean = false, cb: (Result<PdfDoc>) -> Unit) {
            val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "pdf-render") }
            val main = Handler(Looper.getMainLooper())
            ex.execute {
                var pfd: ParcelFileDescriptor? = null
                var opened: PdfRenderer? = null
                try {
                    pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    val r = renderer(pfd, password).also { opened = it }
                    val n = r.pageCount
                    val w = FloatArray(n)
                    val h = FloatArray(n)
                    // the engine reads a page whole to tell its size, which takes seconds in a long book: once is enough
                    if (!Sizes.load(sizes, file, w, h)) {
                        Sizes.read(w, h) { i -> r.openPage(i).use { pg -> pg.width to pg.height } }
                        Sizes.save(sizes, file, w, h)
                    }
                    val d = PdfDoc(ex, pfd, r, w, h)
                    d.password = password
                    d.plain = FutureTask { try { PlainPdf.of(file, plainDir) } catch (e: Throwable) { Log.w(TAG, "no plain copy", e); null } }
                        .also { Thread(it, "pdf-plain").apply { priority = Thread.MIN_PRIORITY }.start() }
                    if (sampleText) d.textSample = d.sampleText()
                    main.post { cb(Result.success(d)) }
                } catch (e: SecurityException) {
                    Log.i(TAG, "password needed: $e")
                    try { pfd?.close() } catch (_: Exception) {}
                    ex.shutdown()
                    main.post { cb(Result.failure(PasswordException(password != null))) }
                } catch (e: Throwable) {
                    Log.w(TAG, "open failed", e)
                    try { opened?.close() } catch (_: Exception) {}
                    try { pfd?.close() } catch (_: Exception) {}
                    ex.shutdown()
                    main.post { cb(Result.failure(e)) }
                }
            }
        }
    }

    /** Queue work on the render thread. Silently dropped once the document is closing. */
    fun submit(task: () -> Unit) {
        if (closed) return
        try {
            executor.execute { if (!closed) task() }
        } catch (_: Exception) {
        }
    }

    /**
     * Like [submit], for work that must not be lost (a highlight being saved): it is finished also
     * when the book is closed meanwhile. False when the book is closed already.
     */
    fun keep(task: () -> Unit): Boolean = try {
        executor.execute {
            keeping = true
            try { task() } finally { keeping = false }
        }
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Render thread only, before anything reads text: from here on the pages come from the copy
     * without reading notes, when the file needs one and the engine finds more letters in it.
     */
    private fun readyText() {
        val made = plain ?: return
        plain = null
        val copy = try { made.get() } catch (e: Exception) { null } ?: return
        letGo()
        // judged once for each copy
        val yes = File(copy.path + ".yes")
        val no = File(copy.path + ".no")
        if (no.exists()) return
        var fd: ParcelFileDescriptor? = null
        var r: PdfRenderer? = null
        try {
            fd = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
            r = renderer(fd, password)
            val good = yes.exists() || r.pageCount == pageCount && letters(r) >= letters(renderer)
            try { (if (good) yes else no).createNewFile() } catch (_: Exception) {}
            if (good) {
                val oldR = renderer
                val oldFd = pfd
                renderer = r
                pfd = fd
                r = oldR
                fd = oldFd
            }
        } catch (e: Throwable) {
            Log.w(TAG, "plain copy unreadable", e)
        }
        try { r?.close() } catch (_: Exception) {}
        try { fd?.close() } catch (_: Exception) {}
    }

    private var held: PdfRenderer.Page? = null
    private var heldPage = -1

    /**
     * Render thread only. Runs [task] on [page], which stays open until another page is asked for:
     * opening a page means reading all of it again, and the text view asks many small things of one.
     */
    private inline fun <T> on(page: Int, task: (PdfRenderer.Page) -> T): T {
        val pg = held?.takeIf { heldPage == page } ?: run {
            letGo()
            renderer.openPage(page).also { held = it; heldPage = page }
        }
        return try { task(pg) } catch (e: Throwable) { letGo(); throw e }
    }

    private fun letGo() {
        try { held?.close() } catch (_: Exception) {}
        held = null
        heldPage = -1
    }

    /** Render thread only. The text of [page], [pg] being that page, open. */
    private fun textOf(page: Int, pg: PdfRenderer.Page): PageText {
        lastText?.let { if (it.first == page) return it.second }
        val t = PageText(pg.textContents.joinToString("") { it.text ?: "" }) { i -> piece(pg, i, i + 1)?.let { p -> p.joinToString("") { it.text ?: "" } } }
        lastText = page to t
        return t
    }

    /** What the engine has for its characters [a] until [b] of [pg]. */
    private fun piece(pg: PdfRenderer.Page, a: Int, b: Int) =
        pg.selectContent(SelectionBoundary(a), SelectionBoundary(b))?.selectedTextContents

    private fun box(pg: PdfRenderer.Page, i: Int) =
        piece(pg, i, i + 1)?.firstOrNull()?.bounds?.firstOrNull()?.let { floatArrayOf(it.left, it.top, it.right, it.bottom) }

    /** Render thread only. Fills white first, then draws the page through [m] (page points -> bitmap px). */
    fun render(bmp: Bitmap, page: Int, m: Matrix): Boolean {
        if (closing) return false
        return try {
            bmp.eraseColor(Color.WHITE)
            on(page) { if (it.damaged) false else { it.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); true } }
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
     * [tight] trims harder on every side:
     *  - top / bottom: running headers, page numbers and footer lines (thin, separate bands at
     *    the very top or bottom of a page) are cut away;
     *  - left / right: one unusually wide sample page (a big table or figure) no longer widens
     *    every page; the second-widest page decides;
     *  - only a hairline of padding is kept.
     *
     * Returns 8 floats: normalized l,t,r,b for even-index pages, then for odd-index pages;
     * or null when there is nothing worth trimming.
     */
    fun computeCrop(tight: Boolean = false): FloatArray? {
        val n = pageCount
        if (n == 0) return null
        val boxes = arrayOfNulls<FloatArray>(2)
        for (parity in 0..1) {
            // the cover usually bleeds to the edges, so leave it out
            val idx = (0 until n).filter { it % 2 == parity && (n < 4 || it != 0) }
            val samples = if (idx.size <= 12) idx else (0 until 12).map { idx[it * (idx.size - 1) / 11] }.distinct()
            val found = ArrayList<FloatArray>()
            for (i in samples) {
                if (closing) return null
                contentBox(i, tight)?.let { found += it }
            }
            if (found.isEmpty()) continue
            val ls = found.map { it[0] }.sorted()
            val rs = found.map { it[2] }.sortedDescending()
            // tight: ignore the single most extreme page on each side (when there are enough samples)
            val k = if (tight && found.size >= 5) 1 else 0
            boxes[parity] = floatArrayOf(ls[k], found.minOf { it[1] }, rs[k], found.maxOf { it[3] })
        }
        val e = boxes[0] ?: boxes[1] ?: return null
        val o = boxes[1] ?: e
        val pad = if (tight) 0.006f else 0.012f
        val t = (minOf(e[1], o[1]) - pad).coerceAtLeast(0f)
        val b = (maxOf(e[3], o[3]) + pad).coerceAtMost(1f)
        val w = (maxOf(e[2] - e[0], o[2] - o[0]) + 2 * pad).coerceAtMost(1f)
        if (w > 0.97f && b - t > 0.97f) return null
        if (w < 0.2f || b - t < 0.2f) return null
        fun place(box: FloatArray): Float = ((box[0] + box[2]) / 2f - w / 2f).coerceIn(0f, 1f - w)
        val le = place(e)
        val lo = place(o)
        return floatArrayOf(le, t, le + w, b, lo, t, lo + w, b)
    }

    /**
     * Render thread only. Normalized l,t,r,b of the ink on one page, or null if blank.
     * With [tight], thin isolated bands at the top/bottom edge (headers, rules, page numbers,
     * footers) are left out, and the sides are measured on the remaining body only.
     */
    private fun contentBox(i: Int, tight: Boolean): FloatArray? {
        val bmp = renderWhole(i, 260) ?: return null
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val rowMin = IntArray(h) { w }
        val rowMax = IntArray(h) { -1 }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val c = px[row + x]
                val lum = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
                if (lum < 200) {
                    if (x < rowMin[y]) rowMin[y] = x
                    if (x > rowMax[y]) rowMax[y] = x
                }
            }
        }
        // bands of inked rows, joined across the small gaps between lines of text
        val joinGap = maxOf(2, (h * 0.012f).toInt())
        val bands = ArrayList<IntArray>()
        var y = 0
        while (y < h) {
            if (rowMax[y] < 0) { y++; continue }
            var end = y
            var gap = 0
            var k = y + 1
            while (k < h) {
                if (rowMax[k] >= 0) { end = k; gap = 0 } else if (++gap > joinGap) break
                k++
            }
            bands += intArrayOf(y, end)
            y = end + 1
        }
        if (bands.isEmpty()) return null
        if (tight && bands.size >= 2) {
            val thin = h * 0.045f
            val sep = h * 0.012f
            val zone = h * 0.16f
            repeat(3) {
                if (bands.size >= 2) {
                    val b0 = bands[0]; val b1 = bands[1]
                    if (b0[1] < zone && b0[1] - b0[0] < thin && b1[0] - b0[1] > sep) bands.removeAt(0)
                }
                if (bands.size >= 2) {
                    val bl = bands[bands.size - 1]; val bp = bands[bands.size - 2]
                    if (bl[0] > h - zone && bl[1] - bl[0] < thin && bl[0] - bp[1] > sep) bands.removeAt(bands.size - 1)
                }
            }
        }
        val top = bands.first()[0]
        val bottom = bands.last()[1]
        var minX = w
        var maxX = -1
        for (r in top..bottom) {
            if (rowMax[r] < 0) continue
            if (rowMin[r] < minX) minX = rowMin[r]
            if (rowMax[r] > maxX) maxX = rowMax[r]
        }
        if (maxX < 0) return null
        return floatArrayOf(minX / w.toFloat(), top / h.toFloat(), (maxX + 1) / w.toFloat(), (bottom + 1) / h.toFloat())
    }

    // ---------------------------------------------------------------------------------
    // Text selection (Android 15's PDF engine). Render thread only.
    // ---------------------------------------------------------------------------------

    /** The word under ([x], [y]) in page points, or null when there is no text there (e.g. a scan). */
    fun selectWord(page: Int, x: Float, y: Float): TextSel? {
        val pt = Point(x.roundToInt(), y.roundToInt())
        // the same point as start and stop asks PDFium for the whole word at that point
        return select(page) { it.selectContent(SelectionBoundary(pt), SelectionBoundary(pt)) }
    }

    /** All the words of [page]. */
    fun selectAll(page: Int): TextSel? {
        if (!hasText(page)) return null
        val n = try { on(page) { pg -> textOf(page, pg).text.length } } catch (e: Throwable) { Log.w(TAG, "select all failed p=$page", e); return null }
        return selectRange(page, 0, n)
    }

    /** The characters [start] until [stop] of [page]'s text. */
    fun selectRange(page: Int, start: Int, stop: Int): TextSel? {
        val from = minOf(start, stop)
        val to = maxOf(start, stop)
        val s = select(page) { pg -> textOf(page, pg).let { t -> pg.selectContent(SelectionBoundary(t.number(from)), SelectionBoundary(t.number(to))) } } ?: return null
        return TextSel(page, from, to, s.text, s.rects, s.startRtl, s.stopRtl)
    }

    /**
     * Which characters of [page]'s text (end exclusive) are the [words] picked there with the boxes
     * [rects]: the engine doesn't say. Null when they can't be told.
     */
    fun locate(page: Int, words: String, rects: FloatArray): IntRange? {
        if (closing || page !in 0 until pageCount) return null
        readyText()
        val w = pw[page]
        val h = ph[page]
        // a point of room: the engine rounds its boxes
        val boxes = (0 until rects.size / 4).map { floatArrayOf(rects[it * 4] * w - 1, rects[it * 4 + 1] * h - 1, rects[it * 4 + 2] * w + 1, rects[it * 4 + 3] * h + 1) }
        return try {
            on(page) { pg -> textOf(page, pg).locate(words, boxes) { box(pg, it) } }
        } catch (e: Throwable) {
            Log.w(TAG, "locate failed p=$page", e)
            null
        }
    }

    /** Everything between two points (page points), for pages where character indices are unavailable. */
    fun selectBetween(page: Int, x0: Float, y0: Float, x1: Float, y1: Float): TextSel? =
        select(page) { it.selectContent(SelectionBoundary(Point(x0.roundToInt(), y0.roundToInt())), SelectionBoundary(Point(x1.roundToInt(), y1.roundToInt()))) }

    /**
     * Render thread only. Text from a few pages spread through the book (the opening pages
     * alone are often a cover, or a copyright page in another language), or null if the engine
     * can't read text.
     */
    private fun sampleText(): String? {
        val n = pageCount
        if (n == 0) return ""
        val pages = (listOf(0, 1, 2) + listOf(10, 25, 40, 55, 70, 85).map { it * n / 100 }).filter { it in 0 until n }.distinct()
        val sb = StringBuilder()
        return try {
            for (i in pages) {
                if (closing || sb.length > 12000) break
                try {
                    on(i) { pg -> pg.textContents.forEach { sb.append(it.text ?: "").append(' ') } }
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "no text sample from p=$i", e) // a damaged page
                }
            }
            sb.toString()
        } catch (e: Throwable) {
            Log.w(TAG, "text sample failed", e)
            if (sb.isEmpty()) null else sb.toString()
        }
    }

    /**
     * Render thread only. The places [key] (folded with [Find]) appears on [page], at most [max];
     * or null when the page has no text at all (a scan). [typed]: the words as typed, for the
     * engine's own search, whose boxes are used when it finds the same matches; otherwise
     * (Arabic with vowel marks, say) the boxes come from selecting the characters matched.
     */
    fun find(page: Int, key: String, typed: String, max: Int): List<Hit>? {
        if (closing || page !in 0 until pageCount) return emptyList()
        readyText()
        return try {
            on(page) { pg ->
                val text = pg.textContents.joinToString("") { it.text ?: "" }
                if (text.isBlank()) return null
                val spots = Find.spots(Find.fold(text), text, key, max)
                if (spots.isEmpty()) return emptyList()
                val engine = try { pg.searchText(typed) } catch (e: Throwable) { emptyList() }
                val w = pw[page]
                val h = ph[page]
                spots.mapIndexed { i, s ->
                    val boxes = if (engine.size == spots.size) engine[i].bounds else try {
                        val t = textOf(page, pg)
                        piece(pg, t.number(s.start), t.number(s.end))?.flatMap { it.bounds ?: emptyList() }
                    } catch (e: Throwable) {
                        null
                    }
                    val rects = ArrayList<Float>()
                    for (r in boxes ?: emptyList()) {
                        if (r.width() <= 0f || r.height() <= 0f) continue
                        rects += (r.left / w).coerceIn(0f, 1f); rects += (r.top / h).coerceIn(0f, 1f)
                        rects += (r.right / w).coerceIn(0f, 1f); rects += (r.bottom / h).coerceIn(0f, 1f)
                    }
                    val p = Find.passage(text, s)
                    Hit(page, i, spots.size, s.start / text.length.toFloat(), p[0], p[1], p[2], rects.toFloatArray(), s.start, s.end)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "find failed p=$page", e)
            emptyList()
        }
    }

    /** Render thread only. The printed lines of [page], each with its box, in the order the PDF holds them. */
    fun lines(page: Int): List<PdfLine> {
        if (closing || page !in 0 until pageCount) return emptyList()
        readyText()
        return try {
            on(page) { pg ->
                val t = textOf(page, pg)
                val text = t.text
                PdfLine.split(text).mapNotNull { at ->
                    val boxes = piece(pg, t.number(at.first), t.number(at.last + 1))?.flatMap { it.bounds ?: emptyList() } ?: return@mapNotNull null
                    var words = PdfLine.spaced(text.substring(at.first, at.last + 1)) { i ->
                        box(pg, t.number(at.first + i))?.let { floatArrayOf(it[0], it[2]) }
                    }
                    if (TextDir.hasRtl(words)) words = TextDir.mendWords(words) { i ->
                        box(pg, t.number(at.first + i))?.let { floatArrayOf(it[0], it[2]) }
                    }
                    PdfLine.of(words, at.first, boxes.map { floatArrayOf(it.left, it.top, it.right, it.bottom) })
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "lines failed p=$page", e)
            emptyList()
        }
    }

    /** Render thread only. The boxes of single characters of [page]'s text (page points). */
    fun boxes(page: Int, chars: List<Int>): List<FloatArray?> {
        if (closing || chars.isEmpty() || page !in 0 until pageCount) return chars.map { null }
        readyText()
        return try {
            on(page) { pg ->
                val t = textOf(page, pg)
                chars.map { if (it in t.text.indices) box(pg, t.number(it)) else null }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "boxes failed p=$page", e)
            chars.map { null }
        }
    }

    /** Render thread only. Where the pictures on [page] are (page points), [words] being its lines. */
    fun pictures(page: Int, words: List<PdfLine>): List<FloatArray> {
        val bmp = try { renderWhole(page, 400) } catch (e: Throwable) { null } ?: return emptyList()
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val found = PictureFinder.find(px, bmp.width, bmp.height, bmp.width / pw[page], words)
        bmp.recycle()
        return found
    }

    /** Render thread only. The part of [page] inside [box] (page points), [scale] pixels to the point. */
    fun renderPart(page: Int, box: FloatArray, scale: Float): Bitmap? {
        val w = ((box[2] - box[0]) * scale).roundToInt().coerceAtLeast(1)
        val h = ((box[3] - box[1]) * scale).roundToInt().coerceAtLeast(1)
        val bmp = try { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) } catch (e: Throwable) { return null }
        val m = Matrix().apply { setTranslate(-box[0], -box[1]); postScale(scale, scale) }
        return if (render(bmp, page, m)) bmp else null
    }

    /** From any other thread: run [task] on the render thread and wait for what it gives (null once closing). */
    fun <T> call(task: () -> T): T? = try {
        executor.submit(java.util.concurrent.Callable { if (closed) null else task() }).get()
    } catch (e: Exception) {
        null
    }

    /** Whether [page] has any text at all (scanned pages don't). */
    fun hasText(page: Int): Boolean {
        if (closing || page !in 0 until pageCount) return false
        readyText()
        return try {
            on(page) { pg -> pg.textContents.any { !it.text.isNullOrBlank() } }
        } catch (e: Throwable) {
            false
        }
    }

    private fun select(page: Int, ask: (PdfRenderer.Page) -> PageSelection?): TextSel? {
        if (closing || page !in 0 until pageCount) return null
        readyText()
        return try {
            on(page) { pg -> ask(pg)?.let { textSel(page, it, pw[page], ph[page]) } }
        } catch (e: Throwable) {
            // older engines without text support, or a page PDFium can't read
            Log.w(TAG, "select failed p=$page", e)
            null
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try {
            executor.execute {
                letGo()
                try { renderer.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        }
        executor.shutdown()
    }
}

/**
 * The engine's [s] on [page] as a [TextSel]: its text and boxes normalized to the page ([w]×[h]
 * points). Null when nothing readable was picked.
 */
fun textSel(page: Int, s: PageSelection, w: Float, h: Float): TextSel? {
    val parts = s.selectedTextContents ?: return null
    val text = parts.joinToString(" ") { it.text ?: "" }.replace(Regex("\\s+"), " ").trim()
    val rects = ArrayList<Float>()
    for (part in parts) for (r in part.bounds ?: emptyList()) {
        if (r.width() <= 0f || r.height() <= 0f) continue
        rects += (r.left / w).coerceIn(0f, 1f); rects += (r.top / h).coerceIn(0f, 1f)
        rects += (r.right / w).coerceIn(0f, 1f); rects += (r.bottom / h).coerceIn(0f, 1f)
    }
    if (text.isEmpty() || rects.isEmpty()) return null
    // Which way the text runs at each end, so the handles sit on the right ends of Arabic lines.
    // The engine reports it; the letters themselves are the fallback.
    val startRtl = s.start?.isRtl == true || TextDir.first(text) == true
    val stopRtl = s.stop?.isRtl == true || TextDir.last(text) == true
    return TextSel(page, s.start?.index ?: -1, s.stop?.index ?: -1, text, rects.toFloatArray(), startRtl, stopRtl)
}
