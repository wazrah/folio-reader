package com.folio.reader

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.min

/*
 * "Calm" design kit: sage / moss / mist / ivory / sand, soft rounded cards with diffuse
 * shadows, pill buttons, thin line icons. Everything the app's chrome is built from.
 */

/** Kit colours, light and dark. */
class CalmColors(val dark: Boolean) {
    val bg = if (dark) 0xFF161917.toInt() else 0xFFF4EFE8.toInt()        // Ivory
    val card = if (dark) 0xFF1F2420.toInt() else 0xFFF9F6F1.toInt()
    val cardEdge = if (dark) 0x1AFFFFFF else 0xB3FFFFFF.toInt()
    val text = if (dark) 0xFFE6E9E3.toInt() else 0xFF1E2A22.toInt()
    val text2 = if (dark) 0xFFA4ACA3.toInt() else 0xFF6E756D.toInt()
    val text3 = if (dark) 0xFF8A928A.toInt() else 0xFF80857D.toInt()
    val accent = if (dark) 0xFF7F9683.toInt() else 0xFF6B7F6E.toInt()     // Sage
    val onAccent = if (dark) 0xFF111612.toInt() else 0xFFFFFFFF.toInt()
    val moss = 0xFFA7B8A7.toInt()                                          // Moss
    val mist = if (dark) 0xFF243029.toInt() else 0xFFE4EAE3.toInt()        // Mist (surface)
    val sand = 0xFFC9BDAF.toInt()                                          // Sand
    val track = if (dark) 0xFF3A433C.toInt() else 0xFFD6CFC5.toInt()
    val line = if (dark) 0x24FFFFFF else 0x1F2B3A2E
    val outline = if (dark) 0x59FFFFFF else 0x8C2B332C.toInt()
    val shadow = if (dark) 0xFF000000.toInt() else 0xFF6E5E4C.toInt()
    val ripple = if (dark) 0x22FFFFFF else 0x1A1E2A22
}

/** Inter if it is bundled as res/font/inter, otherwise the system sans-serif. */
object CalmType {
    private var base: Typeface? = null

    fun init(ctx: Context) {
        if (base != null) return
        val id = ctx.resources.getIdentifier("inter", "font", ctx.packageName)
        base = if (id != 0) try { ctx.resources.getFont(id) } catch (e: Exception) { null } else null
        if (base == null) base = Typeface.SANS_SERIF
    }

    private fun w(weight: Int): Typeface = Typeface.create(base ?: Typeface.SANS_SERIF, weight, false)
    val light get() = w(300)
    val regular get() = w(400)
    val medium get() = w(500)
    val semibold get() = w(600)
}

// ---------------------------------------------------------------------------------------
// Line icons (drawn, so they match the kit's thin round-capped strokes at any size)
// ---------------------------------------------------------------------------------------

class LineIcon(val kind: Kind, color: Int) : Drawable() {
    private companion object {
        val MIRRORED = setOf(Kind.BACK, Kind.ARROW_RIGHT, Kind.LIST, Kind.SORT, Kind.FIRST, Kind.LAST, Kind.TURN_PAGE, Kind.TEXT)
    }

