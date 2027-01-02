package com.folio.reader

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.widget.Magnifier
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The page surface. Two layouts:
 *  - scroll: one continuous column of pages, fit to width
 *  - book: one "spread" at a time (one page, or two side by side when there is room),
 *    turned by tapping the edges, dragging (with a paper-curl that follows the finger),
 *    or volume keys.
 * Pages are rendered by PDFium on white and re-coloured at draw time
 * (white -> paper colour, black -> ink colour), so themes switch instantly.
 */
class ReaderView(context: Context) : View(context) {

    companion object {
        const val TURN_NONE = 0
        const val TURN_SLIDE = 1
        const val TURN_CURL = 2
        /** A page that couldn't be drawn this many times is taken as damaged in the file. */
        private const val FAILS = 3
        private val FULL_CROP = floatArrayOf(0f, 0f, 1f, 1f)
    }

    interface Listener {
        fun onPageChanged(first: Int, last: Int, count: Int)
        fun onMenuTap()
        /** Text was picked (press and hold, then slide). [sel] null = nothing selected any more. */
        fun onSelection(sel: TextSel?, anchor: RectF?) {}
        /** A saved highlight was tapped; [anchor] is where it is on screen. */
        fun onHighlightTap(h: Highlight, anchor: RectF) {}
        /** Press and hold found no text (a scanned page). */
        fun onNoText() {}
        /** A single tap on the small page number at the bottom while the menu is hidden. */
        fun onPageLabelTap() {}
    }

    var listener: Listener? = null
    /** While the toolbar is open every tap just closes it (and the page footer hides). */
    var menuOpen = false
        set(v) { field = v; invalidate() }
    var turnStyle = TURN_CURL
    var message: String? = context.getString(R.string.opening)
        set(v) { field = v; invalidate() }

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    // ---------------- document ----------------
    private var doc: PdfDoc? = null
    private var count = 0
    private var pw = FloatArray(0)
    private var ph = FloatArray(0)
    /** 8 floats: l,t,r,b for even-index pages then for odd-index pages (normalized), or null. */
    private var crop: FloatArray? = null
    private var cropGen = 0

    // ---------------- options ----------------
    private var scrollMode = false
    private var pagesSetting = 0
    private var rtl = false
    private var coverAlone = true
    private var paper = Color.WHITE
    private var ink = Color.BLACK
    private var dark = false
    private var backPaper = Color.WHITE

