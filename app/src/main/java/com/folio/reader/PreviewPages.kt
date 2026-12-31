package com.folio.reader

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.ActivityManager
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
import android.os.SystemClock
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
    /** Page sizes in points: for a page not [known] yet, the size of one before it. */
    val pw: FloatArray,
    val ph: FloatArray,
    /** Pages whose size has been read. Main thread. */
    private val known: BooleanArray,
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
        /** So many pages are measured before the first one shows; the others when they are about to be seen. */
        private const val FIRST = 4
        /** When none of so many pages can be read, the file is taken for unreadable. */
        private const val TRIES = 20

        /**
         * Any background thread. Opens the PDF; throws SecurityException when it has a password.
         * Telling a page's size means reading all of it, so a long book's are not all asked for here.
         */
        fun open(io: ExecutorService, pfd: ParcelFileDescriptor, dir: File): PreviewPdf {
            val again = try { pfd.dup() } catch (_: Exception) { null }
            val r = try { PdfRenderer(pfd) } catch (e: Throwable) { try { pfd.close() } catch (_: Exception) {}; try { again?.close() } catch (_: Exception) {}; throw e }
            try {
                val n = r.pageCount
                val w = FloatArray(n)
                val h = FloatArray(n)
                val known = BooleanArray(n)
                fun first(m: Int) {
                    val a = FloatArray(m)
                    val b = FloatArray(m)
                    Sizes.read(a, b) { i -> r.openPage(i).use { it.width to it.height } }
                    a.copyInto(w); b.copyInto(h)
                    known.fill(true, 0, m)
                    w.fill(a[m - 1], m); h.fill(b[m - 1], m)
                }
                if (n > 0) try { first(min(n, FIRST)) } catch (e: Exception) { if (n <= FIRST) throw e; first(min(n, TRIES)) }
                return PreviewPdf(io, pfd, r, w, h, known, dir, again)
            } catch (e: Throwable) {
                try { r.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
                try { again?.close() } catch (_: Exception) {}
                throw e
            }
        }
    }

    fun known(page: Int) = known[page]

    private var measuring = false

    /**
     * Main thread. Reads the sizes of those of [pages] that aren't known yet, then calls [cb] with
     * the ones that turn out different from what was taken for them, after [before] and the change.
     */
    fun measure(pages: IntRange, before: () -> Unit, cb: (List<Int>) -> Unit) {
        if (closed || measuring) return
        val ask = pages.filter { it in known.indices && !known[it] }
        if (ask.isEmpty()) return
        measuring = true
        try {
            io.execute {
                val got = ask.map { p ->
                    // a damaged page keeps the size taken for it
                    if (closed) null else try { on(p) { if (it.damaged) null else floatArrayOf(it.width.toFloat(), it.height.toFloat()) } } catch (e: Throwable) { null }
                }
                main.post {
                    measuring = false
                    if (closed) return@post
                    before()
                    val other = ArrayList<Int>()
                    ask.forEachIndexed { i, p ->
                        known[p] = true
                        val g = got[i] ?: return@forEachIndexed
                        if (g[0] != pw[p] || g[1] != ph[p]) { pw[p] = g[0]; ph[p] = g[1]; other += p }
                    }
                    cb(other)
                }
            }
        } catch (_: Exception) {
            measuring = false
        }
    }

    /** Draws [page] into a new [w]×[h] bitmap through [m] (page points to bitmap pixels); [cb] gets null on failure. */
    fun render(page: Int, w: Int, h: Int, m: Matrix, cb: (Bitmap?) -> Unit) {
        if (closed) return
        try {
            io.execute {
                val bmp = if (closed) null else try {
                    on(page) { pg ->
                        if (pg.damaged) null else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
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

    /**
     * Like [render], for one of many small squares (at most [TilePlan.SIDE] each way): the bitmap
     * comes back already in the graphics memory, so showing it costs the scrolling nothing.
     */
    fun renderTile(page: Int, w: Int, h: Int, m: Matrix, cb: (Bitmap?) -> Unit) {
        if (closed) return
        try {
            io.execute {
                val bmp = if (closed) null else try {
                    val start = SystemClock.uptimeMillis()
                    val b = scratch ?: Bitmap.createBitmap(TilePlan.SIDE, TilePlan.SIDE, Bitmap.Config.ARGB_8888).also { scratch = it }
                    b.reconfigure(w, h, Bitmap.Config.ARGB_8888)
                    b.eraseColor(Color.WHITE)
                    on(page) { check(!it.damaged); it.render(b, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                    (b.copy(Bitmap.Config.HARDWARE, false) ?: b.copy(Bitmap.Config.ARGB_8888, false)).also { tileMs = SystemClock.uptimeMillis() - start }
                } catch (e: Throwable) {
                    Log.w("PreviewPdf", "square of page $page not drawn", e)
                    null
                }
                main.post { if (!closed) cb(bmp) else bmp?.recycle() }
            }
        } catch (_: Exception) {
        }
    }

    /** How long the last square took to draw. */
    @Volatile var tileMs = 0L
        private set

    /** On [io]: what a square is drawn on before it goes to the graphics memory. */
    private var scratch: Bitmap? = null

    private var held: PdfRenderer.Page? = null
    private var heldPage = -1

    /** On [io]. Runs [task] on [page], which stays open until another one is asked for: opening a page means reading all of it again. */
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
                    on(page) { pg -> pg.selectContent(a(), b())?.let { textSel(page, it, pw[page], ph[page]) } }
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
        letGo()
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
                letGo()
                scratch = null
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
 * with two fingers or a double tap. Pages are drawn at fit-width size as they come into view.
 * While they lie still, what is on screen is also drawn in sharp squares at the size a zoom will
 * need next ([TilePlan]), so zooming in finds them ready and nothing is seen being drawn.
 */
@SuppressLint("ViewConstructor")
class PreviewPagesView(context: Context, private val doc: PreviewPdf, private val c: CalmColors) : View(context) {

    private companion object {
        val MAX_ZOOM = TilePlan.LEVELS.last()
        const val DOUBLE_TAP_ZOOM = 2.5f
        /** How long a square that comes in late takes to appear, in ms. */
        const val FADE = 140f
        const val AT_ONCE = 3
        /** A square that took longer than this to draw, in ms, is slow. */
        const val SLOW = 12L
    }

    // whole pixels, so that at zoom 1 the pages are shown exactly as drawn
    private val pad = context.dp(12).toFloat()
    private val gap = context.dp(10).toFloat()

    /** Bitmaps live outside the Java heap, so what they may take goes by the phone's memory. */
    private val room = ActivityManager.MemoryInfo().let {
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it)
        it.totalMem / 64
    }

    // layout at zoom 1: page tops and the fit width
    private var baseW = 0f
    private var tops = FloatArray(0)
    private var heights = FloatArray(0)
    private var contentH = 0f

    private var zoom = 1f
    private var sx = 0f // scroll, in zoomed pixels
    private var sy = 0f

    private val base = object : LruCache<Int, Bitmap>(room.coerceIn(64L shl 20, 128L shl 20).toInt()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val pending = HashSet<Int>()
    private var baseWidthPx = 0

    /** The sharp squares drawn so far, the longest unused first. */
    private class Tile(val bmp: Bitmap, val cell: IntArray, val bytes: Long, var born: Long)
    private val tiles = LinkedHashMap<TileKey, Tile>(64, 0.75f, true)
    private val tileRoom = room.coerceIn(64L shl 20, 160L shl 20)
    private var tileBytes = 0L
    private var tileGen = 0
    private var plan = TilePlan(0f, 1f, FloatArray(0), FloatArray(0))
    /**
     * Squares being drawn. Few at a time, so that the next one picked is the one needed by then, but
     * more than one, so that the drawing doesn't stop while this thread is busy with a frame.
     */
    private val drawing = HashSet<TileKey>()
    /** The page the last square was drawn from. */
    private var tilePage = -1
    /** Scrolling at fit width, as opposed to lying still or zoomed in. */
    private var browsing = false
    private val failed = HashSet<TileKey>()
    /** Pages that can't be drawn (damaged in the file): a few words say so in their place. */
    private val broken = HashSet<Int>()
    /** Pages that failed once: they get a second try, as it may only have been short of memory. */
    private val shaky = HashSet<Int>()
    private val brokenText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6F756F.toInt()
        textSize = context.dpf(14f)
        typeface = CalmType.regular
        textAlign = Paint.Align.CENTER
    }

    private val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1A000000 }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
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
    /** This touch is a mouse's: dragging over words or a double click picks them. */
    private var mouse = false
    private var mouseTried = false
    private var doubleClick = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var down = false
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x667FB0F0 }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3C7FD9.toInt() }

    private val scroller = OverScroller(context)
    private var zoomAnim: ValueAnimator? = null
    private var scaling = false
    /** A double tap that turned into a drag (one-finger zoom) does not also toggle the zoom. */
    private var quickScaled = false
    private val settle = Runnable { if (scroller.isFinished) { browsing = false; nextTile() } else scheduleTiles() }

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
            invalidate()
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
            flingShift = 0f
            scroller.fling(sx.roundToInt(), sy.roundToInt(), -vx.roundToInt(), -vy.roundToInt(),
                0, maxSx().roundToInt(), 0, maxSy().roundToInt())
            postInvalidateOnAnimation()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (scaling) return
            beginPick(e.x, e.y)
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { doubleClick = mouse; return true }
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            if (mouse) return true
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
        // the box takes another shape when the phone is folded or turned: the same lines stay at its top
        val at = if (oldw > 0 && oldh > 0) placeIn(oldw, oldh) else start
        start = null
        scroller.forceFinished(true)
        baseW = max(1f, w - 2 * pad)
        layPages()
        val px = baseW.roundToInt()
        if (px != baseWidthPx) { baseWidthPx = px; base.evictAll(); pending.clear() }
        dropTiles()
        plan = TilePlan(pad, baseW, tops, heights)
        if (at != null && tops.isNotEmpty()) {
            val p = at[0].toInt().coerceIn(tops.indices)
            zoom = at[2].coerceIn(1f, MAX_ZOOM)
            sy = (tops[p] + at[1] * heights[p]) * zoom
            sx = at[3] * contentW() - w / 2f
        }
        scrollTo(sx, sy)
        scheduleTiles()
    }

    /** Where to be when the pages are laid out for the first time ([place] of the preview before this one). */
    var start: FloatArray? = null

    /** What is being looked at: the page at the top, how far down it, the zoom, and the middle from side to side (0..1). */
    fun place(): FloatArray? = placeIn(width, height) ?: start

    private fun placeIn(w: Int, h: Int): FloatArray? {
        if (tops.isEmpty() || w <= 0 || h <= 0) return null
        val y = if (contentH * zoom < h) 0f else sy / zoom
        val p = pageAt(y)
        return floatArrayOf(p.toFloat(), (y - tops[p]) / heights[p], zoom, (sx + w / 2f) / (w * zoom))
    }

    /** Puts the pages one under the other, by their sizes. */
    private fun layPages() {
        val n = doc.pageCount
        tops = FloatArray(n)
        heights = FloatArray(n)
        var y = pad
        for (i in 0 until n) {
            tops[i] = y
            heights[i] = max(1f, (baseW * doc.ph[i] / doc.pw[i]).roundToInt().toFloat())
            y += heights[i] + gap
        }
        contentH = y - gap + pad
    }

    /** How far the pages moved under a fling that is going on, when the size of one above became known. */
    private var flingShift = 0f

    /** Has the sizes read of the pages on screen and of those a little further on. */
    private fun measureNear(vis: IntRange) {
        if (vis.isEmpty()) return
        var held = -1
        var from = 0f
        doc.measure(max(0, vis.first - 2)..min(doc.pageCount - 1, vis.last + 3), before = {
            // a page that was right already stays where it is on screen
            val now = visiblePages()
            held = now.firstOrNull { doc.known(it) } ?: now.first
            from = tops[held] * zoom - sy
        }) { other ->
            if (other.isNotEmpty() && baseW > 0f) {
                layPages()
                plan = TilePlan(pad, baseW, tops, heights)
                val y = tops[held] * zoom - from
                flingShift += y - sy
                scrollTo(sx, y)
            }
            scheduleTiles()
            invalidate()
        }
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
        if (moved) { showPill(); wantTiles() }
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
        wantTiles()
        invalidate()
    }

    /** This press is of the right button: what it does is done as it goes down. */
    private var rightHeld = false
    /** What the zoom under way is going to. */
    private var zoomGoal = 1f

    private fun animateZoom(to: Float, fx: Float, fy: Float) {
        zoomGoal = to
        zoomAnim?.cancel()
        zoomAnim = ValueAnimator.ofFloat(zoom, to).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { zoomAround(it.animatedValue as Float, fx, fy) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { scheduleTiles(); postInvalidateOnAnimation() }
            })
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            rightHeld = e.isRightPress()
            if (rightHeld) {
                // a right click picks the word under it
                mouse = true
                clearPick()
                beginPick(e.x, e.y, missed = {})
                picking = false
            }
        }
        if (rightHeld) return true
        parent?.requestDisallowInterceptTouchEvent(true)
        lastX = e.x; lastY = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { mouse = e.isMousePress(); mouseTried = false; doubleClick = false; downX = e.x; downY = e.y; down = true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> down = false
        }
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
        // dragging with a mouse picks words; where there are none under it, it drags the page
        if (mouse && !mouseTried && !scaling && e.actionMasked == MotionEvent.ACTION_MOVE && hypot(e.x - downX, e.y - downY) > context.dpf(3f)) {
            mouseTried = true
            stopGestures(e)
            beginPick(downX, downY, missed = ::dragOn)
            if (picking) extendPick(e.x, e.y)
            return true
        }
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        if (doubleClick) {
            doubleClick = false
            mouseTried = true
            stopGestures(e)
            val x = e.x
            val y = e.y
            beginPick(x, y, missed = { animateZoom(if (zoom > 1.2f) 1f else DOUBLE_TAP_ZOOM, x, y) })
        }
        return true
    }

    /** The rest of this touch picks words: it is no tap, drag or zoom. */
    private fun stopGestures(e: MotionEvent) {
        val stop = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
        scaleDetector.onTouchEvent(stop)
        gestures.onTouchEvent(stop)
        stop.recycle()
    }

    /** A drag with the mouse that began beside the words goes on as any drag. */
    private fun dragOn() {
        if (!down) return
        val now = android.os.SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, lastX, lastY, 0).also { gestures.onTouchEvent(it); it.recycle() }
    }

    /** The keyboard: up or down by a line or ([whole]) by about a screen. */
    fun scrollStep(d: Int, whole: Boolean) {
        clearPick()
        scroller.forceFinished(true)
        scrollTo(sx, sy + d * if (whole) height * 0.9f else context.dpf(64f))
    }

    fun toEdge(end: Boolean) {
        clearPick()
        scroller.forceFinished(true)
        scrollTo(sx, if (end) maxSy() else 0f)
    }

    /** Ctrl with + and -: a step larger (1) or smaller (-1); 0: the whole page. */
    fun zoomStep(d: Int) {
        clearPick()
        val from = zoomGoal.takeIf { zoomAnim?.isRunning == true } ?: zoom
        animateZoom((if (d == 0) 1f else if (d > 0) from * ZOOM_STEP else from / ZOOM_STEP).coerceIn(1f, MAX_ZOOM), width / 2f, height / 2f)
    }

    /** The mouse wheel scrolls the pages, and with Ctrl it makes them larger or smaller around the pointer. */
    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.isZoomWheel()) {
            if (down || scaling) return true
            clearPick()
            scroller.forceFinished(true)
            zoomAnim?.cancel()
            zoomAround(zoom * e.wheelZoom(), e.x, e.y)
            return true
        }
        if (!e.isWheel()) return super.onGenericMotionEvent(e)
        if (down || scaling) return true
        val (dx, dy) = e.wheelBy(context)
        clearPick()
        scroller.forceFinished(true)
        scrollTo(sx + dx, sy + dy)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTo(scroller.currX.toFloat(), scroller.currY + flingShift)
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

    /** [missed]: what a mouse does where there are no words. */
    private fun beginPick(x: Float, y: Float, missed: (() -> Unit)? = null) {
        val (page, pt) = pagePoint(x, y) ?: run { missed?.invoke(); return }
        val g = ++selGen
        selAnchorPt = pt
        picking = true
        selBusy = true
        doc.selectWord(page, pt.x, pt.y) { w ->
            if (g != selGen) return@selectWord
            selBusy = false
            if (w == null) { picking = false; selPending = null; hideLoupe(); missed?.invoke(); return@selectWord }
            selection = w
            selAnchor = w
            if (missed == null) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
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
        val reach = context.dpf(if (mouse) 12f else 30f)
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
        if (mouse) return // no finger over the words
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
        val first = pageAt(top)
        var last = first
        while (last + 1 < tops.size && tops[last + 1] < bottom) last++
        return first..last
    }

    /** The first page that ends below [y] (content units). */
    private fun pageAt(y: Float): Int {
        var lo = 0; var hi = tops.size - 1
        while (lo < hi) { val mid = (lo + hi) / 2; if (tops[mid] + heights[mid] < y) lo = mid + 1 else hi = mid }
        return lo
    }

    override fun onDraw(canvas: Canvas) {
        if (tops.isEmpty()) return
        val vis = visiblePages()
        val now = TilePlan.levelFor(zoom)
        // the sharpest size that covers the whole view hides everything under it
        var from = now
        while (from >= 0 && !covers(from)) from--
        for (i in vis) {
            placePage(i, r)
            val rad = context.dpf(4f)
            canvas.drawRoundRect(r.left, r.top + context.dpf(1.5f), r.right, r.bottom + context.dpf(1.5f), rad, rad, shadowPaint)
            canvas.drawRoundRect(r, rad, rad, pagePaint)
            val b = base.get(i)
            if (i in broken) canvas.drawText(context.getString(R.string.page_broken), r.centerX(), max(r.top + context.dpf(28f), min(r.centerY(), height / 2f)), brokenText)
            else if (b == null) requestBase(i)
            else if (from < 0) {
                src.set(0, 0, b.width, b.height)
                canvas.drawBitmap(b, src, r, bmpPaint)
            }
        }
        for (level in max(0, from)..now) drawTiles(canvas, level)
        // while scrolling, load the pages just past the edges too; at rest that waits for the sharp squares
        if (browsing) requestAround()
        measureNear(vis)
        drawPick(canvas)
        drawPill(canvas, vis)
    }

    /** Where page [i] is in the view. At rest it starts on a whole pixel, which keeps the letters crisp. */
    private fun placePage(i: Int, out: RectF) {
        var x = pad * zoom - sx
        var y = tops[i] * zoom - sy + offsetY()
        var w = baseW * zoom
        var h = heights[i] * zoom
        if (!scaling && zoomAnim?.isRunning != true) {
            x = x.roundToInt().toFloat(); y = y.roundToInt().toFloat()
            w = w.roundToInt().toFloat(); h = h.roundToInt().toFloat()
        }
        out.set(x, y, x + w, y + h)
    }

    /** The squares of [level] on screen. */
    private fun onScreen(level: Int): List<TileKey> {
        val y = (sy - offsetY()) / zoom
        return plan.inside(level, sx / zoom, y, (sx + width) / zoom, y + height / zoom)
    }

    /** All of [level] that is on screen is there and has fully appeared. */
    private fun covers(level: Int): Boolean {
        val t = SystemClock.uptimeMillis()
        return onScreen(level).all { k -> tiles[k]?.let { t - it.born >= FADE } ?: false }
    }

    private fun drawTiles(canvas: Canvas, level: Int) {
        val time = SystemClock.uptimeMillis()
        for (k in onScreen(level)) {
            val t = tiles[k] ?: continue
            placePage(k.page, r)
            val kx = r.width() / plan.pageW(level)
            val ky = r.height() / plan.pageH(level, k.page)
            val c = t.cell
            r.set(r.left + c[0] * kx, r.top + c[1] * ky, r.left + c[2] * kx, r.top + c[3] * ky)
            src.set(1, 1, 1 + c[2] - c[0], 1 + c[3] - c[1])
            val a = ((time - t.born) / FADE).coerceIn(0f, 1f)
            tilePaint.alpha = (255 * a).roundToInt()
            canvas.drawBitmap(t.bmp, src, r, tilePaint)
            if (a < 1f) postInvalidateOnAnimation()
        }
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
        if (baseWidthPx <= 0 || !doc.known(i) || i in broken || base.get(i) != null || !pending.add(i)) return
        val w = baseWidthPx
        val h = (w * doc.ph[i] / doc.pw[i]).roundToInt().coerceIn(1, 4 * w)
        val m = Matrix().apply { setScale(w / doc.pw[i], h / doc.ph[i]) }
        val forWidth = baseWidthPx
        doc.render(i, w, h, m) { bmp ->
            // (after a change of width the page may be waited for again, at the new one)
            if (forWidth == baseWidthPx) pending.remove(i)
            if (bmp == null && forWidth == baseWidthPx) { if (!shaky.add(i)) broken += i; invalidate() }
            if (bmp != null && forWidth == baseWidthPx) { base.put(i, bmp); invalidate(); if (tiles.isEmpty()) nextTile() else scheduleTiles() }
        }
    }

    /** The view moved: zoomed in, the next square is wanted at once; at fit width, once the scrolling rests. */
    private fun wantTiles() {
        if (scaling || zoomAnim?.isRunning == true || zoom >= TilePlan.MIN_ZOOM) { browsing = false; nextTile() }
        else { browsing = true; scheduleTiles() }
    }

    private fun scheduleTiles() {
        removeCallbacks(settle)
        postDelayed(settle, 120)
    }

    private fun dropTiles() {
        tileGen++
        for (t in tiles.values) t.bmp.recycle()
        tiles.clear()
        tileBytes = 0
        failed.clear()
        drawing.clear()
    }

    private fun wantedNow(): TilePlan.Want {
        val y = (sy - offsetY()) / zoom
        return plan.wanted(sx / zoom, y, (sx + width) / zoom, y + height / zoom, zoom, tileRoom)
    }

    /** Draws the squares needed most of those that aren't there yet, then the next ones, until all are. */
    private fun nextTile() {
        if (width == 0 || tops.isEmpty()) return
        // slow squares one by one: a zoom would have to wait for those picked before it
        val atOnce = if (doc.tileMs > SLOW) 1 else AT_ONCE
        if (drawing.size >= atOnce) return
        val zooming = scaling || zoomAnim?.isRunning == true
        val want = wantedNow()
        while (drawing.size < atOnce) {
            val k = want.next(tilePage, zooming) { it in tiles || it in failed || it in drawing || it.page in broken || !doc.known(it.page) }
            if (k == null) {
                // nothing left to do for the pages on screen: the ones just past the edges are next
                if (drawing.isEmpty() && !zooming) requestAround()
                return
            }
            drawTile(k)
        }
    }

    private fun requestAround() {
        val vis = visiblePages()
        if (vis.isEmpty()) return
        if (vis.first > 0) requestBase(vis.first - 1)
        if (vis.last + 1 < doc.pageCount) requestBase(vis.last + 1)
    }

    private fun drawTile(k: TileKey) {
        val p = plan
        val cell = p.cell(k)
        val m = Matrix().apply {
            setScale(p.pageW(k.level) / doc.pw[k.page], p.pageH(k.level, k.page) / doc.ph[k.page])
            postTranslate(1f - cell[0], 1f - cell[1])
        }
        val gen = tileGen
        drawing += k
        tilePage = k.page
        doc.renderTile(k.page, cell[2] - cell[0] + 2, cell[3] - cell[1] + 2, m) { bmp ->
            if (gen != tileGen) { bmp?.recycle(); return@renderTile }
            drawing -= k
            if (bmp == null) failed += k
            else {
                val seen = k.level <= TilePlan.levelFor(zoom) && k in onScreen(k.level)
                val t = Tile(bmp, cell, p.bytes(k), if (seen) SystemClock.uptimeMillis() else 0L)
                makeRoom(t.bytes)
                tiles[k] = t
                tileBytes += t.bytes
                if (seen) invalidate()
            }
            nextTile()
        }
    }

    /** Lets go of the squares unused for longest, but of none that is wanted now. */
    private fun makeRoom(bytes: Long) {
        if (tileBytes + bytes <= tileRoom) return
        val keep = wantedNow().all
        val it = tiles.entries.iterator()
        while (tileBytes + bytes > tileRoom && it.hasNext()) {
            val e = it.next()
            if (e.key in keep) continue
            tileBytes -= e.value.bytes
            e.value.bmp.recycle()
            it.remove()
        }
    }

    /** The preview isn't seen any more: keeps no more than the pages it was showing. */
    fun trim() {
        dropTiles()
        val vis = visiblePages()
        for (i in base.snapshot().keys) if (i !in vis) base.remove(i)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) scheduleTiles()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(settle)
        removeCallbacks(hidePill)
        dropTiles()
    }
}