    enum class Kind {
        SEARCH, TUNE, ARROW_RIGHT, BACK, MORE, CLOSE, CHECK, LOCK, EYE, EYE_OFF, PLUS, GRID, BOOK,
        CHECK_CIRCLE, CLOCK, TRASH, KEY, PAGE, INFO, SCROLL, SORT, LIST, SETTINGS, SUN, MOON, PHONE, GLOBE,
        BOOKMARK, BOOKMARK_ON, COPY, UP, DOWN, PEN, PERSON, TRANSLATE, SPARKLE, SHARE, SAVE,
        FIRST, LAST, TURN_PAGE, ENLARGE, TEXT,
    }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.7f
        this.color = color
    }
    private val path = Path()
    private val r = RectF()

    var color: Int
        get() = p.color
        set(v) { p.color = v; invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = min(b.width(), b.height()) / 24f
        canvas.save()
        canvas.translate(b.left + (b.width() - 24f * s) / 2f, b.top + (b.height() - 24f * s) / 2f)
        canvas.scale(s, s)
        if (layoutDirection == View.LAYOUT_DIRECTION_RTL && kind in MIRRORED) canvas.scale(-1f, 1f, 12f, 12f)
        p.style = Paint.Style.STROKE
        when (kind) {
            Kind.SEARCH -> { canvas.drawCircle(10.5f, 10.5f, 6.5f, p); line(canvas, 15.4f, 15.4f, 20f, 20f) }
            Kind.TUNE -> {
                line(canvas, 4f, 8f, 11.5f, 8f); line(canvas, 16.5f, 8f, 20f, 8f); canvas.drawCircle(14f, 8f, 2.5f, p)
                line(canvas, 4f, 16f, 6f, 16f); line(canvas, 11f, 16f, 20f, 16f); canvas.drawCircle(8.5f, 16f, 2.5f, p)
            }
            Kind.ARROW_RIGHT -> { line(canvas, 5f, 12f, 19f, 12f); poly(canvas, 13f, 6f, 19f, 12f, 13f, 18f) }
            Kind.BACK -> { line(canvas, 19f, 12f, 5f, 12f); poly(canvas, 11f, 6f, 5f, 12f, 11f, 18f) }
            Kind.MORE -> {
                p.style = Paint.Style.FILL
                canvas.drawCircle(6f, 12f, 1.7f, p); canvas.drawCircle(12f, 12f, 1.7f, p); canvas.drawCircle(18f, 12f, 1.7f, p)
            }
            Kind.CLOSE -> { line(canvas, 6.5f, 6.5f, 17.5f, 17.5f); line(canvas, 17.5f, 6.5f, 6.5f, 17.5f) }
            Kind.UP -> poly(canvas, 6f, 15f, 12f, 9f, 18f, 15f)
            Kind.PEN -> {
                path.reset(); path.moveTo(15.5f, 5f); path.lineTo(19f, 8.5f); path.lineTo(8.5f, 19f)
                path.lineTo(4.5f, 19.5f); path.lineTo(5f, 15.5f); path.close()
                canvas.drawPath(path, p)
                line(canvas, 13f, 7.5f, 16.5f, 11f)
            }
            Kind.PERSON -> {
                canvas.drawCircle(12f, 8.5f, 3.8f, p)
                path.reset(); path.moveTo(4.5f, 20f); path.quadTo(5f, 14f, 12f, 14f); path.quadTo(19f, 14f, 19.5f, 20f)
                canvas.drawPath(path, p)
            }
            Kind.DOWN -> poly(canvas, 6f, 9f, 12f, 15f, 18f, 9f)
            Kind.FIRST -> { line(canvas, 6.5f, 6f, 6.5f, 18f); poly(canvas, 17f, 6f, 11f, 12f, 17f, 18f) }
            Kind.LAST -> { line(canvas, 17.5f, 6f, 17.5f, 18f); poly(canvas, 7f, 6f, 13f, 12f, 7f, 18f) }
            Kind.CHECK -> poly(canvas, 5f, 12.5f, 10f, 17.5f, 19f, 7f)
            Kind.LOCK -> {
                r.set(5f, 11f, 19f, 20.5f); canvas.drawRoundRect(r, 2.5f, 2.5f, p)
                path.reset(); path.moveTo(8f, 11f); path.lineTo(8f, 8f)
                r.set(8f, 4f, 16f, 12f); path.arcTo(r, 180f, 180f); path.lineTo(16f, 11f)
                canvas.drawPath(path, p)
            }
            Kind.EYE, Kind.EYE_OFF -> {
                path.reset(); path.moveTo(2.5f, 12f); path.quadTo(12f, 3f, 21.5f, 12f); path.quadTo(12f, 21f, 2.5f, 12f)
                canvas.drawPath(path, p); canvas.drawCircle(12f, 12f, 3f, p)
                if (kind == Kind.EYE_OFF) line(canvas, 4f, 4f, 20f, 20f)
            }
            Kind.PLUS -> { line(canvas, 12f, 5f, 12f, 19f); line(canvas, 5f, 12f, 19f, 12f) }
            Kind.GRID -> {
                rr(canvas, 4f, 4f, 10.5f, 10.5f); rr(canvas, 13.5f, 4f, 20f, 10.5f)
                rr(canvas, 4f, 13.5f, 10.5f, 20f); rr(canvas, 13.5f, 13.5f, 20f, 20f)
            }
            Kind.BOOK -> {
                path.reset()
                path.moveTo(12f, 7f); path.quadTo(8f, 4.5f, 3f, 5f); path.lineTo(3f, 18f); path.quadTo(8f, 17.5f, 12f, 20f)
                path.moveTo(12f, 7f); path.quadTo(16f, 4.5f, 21f, 5f); path.lineTo(21f, 18f); path.quadTo(16f, 17.5f, 12f, 20f)
                path.moveTo(12f, 7f); path.lineTo(12f, 20f)
                canvas.drawPath(path, p)
            }
            Kind.CHECK_CIRCLE -> { canvas.drawCircle(12f, 12f, 9f, p); poly(canvas, 8f, 12.3f, 11f, 15.2f, 16.2f, 9.2f) }
            Kind.CLOCK -> { canvas.drawCircle(12f, 12f, 9f, p); poly(canvas, 12f, 7.5f, 12f, 12f, 15f, 14f) }
            Kind.TRASH -> {
                line(canvas, 4f, 7f, 20f, 7f)
                path.reset(); path.moveTo(9f, 7f); path.lineTo(9f, 4.5f); path.lineTo(15f, 4.5f); path.lineTo(15f, 7f)
                path.moveTo(6f, 7f); path.lineTo(7f, 20f); path.lineTo(17f, 20f); path.lineTo(18f, 7f)
                canvas.drawPath(path, p)
                line(canvas, 10f, 11f, 10f, 16f); line(canvas, 14f, 11f, 14f, 16f)
            }
            Kind.KEY -> {
                canvas.drawCircle(8f, 16f, 4f, p); line(canvas, 11f, 13f, 20f, 4f)
                line(canvas, 17f, 7f, 19.5f, 9.5f); line(canvas, 14.5f, 9.5f, 16.5f, 11.5f)
            }
            Kind.PAGE -> {
                r.set(5.5f, 3f, 18.5f, 21f); canvas.drawRoundRect(r, 2.5f, 2.5f, p)
                line(canvas, 9f, 8f, 15f, 8f); line(canvas, 9f, 12f, 15f, 12f); line(canvas, 9f, 16f, 13f, 16f)
            }
            Kind.TURN_PAGE -> {
                // a page with its corner turning over, and an arrow to the next one
                path.reset()
                path.moveTo(18.5f, 11f); path.lineTo(18.5f, 5.5f)
                path.quadTo(18.5f, 4f, 17f, 4f); path.lineTo(7f, 4f)
                path.quadTo(5.5f, 4f, 5.5f, 5.5f); path.lineTo(5.5f, 18.5f)
                path.quadTo(5.5f, 20f, 7f, 20f); path.lineTo(11.5f, 20f)
                path.cubicTo(11.7f, 16.2f, 14.1f, 13.4f, 18.5f, 11f)
                path.cubicTo(17.9f, 12.2f, 17.9f, 13.4f, 18.5f, 14.6f)
                canvas.drawPath(path, p)
                line(canvas, 8.5f, 8f, 15f, 8f); line(canvas, 8.5f, 11.5f, 12f, 11.5f)
                line(canvas, 15f, 20.5f, 20.5f, 20.5f); poly(canvas, 18.6f, 18.5f, 20.6f, 20.5f, 18.6f, 22.5f)
            }
            Kind.ENLARGE -> {
                poly(canvas, 14f, 5f, 19f, 5f, 19f, 10f); line(canvas, 19f, 5f, 13.5f, 10.5f)
                poly(canvas, 10f, 19f, 5f, 19f, 5f, 14f); line(canvas, 5f, 19f, 10.5f, 13.5f)
            }
            Kind.TEXT -> {
                line(canvas, 5f, 6f, 19f, 6f); line(canvas, 5f, 10f, 19f, 10f); line(canvas, 5f, 14f, 19f, 14f); line(canvas, 5f, 18f, 13f, 18f)
            }
            Kind.INFO -> {
                canvas.drawCircle(12f, 12f, 9f, p); line(canvas, 12f, 11f, 12f, 16.5f)
                p.style = Paint.Style.FILL; canvas.drawCircle(12f, 7.8f, 1.1f, p)
            }
            Kind.SCROLL -> {
                r.set(6f, 3f, 18f, 21f); canvas.drawRoundRect(r, 2.5f, 2.5f, p)
                poly(canvas, 9.5f, 9f, 12f, 6.5f, 14.5f, 9f); poly(canvas, 9.5f, 15f, 12f, 17.5f, 14.5f, 15f)
            }
            Kind.SORT -> {
                line(canvas, 4f, 7f, 20f, 7f); line(canvas, 4f, 12f, 15f, 12f); line(canvas, 4f, 17f, 10f, 17f)
            }
            Kind.SETTINGS -> {
                // a gear: 8 teeth around a ring, with a hole in the middle
                path.reset()
                for (t in 0 until 8) {
                    val base = t * 45.0
                    fun pt(deg: Double, r: Float, first: Boolean) {
                        val a = Math.toRadians(deg - 90.0)
                        val x = 12f + r * kotlin.math.cos(a).toFloat()
                        val y = 12f + r * kotlin.math.sin(a).toFloat()
                        if (first) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    pt(base - 14.0, 7.2f, t == 0)
                    pt(base - 8.5, 9.6f, false)
                    pt(base + 8.5, 9.6f, false)
                    pt(base + 14.0, 7.2f, false)
                }
                path.close()
                canvas.drawPath(path, p)
                canvas.drawCircle(12f, 12f, 3f, p)
            }
            Kind.SUN -> {
                canvas.drawCircle(12f, 12f, 4f, p)
                for (t in 0 until 8) {
                    val a = Math.toRadians(t * 45.0)
                    val cx = kotlin.math.cos(a).toFloat()
                    val cy = kotlin.math.sin(a).toFloat()
                    line(canvas, 12f + cx * 7f, 12f + cy * 7f, 12f + cx * 9.5f, 12f + cy * 9.5f)
                }
            }
            Kind.MOON -> {
                path.reset()
                path.moveTo(15.5f, 4.2f)
                path.cubicTo(10f, 4.2f, 5.5f, 8.2f, 5.5f, 13f)
                path.cubicTo(5.5f, 17.5f, 9.2f, 20.5f, 13.5f, 20.5f)
                path.cubicTo(16.5f, 20.5f, 19f, 19f, 20.2f, 16.6f)
                path.cubicTo(13.5f, 17.5f, 9.8f, 10.5f, 15.5f, 4.2f)
                path.close()
                canvas.drawPath(path, p)
            }
            Kind.PHONE -> {
                r.set(7f, 3f, 17f, 21f); canvas.drawRoundRect(r, 2.5f, 2.5f, p)
                line(canvas, 10.5f, 18f, 13.5f, 18f)
            }
            Kind.GLOBE -> {
                canvas.drawCircle(12f, 12f, 9f, p)
                line(canvas, 3f, 12f, 21f, 12f)
                r.set(8f, 3f, 16f, 21f); canvas.drawOval(r, p)
            }
            Kind.BOOKMARK, Kind.BOOKMARK_ON -> {
                path.reset()
                path.moveTo(6.5f, 4.5f); path.quadTo(6.5f, 3.5f, 7.5f, 3.5f); path.lineTo(16.5f, 3.5f)
                path.quadTo(17.5f, 3.5f, 17.5f, 4.5f); path.lineTo(17.5f, 20.5f); path.lineTo(12f, 16.5f)
                path.lineTo(6.5f, 20.5f); path.close()
                if (kind == Kind.BOOKMARK_ON) {
                    p.style = Paint.Style.FILL; canvas.drawPath(path, p); p.style = Paint.Style.STROKE
                }
                canvas.drawPath(path, p)
            }
            Kind.COPY -> {
                rr(canvas, 8.5f, 8f, 19.5f, 20.5f)
                path.reset(); path.moveTo(5f, 16f); path.lineTo(5f, 5.5f)
                path.quadTo(5f, 4.5f, 6f, 4.5f); path.lineTo(15f, 4.5f)
                canvas.drawPath(path, p)
            }
            Kind.TRANSLATE -> {
                // a script glyph and a Latin "A": the usual sign for translation
                line(canvas, 3.5f, 6f, 12.5f, 6f); line(canvas, 8f, 3.5f, 8f, 6f)
                path.reset(); path.moveTo(11f, 6f); path.quadTo(9.5f, 11.5f, 4f, 14.5f); canvas.drawPath(path, p)
                path.reset(); path.moveTo(6.5f, 9f); path.quadTo(8.5f, 12f, 11.5f, 13.5f); canvas.drawPath(path, p)
                poly(canvas, 12.5f, 20.5f, 16.5f, 10.5f, 20.5f, 20.5f)
                line(canvas, 14f, 17f, 19f, 17f)
            }
            Kind.SHARE -> {
                canvas.drawCircle(17.5f, 6f, 2.4f, p); canvas.drawCircle(6.5f, 12f, 2.4f, p); canvas.drawCircle(17.5f, 18f, 2.4f, p)
                line(canvas, 8.6f, 10.8f, 15.4f, 7.2f); line(canvas, 8.6f, 13.2f, 15.4f, 16.8f)
            }
            Kind.SAVE -> {
                // an arrow down into a tray: "keep a copy on the phone"
                line(canvas, 12f, 3.5f, 12f, 14.5f); poly(canvas, 7.5f, 10f, 12f, 14.5f, 16.5f, 10f)
                path.reset(); path.moveTo(4.5f, 14.5f); path.lineTo(4.5f, 19.5f); path.lineTo(19.5f, 19.5f); path.lineTo(19.5f, 14.5f)
                canvas.drawPath(path, p)
            }
            Kind.SPARKLE -> {
                // a big four-point star and a small one: "ask, explain"
                star(canvas, 10f, 13.5f, 7f)
                star(canvas, 18f, 6f, 3.8f)
            }
            Kind.LIST -> {
                line(canvas, 9f, 7f, 20f, 7f); line(canvas, 9f, 12f, 20f, 12f); line(canvas, 9f, 17f, 20f, 17f)
                p.style = Paint.Style.FILL
                canvas.drawCircle(5f, 7f, 1.3f, p); canvas.drawCircle(5f, 12f, 1.3f, p); canvas.drawCircle(5f, 17f, 1.3f, p)
            }
        }
        canvas.restore()
    }

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x1, y1, x2, y2, p)
    private fun rr(c: Canvas, l: Float, t: Float, rt: Float, b: Float) { r.set(l, t, rt, b); c.drawRoundRect(r, 1.8f, 1.8f, p) }
    /** Four-point star with curved sides, centred on (x, y), reaching [r] out along each axis. */
    private fun star(c: Canvas, x: Float, y: Float, r: Float) {
        val k = r * 0.18f
        path.reset(); path.moveTo(x, y - r)
        path.quadTo(x + k, y - k, x + r, y)
        path.quadTo(x + k, y + k, x, y + r)
        path.quadTo(x - k, y + k, x - r, y)
        path.quadTo(x - k, y - k, x, y - r)
        path.close()
        c.drawPath(path, p)
    }
    private fun poly(c: Canvas, vararg xy: Float) {
        path.reset(); path.moveTo(xy[0], xy[1])
        var i = 2
        while (i < xy.size) { path.lineTo(xy[i], xy[i + 1]); i += 2 }
        c.drawPath(path, p)
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { p.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth() = -1
    override fun getIntrinsicHeight() = -1
}

// ---------------------------------------------------------------------------------------
// Builders
// ---------------------------------------------------------------------------------------

fun roundRect(color: Int, radius: Float, strokeColor: Int = 0, strokeW: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (strokeW > 0) setStroke(strokeW, strokeColor)
}

/** Soft, warm, diffuse shadow like the kit's cards. */
fun View.soften(c: CalmColors, elevationDp: Float) {
    elevation = context.dpf(elevationDp)
    outlineSpotShadowColor = c.shadow
    outlineAmbientShadowColor = c.shadow
}

/**
 * On top of whatever the view already draws: a ripple when it is pressed, a light fill while a
 * mouse is over it, and a ring while the keyboard is on it.
 */
fun View.pressable(c: CalmColors, radius: Float) {
    isClickable = true
    defaultFocusHighlightEnabled = false
    foreground = LayerDrawable(arrayOf<Drawable>(
        RippleDrawable(ColorStateList.valueOf(c.ripple), null, roundRect(Color.WHITE, radius)),
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), context.focusRing(c, radius))
            addState(intArrayOf(android.R.attr.state_hovered), roundRect(c.ripple, radius))
        },
    ))
}

