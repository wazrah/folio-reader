package com.folio.reader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import kotlin.math.roundToInt

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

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

/** ScrollView that never grows past a fraction of its parent's height or a max width. */
class CappedScrollView(context: Context, private val maxHeightFrac: Float, private val maxWidthPx: Int) : ScrollView(context) {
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

/** FrameLayout that never measures wider than [maxWidthPx] (re-checked on every layout, e.g. after a fold). */
class MaxWidthFrame(context: Context, private val maxWidthPx: Int) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val capped = if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && w > maxWidthPx + paddingLeft + paddingRight)
            MeasureSpec.makeMeasureSpec(maxWidthPx + paddingLeft + paddingRight, MeasureSpec.EXACTLY) else widthMeasureSpec
        super.onMeasure(capped, heightMeasureSpec)
    }
}
