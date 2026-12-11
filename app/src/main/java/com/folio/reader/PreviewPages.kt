package com.folio.reader

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import java.util.concurrent.ExecutorService
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A PDF kept open for the quick preview. Every call to the renderer runs on [io] (one thread),
 * results come back on the main thread.
 */
class PreviewPdf(
    private val io: ExecutorService,
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    /** Page sizes in points. */
    val pw: FloatArray,
    val ph: FloatArray,
) {
    val pageCount get() = pw.size
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false

    companion object {
        /** Any background thread. Opens the PDF and reads every page's size; throws SecurityException when it has a password. */
        fun open(io: ExecutorService, pfd: ParcelFileDescriptor): PreviewPdf {
            val r = try { PdfRenderer(pfd) } catch (e: Throwable) { try { pfd.close() } catch (_: Exception) {}; throw e }
            try {
                val n = r.pageCount
                val w = FloatArray(n)
                val h = FloatArray(n)
                for (i in 0 until n) r.openPage(i).use { pg -> w[i] = max(1, pg.width).toFloat(); h[i] = max(1, pg.height).toFloat() }
                return PreviewPdf(io, pfd, r, w, h)
            } catch (e: Throwable) {
                try { r.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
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

    fun close() {
        closed = true
        try {
            io.execute {
                try { renderer.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            try { renderer.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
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