/** Two lines, a sage one around a light (at night dark) one, so that one of them shows on any colour. */
private fun Context.focusRing(c: CalmColors, radius: Float): Drawable {
    val w = dp(2)
    return LayerDrawable(arrayOf<Drawable>(
        roundRect(Color.TRANSPARENT, radius, c.accent, w),
        roundRect(Color.TRANSPARENT, (radius - w).coerceAtLeast(0f), c.onAccent, w),
    )).apply { setLayerInset(1, w, w, w, w) }
}

/** Taps on a card's empty parts stop there; there is nothing to press, so the keyboard passes it by. */
fun View.swallowTaps() {
    isClickable = true
    isFocusable = false
}

/**
 * Makes the row one switch: a tap, Enter or Space anywhere on it does [turn]. [knob], the switch or
 * the box drawn on it, only shows how it stands ([on]).
 */
fun View.switchRow(c: CalmColors, knob: View, radius: Float, kind: Class<*>, on: () -> Boolean, turn: () -> Unit) {
    knob.isClickable = false
    knob.isFocusable = false
    knob.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    minimumHeight = maxOf(minimumHeight, context.dp(48))
    pressable(c, radius)
    setOnClickListener { turn() }
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = kind.name
            info.isCheckable = true
            info.isChecked = on()
        }
    }
}

