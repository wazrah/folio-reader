package com.folio.reader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

/** Runs [run] for the keyboard's action button [id], and for Enter on a real keyboard (which would otherwise move on to the page behind). */
fun EditText.onAction(id: Int, run: () -> Unit) = setOnEditorActionListener { _, action, key ->
    val enter = action == EditorInfo.IME_NULL && key != null && (key.keyCode == KeyEvent.KEYCODE_ENTER || key.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
    if (action == id || enter && key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) run()
    action == id || enter
}

/** FrameLayout whose height is width * ratio (book-cover shape). */
class AspectFrame(context: Context, private val ratio: Float) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * ratio).roundToInt()
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
    }
}

/**
 * ScrollView that never grows past a fraction of its parent's height or a max width.
 * With [onSwipeDown] set it behaves like a bottom sheet: dragging down while scrolled to the
 * top pulls the sheet down with the finger, and letting go far enough (or flicking) closes it.
 */
class CappedScrollView(context: Context, private val maxHeightFrac: Float, private val maxWidthPx: Int) : ScrollView(context) {
    var onSwipeDown: (() -> Unit)? = null
    /** As in [RoomyScrollView]: room for the navigation bar under what the keyboard is on. */
    var below = 0

    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int = super.computeScrollDeltaToGetChildRectOnScreen(roomFor(rect, 0, below, height))

    private var pendingOpen: ViewTreeObserver.OnPreDrawListener? = null

    /**
     * Bottom-sheet entrance and exit: slide up from below the screen into place, or back down
     * and out of sight. The sheet is GONE (height 0) before its first showing, so the slide-in
     * starts only once it has been laid out and its real height is known.
     */
    fun slide(show: Boolean) {
        animate().cancel()
        pendingOpen?.let { viewTreeObserver.removeOnPreDrawListener(it) }
        pendingOpen = null
        alpha = 1f
        if (show) {
            if (visibility == View.VISIBLE && height > 0) {
                animate().translationY(0f).setDuration(260).setInterpolator(DecelerateInterpolator(2f)).start()
                return
            }
            // park it off-screen until the layout pass has measured it
            translationY = resources.displayMetrics.heightPixels.toFloat()
            visibility = View.VISIBLE
            val l = object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    viewTreeObserver.removeOnPreDrawListener(this)
                    if (pendingOpen !== this) return true
                    pendingOpen = null
                    translationY = height.toFloat()
                    animate().translationY(0f).setDuration(320).setInterpolator(DecelerateInterpolator(2.2f)).start()
                    return true
                }
            }
            pendingOpen = l
            viewTreeObserver.addOnPreDrawListener(l)
        } else if (visibility == View.VISIBLE) {
            animate().translationY(height.toFloat().coerceAtLeast(1f)).setDuration(220)
                .setInterpolator(AccelerateInterpolator(1.6f))
                .withEndAction { visibility = View.GONE; translationY = 0f }
                .start()
        }
    }

    /** Show or hide at once, with no slide (used when the chrome is rebuilt). */
    fun place(show: Boolean) {
        animate().cancel()
        pendingOpen?.let { viewTreeObserver.removeOnPreDrawListener(it) }
        pendingOpen = null
        alpha = 1f
        translationY = 0f
        visibility = if (show) View.VISIBLE else View.GONE
    }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var atTopOnDown = false
    private var sheetDrag = false
    private var tracker: VelocityTracker? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val dismiss = onSwipeDown ?: return super.dispatchTouchEvent(ev)
        // track in screen coordinates: the view itself moves while being dragged
        val raw = MotionEvent.obtain(ev).apply { setLocation(ev.rawX, ev.rawY) }
        try {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    atTopOnDown = scrollY == 0
                    sheetDrag = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(raw) }
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(raw)
                    val dy = ev.rawY - downY
                    val dx = ev.rawX - downX
                    if (!sheetDrag && atTopOnDown && scrollY == 0 && dy > slop && dy > abs(dx) * 1.2f) {
                        sheetDrag = true
                        animate().cancel()
                        alpha = 1f
                        // take the gesture away from the children (buttons, sliders, the scroll view)
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (sheetDrag) {
                        translationY = (dy - slop).coerceAtLeast(0f)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (sheetDrag) {
                    sheetDrag = false
                    tracker?.addMovement(raw)
                    tracker?.computeCurrentVelocity(1000)
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle(); tracker = null
                    val close = ev.actionMasked == MotionEvent.ACTION_UP &&
                        (translationY > height * 0.25f || vy > context.dpf(900f))
                    if (close) {
                        animate().translationY(height.toFloat()).setDuration(170)
                            .setInterpolator(DecelerateInterpolator()).withEndAction {
                                dismiss()
                                translationY = 0f
                            }.start()
                    } else {
                        animate().translationY(0f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
                    }
                    return true
                }
            }
        } finally {
            raw.recycle()
        }
        return super.dispatchTouchEvent(ev)
    }

    /** The wheel at the end of the sheet stops there, instead of going on to the page behind it. */
    override fun onGenericMotionEvent(event: MotionEvent) = super.onGenericMotionEvent(event) || event.isWheel()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // use the height offered right now (not the parent's old size), so folding/unfolding re-caps it
        val offered = MeasureSpec.getSize(heightMeasureSpec)
        val parentH = if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED && offered > 0) offered
            else resources.displayMetrics.heightPixels
        var w = MeasureSpec.getSize(widthMeasureSpec)
        if (maxWidthPx in 1 until w) w = maxWidthPx
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((parentH * maxHeightFrac).roundToInt(), MeasureSpec.AT_MOST)
        )
    }
}