    // ---------------- paints ----------------
    private val pagePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val backPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val footPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.SERIF }
    /** Where a tap opens the page selector: the page label in the footer (empty while it isn't drawn). */
    private val footerTouch = RectF()
    private val footIcon = LineIcon(LineIcon.Kind.TURN_PAGE, Color.BLACK)
    private val fillPaint = Paint()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val spinePaint = Paint()
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var texturePaint: Paint? = null
    private var textureCache: Paint? = null
    private var textureDark = false

    // ---------------- safe area (camera cut-out) ----------------
    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0
    private val footerH get() = dp(24f) + insetB

    // ---------------- layout ----------------
    private var laidOut = false
    private var layoutGen = 0
    private var colX = 0f
    private var colW = 0f
    private var tops = FloatArray(0)
    private var heights = FloatArray(0)
    private var contentH = 0f
    private var twoUp = false
    private var spreads: Array<IntArray> = emptyArray()
    private var spreadOf = IntArray(0)
    private var cur = 0
    private var pendingPos: Pair<Int, Float>? = null
    private var reportedFirst = -1
    private var reportedLast = -1

    // ---------------- view transform ----------------
    private var zoom = 1f
    private var sx = 0f
    private var sy = 0f
    private var turnX = 0f
    private var dragX = 0f
    private var turnAnim: ValueAnimator? = null
    private var zoomAnim: ValueAnimator? = null
    private val scroller = OverScroller(context)
    private var touching = false
    private var scaling = false
    private var turnDragging = false
    private var downX = 0f
    private var downY = 0f

    // ---------------- page curl ----------------
    /** A turn between spread [from] and [from]+1. forward = started on [from]. */
    private class CurlTurn(
        val from: Int,
        val forward: Boolean,
        val flipY: Boolean,
        val vertical: Boolean,
        val a0x: Float,
        val a0y: Float,
        val gain: Float,
    )

    private class Sheet(
        val rect: RectF,
        val two: Boolean,
        val underPage: Int,
        val underRect: RectF?,
        val backPage: Int,
        val backRect: RectF?,
        val spineX: Float,
    )

    private var curl: CurlTurn? = null
    private var curlAx = 0f
    private var curlAy = 0f
    private var curlAnim: ValueAnimator? = null
    private var curlDragging = false
    private val geo = CurlGeometry()
    private val pathT = Path()
    private val pathB = Path()
    private val pathStrip = Path()
    private val curlMatrix = Matrix()
    private val foldMatrix = Matrix()
    private val spineMatrix = Matrix()
    private val pts = FloatArray(22)

    // ---------------- Folio mode (one big page, the facing page peeking in) ----------------
    /** 0 = reading the spread's first page, 1 = its second page (animated in between). */
    private var peekT = 0f
    private var peekAnim: ValueAnimator? = null
    private var peekDragging = false
    private var peekStartT = 0f

    // ---------------- bitmaps ----------------
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 3).coerceAtMost(320L * 1024 * 1024).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val latestKey = HashMap<Int, String>()
    private val inFlight = HashSet<String>()
    private val failures = HashMap<String, Int>()
    @Volatile private var wanted: Set<String> = emptySet()

    private class Patch(val page: Int, val zoom: Float, val rect: RectF, val bmp: Bitmap, val gen: Int)
    private val patches = ArrayList<Patch>()
    @Volatile private var patchGen = 0

    private val dst = RectF()
    private val dst2 = RectF()

    // ---------------- bookmarks, highlights, text selection ----------------
    private var highlights: Map<Int, List<Highlight>> = emptyMap()
    private var bookmarks: Set<Int> = emptySet()
    /** Places search found, as boxes per page, and the one being looked at. */
    private var found: Map<Int, List<FloatArray>> = emptyMap()
    private var foundPage = -1
    private var foundCurrent: FloatArray? = null
    /** The text being picked (drawn with handles), or null. */
    private var selection: TextSel? = null
    /** The saved highlight whose actions are open (drawn outlined), or null. */
    private var activeHl: Highlight? = null
    /** The finger is down and moving one end of [selection]. */
    private var selecting = false
    /** Dragging a selection handle (the gesture detectors are bypassed). */
    private var handleDrag = false
    /** The end of the selection that stays put while the other end follows the finger. */
    private var selAnchor: TextSel? = null
    private var selAnchorPt = PointF()
    private var selBusy = false
    private var selPending: PointF? = null
    private var selGen = 0
    private var swallowTap = false
    /** The loupe over the finger while picking text, so the words under it can be read. */
    private var loupe: Magnifier? = null
    /** This touch is a mouse's: dragging over words or a double click picks them. */
    private var mouse = false
    /** It has been tried whether this drag picks words; [mousePick]: it does, so nothing else moves. */
    private var mouseTried = false
    private var mousePick = false
    private var lastX = 0f
    private var lastY = 0f
    private val wheel = WheelSteps()
    /** When the wheel last moved the page. */
    private var wheelMovedAt = 0L
    /** A tap in the middle opens the menu after a short wait (a second tap in time zooms instead). */
    private var menuSoonFired = false
    private val menuSoon = Runnable { menuSoonFired = true; listener?.onMenuTap() }
    private val hlPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markPath = Path()
    private val hlPath = Path().apply { fillType = Path.FillType.WINDING }
    private val markRect = RectF()

    // =====================================================================
    // Public API
    // =====================================================================

    fun setDocument(d: PdfDoc, crop: FloatArray?, page: Int, frac: Float) {
        doc = d
        count = d.pageCount
        pw = d.pw
        ph = d.ph
        this.crop = crop
        cropGen++
        cache.evictAll(); latestKey.clear(); patches.clear(); inFlight.clear(); failures.clear()
        reportedFirst = -1; reportedLast = -1
        message = if (count == 0) context.getString(R.string.no_pages) else null
        pendingPos = page to frac
        relayout()
        if (laidOut) applyPosition(page, frac)
        invalidate()
        scheduleRender()
    }

    /** The pages aren't seen (Folio is in the background, or shows the text): keeps no more than those that were on screen. */
    fun trim() {
        patches.clear()
        if (doc == null || !laidOut) return
        val keep = visible().mapTo(HashSet()) { it.first }
        for ((p, key) in latestKey.entries.toList()) if (p !in keep) latestKey.remove(p, key)
        val keys = latestKey.values.toSet()
        for (k in cache.snapshot().keys) if (k !in keys) cache.remove(k)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && doc != null) scheduleRender()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && doc != null) scheduleRender()
    }

    fun release() {
        turnAnim?.cancel(); zoomAnim?.cancel(); curlAnim?.cancel(); scroller.forceFinished(true)
        doc = null
        cache.evictAll(); latestKey.clear(); patches.clear()
    }

    fun setScrollMode(v: Boolean) { if (v != scrollMode) keepingPosition { scrollMode = v } }
    fun setPagesSetting(v: Int) { if (v != pagesSetting) keepingPosition { pagesSetting = v } }
    fun setBookOptions(rtl: Boolean, coverAlone: Boolean) {
        if (rtl != this.rtl || coverAlone != this.coverAlone) keepingPosition { this.rtl = rtl; this.coverAlone = coverAlone }
    }
    fun setCrop(c: FloatArray?) = keepingPosition {
        crop = c; cropGen++
        cache.evictAll(); latestKey.clear(); patches.clear()
    }

    fun setSafeInsets(l: Int, t: Int, r: Int, b: Int) {
        if (l == insetL && t == insetT && r == insetR && b == insetB) return
        keepingPosition { insetL = l; insetT = t; insetR = r; insetB = b }
    }

    fun setLook(look: Look, grayscale: Boolean, texture: Boolean) {
        paper = look.paper; ink = look.ink; dark = look.dark
        pagePaint.colorFilter =
            if (!grayscale && paper == Color.WHITE && ink == Color.BLACK) null
            else ColorMatrixColorFilter(duotone(paper, ink, grayscale))
        // The underside of a sheet: a touch darker, with the text faintly showing through.
        backPaper = blend(paper, ink, if (dark) 0.07f else 0.04f)
        backPaint.colorFilter = ColorMatrixColorFilter(duotone(backPaper, blend(backPaper, ink, 0.22f), grayscale))
        texturePaint = if (texture) (textureCache?.takeIf { textureDark == dark } ?: makeTexture().also { textureCache = it; textureDark = dark }) else null
        invalidate()
    }

    /** First page shown + how far into it (0..1), for saving/restoring the reading spot. */
    fun position(): Pair<Int, Float> {
        if (!laidOut) return pendingPos ?: (0 to 0f)
        return if (scrollMode) {
            val y = (sy + insetT) / zoom
            val p = pageAtY(y)
            p to ((y - tops[p]) / heights[p]).coerceIn(0f, 1f)
        } else if (spreads[cur].size == 2 && peekT >= 0.5f) {
            // the reader is on the spread's second page (Folio mode focus, or arrived on it by fold/unfold)
            spreads[cur][1] to 0f
        } else {
            spreads[cur][0] to 0f
        }
    }

    /**
     * The page being read, for a bookmark: in a two-page spread, its first page (after turning back
     * the reader lands on the spread's last page, which is not the one you mean); in Folio mode, the
     * page in focus; in scroll mode, the page at the top.
     */
    fun focusPage(): Int {
        if (!laidOut || scrollMode) return position().first
        return if (folioActive(cur)) currentRange().first else spreads[cur][0]
    }

    /** Last page that is on screen: the right page of a spread, or the bottom of the screen in scroll mode. */
    fun lastVisiblePage(): Int {
        if (!laidOut) return position().first
        return if (scrollMode) pageAtY((sy + height - footerH) / zoom) else currentRange().second
    }

    fun currentRange(): Pair<Int, Int> {
        if (!laidOut) return 0 to 0
        return if (scrollMode) {
            val p = pageAtY((sy + height * 0.4f) / zoom); p to p
        } else if (folioActive(cur)) {
            val p = spreads[cur][if (peekT >= 0.5f) 1 else 0]; p to p
        } else {
            val s = spreads[cur]; s.min() to s.max()
        }
    }

    fun goTo(page: Int) {
        turnAnim?.end()
        curlAnim?.end()
        scroller.forceFinished(true)
        applyPosition(page, 0f)
    }

    /** Go to [page] with the spot [y] (0..1 down the whole page) in view, about a third of the way down. */
    fun goTo(page: Int, y: Float) {
        if (!laidOut || !scrollMode || page !in 0 until count) { goTo(page); return }
        turnAnim?.end()
        curlAnim?.end()
        scroller.forceFinished(true)
        boxOf(page, box)
        val f = ((y - box[1]) / (box[3] - box[1]).coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
        applyPosition(page, (f - height / 3f / heights[page].coerceAtLeast(1f)).coerceAtLeast(0f))
    }

    /** Mark what search found: boxes per page, with [current] (on [page]) stronger. Empty clears. */
    fun setFound(boxes: Map<Int, List<FloatArray>>, page: Int, current: FloatArray?) {
        found = boxes
        foundPage = page
        foundCurrent = current
        invalidate()
    }

    fun next() = step(1)
    fun prev() = step(-1)

    /** Ctrl with + and -: a step larger (1) or smaller (-1) around the middle; 0: the whole page again. */
    fun zoomStep(d: Int) {
        if (!laidOut || touching || curlAnim != null || turnAnim != null) return
        clearSelection()
        val now = zoomGoal.takeIf { zoomAnim != null } ?: zoom
        animateZoom(if (d == 0) 1f else (now * if (d > 0) ZOOM_STEP else 1 / ZOOM_STEP), width / 2f, height / 2f)
    }

    /**
     * The keyboard goes from one highlight on screen to the next (1) or the one before (-1), and draws
     * a line around it. False when there is none further on; then none has a line.
     */
    fun nextMark(d: Int): Boolean {
        if (!canPick()) return false
        val all = visible().sortedBy { it.first }.flatMap { (p, _) ->
            highlights[p].orEmpty().filter { h ->
                val b = screenBounds(p, h.rects)
                b != null && b.right > 0 && b.left < width && b.bottom > 0 && b.top < height
            }.sortedBy { it.rects.getOrElse(1) { 0f } }
        }
        val at = all.indexOfFirst { it === activeHl }
        val next = all.getOrNull(if (at >= 0) at + d else if (d > 0) 0 else all.size - 1)
        clearSelection()
        activeHl = next
        invalidate()
        return next != null
    }

    /** Opens the highlight the keyboard is on. */
    fun openMark(): Boolean {
        val h = activeHl ?: return false
        val box = screenBounds(h.page, h.rects) ?: return false
        listener?.onHighlightTap(h, box)
        return true
    }

    /** Picks all the words of the page being read. */
    fun pickPage() {
        val d = doc ?: return
        if (!canPick()) return
        clearSelection()
        val p = focusPage()
        val gen = ++selGen
        selBusy = true
        d.submit {
            val all = d.selectAll(p)
            post {
                selBusy = false
                if (gen != selGen || doc !== d) return@post
                if (all == null) { listener?.onNoText(); return@post }
                selAnchor = all
                selection = all
                invalidate()
                finishPick()
            }
        }
    }

    /** A right click: the actions for the highlight or the word under it, and elsewhere the menu. */
    private fun rightClick(x: Float, y: Float) {
        if (!laidOut) return
        if (menuOpen) { listener?.onMenuTap(); return }
        if (!canPick()) return
        mouse = true
        val h = highlightAt(x, y)
        if (h != null) {
            clearSelection()
            activeHl = h
            invalidate()
            openMark()
        } else if (startPick(x, y, missed = { listener?.onMenuTap() })) selecting = false // no drag follows: it is done with the word
        else listener?.onMenuTap()
    }

    /** Saved highlights and bookmarked pages to draw on the pages. */
    fun setNotes(hl: List<Highlight>, bookmarked: Collection<Int>) {
        highlights = hl.groupBy { it.page }
        bookmarks = bookmarked.toSet()
        activeHl?.let { a -> if (hl.none { it.id == a.id }) activeHl = null }
        invalidate()
    }

    /** Drop the picked text / the open highlight. [notify] tells the listener (to hide its actions). */
    fun clearSelection(notify: Boolean = true) {
        val had = selection != null || activeHl != null || selecting
        selGen++
        selecting = false; handleDrag = false
        selection = null; activeHl = null; selAnchor = null; selPending = null
        hideLoupe()
        if (had) {
            invalidate()
            if (notify) listener?.onSelection(null, null)
        }
    }

    /**
     * Shows (or moves) the loupe over the point the finger is picking, centred a little above
     * the fingertip so the enlarged words are the ones being picked, not the finger.
     */
    private fun showLoupe(x: Float, y: Float) {
        if (mouse) return // no finger over the words
        val m = loupe ?: Magnifier.Builder(this)
            .setSize(dp(150f).toInt(), dp(56f).toInt())
            .setInitialZoom(1.6f)
            .setCornerRadius(dp(28f))
            .setElevation(dp(6f))
            .setDefaultSourceToMagnifierOffset(0, -dp(52f).toInt())
            .build().also { loupe = it }
        m.show(x.coerceIn(0f, width.toFloat()), y.coerceIn(0f, height.toFloat()))
    }

    private fun hideLoupe() {
        loupe?.dismiss()
    }

    /** Where the picked text (or the open highlight) is on screen, for placing its actions. */
    fun selectionAnchor(): RectF? {
        selection?.let { return screenBounds(it.page, it.rects) }
        activeHl?.let { return screenBounds(it.page, it.rects) }
        return null
    }

    // =====================================================================
    // Colour helpers
    // =====================================================================

    /** out = ink + (paper - ink) * in/255 : white becomes paper, black becomes ink. */
    private fun duotone(p: Int, i: Int, grayscale: Boolean): ColorMatrix {
        val m = ColorMatrix()
        if (grayscale) m.setSaturation(0f)
        val pr = Color.red(p).toFloat(); val pg = Color.green(p).toFloat(); val pb = Color.blue(p).toFloat()
        val ir = Color.red(i).toFloat(); val ig = Color.green(i).toFloat(); val ib = Color.blue(i).toFloat()
        m.postConcat(
            ColorMatrix(
                floatArrayOf(
                    (pr - ir) / 255f, 0f, 0f, 0f, ir,
                    0f, (pg - ig) / 255f, 0f, 0f, ig,
                    0f, 0f, (pb - ib) / 255f, 0f, ib,
                    0f, 0f, 0f, 1f, 0f,
                )
            )
        )
        return m
    }

    private fun blend(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).roundToInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).roundToInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).roundToInt(),
    )

    // =====================================================================
    // Layout
    // =====================================================================

    /** Offset of the crop box (even pages vs odd pages) for page [i]. */
    private fun co(i: Int) = if (i % 2 == 0) 0 else 4
    private fun ew(i: Int): Float { val c = crop ?: return pw[i]; val o = co(i); return pw[i] * (c[o + 2] - c[o]) }
    private fun eh(i: Int): Float { val c = crop ?: return ph[i]; val o = co(i); return ph[i] * (c[o + 3] - c[o + 1]) }

    private inline fun keepingPosition(block: () -> Unit) {
        val pos = position()
        block()
        relayout()
        applyPosition(pos.first, pos.second)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val pos = position()
        relayout()
        applyPosition(pos.first, pos.second)
        // Let a page be peeled from its lower corners without triggering the system Back
        // gesture (Android allows up to 200dp per screen edge).
        val ex = min(dp(200f), h / 3f).roundToInt()
        val ew = dp(32f).roundToInt()
        systemGestureExclusionRects = listOf(
            android.graphics.Rect(0, h - ex, ew, h),
            android.graphics.Rect(w - ew, h - ex, w, h),
        )
    }

    private fun cancelTurns() {
        turnAnim?.cancel(); turnAnim = null
        curlAnim?.cancel(); curlAnim = null
        curl = null; curlDragging = false
        turnX = 0f; dragX = 0f; turnDragging = false
        peekAnim?.cancel(); peekAnim = null
        peekDragging = false
        peekT = if (peekT >= 0.5f) 1f else 0f
    }

    private fun relayout() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0 || count == 0) { laidOut = false; return }
        layoutGen++
        patches.clear()
        cancelTurns()
        if (selection != null || activeHl != null) {
            // relayout runs inside the layout pass when the screen turns; the activity removes its
            // colour card when told, which must wait until that pass is over (it crashed Folio)
            clearSelection(notify = false)
            post { if (selection == null && activeHl == null) listener?.onSelection(null, null) }
        }
        zoomAnim?.cancel(); zoomAnim = null
        scroller.forceFinished(true)
        zoom = 1f; sx = 0f; sy = 0f

        var asp = 0f
        for (i in 0 until count) asp += ew(i) / eh(i)
        asp /= count
        val wideScreen = w / density >= 580f && w > h * 0.7f
        twoUp = when (pagesSetting) {
            1 -> false
            2 -> true
            // Folio: always side by side on a wide (unfolded) screen, whatever shape the trimmed pages are
            3 -> wideScreen
            // Auto: landscape pages (slides) stay one per screen
            else -> wideScreen && asp < 1.0f
        }

        // continuous column
        val side = if (crop != null) dp(10f).roundToInt() else 0
        colX = (insetL + side).toFloat()
        colW = (w - insetL - insetR - 2 * side).toFloat()
        val gap = dp(8f)
        if (tops.size != count) { tops = FloatArray(count); heights = FloatArray(count) }
        var y = insetT.toFloat()
        for (i in 0 until count) {
            tops[i] = y
            heights[i] = colW * eh(i) / ew(i)
            y += heights[i] + gap
        }
        contentH = y - gap + footerH

        // book spreads
        val list = ArrayList<IntArray>()
        if (!twoUp) {
            for (i in 0 until count) list.add(intArrayOf(i))
        } else {
            var i = 0
            if (coverAlone) { list.add(intArrayOf(0)); i = 1 }
            while (i < count) {
                list.add(if (i + 1 < count) intArrayOf(i, i + 1) else intArrayOf(i))
                i += 2
            }
        }
        spreads = list.toTypedArray()
        spreadOf = IntArray(count)
        spreads.forEachIndexed { s, a -> a.forEach { spreadOf[it] = s } }
        cur = cur.coerceIn(0, spreads.size - 1)
        laidOut = true
    }

    private fun applyPosition(page: Int, frac: Float) {
        if (!laidOut) { pendingPos = page to frac; return }
        pendingPos = null
        val p = page.coerceIn(0, count - 1)
        zoom = 1f; sx = 0f; patches.clear()
        if (scrollMode) {
            sy = tops[p] + frac.coerceIn(0f, 1f) * heights[p] - insetT
            clamp()
        } else {
            cur = spreadOf[p]
            sy = 0f
            peekAnim?.cancel(); peekAnim = null
            peekT = if (spreads[cur].size == 2 && spreads[cur][1] == p) 1f else 0f
        }
        checkPage()
        invalidate()
        scheduleRender()
    }

    private fun pageAtY(y: Float): Int {
        var lo = 0
        var hi = count - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (tops[mid] <= y) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun colRect(i: Int) = RectF(colX, tops[i], colX + colW, tops[i] + heights[i])

    /** "Folio mode": pages at single-page size, the facing page peeking in at the side. */
    private val folioMode get() = pagesSetting == 3 && twoUp

    /** Area that spreads are laid out in (zoom 1, view coordinates). */
    private fun spreadArea(): RectF {
        // Two pages side by side are usually limited by the screen width, so keep the
        // side margins thin; a trimmed page gets a little breathing room.
        val mx = if (crop != null) dp(3f) else dp(2f)
        // side by side the pages are as big as the screen allows, so keep the top edge slim too
        val my = if (twoUp) dp(4f) else dp(10f)
        return RectF(insetL + mx, insetT + my, width - insetR - mx, height - footerH)
    }

    private fun spreadHeight(s: Int, aw: Float, ah: Float): Float {
        val pages = spreads[s]
        if (folioMode) {
            // every page as big as it would be on its own, but never the full width:
            // a strip of the facing page always stays in view (that is what Folio mode is)
            var maxAsp = 0f
            for (p in pages) maxAsp = max(maxAsp, ew(p) / eh(p))
            return floor(min(ah, aw * 0.92f / maxAsp))
        }
        var asp = 0f
        for (p in pages) asp += ew(p) / eh(p)
        if (twoUp && pages.size == 1) asp *= 2f // lone cover / last page: same size as a pair
        return floor(min(ah, aw / asp))
    }

    /** How far (px) a Folio mode spread slides between its two pages; 0 when it fits on screen. */
    private fun peekRange(s: Int): Float {
        if (!folioMode || !spreadExists(s) || spreads[s].size != 2) return 0f
        val a = spreadArea()
        val hh = spreadHeight(s, a.width(), a.height())
        var total = 0f
        for (p in spreads[s]) total += floor(hh * ew(p) / eh(p))
        return max(0f, total - a.width())
    }

    private fun folioActive(s: Int) = peekRange(s) > 1f

    /**
     * Page rectangles (zoom 1, view coordinates) for one spread, in display order (left to right).
     * [peek] is the Folio mode focus to lay it out with (0 = first page, 1 = second page).
     */
    private fun spreadRects(s: Int, peek: Float = peekT): List<Pair<Int, RectF>> {
        val pages = spreads[s]
        val a = spreadArea()
        val aw = a.width()
        val ah = a.height()
        val hh = spreadHeight(s, aw, ah)
        var total = 0f
        for (p in pages) total += floor(hh * ew(p) / eh(p))
        var x0 = a.left + (aw - total) / 2f
        if (folioMode && pages.size == 2 && total > aw + 1f) {
            // slide so the page being read is fully on screen, the other one peeking in
            val dispT = if (rtl) 1f - peek else peek
            x0 += (total - aw) / 2f * (1f - 2f * dispT)
        }
        var x = floor(x0)
        val y = floor(a.top + (ah - hh) / 2f)
        val order = if (rtl) pages.reversedArray() else pages
        return order.map { p ->
            val w = floor(hh * ew(p) / eh(p))
            val rect = RectF(x, y, x + w, y + hh)
            x += w
            p to rect
        }
    }

    private fun visible(): List<Pair<Int, RectF>> {
        if (!laidOut) return emptyList()
        if (!scrollMode) return spreadRects(cur)
        val out = ArrayList<Pair<Int, RectF>>()
        val top = sy / zoom
        val bot = (sy + height) / zoom
        var i = pageAtY(top)
        while (i < count && tops[i] <= bot) {
            if (tops[i] + heights[i] >= top) out.add(i to colRect(i))
            i++
        }
        return out
    }

    private fun maxX() = max(0f, width * zoom - width)
    private fun maxY() = if (scrollMode) max(0f, contentH * zoom - height) else max(0f, height * zoom - height)
    private fun clamp() {
        sx = sx.coerceIn(0f, maxX())
        sy = sy.coerceIn(0f, maxY())
    }

    private fun checkPage() {
        if (!laidOut) return
        val (a, b) = currentRange()
        if (a != reportedFirst || b != reportedLast) {
            reportedFirst = a; reportedLast = b
            if (!selecting && (selection != null || activeHl != null)) clearSelection()
            listener?.onPageChanged(a, b, count)
        }
    }

    private fun afterMove() {
        checkPage()
        invalidate()
        scheduleRender()
    }

    // =====================================================================
    // Page turning (shared)
    // =====================================================================

    private fun spreadExists(s: Int) = s >= 0 && s < spreads.size

    private fun step(d: Int) {
        if (!laidOut) return
        if (scrollMode) {
            val target = (sy + (height - footerH - insetT) * 0.92f * d).coerceIn(0f, maxY())
            scroller.forceFinished(true)
            if (turnStyle != TURN_NONE) {
                scroller.startScroll(sx.roundToInt(), sy.roundToInt(), 0, (target - sy).roundToInt(), 260)
                postInvalidateOnAnimation()
            } else {
                sy = target; afterMove()
            }
            return
        }
        turnAnim?.end()
        curlAnim?.end()
        peekAnim?.end()
        if (curlDragging || peekDragging) return
        if (zoom > 1f) {
            val next = cur + d
            if (!folioActive(cur) && spreadExists(next)) {
                // Zoomed in: turn straight away and keep the zoom and the column you're reading,
                // starting at the top of the next page (the bottom, going back).
                cur = next
                peekT = if (d > 0) 0f else 1f
                sy = if (d > 0) 0f else maxY()
                patches.clear()
                clamp()
                afterMove()
                return
            }
            zoom = 1f; sx = 0f; sy = 0f; patches.clear()
        }
        // Folio mode: first slide across to the other page of this spread, then turn the page.
        if (folioActive(cur)) {
            if (d > 0 && peekT < 0.5f) { animatePeek(1f); return }
            if (d < 0 && peekT >= 0.5f) { animatePeek(0f); return }
        }
        val target = cur + d
        if (!spreadExists(target)) return
        // after turning forward you start on the new spread's first page; going back, its last
        val want = if (d > 0) 0f else 1f
        when (turnStyle) {
            TURN_CURL -> curlTurn(d > 0)
            TURN_SLIDE -> {
                if (!folioActive(cur)) peekT = want
                val dir = if ((d > 0) != rtl) -1f else 1f
                animateSlide(dir * width) { cur = target; turnX = 0f; dragX = 0f; peekT = want; checkPage() }
            }
            else -> { cur = target; peekT = want; checkPage(); invalidate(); scheduleRender() }
        }
    }

    // =====================================================================
    // Folio mode: sliding between the two pages of a spread
    // =====================================================================

    private fun animatePeek(to: Float, instant: Boolean = turnStyle == TURN_NONE) {
        peekAnim?.cancel()
        peekAnim = null
        if (instant || abs(peekT - to) < 0.001f) {
            peekT = to
            checkPage(); invalidate(); scheduleRender()
            return
        }
        val a = ValueAnimator.ofFloat(peekT, to)
        a.duration = (140 + 220 * abs(to - peekT)).toLong()
        a.interpolator = DecelerateInterpolator(1.4f)
        a.addUpdateListener { peekT = it.animatedValue as Float; invalidate() }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (peekAnim === a) peekAnim = null
                checkPage(); invalidate(); scheduleRender()
            }
        })
        peekAnim = a
        a.start()
    }

    /** After landing on a new spread, bring the right page into focus. */
    private fun settlePeek(want: Float) {
        if (folioActive(cur) && abs(peekT - want) > 0.001f) animatePeek(want, instant = false)
        else peekT = want
    }

    private fun endPeekDrag(vx: Float) {
        peekDragging = false
        val vxc = if (rtl) -vx else vx
        val fl = dp(350f)
        val to = when {
            vxc < -fl -> 1f
            vxc > fl -> 0f
            else -> if (peekT >= 0.5f) 1f else 0f
        }
        animatePeek(to, instant = false)
    }

    private fun tapTurn(zone: Int) {
        val forward = if (rtl) zone < 0 else zone > 0
        step(if (forward) 1 else -1)
    }

    // =====================================================================
    // Slide turning
    // =====================================================================

    /** Which spread slides in when the current one is pushed in direction [dir]. */
    private fun neighborFor(dir: Float): Int {
        if (dir == 0f) return -1
        val forward = if (rtl) dir > 0 else dir < 0
        return if (forward) cur + 1 else cur - 1
    }

    private fun endSlideDrag(vx: Float) {
        turnDragging = false
        val w = width.toFloat()
        val target = neighborFor(turnX)
        val fling = abs(vx) > dp(350f) && sign(vx) == sign(turnX)
        val commit = turnX != 0f && spreadExists(target) && (abs(turnX) > w * 0.18f || fling)
        if (commit) {
            val want = if (target > cur) 0f else 1f
            animateSlide(sign(turnX) * w) { cur = target; turnX = 0f; dragX = 0f; peekT = want; checkPage() }
        } else {
            animateSlide(0f) { turnX = 0f; dragX = 0f }
        }
    }

    private fun animateSlide(to: Float, end: () -> Unit) {
        turnAnim?.cancel()
        turnAnim = null
        if (turnX == to) { end(); invalidate(); scheduleRender(); return }
        val a = ValueAnimator.ofFloat(turnX, to)
        a.duration = (140 + 160 * abs(to - turnX) / max(1, width)).toLong()
        a.interpolator = DecelerateInterpolator(1.5f)
        a.addUpdateListener { turnX = it.animatedValue as Float; invalidate() }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (turnAnim === a) turnAnim = null
                if (!cancelled) end()
                invalidate()
                scheduleRender()
            }
        })
        turnAnim = a
        a.start()
    }

    // =====================================================================
    // Curl turning
    // =====================================================================

    /** Which sheet lifts when going from spread [from] to [from]+1, and what shows under/behind it. */
    private fun sheetFor(from: Int): Sheet {
        val fr = spreadRects(from)
        val tr = spreadRects(from + 1)
        if (fr.size == 2 && tr.size == 2) {
            // A real book: the outer page lifts and lands on the other side of the spine.
            return if (!rtl) Sheet(RectF(fr[1].second), true, tr[1].first, tr[1].second, tr[0].first, tr[0].second, fr[1].second.left)
            else Sheet(RectF(fr[0].second), true, tr[0].first, tr[0].second, tr[1].first, tr[1].second, fr[0].second.right)
        }
        // One page per screen: the whole screen is the sheet.
        return Sheet(RectF(0f, 0f, width.toFloat(), height.toFloat()), false, -1, null, -1, null, if (rtl) width.toFloat() else 0f)
    }

    private fun startCurlDrag(totalDx: Float): Boolean {
        val dxc = if (rtl) -totalDx else totalDx
        val forward = dxc < 0
        val from = if (forward) cur else cur - 1
        if (from < 0 || from + 1 >= spreads.size) return false
        peekAnim?.end()
        if (!folioActive(cur)) peekT = if (forward) 0f else 1f
        val sh = sheetFor(from)
        val w = sh.rect.width()
        val h = sh.rect.height()
        val y0 = (downY - sh.rect.top) / h
        // Grab near a corner = peel that corner; grab the middle = turn the whole edge.
        val flipY = y0 < 0.33f
        val vertical = !flipY && y0 <= 0.67f
        val lift = if (vertical) h * 0.04f else 1f
        val c = CurlTurn(
            from = from,
            forward = forward,
            flipY = flipY,
            vertical = vertical,
            a0x = if (forward) w else -w,
            a0y = h - lift,
            gain = if (forward || sh.two) 1f else 2f,
        )
        curl = c
        curlAx = c.a0x
        curlAy = c.a0y
        curlDragging = true
        return true
    }

    private fun updateCurlDrag(x: Float, y: Float) {
        val c = curl ?: return
        val sh = sheetFor(c.from)
        val w = sh.rect.width()
        val h = sh.rect.height()
        val dxc = if (rtl) -(x - downX) else (x - downX)
        val dyc = if (c.flipY) -(y - downY) else (y - downY)
        curlAx = (c.a0x + dxc * c.gain).coerceIn(-w, w - 0.5f)
        curlAy = if (c.vertical) c.a0y else (c.a0y + dyc).coerceIn(-0.1f * h, h - 1f)
        invalidate()
        scheduleRender()
    }

    private fun endCurlDrag(vx: Float) {
        curlDragging = false
        val c = curl ?: return
        val w = sheetFor(c.from).rect.width()
        val vxc = if (rtl) -vx else vx
        val p = (w - curlAx) / (2f * w)
        val fl = dp(350f)
        val turned = if (c.forward) vxc < -fl || (p > 0.12f && vxc < fl)
        else !(vxc > fl || (p < 0.88f && vxc > -fl))
        animateCurl(if (turned) -w else w, arc = 0f)
    }

    /** Tap / key turn: the page lifts from the bottom edge and arcs over. */
    private fun curlTurn(forward: Boolean) {
        val from = if (forward) cur else cur - 1
        if (from < 0 || from + 1 >= spreads.size) return
        if (!folioActive(cur)) peekT = if (forward) 0f else 1f
        val sh = sheetFor(from)
        val w = sh.rect.width()
        val h = sh.rect.height()
        curl = CurlTurn(from, forward, flipY = false, vertical = true, a0x = 0f, a0y = h, gain = 1f)
        curlAx = if (forward) w - 1f else -w
        curlAy = h
        animateCurl(if (forward) -w else w, arc = 0.12f)
    }

    private fun animateCurl(toX: Float, arc: Float) {
        val c = curl ?: return
        curlAnim?.cancel()
        val h = sheetFor(c.from).rect.height()
        val w = sheetFor(c.from).rect.width()
        val x0 = curlAx
        val y0 = curlAy
        val y1 = h
        val turned = toX < 0
        val a = ValueAnimator.ofFloat(0f, 1f)
        val frac = abs(toX - x0) / (2f * w)
        a.duration = if (arc > 0f) 520L else (160 + 340 * frac).toLong()
        a.interpolator = if (arc > 0f) AccelerateDecelerateInterpolator() else DecelerateInterpolator(1.3f)
        a.addUpdateListener {
            val t = it.animatedValue as Float
            curlAx = x0 + (toX - x0) * t
            curlAy = y0 + (y1 - y0) * t - h * arc * sin(PI * t).toFloat()
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (curlAnim === a) curlAnim = null
                if (!cancelled && curl === c) {
                    cur = if (turned) c.from + 1 else c.from
                    curl = null
                    settlePeek(if (turned) 0f else 1f)
                    checkPage()
                }
                invalidate()
                scheduleRender()
            }
        })
        curlAnim = a
        a.start()
    }

    private fun drawCurl(c: Canvas, t: CurlTurn) {
        val sh = sheetFor(t.from)
        val sheet = sh.rect
        val w = sheet.width()
        val h = sheet.height()
        val p = ((w - curlAx) / (2f * w)).coerceIn(0f, 1f)
        val kappa = 0.5f * minOf(1f, 2f * (1f - p), 8f * p)
        val strength = (kappa / 0.5f).coerceIn(0f, 1f)
        geo.compute(curlAx, curlAy, w, h, kappa)

        // 1. the spread we are turning away from
        drawSpread(c, t.from, 0f, pagePaint)
        if (!geo.valid) return

        // canonical sheet frame -> screen (mirrored for right-to-left books / top corners)
        curlMatrix.setScale(if (rtl) -1f else 1f, if (t.flipY) -1f else 1f)
        curlMatrix.postTranslate(if (rtl) sheet.right else sheet.left, if (t.flipY) sheet.bottom else sheet.top)

        val g = geo
        pathT.reset()
        pathT.moveTo(g.cx, g.cy)
        pathT.quadTo(g.ex, g.ey, g.bx, g.by)
        pathT.lineTo(g.ax, g.ay)
        pathT.lineTo(g.kx, g.ky)
        pathT.quadTo(g.hx, g.hy, g.jx, g.jy)
        pathT.lineTo(w, h)
        pathT.close()
        pathT.transform(curlMatrix)

        pathB.reset()
        pathB.moveTo(g.cx, g.cy)
        pathB.lineTo(g.dx, g.dy)
        pathB.lineTo(g.ix, g.iy)
        pathB.lineTo(g.jx, g.jy)
        pathB.lineTo(w, h)
        pathB.close()
        pathB.transform(curlMatrix)

        // screen-space points: a, e, h, d, f, g, i
        pts[0] = g.ax; pts[1] = g.ay
        pts[2] = g.ex; pts[3] = g.ey
        pts[4] = g.hx; pts[5] = g.hy
        pts[6] = g.dx; pts[7] = g.dy
        pts[8] = w; pts[9] = h
        pts[10] = g.gx; pts[11] = g.gy
        pts[12] = g.ix; pts[13] = g.iy
        curlMatrix.mapPoints(pts, 0, pts, 0, 7)
        val ax = pts[0]; val ay = pts[1]
        val ex = pts[2]; val ey = pts[3]
        val hx = pts[4]; val hy = pts[5]
        val dx = pts[6]; val dy = pts[7]
        val fx = pts[8]; val fy = pts[9]
        val gx = pts[10]; val gy = pts[11]
        val ix = pts[12]; val iy = pts[13]

        // unit normal of the crease, pointing towards the lifted corner's original spot
        var nx = fx - gx
        var ny = fy - gy
        val nl = hypot(nx, ny).coerceAtLeast(0.001f)
        nx /= nl; ny /= nl
        val lift = hypot(fx - ax, fy - ay)
        val shadowA = if (dark) 150 else 95

        // 2. what the sheet reveals underneath
        c.save()
        c.clipRect(sheet)
        c.clipPath(pathT)
        c.clipPath(pathB)
        fillPaint.color = paper
        c.drawRect(sheet, fillPaint)
        if (sh.two) {
            drawPage(c, sh.underPage, sh.underRect!!, 0f, pagePaint)
            drawSpine(c, sh.spineX, sheet.top, sheet.bottom, 0f)
        } else {
            drawSpread(c, t.from + 1, 0f, pagePaint)
        }
        val wb = min(dp(42f), lift * 0.3f).coerceAtLeast(1f)
        shadePaint.shader = LinearGradient(
            dx, dy, dx + nx * wb, dy + ny * wb,
            Themes.withAlpha(Color.BLACK, (shadowA * strength).roundToInt()), 0, Shader.TileMode.CLAMP
        )
        c.drawCreaseShade(dx, dy, nx, ny, wb, shadePaint, pathStrip)
        c.restore()

        // reflection across the crease: where each point of the sheet lands when folded over
        val ux0 = hx - ex
        val uy0 = hy - ey
        val ul = hypot(ux0, uy0).coerceAtLeast(0.001f)
        val ux = ux0 / ul
        val uy = uy0 / ul
        val m11 = ux * ux - uy * uy
        val m12 = 2f * ux * uy
        val m22 = uy * uy - ux * ux
        foldMatrix.setValues(
            floatArrayOf(
                m11, m12, ex - (m11 * ex + m12 * ey),
                m12, m22, ey - (m12 * ex + m22 * ey),
                0f, 0f, 1f,
            )
        )

        // 3. the folded-over part of the sheet casts a soft shadow on whatever is under it
        //    (the flat part of this page, or the facing page when it crosses the spine)
        castShadow(c, sheet, ax, ay, dx, dy, ix, iy, lift, strength)

        // 4. the back of the sheet, folded over (never larger than the sheet itself)
        c.save()
        c.clipPath(pathT)
        c.clipOutPath(pathB)
        c.concat(foldMatrix)
        c.clipRect(sheet)
        c.concat(foldMatrix) // a reflection is its own inverse: back to screen space
        c.save()
        c.concat(foldMatrix)
        if (sh.two) {
            // the next left-hand page, printed on the back of this sheet
            spineMatrix.setScale(-1f, 1f, sh.spineX, 0f)
            c.concat(spineMatrix)
            fillPaint.color = paper
            c.drawRect(sh.backRect!!, fillPaint)
            drawPage(c, sh.backPage, sh.backRect, 0f, pagePaint)
            drawSpine(c, sh.spineX, sh.backRect.top, sh.backRect.bottom, 0f)
        } else {
            // the underside of the page: the print faintly shows through, mirrored
            fillPaint.color = backPaper
            c.drawRect(sheet, fillPaint)
            drawSpread(c, t.from, 0f, backPaint)
        }
        c.restore()
        val wf = min(dp(34f), lift * 0.25f).coerceAtLeast(1f)
        shadePaint.shader = LinearGradient(
            dx, dy, dx - nx * wf, dy - ny * wf,
            Themes.withAlpha(Color.BLACK, ((if (dark) 110 else 60) * strength).roundToInt()), 0, Shader.TileMode.CLAMP
        )
        c.drawCreaseShade(dx, dy, -nx, -ny, wf, shadePaint, pathStrip)
        c.restore()
    }

    private val flapPoly = FloatArray(20)
    private val quad = FloatArray(8)

    /**
     * Soft shadow along the outer edges of the folded-over flap. The flap outline is the sheet
     * reflected across the crease, cut by the curl line d-i; every edge except that cut gets a
     * gradient band on its outside.
     */
    private fun castShadow(
        c: Canvas, sheet: RectF, ax: Float, ay: Float,
        dx: Float, dy: Float, ix: Float, iy: Float, lift: Float, strength: Float,
    ) {
        val alpha = ((if (dark) 120 else 60) * strength).roundToInt()
        if (alpha <= 0) return
        quad[0] = sheet.left; quad[1] = sheet.top
        quad[2] = sheet.right; quad[3] = sheet.top
        quad[4] = sheet.right; quad[5] = sheet.bottom
        quad[6] = sheet.left; quad[7] = sheet.bottom
        foldMatrix.mapPoints(quad)
        // half-plane on the flap's side of the curl line d-i
        var nx = -(iy - dy)
        var ny = ix - dx
        val nl = hypot(nx, ny)
        if (nl < 1e-3f) return
        nx /= nl; ny /= nl
        if (nx * (ax - dx) + ny * (ay - dy) < 0) { nx = -nx; ny = -ny }
        fun side(x: Float, y: Float) = (x - dx) * nx + (y - dy) * ny
        // Sutherland–Hodgman: clip the reflected sheet to that half-plane
        var n = 0
        for (k in 0 until 4) {
            val px = quad[2 * k]; val py = quad[2 * k + 1]
            val qx = quad[(2 * k + 2) % 8]; val qy = quad[(2 * k + 3) % 8]
            val sp = side(px, py); val sq = side(qx, qy)
            if (sp >= 0) { flapPoly[2 * n] = px; flapPoly[2 * n + 1] = py; n++ }
            if ((sp >= 0) != (sq >= 0)) {
                val t = sp / (sp - sq)
                flapPoly[2 * n] = px + (qx - px) * t; flapPoly[2 * n + 1] = py + (qy - py) * t; n++
            }
        }
        if (n < 3) return
        var cx = 0f; var cy = 0f
        for (k in 0 until n) { cx += flapPoly[2 * k]; cy += flapPoly[2 * k + 1] }
        cx /= n; cy /= n
        val w = min(dp(18f), lift * 0.12f).coerceAtLeast(1f)
        for (k in 0 until n) {
            val px = flapPoly[2 * k]; val py = flapPoly[2 * k + 1]
            val qx = flapPoly[(2 * k + 2) % (2 * n)]; val qy = flapPoly[(2 * k + 3) % (2 * n)]
            if (abs(side(px, py)) < 0.5f && abs(side(qx, qy)) < 0.5f) continue // the curl itself
            val ex = qx - px
            val ey = qy - py
            val l = hypot(ex, ey)
            if (l < 1f) continue
            var mx = -ey / l
            var my = ex / l
            if (mx * (cx - px) + my * (cy - py) > 0) { mx = -mx; my = -my }
            pathStrip.reset()
            pathStrip.moveTo(px, py)
            pathStrip.lineTo(qx, qy)
            pathStrip.lineTo(qx + mx * w, qy + my * w)
            pathStrip.lineTo(px + mx * w, py + my * w)
            pathStrip.close()
            c.save()
            c.clipPath(pathStrip)
            shadePaint.shader = LinearGradient(
                px, py, px + mx * w, py + my * w,
                Themes.withAlpha(Color.BLACK, alpha), 0, Shader.TileMode.CLAMP
            )
            c.drawPaint(shadePaint)
            c.restore()
        }
    }

    // =====================================================================
    // Text selection and highlights
    // =====================================================================

    /** The trim box (normalized l,t,r,b of the whole page) that page [p] is shown with. */
    private fun boxOf(p: Int, out: FloatArray = FloatArray(4)): FloatArray {
        val c = crop
        if (c == null) { out[0] = 0f; out[1] = 0f; out[2] = 1f; out[3] = 1f; return out }
        val o = co(p)
        out[0] = c[o]; out[1] = c[o + 1]; out[2] = c[o + 2]; out[3] = c[o + 3]
        return out
    }
    private val box = FloatArray(4)

    /** Normalized page point (u, v) -> view x for page [p] laid out in [r] (zoom-1 coordinates). */
    private fun vx(p: Int, r: RectF, u: Float, dx: Float): Float {
        boxOf(p, box)
        return (r.left + (u - box[0]) / (box[2] - box[0]) * r.width()) * zoom - sx + dx
    }
    private fun vy(p: Int, r: RectF, v: Float): Float {
        boxOf(p, box)
        return (r.top + (v - box[1]) / (box[3] - box[1]) * r.height()) * zoom - sy
    }

    /** View point -> normalized page point (not clamped) for page [p] laid out in [r]. */
    private fun toPage(p: Int, r: RectF, x: Float, y: Float): PointF {
        boxOf(p, box)
        val cx = (x + sx) / zoom
        val cy = (y + sy) / zoom
        return PointF(
            box[0] + (cx - r.left) / r.width() * (box[2] - box[0]),
            box[1] + (cy - r.top) / r.height() * (box[3] - box[1]),
        )
    }

    private fun rectOf(p: Int): RectF? = visible().firstOrNull { it.first == p }?.second

    /** The page under a view point, with its layout rect. */
    private fun pageAt(x: Float, y: Float): Pair<Int, RectF>? {
        val cx = (x + sx) / zoom
        val cy = (y + sy) / zoom
        return visible().firstOrNull { it.second.contains(cx, cy) }
    }

    /** On-screen bounding box of some normalized rects on page [p], or null if it is not showing. */
    private fun screenBounds(p: Int, rects: FloatArray): RectF? {
        val r = rectOf(p) ?: return null
        val out = RectF()
        var i = 0
        while (i + 3 < rects.size) {
            val l = vx(p, r, rects[i], 0f); val t = vy(p, r, rects[i + 1])
            val rr = vx(p, r, rects[i + 2], 0f); val b = vy(p, r, rects[i + 3])
            if (i == 0) out.set(l, t, rr, b) else out.union(l, t, rr, b)
            i += 4
        }
        return out
    }

    private fun highlightAt(x: Float, y: Float): Highlight? {
        val (p, r) = pageAt(x, y) ?: return null
        val list = highlights[p] ?: return null
        val pt = toPage(p, r, x, y)
        // a little slop, in page units, so thin lines of text are easy to hit
        val slop = dp(4f) / max(1f, r.height() * zoom)
        return list.lastOrNull { it.contains(pt.x, pt.y, slop) }
    }

    private fun canPick() = laidOut && !menuOpen && !scaling && curl == null && curlAnim == null &&
        turnX == 0f && turnAnim == null && !peekDragging && peekAnim == null && zoomAnim == null

    /**
     * Press and hold: open a saved highlight, or pick the word under the finger. A mouse only picks
     * words, and does what [missed] says where there are none; false when picking can't start at all.
     */
    private fun startPick(x: Float, y: Float, missed: (() -> Unit)? = null): Boolean {
        val d = doc ?: return false
        if (!canPick()) return false
        if (missed == null) highlightAt(x, y)?.let { h ->
            clearSelection(notify = false)
            activeHl = h
            invalidate()
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            screenBounds(h.page, h.rects)?.let { listener?.onHighlightTap(h, it) }
            return true
        }
        val (p, r) = pageAt(x, y) ?: return false
        clearSelection(notify = false)
        listener?.onSelection(null, null)
        showLoupe(x, y)
        val pt = toPage(p, r, x, y)
        val px = pt.x.coerceIn(0f, 1f) * pw[p]
        val py = pt.y.coerceIn(0f, 1f) * ph[p]
        selAnchorPt.set(px, py)
        selecting = true
        val gen = ++selGen
        selBusy = true
        if (missed == null) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        d.submit {
            val w = d.selectWord(p, px, py)
            // nothing under the finger: say so only when the whole page is a picture (a scan)
            val scanned = w == null && !d.hasText(p)
            post {
                selBusy = false
                if (gen != selGen || doc !== d) return@post
                if (w == null) {
                    selecting = false
                    hideLoupe()
                    selPending = null
                    if (missed != null) missed() else if (scanned) listener?.onNoText()
                    return@post
                }
                selAnchor = w
                selection = w
                invalidate()
                val next = selPending
                selPending = null
                if (next != null) extendPick(next.x, next.y)
                else if (!selecting) finishPick()
            }
        }
        return true
    }

    /** A drag with the mouse that began beside the words goes on as any drag: it moves or turns the page. */
    private fun dragOn() {
        if (!mousePick) return
        mousePick = false
        if (!touching) return
        downX = lastX; downY = lastY
        val now = android.os.SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, lastX, lastY, 0).also { gestures.onTouchEvent(it); it.recycle() }
    }

    /** Move the free end of the selection to the word under the finger. */
    private fun extendPick(x: Float, y: Float) {
        val d = doc ?: return
        val anchor = selAnchor ?: run { selPending = PointF(x, y); return }
        if (selBusy) { selPending = PointF(x, y); return }
        val p = anchor.page
        val r = rectOf(p) ?: run { if (!selecting) finishPick(); return }
        val pt = toPage(p, r, x, y)
        val px = pt.x.coerceIn(0f, 1f) * pw[p]
        val py = pt.y.coerceIn(0f, 1f) * ph[p]
        val ax = selAnchorPt.x
        val ay = selAnchorPt.y
        val gen = selGen
        selBusy = true
        d.submit {
            val w = d.selectWord(p, px, py)
            val res = when {
                w == null -> null // between words: keep what is selected
                anchor.start >= 0 && w.start >= 0 ->
                    d.selectRange(p, min(anchor.start, w.start), max(max(anchor.stop, anchor.start), w.stop))
                else -> d.selectBetween(p, ax, ay, px, py)
            }
            post {
                selBusy = false
                if (gen != selGen || doc !== d) return@post
                if (res != null) { selection = res; invalidate() }
                val next = selPending
                selPending = null
                if (next != null) extendPick(next.x, next.y)
                else if (!selecting) finishPick()
            }
        }
    }

    /** The finger is up: offer the actions for the picked text. */
    private fun finishPick() {
        selecting = false
        hideLoupe()
        if (selPending != null || selBusy) return
        val sel = selection ?: return
        listener?.onSelection(sel, screenBounds(sel.page, sel.rects))
    }

    /**
     * Where the start handle stands (normalized page x): the leading edge of the first box. That
     * is its left edge in English, but its right edge in Arabic, where a line starts on the right.
     */
    private fun startEdge(sel: TextSel): Float = if (sel.startRtl) sel.rects[2] else sel.rects[0]

    /** Where the end handle stands: the trailing edge of the last box (its left edge in Arabic). */
    private fun endEdge(sel: TextSel): Float {
        val n = sel.rects.size
        return if (sel.stopRtl) sel.rects[n - 4] else sel.rects[n - 2]
    }

    /** -1 = the start handle, 1 = the end handle, 0 = neither. */
    private fun handleAt(x: Float, y: Float): Int {
        val sel = selection ?: return 0
        val r = rectOf(sel.page) ?: return 0
        val n = sel.rects.size
        if (n < 4) return 0
        val reach = dp(if (mouse) 12f else 30f)
        val ex = vx(sel.page, r, endEdge(sel), 0f); val ey = vy(sel.page, r, sel.rects[n - 1])
        if (hypot(x - ex, y - ey - dp(8f)) < reach) return 1
        val sx0 = vx(sel.page, r, startEdge(sel), 0f); val sy0 = vy(sel.page, r, sel.rects[3])
        if (hypot(x - sx0, y - sy0 - dp(8f)) < reach) return -1
        return 0
    }

    /** Start dragging one handle: the other end becomes the fixed anchor. */
    private fun startHandleDrag(which: Int) {
        val sel = selection ?: return
        val n = sel.rects.size
        val fixed = if (which > 0) sel.start else sel.stop
        selAnchor = TextSel(sel.page, fixed, fixed, "", sel.rects, sel.startRtl, sel.stopRtl)
        // the anchor point sits just inside the fixed end, on the side the text starts / ends
        if (which > 0) selAnchorPt.set(startEdge(sel) * pw[sel.page] + (if (sel.startRtl) -0.5f else 0.5f), (sel.rects[1] + sel.rects[3]) / 2f * ph[sel.page])
        else selAnchorPt.set(endEdge(sel) * pw[sel.page] + (if (sel.stopRtl) 0.5f else -0.5f), (sel.rects[n - 3] + sel.rects[n - 1]) / 2f * ph[sel.page])
        selGen++
        selBusy = false
        selPending = null
        selecting = true
        handleDrag = true
        listener?.onSelection(null, null)
    }

    /** Highlights, the selection and the bookmark ribbon on top of page [p]. */
    private fun drawMarks(c: Canvas, p: Int, r: RectF, dx: Float) {
        val hl = highlights[p]
        val sel = selection?.takeIf { it.page == p }
        val active = activeHl?.takeIf { it.page == p }
        val marked = p in bookmarks
        val hits = found[p]
        if (hl == null && sel == null && !marked && hits == null) return
        c.save()
        c.clipRect(r.left * zoom - sx + dx, r.top * zoom - sy, r.right * zoom - sx + dx, r.bottom * zoom - sy)
        val pad = dp(1f)
        hl?.forEach { h -> drawRects(c, p, r, dx, h.rects, Notes.COLORS[h.color.coerceIn(0, Notes.COLORS.size - 1)], pad) }
        if (hits != null) {
            // places search found: amber marker, the one being looked at outlined as well
            val cur = foundCurrent?.takeIf { foundPage == p }
            for (rects in hits) if (rects !== cur) drawRects(c, p, r, dx, rects, FOUND_COLOR, pad)
            if (cur != null) {
                drawRects(c, p, r, dx, cur, FOUND_COLOR, pad)
                drawRects(c, p, r, dx, cur, FOUND_COLOR, pad)
                hlPaint.blendMode = null
                hlPaint.style = Paint.Style.STROKE
                hlPaint.strokeWidth = dp(2f)
                hlPaint.color = if (dark) 0xFFFFC94D.toInt() else 0xFFD98200.toInt()
                forRects(p, r, dx, cur, pad + dp(1f)) { c.drawRoundRect(markRect, dp(3f), dp(3f), hlPaint) }
                hlPaint.style = Paint.Style.FILL
            }
        }
        if (active != null) {
            hlPaint.blendMode = null
            hlPaint.style = Paint.Style.STROKE
            hlPaint.strokeWidth = dp(1.5f)
            hlPaint.color = Themes.withAlpha(ink, 150)
            forRects(p, r, dx, active.rects, pad) { c.drawRoundRect(markRect, dp(2f), dp(2f), hlPaint) }
            hlPaint.style = Paint.Style.FILL
        }
        if (sel != null) {
            drawRects(c, p, r, dx, sel.rects, 0xFF7FB0F0.toInt(), pad)
            // the two handles: drag either one to pick more or less. They stand at the start of
            // the first line and the end of the last, which in Arabic are the right and left ends.
            hlPaint.blendMode = null
            hlPaint.color = 0xFF3C7FD9.toInt()
            val n = sel.rects.size
            val rad = dp(6f)
            val x0 = vx(p, r, startEdge(sel), dx); val y0 = vy(p, r, sel.rects[3])
            val x1 = vx(p, r, endEdge(sel), dx); val y1 = vy(p, r, sel.rects[n - 1])
            c.drawRect(x0 - dp(1f), vy(p, r, sel.rects[1]), x0 + dp(1f), y0, hlPaint)
            c.drawCircle(x0, y0 + rad, rad, hlPaint)
            c.drawRect(x1 - dp(1f), vy(p, r, sel.rects[n - 3]), x1 + dp(1f), y1, hlPaint)
            c.drawCircle(x1, y1 + rad, rad, hlPaint)
        }
        if (marked) {
            // a ribbon hanging from the top edge, near the outer corner
            val w = dp(13f)
            val h = dp(24f)
            val x1 = r.right * zoom - sx + dx - dp(18f)
            val x0 = x1 - w
            val y0 = r.top * zoom - sy
            markPath.reset()
            markPath.moveTo(x0, y0)
            markPath.lineTo(x1, y0)
            markPath.lineTo(x1, y0 + h)
            markPath.lineTo((x0 + x1) / 2f, y0 + h - dp(5f))
            markPath.lineTo(x0, y0 + h)
            markPath.close()
            hlPaint.blendMode = null
            hlPaint.color = if (dark) 0xFF8FA693.toInt() else 0xFF6B7F6E.toInt()
            c.drawPath(markPath, hlPaint)
        }
        c.restore()
    }

    private inline fun forRects(p: Int, r: RectF, dx: Float, rects: FloatArray, pad: Float, draw: () -> Unit) {
        var i = 0
        while (i + 3 < rects.size) {
            markRect.set(
                vx(p, r, rects[i], dx) - pad, vy(p, r, rects[i + 1]) - pad,
                vx(p, r, rects[i + 2], dx) + pad, vy(p, r, rects[i + 3]) + pad,
            )
            draw()
            i += 4
        }
    }

    /** Marker-pen fill: multiplied onto light paper so the ink stays crisp; a soft tint on dark paper. */
    private fun drawRects(c: Canvas, p: Int, r: RectF, dx: Float, rects: FloatArray, color: Int, pad: Float) {
        hlPaint.style = Paint.Style.FILL
        if (dark) {
            hlPaint.blendMode = null
            hlPaint.color = Themes.withAlpha(color, 92)
        } else {
            hlPaint.blendMode = BlendMode.MULTIPLY
            hlPaint.color = blend(color, Color.WHITE, 0.15f)
        }
        // one path, so where two lines' boxes touch the colour isn't laid on twice
        hlPath.reset()
        forRects(p, r, dx, rects, pad) { hlPath.addRect(markRect, Path.Direction.CW) }
        c.drawPath(hlPath, hlPaint)
        hlPaint.blendMode = null
    }

    // =====================================================================
    // Zoom
    // =====================================================================

    private fun toggleZoom(x: Float, y: Float) {
        if (laidOut) animateZoom(if (zoom > 1.2f) 1f else 2.5f, x, y)
    }

    /** What the zoom under way is going to. */
    private var zoomGoal = 1f

    private fun animateZoom(goal: Float, x: Float, y: Float) {
        val from = zoom
        val to = goal.coerceIn(1f, 6f)
        zoomGoal = to
        val cx = (x + sx) / zoom
        val cy = (y + sy) / zoom
        zoomAnim?.cancel()
        val a = ValueAnimator.ofFloat(from, to)
        a.duration = 220
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            zoom = it.animatedValue as Float
            sx = cx * zoom - x; sy = cy * zoom - y
            clamp(); afterMove()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (zoomAnim === a) zoomAnim = null
                if (zoom <= 1.001f) { zoom = 1f; patches.clear(); clamp() }
                invalidate(); scheduleRender()
            }
        })
        zoomAnim = a
        a.start()
    }

    // =====================================================================
    // Touch
    // =====================================================================

    /** -1 = left edge, 1 = right edge, 0 = middle (menu). */
    private fun zone(x: Float): Int {
        val f = x / width
        return if (f < 0.28f) -1 else if (f > 0.72f) 1 else 0
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            if (!scroller.isFinished) scroller.forceFinished(true)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (selection != null || activeHl != null) {
                // a tap anywhere puts the picked text (or the open highlight) away
                clearSelection(); swallowTap = true; return true
            }
            if (menuOpen && laidOut) {
                // the menu is open: a tap anywhere closes it, at once
                listener?.onMenuTap(); swallowTap = true; return true
            }
            if (!laidOut) return false
            if (footerTouch.contains(e.x, e.y)) {
                // the small page number at the bottom: open the page selector, nothing else
                listener?.onPageLabelTap(); swallowTap = true; return true
            }
            highlightAt(e.x, e.y)?.let { h ->
                if (!canPick()) return@let
                activeHl = h
                invalidate()
                screenBounds(h.page, h.rects)?.let { listener?.onHighlightTap(h, it) }
                swallowTap = true
                return true
            }
            // a click waits to see whether it is a double one, which picks a word
            if (mouse) return false
            val z = zone(e.x)
            if (z != 0) { tapTurn(z); return true }
            // The middle: open the menu without waiting out the whole double-tap time (about 0.3 s).
            // Most double taps land well inside this shorter wait.
            removeCallbacks(menuSoon)
            menuSoonFired = false
            postDelayed(menuSoon, 160)
            return false
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (swallowTap) { swallowTap = false; return true }
            if (menuSoonFired) { menuSoonFired = false; return true }
            removeCallbacks(menuSoon)
            if (menuOpen || zone(e.x) == 0 || !laidOut) listener?.onMenuTap()
            else if (mouse) tapTurn(zone(e.x))
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (swallowTap) { swallowTap = false; return true }
            removeCallbacks(menuSoon)
            // a slow double tap: the menu had already opened, so put it away again and zoom
            if (menuSoonFired) { menuSoonFired = false; listener?.onMenuTap() }
            if (menuOpen || !laidOut) return true
            val x = e.x
            val y = e.y
            val turnOrZoom = { val z = zone(x); if (z != 0) tapTurn(z) else toggleZoom(x, y) }
            if (mouse) {
                mouseTried = true
                if (startPick(x, y, missed = turnOrZoom)) return true
            }
            turnOrZoom()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaling || e2.pointerCount > 1 || !laidOut || zoomAnim != null) return false
            if (selecting) return true
            if (selection != null || activeHl != null) clearSelection()
            if (!scrollMode && zoom <= 1.001f) {
                // Folio mode: dragging towards the other page of this spread slides across to it
                if (folioActive(cur) && curl == null && !turnDragging && curlAnim == null && turnAnim == null) {
                    if (!peekDragging) {
                        val tdx = e2.x - downX
                        val tdy = e2.y - downY
                        if (abs(tdx) < abs(tdy) * 0.6f) return true
                        val forward = (if (rtl) -tdx else tdx) < 0
                        if ((forward && peekT < 0.5f) || (!forward && peekT >= 0.5f)) {
                            peekAnim?.cancel(); peekAnim = null
                            peekDragging = true
                            peekStartT = peekT
                        }
                    }
                    if (peekDragging) {
                        val dxc = if (rtl) -(e2.x - downX) else (e2.x - downX)
                        peekT = (peekStartT - dxc / peekRange(cur)).coerceIn(0f, 1f)
                        invalidate()
                        scheduleRender()
                        return true
                    }
                }
                if (turnStyle == TURN_CURL) {
                    if (curlAnim != null) return true
                    if (curl == null) {
                        val tdx = e2.x - downX
                        val tdy = e2.y - downY
                        if (abs(tdx) < abs(tdy) * 0.6f) return true
                        if (!startCurlDrag(tdx)) return true
                    }
                    if (curlDragging) updateCurlDrag(e2.x, e2.y)
                    return true
                }
                if (turnAnim != null) return true
                turnDragging = true
                dragX -= dx
                turnX = if (spreadExists(neighborFor(dragX))) dragX else dragX * 0.25f
                invalidate()
                scheduleRender()
            } else {
                sx += dx; sy += dy
                clamp(); afterMove()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaling || !laidOut || selecting) return false
            if (peekDragging) { endPeekDrag(vx); return true }
            if (curlDragging) { endCurlDrag(vx); return true }
            if (turnDragging) { endSlideDrag(vx); return true }
            if (!scrollMode && zoom <= 1.001f) return false
            scroller.fling(
                sx.roundToInt(), sy.roundToInt(), (-vx).roundToInt(), (-vy).roundToInt(),
                0, maxX().roundToInt(), 0, maxY().roundToInt()
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (!selecting) startPick(e.x, e.y)
        }
    }).apply { setIsLongpressEnabled(true) }

    private var lastFx = 0f
    private var lastFy = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (!laidOut) return false
            scaling = true
            if (selection != null || activeHl != null || selecting) clearSelection()
            if (turnX != 0f || turnDragging || curl != null || peekDragging || peekAnim != null) cancelTurns()
            zoomAnim?.cancel(); zoomAnim = null
            scroller.forceFinished(true)
            lastFx = d.focusX; lastFy = d.focusY
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val cx = (lastFx + sx) / zoom
            val cy = (lastFy + sy) / zoom
            zoom = (zoom * d.scaleFactor).coerceIn(1f, 6f)
            sx = cx * zoom - d.focusX
            sy = cy * zoom - d.focusY
            lastFx = d.focusX; lastFy = d.focusY
            clamp(); afterMove()
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            if (zoom < 1.04f) { zoom = 1f; clamp(); patches.clear() }
            invalidate(); scheduleRender()
        }
    }).apply { isQuickScaleEnabled = false }

    /** Ctrl and the wheel: larger or smaller around the pointer. */
    private fun wheelZoom(ev: MotionEvent) {
        if (!laidOut || touching || scaling || zoomAnim != null || curlAnim != null || turnAnim != null || peekAnim != null) return
        val to = (zoom * ev.wheelZoom()).let { if (it < 1.04f) 1f else min(it, 6f) }
        if (to == zoom) return
        clearSelection()
        scroller.forceFinished(true)
        val cx = (ev.x + sx) / zoom
        val cy = (ev.y + sy) / zoom
        zoom = to
        sx = cx * zoom - ev.x
        sy = cy * zoom - ev.y
        if (zoom == 1f) patches.clear()
        clamp(); afterMove()
    }

    /** The mouse wheel: scrolls, moves a page that is zoomed in, and turns pages that fit the screen. */
    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.isZoomWheel()) { wheelZoom(ev); return true }
        if (!ev.isWheel()) return super.onGenericMotionEvent(ev)
        if (!laidOut || touching || scaling || zoomAnim != null) return true
        if (scrollMode || zoom > 1.001f) {
            val (dx, dy) = ev.wheelBy(context)
            val x = sx
            val y = sy
            scroller.forceFinished(true)
            sx += dx; sy += dy
            clamp()
            if (sx != x || sy != y) {
                if (selection != null || activeHl != null) clearSelection()
                afterMove()
                wheelMovedAt = ev.eventTime
                return true
            }
            // the foot of a zoomed page: a turn of the wheel after a short stop goes on to the next one
            if (scrollMode || dy == 0f) return true
            if (ev.eventTime - wheelMovedAt < 350) { wheelMovedAt = ev.eventTime; return true }
        }
        val d = wheel.add(ev)
        if (d != 0) { clearSelection(); step(d) }
        return true
    }

    /** This press is of the right button: what it does is done as it goes down. */
    private var rightHeld = false

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            rightHeld = ev.isRightPress()
            if (rightHeld) rightClick(ev.x, ev.y)
        }
        if (rightHeld) return true
        lastX = ev.x; lastY = ev.y
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { mouse = ev.isMousePress(); mouseTried = false; mousePick = false }
        // dragging a selection handle: the page itself stays put
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && selection != null && !selecting) {
            val which = handleAt(ev.x, ev.y)
            if (which != 0) { startHandleDrag(which); return true }
        }
        if (handleDrag) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> { showLoupe(ev.x, ev.y); extendPick(ev.x, ev.y) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handleDrag = false; selecting = false
                    hideLoupe()
                    if (!selBusy) finishPick()
                }
            }
            return true
        }
        if (selecting && ev.actionMasked == MotionEvent.ACTION_MOVE && ev.pointerCount == 1) { showLoupe(ev.x, ev.y); extendPick(ev.x, ev.y) }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            touching = true
            swallowTap = false
            patchGen++
            downX = ev.x
            downY = ev.y
            if (turnAnim == null) dragX = turnX
        }
        // dragging with a mouse picks words; where there are none under it, it drags the page
        if (mouse && !mouseTried && !selecting && ev.actionMasked == MotionEvent.ACTION_MOVE && hypot(ev.x - downX, ev.y - downY) > dp(3f)) {
            mouseTried = true
            mousePick = true
            if (startPick(downX, downY, missed = ::dragOn)) {
                val stop = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                scaleDetector.onTouchEvent(stop)
                gestures.onTouchEvent(stop)
                stop.recycle()
                extendPick(ev.x, ev.y)
            } else mousePick = false
        }
        if (!mousePick) {
            scaleDetector.onTouchEvent(ev)
            gestures.onTouchEvent(ev)
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            if (selecting) { selecting = false; hideLoupe(); if (!selBusy) finishPick() }
            if (peekDragging) endPeekDrag(0f)
            if (curlDragging) endCurlDrag(0f)
            if (turnDragging) endSlideDrag(0f)
            scheduleRender()
        }
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            sx = scroller.currX.toFloat()
            sy = scroller.currY.toFloat()
            clamp()
            checkPage()
            scheduleRender()
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        turnAnim?.cancel(); zoomAnim?.cancel(); curlAnim?.cancel(); peekAnim?.cancel()
        removeCallbacks(menuSoon)
        hideLoupe()
    }

    // =====================================================================
    // Drawing
    // =====================================================================

    override fun onDraw(c: Canvas) {
        c.drawColor(paper)
        if (!laidOut) {
            message?.let {
                footPaint.textAlign = Paint.Align.CENTER
                footPaint.textSize = sp(16f)
                footPaint.color = Themes.withAlpha(ink, 140)
                c.drawText(it, width / 2f, height / 2f, footPaint)
            }
            return
        }
        if (scrollMode) {
            val vis = visible()
            for ((p, r) in vis) drawPage(c, p, r, 0f, pagePaint)
            linePaint.color = Themes.withAlpha(ink, 34)
            linePaint.strokeWidth = max(1f, dp(0.75f))
            for ((p, r) in vis) if (p > 0) {
                val y = (r.top - dp(4f)) * zoom - sy
                val inset = r.width() * 0.08f
                c.drawLine((r.left + inset) * zoom - sx, y, (r.right - inset) * zoom - sx, y, linePaint)
            }
        } else {
            val t = curl
            if (t != null && zoom == 1f) {
                drawCurl(c, t)
            } else {
                if (turnX != 0f) {
                    val n = neighborFor(turnX)
                    if (spreadExists(n)) drawSpread(c, n, turnX + if (turnX < 0) width else -width, pagePaint, if (n > cur) 0f else 1f)
                }
                drawSpread(c, cur, turnX, pagePaint)
            }
        }
        texturePaint?.let { c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), it) }
        if (!menuOpen) drawFooter(c) else footerTouch.setEmpty() // the bottom card shows the same thing while the menu is open
    }

    private fun drawSpread(c: Canvas, s: Int, dx: Float, paint: Paint, peek: Float = peekT) {
        val rects = spreadRects(s, peek)
        for ((p, r) in rects) drawPage(c, p, r, dx, paint)
        if (rects.size == 2) {
            val r0 = rects[0].second
            drawSpine(c, r0.right, r0.top, r0.bottom, dx)
        }
    }

    /** A soft gutter shadow where two pages meet. */
    private fun drawSpine(c: Canvas, spine: Float, top: Float, bottom: Float, dx: Float) {
        val x = spine * zoom - sx + dx
        val w = dp(16f) * zoom
        spinePaint.shader = LinearGradient(
            x - w, 0f, x + w, 0f,
            intArrayOf(0, Themes.withAlpha(Color.BLACK, if (dark) 70 else 30), 0),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRect(x - w, top * zoom - sy, x + w, bottom * zoom - sy, spinePaint)
    }

    private fun drawPage(c: Canvas, p: Int, r: RectF, dx: Float, paint: Paint) {
        val l = r.left * zoom - sx + dx
        val t = r.top * zoom - sy
        val rr = r.right * zoom - sx + dx
        val b = r.bottom * zoom - sy
        dst.set(l, t, rr, b)
        val bw = r.width().roundToInt()
        var bmp = cache.get(baseKey(p, bw))
        if (bmp != null && zoom == 1f && bmp.width == bw) {
            // pixel-exact placement keeps text razor sharp
            val x0 = l.roundToInt().toFloat()
            val y0 = t.roundToInt().toFloat()
            dst.set(x0, y0, x0 + bmp.width, y0 + bmp.height)
        }
        if (bmp == null) bmp = latestKey[p]?.let { cache.get(it) }
        if (bmp != null) {
            c.drawBitmap(bmp, null, dst, paint)
        } else {
            linePaint.color = Themes.withAlpha(ink, 26)
            linePaint.strokeWidth = max(1f, dp(1f))
            linePaint.style = Paint.Style.STROKE
            c.drawRect(dst, linePaint)
            linePaint.style = Paint.Style.FILL
            if ((failures[baseKey(p, bw)] ?: 0) >= FAILS) drawBroken(c, dst)
        }
        if (zoom > 1.001f) {
            for (pt in patches) {
                if (pt.page != p || pt.gen != layoutGen) continue
                val k = zoom / pt.zoom
                dst2.set(pt.rect.left * k - sx + dx, pt.rect.top * k - sy, pt.rect.right * k - sx + dx, pt.rect.bottom * k - sy)
                c.save()
                c.clipRect(dst)
                c.drawBitmap(pt.bmp, null, dst2, paint)
                c.restore()
            }
        }
        // the underside of a curling page shows no marks
        if (paint === pagePaint) drawMarks(c, p, r, dx)
    }

    private val brokenPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

    /** In place of a page that can't be drawn (damaged in the file): says so, instead of leaving it empty. */
    private fun drawBroken(c: Canvas, r: RectF) {
        brokenPaint.color = Themes.withAlpha(ink, 150)
        brokenPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        val words = context.getString(R.string.page_broken)
        val w = (r.width() - dp(32f)).toInt().coerceAtLeast(1)
        val l = StaticLayout.Builder.obtain(words, 0, words.length, brokenPaint, w).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        c.save()
        c.translate(r.left + dp(16f), r.centerY() - l.height / 2f)
        l.draw(c)
        c.restore()
    }

    private fun drawFooter(c: Canvas) {
        val (a, b) = currentRange()
        val left = if (b > a) context.getString(R.string.pages_of, a + 1, b + 1, count) else context.getString(R.string.page_of, a + 1, count)
        val pct = context.getString(R.string.percent, ((b + 1) * 100f / count).roundToInt())
        val top = height - footerH
        if (scrollMode || zoom > 1f) {
            fillPaint.color = paper
            c.drawRect(0f, top, width.toFloat(), height.toFloat(), fillPaint)
        }
        footPaint.textSize = sp(12f)
        footPaint.color = Themes.withAlpha(ink, 150)
        val y = height - insetB - dp(8f)
        val pad = dp(26f)
        // Arabic (right-to-left) interface: the page label goes on the right, the percentage on the left
        val rtlUi = layoutDirection == View.LAYOUT_DIRECTION_RTL
        footPaint.textAlign = if (rtlUi) Paint.Align.RIGHT else Paint.Align.LEFT
        val edge = if (rtlUi) width - insetR - pad else insetL + pad
        val shift = dp(22f)
        val lx = if (rtlUi) edge - shift else edge + shift
        c.drawText(left, lx, y, footPaint)
        // the page-turning icon before it, the same as on the page selector's button in the bottom card
        val cy = y - footPaint.textSize * 0.35f
        val s = dp(17f)
        val ix = if (rtlUi) edge - s else edge
        footIcon.color = footPaint.color
        footIcon.setLayoutDirection(layoutDirection)
        footIcon.setBounds(ix.roundToInt(), (cy - s / 2).roundToInt(), (ix + s).roundToInt(), (cy + s / 2).roundToInt())
        footIcon.draw(c)
        // a finger-sized area around both, so one tap there opens the page selector
        val lw = footPaint.measureText(left) + shift
        val tx0 = if (rtlUi) edge - lw else edge
        val slack = dp(14f)
        val half = max(dp(24f), footPaint.textSize)
        val low = min(height.toFloat(), cy + half)
        footerTouch.set(tx0 - slack, min(cy - half, low - dp(48f)), tx0 + lw + slack, low)
        footPaint.textAlign = if (rtlUi) Paint.Align.LEFT else Paint.Align.RIGHT
        c.drawText(pct, if (rtlUi) insetL + pad else width - insetR - pad, y, footPaint)
    }

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun makeTexture(): Paint {
        val n = 256
        val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val rnd = java.util.Random(11)
        val px = IntArray(n * n)
        val darkA = if (dark) 14 else 18
        val lightA = if (dark) 10 else 12
        for (i in px.indices) {
            px[i] = if (rnd.nextBoolean()) Color.argb(rnd.nextInt(darkA), 60, 45, 25)
            else Color.argb(rnd.nextInt(lightA), 255, 255, 255)
        }
        bmp.setPixels(px, 0, n, 0, 0, n, n)
        val shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        shader.setLocalMatrix(Matrix().apply { setScale(1.5f, 1.5f) })
        return Paint(Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader }
    }

    // =====================================================================
    // Rendering
    // =====================================================================

    private fun baseKey(p: Int, w: Int) = "$p:$w:$cropGen"

    private val renderTask = Runnable { updateRenders() }

    private fun scheduleRender() {
        removeCallbacks(renderTask)
        post(renderTask)
    }

    private fun isIdle() = !touching && !scaling && scroller.isFinished &&
        turnAnim == null && zoomAnim == null && curlAnim == null && curl == null && turnX == 0f &&
        peekAnim == null && !peekDragging

    private fun updateRenders() {
        val d = doc ?: return
        // behind the Text view nothing needs drawing: that waits until the pages are back
        if (!laidOut || visibility != VISIBLE) return
        val need = LinkedHashMap<String, Pair<Int, RectF>>()
        fun add(p: Int, r: RectF) {
            if (p in 0 until count) need.putIfAbsent(baseKey(p, r.width().roundToInt()), p to r)
        }
        val vis = visible()
        vis.forEach { add(it.first, it.second) }
        if (!scrollMode) {
            curl?.let { t ->
                for (s in intArrayOf(t.from, t.from + 1)) if (spreadExists(s)) spreadRects(s).forEach { add(it.first, it.second) }
            }
            if (turnX != 0f) neighborFor(turnX).let { s -> if (spreadExists(s)) spreadRects(s).forEach { add(it.first, it.second) } }
            for (s in intArrayOf(cur + 1, cur - 1, cur + 2)) if (spreadExists(s)) spreadRects(s).forEach { add(it.first, it.second) }
        } else if (vis.isNotEmpty()) {
            val a = vis.first().first
            val b = vis.last().first
            for (p in intArrayOf(b + 1, b + 2, a - 1)) if (p in 0 until count) add(p, colRect(p))
        }
        wanted = HashSet(need.keys)
        val cg = cropGen
        val cr = crop
        for ((key, pr) in need) {
            if (cache.get(key) != null || key in inFlight || (failures[key] ?: 0) >= FAILS) continue
            inFlight.add(key)
            val (p, r) = pr
            val bw = r.width().roundToInt()
            val bh = r.height().roundToInt()
            d.submit {
                val bmp = if (key in wanted) renderBase(d, p, bw, bh, cr) else null
                post {
                    inFlight.remove(key)
                    if (bmp != null && cg == cropGen && doc === d) {
                        cache.put(key, bmp)
                        latestKey[p] = key
                        invalidate()
                    } else if (bmp == null && key in wanted) {
                        val n = (failures[key] ?: 0) + 1
                        failures[key] = n
                        if (n < FAILS) postDelayed({ scheduleRender() }, 250L * n) else invalidate()
                    }
                }
            }
        }
        if (zoom > 1.01f) {
            if (isIdle()) requestPatches(d, vis)
        } else if (patches.isNotEmpty()) {
            patches.clear()
        }
    }

    /** Maps page points so the (cropped) page fills a w x h box whose top-left is at (ox, oy). */
    private fun pageMatrix(d: PdfDoc, p: Int, c: FloatArray?, w: Float, h: Float, ox: Float, oy: Float): Matrix {
        val cc = c ?: FULL_CROP
        val o = if (c != null) co(p) else 0
        val l = cc[o]
        val t = cc[o + 1]
        val r = cc[o + 2]
        val b = cc[o + 3]
        val kx = w / (d.pw[p] * (r - l))
        val ky = h / (d.ph[p] * (b - t))
        return Matrix().apply {
            setScale(kx, ky)
            postTranslate(ox - l * d.pw[p] * kx, oy - t * d.ph[p] * ky)
        }
    }

    /** Render thread. */
    private fun renderBase(d: PdfDoc, p: Int, bw0: Int, bh0: Int, c: FloatArray?): Bitmap? {
        var bw = bw0
        var bh = bh0
        if (bw <= 0 || bh <= 0) return null
        val maxPx = 14_000_000L
        if (bw.toLong() * bh > maxPx) {
            val f = sqrt(maxPx.toDouble() / (bw.toLong() * bh))
            bw = (bw * f).toInt(); bh = (bh * f).toInt()
        }
        val bmp = try { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) } catch (e: OutOfMemoryError) { return null }
        return if (d.render(bmp, p, pageMatrix(d, p, c, bw.toFloat(), bh.toFloat(), 0f, 0f))) bmp else null
    }

    /** When zoomed in and idle, re-render just the visible part of each page at full sharpness. */
    private fun requestPatches(d: PdfDoc, vis: List<Pair<Int, RectF>>) {
        val z = zoom
        val lg = layoutGen
        val cg = cropGen
        val cr = crop
        val view = RectF(sx, sy, sx + width, sy + height)
        val visPages = vis.map { it.first }.toSet()
        patches.removeAll { it.page !in visPages || it.gen != lg }
        val jobs = ArrayList<Triple<Int, RectF, RectF>>()
        for ((p, r) in vis) {
            val content = RectF(r.left * z, r.top * z, r.right * z, r.bottom * z)
            val area = RectF()
            if (!area.setIntersect(content, view)) continue
            if (patches.any { it.page == p && it.zoom == z && it.rect.contains(area) }) continue
            area.set(floor(area.left), floor(area.top), ceil(area.right), ceil(area.bottom))
            jobs.add(Triple(p, content, area))
        }
        if (jobs.isEmpty()) return
        val gen = ++patchGen
        for ((p, content, area) in jobs) {
            val w = area.width().toInt()
            val h = area.height().toInt()
            if (w <= 0 || h <= 0) continue
            d.submit {
                if (gen != patchGen) return@submit
                val bmp = try { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) } catch (e: OutOfMemoryError) { return@submit }
                val m = pageMatrix(d, p, cr, content.width(), content.height(), content.left - area.left, content.top - area.top)
                if (!d.render(bmp, p, m)) return@submit
                post {
                    if (lg == layoutGen && cg == cropGen && doc === d && gen == patchGen && zoom > 1.001f) {
                        patches.removeAll { it.page == p }
                        patches.add(Patch(p, z, area, bmp, lg))
                        invalidate()
                    }
                }
            }
        }
    }
}