fun Context.cardBackground(c: CalmColors, radiusDp: Float = 22f) =
    roundRect(c.card, dpf(radiusDp), c.cardEdge, dp(1))

fun Context.icon(kind: LineIcon.Kind, color: Int, sizeDp: Int = 22): ImageView = ImageView(this).apply {
    setImageDrawable(LineIcon(kind, color))
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

/**
 * Text that lines up on the reading side of the interface: right in Arabic, left in English,
 * even when the text itself is in the other script (an English book title in the Arabic app).
 * Text that is deliberately centred stays centred.
 */
class CalmTextView(context: Context) : TextView(context) {
    init { textAlignment = TEXT_ALIGNMENT_VIEW_START }

    override fun setGravity(gravity: Int) {
        super.setGravity(gravity)
        textAlignment = if (gravity and Gravity.HORIZONTAL_GRAVITY_MASK == Gravity.CENTER_HORIZONTAL) TEXT_ALIGNMENT_CENTER
        else TEXT_ALIGNMENT_VIEW_START
    }
}

fun Context.calmText(s: CharSequence, sizeSp: Float, color: Int, face: Typeface = CalmType.regular): TextView =
    CalmTextView(this).apply {
        text = s
        textSize = sizeSp
        setTextColor(color)
        typeface = face
        includeFontPadding = false
        setLineSpacing(0f, 1.15f)
    }

/** Kit section label: "01.  COLOR PALETTE". */
fun Context.sectionLabel(c: CalmColors, s: String): TextView = calmText(s.uppercase(), 11f, c.text2, CalmType.medium).apply {
    letterSpacing = spacing(0.2f)
}

fun Context.primaryButton(
    c: CalmColors, label: String, trailing: LineIcon.Kind? = LineIcon.Kind.ARROW_RIGHT, onClick: () -> Unit,
): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER
    minimumHeight = dp(48)
    background = roundRect(c.accent, dpf(100f))
    setPaddingRelative(dp(26), dp(14), dp(if (trailing != null) 22 else 26), dp(14))
    soften(c, 3f)
    addView(calmText(label, 16f, c.onAccent, CalmType.medium))
    if (trailing != null) {
        addView(icon(trailing, c.onAccent, 20), LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(12) })
    }
    pressable(c, dpf(100f))
    setOnClickListener { onClick() }
}

fun Context.secondaryButton(c: CalmColors, label: String, onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER
    minimumHeight = dp(48)
    background = roundRect(Color.TRANSPARENT, dpf(100f), c.outline, dp(1))
    setPaddingRelative(dp(26), dp(14), dp(26), dp(14))
    addView(calmText(label, 16f, c.text, CalmType.medium))
    pressable(c, dpf(100f))
    setOnClickListener { onClick() }
}

