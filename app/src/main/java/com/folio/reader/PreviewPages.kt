package com.folio.reader

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import android.util.LruCache
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Magnifier
import android.widget.OverScroller
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A PDF kept open for the quick preview. Every call to the renderer runs on [io] (one thread),
 * results come back on the main thread.
 */
class PreviewPdf(
    private val io: ExecutorService,
    private var pfd: ParcelFileDescriptor,
    private var renderer: PdfRenderer,
    /** Page sizes in points. */
    val pw: FloatArray,
    val ph: FloatArray,
    /** Where a copy to read the text from can be made for a moment. */
    private val dir: File,
    /** The file once more, to make that copy from: the renderer keeps [pfd] to itself. */
    private var again: ParcelFileDescriptor?,
) {
    val pageCount get() = pw.size
    private var textReady = false
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false

    companion object {
        /** Any background thread. Opens the PDF and reads every page's size; throws SecurityException when it has a password. */
        fun open(io: ExecutorService, pfd: ParcelFileDescriptor, dir: File): PreviewPdf {
            val again = try { pfd.dup() } catch (_: Exception) { null }
            val r = try { PdfRenderer(pfd) } catch (e: Throwable) { try { pfd.close() } catch (_: Exception) {}; try { again?.close() } catch (_: Exception) {}; throw e }
            try {
                val n = r.pageCount
                val w = FloatArray(n)
                val h = FloatArray(n)
                for (i in 0 until n) r.openPage(i).use { pg -> w[i] = max(1, pg.width).toFloat(); h[i] = max(1, pg.height).toFloat() }
                return PreviewPdf(io, pfd, r, w, h, dir, again)
            } catch (e: Throwable) {
                try { r.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
                try { again?.close() } catch (_: Exception) {}
                throw e
            }
        }
    }

    /** Draws [page] into a new [w]×[h] bitmap through [m] (page points to bitmap pixels); [cb] gets null on failure. */
    fun render(page: Int, w: Int, h: Int, m: Matrix, cb: (Bitmap?) -> Unit) {
        if (closed) return
        try {
            io.execute {
                val bmp = if (closed) null else try {
                    renderer.openPage(page).use { pg ->
                        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                            b.eraseColor(Color.WHITE)
                            pg.render(b, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                } catch (e: Throwable) {
                    null
                }
                main.post { if (!closed) cb(bmp) }
            }
        } catch (_: Exception) {
            // executor already shut down: the preview is closing
        }
    }

    /** The word at ([x], [y]) in page points, or null when there is no text there (a scan). */
    fun selectWord(page: Int, x: Float, y: Float, cb: (TextSel?) -> Unit) {
        val pt = Point(x.roundToInt(), y.roundToInt())
        // the same point as start and stop asks the engine for the whole word there
        select(page, { SelectionBoundary(pt) }, { SelectionBoundary(pt) }, cb)
    }

    /** Everything between two points on [page] (page points). */
    fun selectBetween(page: Int, from: PointF, to: PointF, cb: (TextSel?) -> Unit) =
        select(page, { SelectionBoundary(Point(from.x.roundToInt(), from.y.roundToInt())) }, { SelectionBoundary(Point(to.x.roundToInt(), to.y.roundToInt())) }, cb)

    private fun select(page: Int, a: () -> SelectionBoundary, b: () -> SelectionBoundary, cb: (TextSel?) -> Unit) {
        if (closed || page !in 0 until pageCount) return
        try {
            io.execute {
                val sel = if (closed) null else try {
                    readyText()
                    renderer.openPage(page).use { pg -> pg.selectContent(a(), b())?.let { textSel(page, it, pw[page], ph[page]) } }
                } catch (e: Throwable) {
                    null
                }
                main.post { if (!closed) cb(sel) }
            }
        } catch (_: Exception) {
        }
    }

    /** On [io], before text is picked: from here on the pages come from a copy that reads right ([PlainPdf]), if the file needs one. */
    private fun readyText() {
        if (textReady) return
        textReady = true
        val from = again ?: return
        val copy = File(dir, "text-${System.nanoTime()}.pdf")
        val whole = File(copy.path + ".in")
        var fd: ParcelFileDescriptor? = null
        var r: PdfRenderer? = null
        try {
            dir.mkdirs()
            val made = try {
                PlainPdf.make(FileInputStream(from.fileDescriptor).channel, copy)
            } catch (e: Exception) {
                // some apps' files can only be read, not mapped into memory
                Log.i("PreviewPdf", "copying the file to read its text: $e")
                copyOf(from, whole)
                FileInputStream(whole).use { PlainPdf.make(it.channel, copy) }
            }
            if (!made) return
            fd = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
            r = PdfRenderer(fd)
            if (r.pageCount == pageCount && PdfDoc.letters(r) >= PdfDoc.letters(renderer)) {
                val oldR = renderer
                val oldFd = pfd
                renderer = r
                pfd = fd
                r = oldR
                fd = oldFd
            }
        } catch (e: Throwable) {
            // the file as it is will do
            Log.w("PreviewPdf", "no plain copy", e)
        } finally {
            whole.delete()
            again = null
            try { from.close() } catch (_: Exception) {}
            // gone from the folder at once; the renderer keeps it until it closes
            copy.delete()
            try { r?.close() } catch (_: Exception) {}
            try { fd?.close() } catch (_: Exception) {}
        }
    }

    /** Reads [from] at fixed places, so that the renderer's own place in it doesn't move. */
    private fun copyOf(from: ParcelFileDescriptor, to: File) = FileOutputStream(to).use { out ->
        val b = ByteArray(1 shl 18)
        var at = 0L
        while (true) {
            val n = Os.pread(from.fileDescriptor, b, 0, b.size, at)
            if (n <= 0) break
            out.write(b, 0, n)
            at += n
        }
    }

    fun close() {
        closed = true
        try {
            io.execute {
                try { again?.close() } catch (_: Exception) {}
                try { renderer.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            try { renderer.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
            try { again?.close() } catch (_: Exception) {}
        }
    }
}

/**
 * The quick preview's pages: all of them one under the other, scrolled with a finger, zoomed
 * with two fingers or a double tap. Pages are drawn at fit-width size as they come into view;
 * once a zoom settles, the part of each page on screen is drawn again sharp at that zoom.
 */
@SuppressLint("ViewConstructor")
class PreviewPagesView(context: Context, private val doc: PreviewPdf, private val c: CalmColors) : View(context) {

    private companion object {
        const val MAX_ZOOM = 6f
        const val DOUBLE_TAP_ZOOM = 2.5f
    }

    private val pad = context.dpf(12f)
    private val gap = context.dpf(10f)

    // layout at zoom 1: page tops and the fit width
    private var baseW = 0f
    private var tops = FloatArray(0)
    private var heights = FloatArray(0)
    private var contentH = 0f

    private var zoom = 1f
    private var sx = 0f // scroll, in zoomed pixels
    private var sy = 0f

    private val base = object : LruCache<Int, Bitmap>((Runtime.getRuntime().maxMemory() / 10).toInt()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val pending = HashSet<Int>()
    private var baseWidthPx = 0

    /** Sharp pieces for the current zoom: page, where it sits (zoomed content pixels), bitmap. */
    private class Tile(val page: Int, val zoom: Float, val gen: Int, val rect: RectF, val bmp: Bitmap)
    private val tiles = ArrayList<Tile>()
    private var tileGen = 0

    private val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1A000000 }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB3202622.toInt() }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = context.dpf(12.5f)
        typeface = CalmType.medium
        textAlign = Paint.Align.CENTER
    }
    private var pillAlpha = 0f
    private var pillAnim: ValueAnimator? = null
    private val hidePill = Runnable {
        pillAnim?.cancel()
        pillAnim = ValueAnimator.ofFloat(pillAlpha, 0f).apply {
            duration = 250
            addUpdateListener { pillAlpha = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    // ---------------- picking text ----------------
    /** Picked text: [text] null = nothing picked any more. [anchor] is in this view's coordinates. */
    var onPick: ((text: String?, anchor: RectF?) -> Unit)? = null
    private var selection: TextSel? = null
    /** The part that stays picked while the finger (or a handle) moves the other end. */
    private var selAnchor: TextSel? = null
    /** Where the end of the picked text that stays put is, in page points. */
    private var selAnchorPt = PointF()
    /** The finger is down and moving one end of [selection]. */
    private var picking = false
    private var selBusy = false
    private var selPending: PointF? = null
    private var selGen = 0
    private var loupe: Magnifier? = null
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x667FB0F0 }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3C7FD9.toInt() }

    private val scroller = OverScroller(context)
    private var zoomAnim: ValueAnimator? = null
    private var scaling = false
    /** A double tap that turned into a drag (one-finger zoom) does not also toggle the zoom. */
    private var quickScaled = false
    private val settle = Runnable { requestTiles() }

    private val r = RectF()
    private val src = Rect()

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            scaling = true
            quickScaled = true
            zoomAnim?.cancel()
            scroller.forceFinished(true)
            return true
        }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomAround(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            scheduleTiles()
        }
    }).apply { isQuickScaleEnabled = true }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaling) return true
            scrollTo(sx + dx, sy + dy)
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaling) return true
            scroller.fling(sx.roundToInt(), sy.roundToInt(), -vx.roundToInt(), -vy.roundToInt(),
                0, maxSx().roundToInt(), 0, maxSy().roundToInt())
            postInvalidateOnAnimation()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (scaling) return
            beginPick(e.x, e.y)
        }
        override fun onDoubleTap(e: MotionEvent) = true
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> quickScaled = false
                MotionEvent.ACTION_UP -> if (!quickScaled) animateZoom(if (zoom > 1.2f) 1f else DOUBLE_TAP_ZOOM, e.x, e.y)
            }
            return true
        }
    })

    init {
        contentDescription = context.resources.getQuantityString(R.plurals.pages_count, doc.pageCount, doc.pageCount)
    }

    // ---------------------------------------------------------------------------------------
    // Layout and scrolling
    // ---------------------------------------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // show "1 / 12" for a moment, so it is clear there is more to scroll to
        post { showPill(); invalidate() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val n = doc.pageCount
        baseW = max(1f, w - 2 * pad)
        tops = FloatArray(n)
        heights = FloatArray(n)
        var y = pad
        for (i in 0 until n) {
            tops[i] = y
            heights[i] = baseW * doc.ph[i] / doc.pw[i]
            y += heights[i] + gap
        }
        contentH = y - gap + pad
        val px = baseW.roundToInt()
        if (px != baseWidthPx) { baseWidthPx = px; base.evictAll(); pending.clear() }
        dropTiles()
        scrollTo(sx, sy)
    }

    private fun contentW() = width * zoom
    private fun maxSx() = max(0f, contentW() - width)
    private fun maxSy() = max(0f, contentH * zoom - height)

    /** Content shorter than the box (one small page) sits in the middle of it. */
    private fun offsetY() = if (contentH * zoom < height) (height - contentH * zoom) / 2f else 0f

    private fun scrollTo(x: Float, y: Float) {
        val nx = x.coerceIn(0f, maxSx())
        val ny = y.coerceIn(0f, maxSy())
        val moved = abs(nx - sx) > 0.5f || abs(ny - sy) > 0.5f
        sx = nx; sy = ny
        if (moved) { showPill(); scheduleTiles() }
        invalidate()
    }

    private fun zoomAround(z: Float, fx: Float, fy: Float) {
        val nz = z.coerceIn(1f, MAX_ZOOM)
        if (nz == zoom) return
        // keep the content under the fingers where it is
        val cx = (sx + fx) / zoom
        val cy = (sy + fy - offsetY()) / zoom
        zoom = nz
        sx = cx * zoom - fx
        sy = cy * zoom - fy + offsetY()
        scrollTo(sx, sy)
        invalidate()
    }

    private fun animateZoom(to: Float, fx: Float, fy: Float) {
        zoomAnim?.cancel()
        zoomAnim = ValueAnimator.ofFloat(zoom, to).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { zoomAround(it.animatedValue as Float, fx, fy) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { scheduleTiles() }
            })
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        if (e.actionMasked == MotionEvent.ACTION_DOWN && selection != null && !picking) {
            // on a handle: move that end; anywhere else: put the picked words down, then scroll as usual
            val which = handleAt(e.x, e.y)
            if (which != 0) { startHandleDrag(which); return true }
            clearPick()
        }
        if (picking) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1) { showLoupe(e.x, e.y); extendPick(e.x, e.y) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    picking = false
                    hideLoupe()
                    if (!selBusy) finishPick()
                }
            }
            return true
        }
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTo(scroller.currX.toFloat(), scroller.currY.toFloat())
            postInvalidateOnAnimation()
        }
    }

    private fun showPill() {
        if (doc.pageCount < 2) return
        pillAnim?.cancel()
        pillAlpha = 1f
        removeCallbacks(hidePill)
        postDelayed(hidePill, 1200)
    }

    // ---------------------------------------------------------------------------------------
    // Picking text: press and hold a word, slide to pick more, drag a handle to change it
    // ---------------------------------------------------------------------------------------

    /** The page under view point ([x], [y]) and the point on it in page points, or null between pages. */
    private fun pagePoint(x: Float, y: Float, page: Int = -1): Pair<Int, PointF>? {
        if (tops.isEmpty()) return null
        val cx = (sx + x) / zoom - pad
        val cy = (sy + y - offsetY()) / zoom
        val i = if (page >= 0) page else tops.indices.firstOrNull { cy >= tops[it] && cy <= tops[it] + heights[it] } ?: return null
        val fx = (cx / baseW).coerceIn(0f, 1f)
        val fy = ((cy - tops[i]) / heights[i]).coerceIn(0f, 1f)
        return i to PointF(fx * doc.pw[i], fy * doc.ph[i])
    }

    /** View x of normalized page x [nx] on page [p]; view y of normalized [ny]. */
    private fun vx(nx: Float) = (pad + nx * baseW) * zoom - sx
    private fun vy(p: Int, ny: Float) = (tops[p] + ny * heights[p]) * zoom - sy + offsetY()

    private fun beginPick(x: Float, y: Float) {
        val (page, pt) = pagePoint(x, y) ?: return
        val g = ++selGen
        selAnchorPt = pt
        picking = true
        selBusy = true
        doc.selectWord(page, pt.x, pt.y) { w ->
            if (g != selGen) return@selectWord
            selBusy = false
            if (w == null) { picking = false; hideLoupe(); return@selectWord }
            selection = w
            selAnchor = w
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            invalidate()
            val p = selPending
            selPending = null
            if (p != null) extendPick(p.x, p.y) else if (!picking) finishPick()
        }
        showLoupe(x, y)
    }

    /** Move the free end of the picked text to the word under the finger (on the same page). */
    private fun extendPick(x: Float, y: Float) {
        val anchor = selAnchor ?: run { selPending = PointF(x, y); return }
        if (selBusy) { selPending = PointF(x, y); return }
        val (page, pt) = pagePoint(x, y, anchor.page) ?: return
        val g = selGen
        selBusy = true
        doc.selectWord(page, pt.x, pt.y) { w ->
            if (g != selGen) return@selectWord
            // between words: keep what is picked
            if (w == null) { selBusy = false; afterStep(); return@selectWord }
            doc.selectBetween(page, selAnchorPt, pt) { r ->
                if (g != selGen) return@selectBetween
                selBusy = false
                if (r != null) { selection = r; invalidate() }
                afterStep()
            }
        }
    }

    private fun afterStep() {
        val p = selPending
        selPending = null
        if (p != null) extendPick(p.x, p.y) else if (!picking) finishPick()
    }

    private fun finishPick() {
        val sel = selection ?: return
        val n = sel.rects.size
        val anchor = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        var i = 0
        while (i + 3 < n) {
            anchor.union(vx(sel.rects[i]), vy(sel.page, sel.rects[i + 1]), vx(sel.rects[i + 2]), vy(sel.page, sel.rects[i + 3]))
            i += 4
        }
        onPick?.invoke(sel.text, anchor)
    }

    /** Put the picked words down. */
    fun clearPick(notify: Boolean = true) {
        val had = selection != null || picking
        selGen++
        selection = null; selAnchor = null; picking = false; selBusy = false; selPending = null
        hideLoupe()
        if (had) {
            invalidate()
            if (notify) onPick?.invoke(null, null)
        }
    }

    fun hasPick() = selection != null

    private fun startEdge(sel: TextSel) = if (sel.startRtl) sel.rects[2] else sel.rects[0]
    private fun endEdge(sel: TextSel): Float { val n = sel.rects.size; return if (sel.stopRtl) sel.rects[n - 4] else sel.rects[n - 2] }

    /** -1 = on the start handle, 1 = on the end handle, 0 = neither. */
    private fun handleAt(x: Float, y: Float): Int {
        val sel = selection ?: return 0
        val n = sel.rects.size
        if (n < 4) return 0
        val reach = context.dpf(30f)
        if (hypot(x - vx(endEdge(sel)), y - vy(sel.page, sel.rects[n - 1]) - context.dpf(8f)) < reach) return 1
        if (hypot(x - vx(startEdge(sel)), y - vy(sel.page, sel.rects[3]) - context.dpf(8f)) < reach) return -1
        return 0
    }

    /** Start dragging one handle: the other end stays put. */
    private fun startHandleDrag(which: Int) {
        val sel = selection ?: return
        val n = sel.rects.size
        if (n < 4) return
        selAnchor = sel
        // just inside the end that stays, on the side the text starts / ends
        val w = doc.pw[sel.page]
        val h = doc.ph[sel.page]
        selAnchorPt = if (which > 0) PointF(startEdge(sel) * w + (if (sel.startRtl) -0.5f else 0.5f), (sel.rects[1] + sel.rects[3]) / 2f * h)
        else PointF(endEdge(sel) * w + (if (sel.stopRtl) 0.5f else -0.5f), (sel.rects[n - 3] + sel.rects[n - 1]) / 2f * h)
        selGen++
        selBusy = false
        selPending = null
        picking = true
        onPick?.invoke(null, null)
    }

    private fun showLoupe(x: Float, y: Float) {
        val m = loupe ?: Magnifier.Builder(this)
            .setSize(context.dp(150), context.dp(56))
            .setInitialZoom(1.6f)
            .setCornerRadius(context.dpf(28f))
            .setElevation(context.dpf(6f))
            .setDefaultSourceToMagnifierOffset(0, -context.dp(52))
            .build().also { loupe = it }
        m.show(x.coerceIn(0f, width.toFloat()), y.coerceIn(0f, height.toFloat()))
    }

    private fun hideLoupe() {
        loupe?.dismiss()
    }

    private fun drawPick(canvas: Canvas) {
        val sel = selection ?: return
        val n = sel.rects.size
        if (n < 4) return
        val p = sel.page
        var i = 0
        while (i + 3 < n) {
            canvas.drawRect(vx(sel.rects[i]), vy(p, sel.rects[i + 1]), vx(sel.rects[i + 2]), vy(p, sel.rects[i + 3]), selPaint)
            i += 4
        }
        if (picking) return
        val rad = context.dpf(6f)
        val one = context.dpf(1f)
        val x0 = vx(startEdge(sel)); val y0 = vy(p, sel.rects[3])
        val x1 = vx(endEdge(sel)); val y1 = vy(p, sel.rects[n - 1])
        canvas.drawRect(x0 - one, vy(p, sel.rects[1]), x0 + one, y0, handlePaint)
        canvas.drawCircle(x0, y0 + rad, rad, handlePaint)
        canvas.drawRect(x1 - one, vy(p, sel.rects[n - 3]), x1 + one, y1, handlePaint)
        canvas.drawCircle(x1, y1 + rad, rad, handlePaint)
    }

    // ---------------------------------------------------------------------------------------
    // Drawing
    // ---------------------------------------------------------------------------------------

    private fun visiblePages(): IntRange {
        if (tops.isEmpty()) return IntRange.EMPTY
        val top = (sy - offsetY()) / zoom
        val bottom = top + height / zoom
        // binary search for the first page whose bottom is below the top edge
        var lo = 0; var hi = tops.size - 1
        while (lo < hi) { val mid = (lo + hi) / 2; if (tops[mid] + heights[mid] < top) lo = mid + 1 else hi = mid }
        val first = lo
        var last = first
        while (last + 1 < tops.size && tops[last + 1] < bottom) last++
        return first..last
    }

    override fun onDraw(canvas: Canvas) {
        if (tops.isEmpty()) return
        val vis = visiblePages()
        canvas.save()
        canvas.translate(-sx, -sy + offsetY())
        for (i in vis) {
            r.set(pad * zoom, tops[i] * zoom, (pad + baseW) * zoom, (tops[i] + heights[i]) * zoom)
            val rad = context.dpf(4f)
            canvas.drawRoundRect(r.left, r.top + context.dpf(1.5f), r.right, r.bottom + context.dpf(1.5f), rad, rad, shadowPaint)
            canvas.drawRoundRect(r, rad, rad, pagePaint)
            val b = base.get(i)
            if (b != null) {
                src.set(0, 0, b.width, b.height)
                canvas.drawBitmap(b, src, r, bmpPaint)
            } else {
                requestBase(i)
            }
        }
        for (t in tiles) if (t.zoom == zoom && t.page in vis) canvas.drawBitmap(t.bmp, null, t.rect, bmpPaint)
        canvas.restore()
        // load the pages just past the edges too, so scrolling finds them ready
        if (!vis.isEmpty()) {
            if (vis.first > 0) requestBase(vis.first - 1)
            if (vis.last + 1 < doc.pageCount) requestBase(vis.last + 1)
        }
        drawPick(canvas)
        drawPill(canvas, vis)
    }

    private fun drawPill(canvas: Canvas, vis: IntRange) {
        if (pillAlpha <= 0f || vis.isEmpty()) return
        // the page most of the box shows
        val mid = (sy - offsetY() + height / 2f) / zoom
        var page = vis.first
        for (i in vis) if (tops[i] <= mid) page = i
        val label = "${page + 1} / ${doc.pageCount}"
        val tw = pillText.measureText(label)
        val h = context.dpf(26f)
        val w = tw + context.dpf(22f)
        val cx = width / 2f
        val bottom = height - context.dpf(12f)
        pillPaint.alpha = (0xB3 * pillAlpha).toInt()
        pillText.alpha = (255 * pillAlpha).toInt()
        canvas.drawRoundRect(cx - w / 2, bottom - h, cx + w / 2, bottom, h / 2, h / 2, pillPaint)
        val fm = pillText.fontMetrics
        canvas.drawText(label, cx, bottom - h / 2 - (fm.ascent + fm.descent) / 2, pillText)
    }

    // ---------------------------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------------------------

    private fun requestBase(i: Int) {
        if (baseWidthPx <= 0 || base.get(i) != null || !pending.add(i)) return
        val w = baseWidthPx
        val h = (w * doc.ph[i] / doc.pw[i]).roundToInt().coerceIn(1, 4 * w)
        val m = Matrix().apply { setScale(w / doc.pw[i], h / doc.ph[i]) }
        val forWidth = baseWidthPx
        doc.render(i, w, h, m) { bmp ->
            pending.remove(i)
            if (bmp != null && forWidth == baseWidthPx) { base.put(i, bmp); invalidate() }
        }
    }

    private fun scheduleTiles() {
        removeCallbacks(settle)
        postDelayed(settle, 220)
    }

    private fun dropTiles() {
        tileGen++
        tiles.clear()
    }

    /**
     * Once still, draws the part of each visible page that is on screen sharp at this zoom. The
     * pieces drawn before stay up (they are still in the right place) until the new ones land.
     */
    private fun requestTiles() {
        if (scaling || zoomAnim?.isRunning == true || !scroller.isFinished) { scheduleTiles(); return }
        val gen = ++tileGen
        tiles.removeAll { it.zoom != zoom }
        if (zoom < 1.15f || width == 0) { tiles.clear(); invalidate(); return }
        val z = zoom
        for (i in visiblePages()) {
            // the page on screen, in zoomed content pixels, cut to the visible box
            val page = RectF(pad * z, tops[i] * z, (pad + baseW) * z, (tops[i] + heights[i]) * z)
            val view = RectF(sx, sy - offsetY(), sx + width, sy - offsetY() + height)
            val cut = RectF()
            if (!cut.setIntersect(page, view)) continue
            val left = cut.left.toInt(); val top = cut.top.toInt()
            val w = (cut.right.toInt() - left).coerceAtLeast(1)
            val h = (cut.bottom.toInt() - top).coerceAtLeast(1)
            val m = Matrix().apply {
                setScale(page.width() / doc.pw[i], page.height() / doc.ph[i])
                postTranslate(page.left - left, page.top - top)
            }
            doc.render(i, w, h, m) { bmp ->
                if (bmp == null) return@render
                if (gen != tileGen || z != zoom) { bmp.recycle(); return@render }
                tiles.removeAll { it.page == i && it.gen != gen }
                tiles += Tile(i, z, gen, RectF(left.toFloat(), top.toFloat(), (left + w).toFloat(), (top + h).toFloat()), bmp)
                invalidate()
            }
        }
    }
}