/** Thin reading-progress line under a cover. */
class ProgressLine(context: Context) : View(context) {
    var progress = 0f
        set(v) { field = v; invalidate() }
    var trackColor = 0
    var fillColor = 0
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        p.color = trackColor
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2, h / 2, p)
        if (progress > 0f) {
            p.color = fillColor
            canvas.drawRoundRect(0f, 0f, maxOf(h, width * progress.coerceIn(0f, 1f)), h, h / 2, h / 2, p)
        }
    }
}

/** The width offered by [spec], but no more than [maxPx] (0: no limit). */
fun cappedSpec(spec: Int, maxPx: Int): Int =
    if (maxPx > 0 && View.MeasureSpec.getMode(spec) != View.MeasureSpec.UNSPECIFIED && View.MeasureSpec.getSize(spec) > maxPx)
        View.MeasureSpec.makeMeasureSpec(maxPx, View.MeasureSpec.EXACTLY) else spec

/** The reader's cards and search bar are no wider than this (dp), so that on a large screen their buttons stay close together. */
const val CHROME_WIDTH = 720

/** LinearLayout that never measures wider than [maxWidthPx], for the reader's cards on a large screen. */
class CappedCard(context: Context, private val maxWidthPx: Int) : LinearLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(cappedSpec(widthMeasureSpec, maxWidthPx), heightMeasureSpec)
}

/** FrameLayout that never measures wider than [maxWidthPx] (re-checked on every layout, e.g. after a fold). */
class MaxWidthFrame(context: Context, private val maxWidthPx: Int) : FrameLayout(context) {
    /** What Esc does while the cursor is in a text field in here; without it the first press only puts the keyboard away. */
    var onEscape: (() -> Unit)? = null
    private var escaping = false

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        val run = onEscape
        if (run != null && event.keyCode == KeyEvent.KEYCODE_ESCAPE && findFocus()?.onCheckIsTextEditor() == true) {
            if (event.action == KeyEvent.ACTION_DOWN) { if (event.repeatCount == 0) escaping = true }
            else if (escaping) { escaping = false; if (!event.isCanceled) run() }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(cappedSpec(widthMeasureSpec, maxWidthPx + paddingLeft + paddingRight), heightMeasureSpec)
    }
}

/**
 * Sections one under the other, or on a large screen in two columns: [second] beside all the others.
 * Whether there is room for two is looked at again on every layout, so it follows a fold.
 */
class SectionColumns(context: Context) : ViewGroup(context) {
    var second: View? = null
    private val gap = context.dp(32)
    private val narrowest = context.dp(332)
    private val widest = context.dp(640)
    private var two = false
    private var column = 0

    init { clipChildren = false; clipToPadding = false }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        two = second != null && w >= 2 * narrowest + gap
        column = min(widest, if (two) (w - gap) / 2 else w)
        var a = 0
        var b = 0
        val cw = MeasureSpec.makeMeasureSpec(column, MeasureSpec.EXACTLY)
        val ch = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            v.measure(cw, ch)
            if (two && v === second) b += v.measuredHeight else a += v.measuredHeight
        }
        setMeasuredDimension(w, max(a, b))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var y = 0
        var y2 = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            val beside = two && v === second
            val start = if (beside) column + gap else 0
            val x = if (rtl) width - start - column else start
            val top = if (beside) y2 else y
            v.layout(x, top, x + column, top + v.measuredHeight)
            if (beside) y2 += v.measuredHeight else y += v.measuredHeight
        }
    }
}

/**
 * ScrollView under bars or buttons that lie over its edges ([above] and [below], in pixels): what
 * gets the keyboard's focus is brought to where they don't cover it.
 */
class RoomyScrollView(context: Context) : ScrollView(context) {
    var above = 0
    var below = 0

    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int = super.computeScrollDeltaToGetChildRectOnScreen(roomFor(rect, above, below, height))
}

private fun roomFor(rect: Rect, above: Int, below: Int, height: Int) = Rect(rect).apply {
    if (height() + above + below <= height) { top = max(0, top - above); bottom += below }
}