/** Round icon button (the kit's "..." circle). */
fun Context.circleButton(
    c: CalmColors, kind: LineIcon.Kind?, label: String? = null, sizeDp: Int = 48,
    filled: Boolean = false, raised: Boolean = true, onClick: () -> Unit,
): FrameLayout = FrameLayout(this).apply {
    background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (filled) c.accent else c.card)
        if (!filled) setStroke(dp(1), c.cardEdge)
    }
    if (raised) soften(c, 2f)
    val fg = if (filled) c.onAccent else c.text
    if (kind != null) addView(icon(kind, fg, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
    if (label != null) addView(calmText(label, 17f, fg, CalmType.medium), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    layoutParams = ViewGroup.LayoutParams(dp(sizeDp), dp(sizeDp))
    pressable(c, dpf(sizeDp / 2f))
    setOnClickListener { onClick() }
}

/** Mist circle holding an accent icon (dialog headers, list rows). */
fun Context.iconBadge(c: CalmColors, kind: LineIcon.Kind, sizeDp: Int = 52): FrameLayout = FrameLayout(this).apply {
    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
    addView(icon(kind, c.accent, sizeDp * 11 / 26), FrameLayout.LayoutParams(dp(sizeDp * 11 / 26), dp(sizeDp * 11 / 26), Gravity.CENTER))
}

@SuppressLint("RtlHardcoded") // Gravity.LEFT on purpose, see below
fun SeekBar.calm(c: CalmColors) {
    val h = context.dp(6)
    val track = roundRect(c.track, h / 2f)
    // LEFT, not START: in right-to-left a SeekBar already mirrors its canvas (mirrorForRtl), so
    // a START fill would be flipped twice and grow from the left while the thumb runs from the right.
    val fill = ClipDrawable(roundRect(c.accent, h / 2f), Gravity.LEFT, ClipDrawable.HORIZONTAL)
    progressDrawable = LayerDrawable(arrayOf(track, fill)).apply {
        setId(0, android.R.id.background)
        setId(1, android.R.id.progress)
    }
    maxHeight = h
    minHeight = h
    fun knob(fill: Int, edge: Int, edgeDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        setStroke(context.dp(edgeDp), edge)
        setSize(context.dp(22), context.dp(22))
    }
    thumb = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), knob(c.accent, c.text, 3))
        addState(intArrayOf(android.R.attr.state_hovered), knob(Color.WHITE, c.accent, 4))
        addState(intArrayOf(), knob(Color.WHITE, c.accent, 2))
    }
    defaultFocusHighlightEnabled = false
    splitTrack = false
    background = null
}

// ---------------------------------------------------------------------------------------
// Controls
// ---------------------------------------------------------------------------------------

/** Pill toggle: sage track and white knob when on, grey track when off. */
class CalmToggle(context: Context, private val c: CalmColors) : View(context) {
    var onChange: ((Boolean) -> Unit)? = null
    private var pos = 0f
    private var anim: ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    var checked = false
        set(v) {
            if (field == v) return
            field = v
            anim?.cancel()
            anim = ValueAnimator.ofFloat(pos, if (v) 1f else 0f).apply {
                duration = 160
                interpolator = DecelerateInterpolator()
                addUpdateListener { pos = it.animatedValue as Float; invalidate() }
                start()
            }
        }

    fun setInitial(v: Boolean) { checked = v; anim?.end(); pos = if (v) 1f else 0f; invalidate() }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
        info.isCheckable = true
        info.isChecked = checked
    }

    init {
        isClickable = true
        setOnClickListener { checked = !checked; onChange?.invoke(checked) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(context.dp(54), context.dp(32))
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        r.set(0f, 0f, width.toFloat(), h)
        p.clearShadowLayer()
        p.color = blendColor(c.track, c.accent, pos)
        canvas.drawRoundRect(r, h / 2, h / 2, p)
        val inset = context.dpf(3f)
        val kr = h / 2 - inset
        val travel = (width - 2 * (inset + kr)) * pos
        val cx = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - inset - kr - travel else inset + kr + travel
        p.color = Color.WHITE
        p.setShadowLayer(context.dpf(2f), 0f, context.dpf(1f), 0x33000000)
        canvas.drawCircle(cx, h / 2, kr, p)
        p.clearShadowLayer()
    }
}

/** Rounded-square checkbox, sage with a white tick when checked. */
class CalmCheck(context: Context, private val c: CalmColors) : View(context) {
    var onChange: ((Boolean) -> Unit)? = null
    var checked = false
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private val tick = LineIcon(LineIcon.Kind.CHECK, c.onAccent)

    init {
        isClickable = true
        setOnClickListener { checked = !checked; onChange?.invoke(checked) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(context.dp(26), context.dp(26))
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.CheckBox::class.java.name
        info.isCheckable = true
        info.isChecked = checked
    }

    override fun onDraw(canvas: Canvas) {
        val s = context.dpf(1.5f)
        r.set(s, s, width - s, height - s)
        val rad = context.dpf(7f)
        if (checked) {
            p.style = Paint.Style.FILL; p.color = c.accent
            canvas.drawRoundRect(r, rad, rad, p)
            val inset = context.dp(5)
            tick.setBounds(inset, inset, width - inset, height - inset)
            tick.draw(canvas)
        } else {
            p.style = Paint.Style.STROKE; p.strokeWidth = s; p.color = c.text3
            canvas.drawRoundRect(r, rad, rad, p)
        }
    }
}

/** Thin rounded progress bar. */
class CalmProgress(context: Context, private val c: CalmColors, private val heightDp: Int = 8) : View(context) {
    var progress = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), context.dp(heightDp))
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        r.set(0f, 0f, width.toFloat(), h)
        p.color = c.track
        canvas.drawRoundRect(r, h / 2, h / 2, p)
        if (progress > 0f) {
            val fill = maxOf(h, width * progress)
            if (layoutDirection == LAYOUT_DIRECTION_RTL) r.left = width - fill else r.right = fill
            p.color = c.accent
            canvas.drawRoundRect(r, h / 2, h / 2, p)
        }
    }
}

/** Kit segmented tabs: one card, the selected segment filled sage. Optional icon above each label. */
class Segmented(
    context: Context,
    private val c: CalmColors,
    items: List<Pair<LineIcon.Kind?, String>>,
    selected: Int,
    private val onSelect: (Int) -> Unit,
) : LinearLayout(context) {
    /** Never wider than this, on a large screen; 0 for no limit. */
    var maxWidthPx = 0

    private val cells = ArrayList<LinearLayout>()
    private val labels = ArrayList<TextView>()
    private val icons = ArrayList<LineIcon?>()
    private val dividers = ArrayList<View>()
    var selected = selected
        private set

    init {
        orientation = HORIZONTAL
        background = context.cardBackground(c, 18f)
        soften(c, 2f)
        clipToOutline = true
        val withIcons = items.any { it.first != null }
        items.forEachIndexed { i, (kind, label) ->
            if (i > 0) {
                // Fixed height on purpose: a plain View set to MATCH_PARENT takes all the
                // height it is offered, which stretched the whole tab bar to fill the screen.
                val d = View(context).apply { setBackgroundColor(c.line) }
                dividers += d
                addView(d, LayoutParams(context.dp(1), context.dp(if (withIcons) 40 else 24)).apply { gravity = Gravity.CENTER_VERTICAL })
            }
            val cell = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPaddingRelative(context.dp(6), context.dp(if (withIcons) 12 else 13), context.dp(6), context.dp(if (withIcons) 10 else 13))
                minimumHeight = context.dp(48)
                pressable(c, context.dpf(18f))
                setOnClickListener { select(i); onSelect(i) }
            }
            val ic = kind?.let { LineIcon(it, c.text2) }
            if (ic != null) cell.addView(ImageView(context).apply { setImageDrawable(ic) }, LayoutParams(context.dp(22), context.dp(22)).apply { bottomMargin = context.dp(5) })
            val tv = context.calmText(label, 13.5f, c.text2, CalmType.medium).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            }
            cell.addView(tv, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            cells += cell; labels += tv; icons += ic
            // WRAP_CONTENT (not MATCH_PARENT): every cell has the same content height, and mixing
            // MATCH_PARENT cells with fixed-height dividers makes LinearLayout size the bar to the divider.
            addView(cell, LayoutParams(0, WRAP_CONTENT, 1f))
        }
        restyle()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(cappedSpec(widthMeasureSpec, maxWidthPx), heightMeasureSpec)

    fun select(i: Int) { selected = i; restyle() }
    fun setLabel(i: Int, text: String) { labels.getOrNull(i)?.text = text }

    private fun restyle() {
        cells.forEachIndexed { i, cell ->
            val on = i == selected
            cell.background = if (on) ColorDrawable(c.accent) else null
            labels[i].setTextColor(if (on) c.onAccent else c.text2)
            icons[i]?.color = if (on) c.onAccent else c.text2
        }
        // hide dividers that touch the selected segment
        dividers.forEachIndexed { k, d -> d.visibility = if (k == selected - 1 || k == selected) INVISIBLE else VISIBLE }
    }
}

/** Kit search input: icon, text field, divider, trailing icon button. */
class InputPill(
    context: Context, private val c: CalmColors, leading: LineIcon.Kind, hint: String,
    trailing: LineIcon.Kind?, onTrailing: (() -> Unit)? = null,
) : LinearLayout(context) {
    val edit: EditText
    /** Never wider than this, on a large screen; 0 for no limit. */
    var maxWidthPx = 0
    /** What Esc does while the cursor is in here, before anything else sees it: false to leave it to others. */
    var onEscape: () -> Boolean = { false }
    private var escaped = false
    private var trailingImage: ImageView? = null
    /** The box with the cursor has the ring of the other buttons, but only for someone who uses the keys. */
    private val ring = ViewTreeObserver.OnTouchModeChangeListener { showRing() }
    /** The keyboard was used in here since the last touch. Android itself doesn't count shortcuts and typed letters. */
    private var keyed = false

    private fun showRing() { foreground = if (edit.isFocused && (keyed || !isInTouchMode)) context.focusRing(c, context.dpf(28f)) else null }

    /** Puts the cursor in here for a shortcut, with what is written picked. */
    fun focusByKey() {
        edit.requestFocus()
        edit.selectAll()
        keyed = true
        showRing()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && keyed) { keyed = false; showRing() }
        return super.dispatchTouchEvent(e)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); viewTreeObserver.addOnTouchModeChangeListener(ring); showRing() }
    override fun onDetachedFromWindow() { viewTreeObserver.removeOnTouchModeChangeListener(ring); super.onDetachedFromWindow() }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && edit.isFocused) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) escaped = onEscape()
            if (escaped) return true
        }
        if (!keyed && event.isPrintingKey && event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0) { keyed = true; showRing() }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(cappedSpec(widthMeasureSpec, maxWidthPx), heightMeasureSpec)

    fun setTrailing(kind: LineIcon.Kind) { trailingImage?.setImageDrawable(LineIcon(kind, c.text2)) }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = context.cardBackground(c, 100f)
        soften(c, 2f)
        setPaddingRelative(context.dp(20), 0, context.dp(if (trailing != null) 6 else 20), 0)
        minimumHeight = context.dp(56)
        addView(context.icon(leading, c.text2, 22))
        edit = EditText(context).apply {
            background = null
            this.hint = hint
            textSize = 16f
            typeface = CalmType.regular
            setTextColor(c.text)
            setHintTextColor(c.text3)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setPaddingRelative(context.dp(14), context.dp(14), context.dp(8), context.dp(14))
            defaultFocusHighlightEnabled = false
            setOnFocusChangeListener { _, on -> if (!on) keyed = false; showRing() }
        }
        addView(edit, LayoutParams(0, WRAP_CONTENT, 1f))
        if (trailing != null) {
            addView(View(context).apply { setBackgroundColor(c.line) }, LayoutParams(context.dp(1), context.dp(26)))
            val img = ImageView(context).apply { setImageDrawable(LineIcon(trailing, c.text2)) }
            trailingImage = img
            val btn = FrameLayout(context).apply {
                addView(img, FrameLayout.LayoutParams(context.dp(22), context.dp(22), Gravity.CENTER))
                pressable(c, context.dpf(24f))
                setOnClickListener { onTrailing?.invoke() }
            }
            addView(btn, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = context.dp(4) })
        }
    }
}

fun blendColor(a: Int, b: Int, t: Float): Int = Color.argb(
    (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t).toInt(),
    (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
    (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
    (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt(),
)

// ---------------------------------------------------------------------------------------
// Notification card ("All set! Your changes have been saved.")
// ---------------------------------------------------------------------------------------

object Notice {
    private const val TAG = "calm-notice"

    fun show(host: FrameLayout, c: CalmColors, title: String, message: String? = null, ok: Boolean = true, top: Boolean = false, offsetPx: Int = 0) {
        val ctx = host.context
        host.findViewWithTag<View>(TAG)?.let { host.removeView(it) }
        val card = LinearLayout(ctx).apply {
            tag = TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(c.mist, ctx.dpf(22f), c.cardEdge, ctx.dp(1))
            soften(c, 6f)
            setPaddingRelative(ctx.dp(14), ctx.dp(14), ctx.dp(8), ctx.dp(14))
        }
        val badge = FrameLayout(ctx).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (ok) c.accent else c.sand) }
            addView(ctx.icon(if (ok) LineIcon.Kind.CHECK else LineIcon.Kind.INFO, if (ok) c.onAccent else 0xFF2A2620.toInt(), 18), FrameLayout.LayoutParams(ctx.dp(18), ctx.dp(18), Gravity.CENTER))
        }
        card.addView(badge, LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38)))
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(ctx.dp(14), 0, ctx.dp(8), 0) }
        col.addView(ctx.calmText(title, 15.5f, c.text, CalmType.semibold))
        if (message != null) col.addView(ctx.calmText(message, 13f, c.text2).apply { setPaddingRelative(0, ctx.dp(4), 0, 0) })
        card.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val close = FrameLayout(ctx).apply {
            addView(ctx.icon(LineIcon.Kind.CLOSE, c.text2, 18), FrameLayout.LayoutParams(ctx.dp(18), ctx.dp(18), Gravity.CENTER))
            pressable(c, ctx.dpf(24f))
        }
        card.addView(close, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        val w = min(host.width.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels, ctx.dp(480) + ctx.dp(32)) - ctx.dp(32)
        val lp = FrameLayout.LayoutParams(w, WRAP_CONTENT, (if (top) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL)
        if (top) lp.topMargin = offsetPx + ctx.dp(16) else lp.bottomMargin = offsetPx + ctx.dp(20)
        host.addView(card, lp)
        val dy = ctx.dpf(if (top) -24f else 24f)
        card.alpha = 0f
        card.translationY = dy
        card.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
        val hide = Runnable {
            card.animate().alpha(0f).translationY(dy).setDuration(180).withEndAction { host.removeView(card) }.start()
        }
        close.setOnClickListener { card.removeCallbacks(hide); hide.run() }
        card.postDelayed(hide, 3200)
    }
}

// ---------------------------------------------------------------------------------------
// Dialogs and bottom sheets in kit style
// ---------------------------------------------------------------------------------------

/**
 * [sheet]: a bottom sheet. [top]: a card pinned to the top of the screen, for boxes you type in,
 * so the keyboard can never cover it (some keyboards, split ones on foldables in particular,
 * don't report their height to a dialog, and a bottom sheet then stays hidden behind them).
 * [beside]: a menu next to this point of the window, for a right click or on a large screen.
 */
class CalmDialog(
    private val act: Activity, private val c: CalmColors, private val sheet: Boolean = false, private val top: Boolean = false,
    private val beside: Point? = null,
) {
    val dialog = Dialog(act)
    val body: LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        val r = act.dpf(28f)
        background = if (sheet) GradientDrawable().apply {
            setColor(c.card)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        } else roundRect(c.card, r, c.cardEdge, act.dp(1))
        soften(c, 10f)
        if (beside != null) setPaddingRelative(act.dp(14), act.dp(18), act.dp(14), act.dp(10))
        else setPaddingRelative(act.dp(24), act.dp(if (sheet) 12 else 26), act.dp(24), act.dp(if (sheet) 28 else 24))
    }
    private val frame = MaxWidthFrame(act, act.dp(if (sheet) 640 else 440))

    private val bodyPadBottom = act.dp(if (sheet) 28 else 24)

    /** Sheets only: called with each new set of window insets (the keyboard opening, say). */
    var onInsets: ((android.view.WindowInsets) -> Unit)? = null

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        frame.onEscape = { dialog.cancel() }
        frame.setPaddingRelative(if (sheet) 0 else act.dp(16), act.dp(16), if (sheet) 0 else act.dp(16), if (sheet) 0 else act.dp(16))
        if (beside == null) frame.addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        else {
            // a low window: the menu scrolls
            frame.addView(ScrollView(act).apply {
                isVerticalScrollBarEnabled = false
                clipChildren = false
                addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            frame.clipChildren = false
            frame.clipToPadding = false
        }
        if (sheet) {
            frame.setOnApplyWindowInsetsListener { _, insets ->
                // stay above the navigation bar, and above the keyboard when a sheet has a text field
                val nav = insets.getInsets(android.view.WindowInsets.Type.navigationBars() or android.view.WindowInsets.Type.ime()).bottom
                body.setPadding(body.paddingLeft, body.paddingTop, body.paddingRight, bodyPadBottom + nav)
                onInsets?.invoke(insets)
                insets
            }
        }
        if (sheet) {
            body.addView(View(act).apply { background = roundRect(c.line, act.dpf(2f)) }, LinearLayout.LayoutParams(act.dp(40), act.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = act.dp(18)
            })
        }
        dialog.setContentView(frame, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL or (if (sheet) Gravity.BOTTOM else if (top) Gravity.TOP else Gravity.CENTER_VERTICAL)))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(if (sheet) Gravity.BOTTOM else if (top) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER)
            // a top card stays where it is when the keyboard opens (nothing to pan or squeeze)
            if (top) setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            setDimAmount(0.32f)
            if (sheet) {
                setDecorFitsSystemWindows(false)
                attributes = attributes.apply { fitInsetsTypes = 0; fitInsetsSides = 0 }
                isNavigationBarContrastEnforced = false
            }
        }
    }

    fun badge(kind: LineIcon.Kind) = apply {
        body.addView(act.iconBadge(c, kind, 56), LinearLayout.LayoutParams(act.dp(56), act.dp(56)).apply { bottomMargin = act.dp(16) })
    }

    fun title(s: String) = apply {
        body.addView(act.calmText(s, 20f, c.text, CalmType.semibold).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
    }

    fun label(s: String) = apply {
        body.addView(act.sectionLabel(c, s), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = act.dp(14) })
    }

    fun message(s: String) = apply {
        body.addView(act.calmText(s, 14.5f, c.text2).apply { setPaddingRelative(0, act.dp(8), 0, 0) })
    }

    fun add(v: View, topMarginDp: Int = 18) = apply {
        body.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = act.dp(topMarginDp) })
    }

    /** List row with an icon badge; [selected] shows a tick. */
    fun row(kind: LineIcon.Kind, label: String, sub: String? = null, selected: Boolean = false, onClick: () -> Unit) = apply {
        if (body.childCount > 1 && body.getChildAt(body.childCount - 1) !is LinearLayout) {
            body.addView(View(act), LinearLayout.LayoutParams(MATCH_PARENT, act.dp(10)))
        }
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(act.dp(6), act.dp(10), act.dp(6), act.dp(10))
            pressable(c, act.dpf(16f))
            setOnClickListener { dialog.dismiss(); onClick() }
        }
        row.addView(act.iconBadge(c, kind, 44), LinearLayout.LayoutParams(act.dp(44), act.dp(44)))
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(act.dp(16), 0, act.dp(8), 0) }
        col.addView(act.calmText(label, 16f, c.text, CalmType.medium))
        if (sub != null) col.addView(act.calmText(sub, 13f, c.text2).apply { setPaddingRelative(0, act.dp(3), 0, 0) })
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (selected) row.addView(act.icon(LineIcon.Kind.CHECK, c.accent, 22))
        body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** List row for another app: its own icon instead of an icon badge. */
    fun appRow(icon: android.graphics.drawable.Drawable?, label: String, onClick: () -> Unit) = apply {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(act.dp(6), act.dp(10), act.dp(6), act.dp(10))
            pressable(c, act.dpf(16f))
            setOnClickListener { dialog.dismiss(); onClick() }
        }
        val box = FrameLayout(act)
        if (icon != null) box.addView(ImageView(act).apply { setImageDrawable(icon) }, FrameLayout.LayoutParams(act.dp(34), act.dp(34), Gravity.CENTER))
        row.addView(box, LinearLayout.LayoutParams(act.dp(44), act.dp(44)))
        row.addView(act.calmText(label, 16f, c.text, CalmType.medium).apply { setPaddingRelative(act.dp(16), 0, act.dp(8), 0) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** Secondary (outlined) and primary (sage, with arrow) pill buttons side by side. */
    fun actions(secondary: String?, onSecondary: () -> Unit = {}, primary: String, primaryIcon: LineIcon.Kind? = LineIcon.Kind.ARROW_RIGHT, autoDismiss: Boolean = true, onPrimary: () -> Unit) = apply {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            clipChildren = false // let the pill's soft shadow show
            clipToPadding = false
        }
        if (secondary != null) {
            row.addView(act.secondaryButton(c, secondary) { dialog.dismiss(); onSecondary() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = act.dp(12) })
        }
        row.addView(act.primaryButton(c, primary, primaryIcon) { if (autoDismiss) dialog.dismiss(); onPrimary() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = act.dp(24) })
    }

    /** Puts the menu with a corner at [at], on the side where it fits, whole inside the window. */
    @SuppressLint("RtlHardcoded") // a place in the window, whichever way the words run
    private fun moveTo(at: Point) {
        val app = act.window.decorView
        val bars = app.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()) ?: Insets.NONE
        val w = min(act.dp(344), app.width - bars.left - bars.right)
        val room = app.height - bars.top - bars.bottom
        frame.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(room, View.MeasureSpec.AT_MOST))
        val h = frame.measuredHeight
        // the frame leaves room for the shadow around the card itself
        val pad = act.dp(16)
        val right = at.x - pad
        val left = at.x - w + pad
        val x = if (act.rtlUi()) { if (left >= bars.left) left else right } else if (right + w <= app.width - bars.right) right else left
        val y = if (at.y - pad + h <= app.height - bars.bottom) at.y - pad else at.y - h + pad
        dialog.window?.apply {
            setGravity(Gravity.TOP or Gravity.LEFT)
            setLayout(w, WRAP_CONTENT)
            setDimAmount(0.14f)
            attributes = attributes.apply {
                fitInsetsTypes = 0
                fitInsetsSides = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                this.x = x.coerceIn(bars.left, maxOf(bars.left, app.width - bars.right - w))
                this.y = y.coerceIn(bars.top, maxOf(bars.top, app.height - bars.bottom - h))
            }
        }
    }

    fun show() = apply { beside?.let(::moveTo); dialog.show() }
    fun dismiss() = dialog.dismiss()
}

/** True when the interface is in Arabic (or another right-to-left language). */
fun Context.rtlUi(): Boolean = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

/**
 * Letter spacing for Latin labels only: spacing out Arabic letters breaks the way they join,
 * so right-to-left interfaces get none.
 */
fun Context.spacing(em: Float): Float = if (rtlUi()) 0f else em

/**
 * The reader's floating top card: one row of buttons with the title (and progress) between them.
 * When the buttons leave the title less than [minTitleDp] (a foldable's narrow cover screen, a
 * small split window), the title moves to its own line under the buttons instead of being cut to
 * a word. It checks on every measure, so rotating, folding or resizing the window switches it back.
 */
class TopCard(context: Context, private val maxWidthPx: Int = 0, private val minTitleDp: Int = 150) : LinearLayout(context) {
    /** Add the buttons here, and the title with [addTitle] where it sits in the wide layout. */
    val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val inline = FrameLayout(context)
    private val below = FrameLayout(context)
    private var title: View? = null
    private var stacked = false

    init {
        orientation = VERTICAL
        addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(below, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        below.visibility = GONE
        val d = resources.displayMetrics.density
        below.setPaddingRelative((8 * d).toInt(), (2 * d).toInt(), 0, (6 * d).toInt())
    }

    fun addTitle(v: View) {
        title = v
        // the slot keeps its weight when the title moves out, so the buttons stay at the end
        row.addView(inline, LayoutParams(0, WRAP_CONTENT, 1f))
        inline.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL))
    }

    override fun onMeasure(offered: Int, heightMeasureSpec: Int) {
        val widthMeasureSpec = cappedSpec(offered, maxWidthPx)
        val t = title
        if (t != null && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val avail = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight -
                row.paddingLeft - row.paddingRight
            var fixed = 0
            for (i in 0 until row.childCount) {
                val ch = row.getChildAt(i)
                if (ch === inline || ch.visibility == GONE) continue
                val lp = ch.layoutParams as LayoutParams
                val w = if (lp.width >= 0) lp.width else {
                    ch.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    ch.measuredWidth
                }
                fixed += w + lp.leftMargin + lp.rightMargin
            }
            val want = avail - fixed < (minTitleDp * resources.displayMetrics.density)
            if (want != stacked) {
                stacked = want
                (t.parent as? ViewGroup)?.removeView(t)
                if (want) {
                    below.addView(t, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    below.visibility = VISIBLE
                } else {
                    inline.addView(t, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL))
                    below.visibility = GONE
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
