package com.folio.reader

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Animates a page turn between two snapshots of the reading surface:
 * [earlier] (the screen before, in book order) and [later] (the screen after).
 * Used by the EPUB reader, whose pages live in a WebView that can only show one screen at a time.
 *
 * State 0 shows [earlier], state 1 shows [later]. A forward turn goes 0 -> 1, a backward one 1 -> 0.
 */
class TurnOverlay(context: Context) : View(context) {

    var earlier: Bitmap? = null
        set(v) { field = v; invalidate() }
    var later: Bitmap? = null
        set(v) { field = v; invalidate() }

    var style = ReaderView.TURN_CURL
    var rtl = false
    var twoUp = false
    var paper = Color.WHITE
    var ink = Color.BLACK
    var dark = false

    val running get() = anim != null || dragging
    private var forward = true
    private var dragging = false
    private var anim: ValueAnimator? = null
    private var downX = 0f
    private var downY = 0f

    // curl state (canonical sheet frame, like ReaderView)
    private var ax = 0f
    private var ay = 0f
    private var a0x = 0f
    private var a0y = 0f
    private var gain = 1f
    private var flipY = false
    private var vertical = true
    // slide state: 0 shows earlier, 1 shows later
    private var t = 0f

    private val geo = CurlGeometry()
    private val pathT = Path()
    private val pathB = Path()
    private val pathStrip = Path()
    private val curlMatrix = Matrix()
    private val foldMatrix = Matrix()
    private val spineMatrix = Matrix()
    private val pts = FloatArray(14)
    private val quad = FloatArray(8)
    private val flapPoly = FloatArray(20)
    private val fill = Paint()
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val faint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val spine = Paint()

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun sheet(): RectF {
        val w = width.toFloat()
        val h = height.toFloat()
        if (!twoUp) return RectF(0f, 0f, w, h)
        return if (!rtl) RectF(w / 2f, 0f, w, h) else RectF(0f, 0f, w / 2f, h)
    }

    // =====================================================================
    // Driving the turn
    // =====================================================================

    /** Finger went down at (x, y) and started dragging; [forward] = towards later pages. */
    fun beginDrag(forward: Boolean, x: Float, y: Float) {
        cancelAnim()
        this.forward = forward
        dragging = true
        downX = x; downY = y
        if (style == ReaderView.TURN_CURL) {
            val s = sheet()
            val w = s.width(); val h = s.height()
            val y0 = (y - s.top) / h
            flipY = y0 < 0.33f
            vertical = !flipY && y0 <= 0.67f
            a0x = if (forward) w else -w
            a0y = h - if (vertical) h * 0.04f else 1f
            gain = if (forward || twoUp) 1f else 2f
            ax = a0x; ay = a0y
        } else {
            t = if (forward) 0f else 1f
        }
        invalidate()
    }

    fun drag(x: Float, y: Float) {
        if (!dragging) return
        val dxc = if (rtl) -(x - downX) else (x - downX)
        if (style == ReaderView.TURN_CURL) {
            val s = sheet()
            val w = s.width(); val h = s.height()
            val dyc = if (flipY) -(y - downY) else (y - downY)
            ax = (a0x + dxc * gain).coerceIn(-w, w - 0.5f)
            ay = if (vertical) a0y else (a0y + dyc).coerceIn(-0.1f * h, h - 1f)
        } else {
            t = ((if (forward) 0f else 1f) - dxc / width).coerceIn(0f, 1f)
        }
        invalidate()
    }

    /** Finger lifted. [done] receives true if the turn completed (the other screen is now showing). */
    fun release(vx: Float, done: (Boolean) -> Unit) {
        dragging = false
        val vxc = if (rtl) -vx else vx
        val fl = dp(350f)
        val showLater = if (style == ReaderView.TURN_CURL) {
            val w = sheet().width()
            val p = (w - ax) / (2f * w)
            if (forward) vxc < -fl || (p > 0.12f && vxc < fl) else !(vxc > fl || (p < 0.88f && vxc > -fl))
        } else {
            if (forward) vxc < -fl || (t > 0.18f && vxc < fl) else !(vxc > fl || (t < 0.82f && vxc > -fl))
        }
        animateTo(showLater, arc = 0f) { done(showLater == forward) }
    }

    /** Tap / key turn: the whole turn plays by itself. */
    fun play(forward: Boolean, done: () -> Unit) {
        cancelAnim()
        this.forward = forward
        dragging = false
        if (style == ReaderView.TURN_CURL) {
            val s = sheet()
            flipY = false; vertical = true
            ax = if (forward) s.width() - 1f else -s.width()
            ay = s.height()
            a0y = s.height()
        } else {
            t = if (forward) 0f else 1f
        }
        animateTo(forward, arc = 0.12f) { done() }
    }

    fun cancelAnim() {
        anim?.cancel()
        anim = null
    }

    private fun animateTo(showLater: Boolean, arc: Float, end: () -> Unit) {
        anim?.cancel()
        val a = ValueAnimator.ofFloat(0f, 1f)
        if (style == ReaderView.TURN_CURL) {
            val s = sheet()
            val toX = if (showLater) -s.width() else s.width()
            val x0 = ax; val y0 = ay; val y1 = s.height()
            a.duration = if (arc > 0f) 520L else (160 + 340 * abs(toX - x0) / (2f * s.width())).toLong()
            a.interpolator = if (arc > 0f) AccelerateDecelerateInterpolator() else DecelerateInterpolator(1.3f)
            a.addUpdateListener {
                val k = it.animatedValue as Float
                ax = x0 + (toX - x0) * k
                ay = y0 + (y1 - y0) * k - s.height() * arc * sin(PI * k).toFloat()
                invalidate()
            }
        } else {
            val t0 = t
            val t1 = if (showLater) 1f else 0f
            a.duration = (140 + 220 * abs(t1 - t0)).toLong()
            a.interpolator = DecelerateInterpolator(1.5f)
            a.addUpdateListener { t = t0 + (t1 - t0) * (it.animatedValue as Float); invalidate() }
        }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (anim === a) anim = null
                if (!cancelled) end()
            }
        })
        anim = a
        a.start()
    }

    // =====================================================================
    // Drawing
    // =====================================================================

    override fun onDraw(c: Canvas) {
        if (style == ReaderView.TURN_CURL) drawCurl(c) else drawSlide(c)
    }

    private fun drawScreen(c: Canvas, b: Bitmap?) {
        if (b != null && !b.isRecycled) c.drawBitmap(b, 0f, 0f, bmpPaint)
        else { fill.color = paper; c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill) }
    }

    private fun drawSpine(c: Canvas, top: Float, bottom: Float) {
        if (!twoUp) return
        val x = width / 2f
        val w = dp(16f)
        spine.shader = LinearGradient(
            x - w, 0f, x + w, 0f,
            intArrayOf(0, Themes.withAlpha(Color.BLACK, if (dark) 70 else 30), 0),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
        )
        c.drawRect(x - w, top, x + w, bottom, spine)
    }

    private fun drawSlide(c: Canvas) {
        val w = width.toFloat()
        // later page slides in from the reading direction's far side
        val dirSign = if (rtl) -1f else 1f
        val offEarlier = -t * w * dirSign
        val offLater = (1f - t) * w * dirSign
        c.save(); c.translate(offEarlier, 0f); drawScreen(c, earlier); drawSpine(c, 0f, height.toFloat()); c.restore()
        c.save(); c.translate(offLater, 0f); drawScreen(c, later); drawSpine(c, 0f, height.toFloat()); c.restore()
    }

    private fun drawCurl(c: Canvas) {
        val sheet = sheet()
        val w = sheet.width()
        val h = sheet.height()
        val p = ((w - ax) / (2f * w)).coerceIn(0f, 1f)
        val kappa = 0.5f * minOf(1f, 2f * (1f - p), 8f * p)
        val strength = (kappa / 0.5f).coerceIn(0f, 1f)
        geo.compute(ax, ay, w, h, kappa)

        // 1. the earlier screen
        drawScreen(c, earlier)
        drawSpine(c, 0f, height.toFloat())
        if (!geo.valid) return

        curlMatrix.setScale(if (rtl) -1f else 1f, if (flipY) -1f else 1f)
        curlMatrix.postTranslate(if (rtl) sheet.right else sheet.left, if (flipY) sheet.bottom else sheet.top)
        val g = geo
        pathT.reset()
        pathT.moveTo(g.cx, g.cy); pathT.quadTo(g.ex, g.ey, g.bx, g.by); pathT.lineTo(g.ax, g.ay)
        pathT.lineTo(g.kx, g.ky); pathT.quadTo(g.hx, g.hy, g.jx, g.jy); pathT.lineTo(w, h); pathT.close()
        pathT.transform(curlMatrix)
        pathB.reset()
        pathB.moveTo(g.cx, g.cy); pathB.lineTo(g.dx, g.dy); pathB.lineTo(g.ix, g.iy); pathB.lineTo(g.jx, g.jy); pathB.lineTo(w, h); pathB.close()
        pathB.transform(curlMatrix)

        pts[0] = g.ax; pts[1] = g.ay; pts[2] = g.ex; pts[3] = g.ey; pts[4] = g.hx; pts[5] = g.hy
        pts[6] = g.dx; pts[7] = g.dy; pts[8] = w; pts[9] = h; pts[10] = g.gx; pts[11] = g.gy; pts[12] = g.ix; pts[13] = g.iy
        curlMatrix.mapPoints(pts, 0, pts, 0, 7)
        val sax = pts[0]; val say = pts[1]; val ex = pts[2]; val ey = pts[3]; val hx = pts[4]; val hy = pts[5]
        val dx = pts[6]; val dy = pts[7]; val fx = pts[8]; val fy = pts[9]; val gx = pts[10]; val gy = pts[11]
        val ix = pts[12]; val iy = pts[13]
        var nx = fx - gx
        var ny = fy - gy
        val nl = hypot(nx, ny).coerceAtLeast(0.001f)
        nx /= nl; ny /= nl
        val lift = hypot(fx - sax, fy - say)

        // 2. what the turning sheet reveals: the later screen
        c.save()
        c.clipRect(sheet); c.clipPath(pathT); c.clipPath(pathB)
        drawScreen(c, later)
        drawSpine(c, 0f, height.toFloat())
        val wb = min(dp(42f), lift * 0.3f).coerceAtLeast(1f)
        shade.shader = LinearGradient(dx, dy, dx + nx * wb, dy + ny * wb, Themes.withAlpha(Color.BLACK, ((if (dark) 150 else 95) * strength).roundToInt()), 0, Shader.TileMode.CLAMP)
        c.drawCreaseShade(dx, dy, nx, ny, wb, shade, pathStrip)
        c.restore()

        // fold reflection across the crease
        val ul = hypot(hx - ex, hy - ey).coerceAtLeast(0.001f)
        val ux = (hx - ex) / ul
        val uy = (hy - ey) / ul
        val m11 = ux * ux - uy * uy
        val m12 = 2f * ux * uy
        val m22 = uy * uy - ux * ux
        foldMatrix.setValues(floatArrayOf(m11, m12, ex - (m11 * ex + m12 * ey), m12, m22, ey - (m12 * ex + m22 * ey), 0f, 0f, 1f))

        castShadow(c, sheet, sax, say, dx, dy, ix, iy, lift, strength)

        // 3. the back of the sheet
        c.save()
        c.clipPath(pathT); c.clipOutPath(pathB)
        c.concat(foldMatrix); c.clipRect(sheet); c.concat(foldMatrix)
        c.save()
        c.concat(foldMatrix)
        if (twoUp) {
            // a book: the back of this sheet is the later screen's facing page
            val spineX = width / 2f
            spineMatrix.setScale(-1f, 1f, spineX, 0f)
            c.concat(spineMatrix)
            c.clipRect(if (!rtl) RectF(0f, 0f, spineX, height.toFloat()) else RectF(spineX, 0f, width.toFloat(), height.toFloat()))
            drawScreen(c, later)
        } else {
            // a single sheet: the print of the earlier page shows faintly through the paper
            fill.color = blend(paper, ink, if (dark) 0.07f else 0.04f)
            c.drawRect(sheet, fill)
            earlier?.let { if (!it.isRecycled) { faint.alpha = 34; c.drawBitmap(it, 0f, 0f, faint) } }
        }
        c.restore()
        val wf = min(dp(34f), lift * 0.25f).coerceAtLeast(1f)
        shade.shader = LinearGradient(dx, dy, dx - nx * wf, dy - ny * wf, Themes.withAlpha(Color.BLACK, ((if (dark) 110 else 60) * strength).roundToInt()), 0, Shader.TileMode.CLAMP)
        c.drawCreaseShade(dx, dy, -nx, -ny, wf, shade, pathStrip)
        c.restore()
    }

    private fun castShadow(c: Canvas, sheet: RectF, ax: Float, ay: Float, dx: Float, dy: Float, ix: Float, iy: Float, lift: Float, strength: Float) {
        val alpha = ((if (dark) 120 else 60) * strength).roundToInt()
        if (alpha <= 0) return
        quad[0] = sheet.left; quad[1] = sheet.top; quad[2] = sheet.right; quad[3] = sheet.top
        quad[4] = sheet.right; quad[5] = sheet.bottom; quad[6] = sheet.left; quad[7] = sheet.bottom
        foldMatrix.mapPoints(quad)
        var nx = -(iy - dy)
        var ny = ix - dx
        val nl = hypot(nx, ny)
        if (nl < 1e-3f) return
        nx /= nl; ny /= nl
        if (nx * (ax - dx) + ny * (ay - dy) < 0) { nx = -nx; ny = -ny }
        fun side(x: Float, y: Float) = (x - dx) * nx + (y - dy) * ny
        var n = 0
        for (k in 0 until 4) {
            val px = quad[2 * k]; val py = quad[2 * k + 1]
            val qx = quad[(2 * k + 2) % 8]; val qy = quad[(2 * k + 3) % 8]
            val sp = side(px, py); val sq = side(qx, qy)
            if (sp >= 0) { flapPoly[2 * n] = px; flapPoly[2 * n + 1] = py; n++ }
            if ((sp >= 0) != (sq >= 0)) {
                val tt = sp / (sp - sq)
                flapPoly[2 * n] = px + (qx - px) * tt; flapPoly[2 * n + 1] = py + (qy - py) * tt; n++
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
            if (abs(side(px, py)) < 0.5f && abs(side(qx, qy)) < 0.5f) continue
            val l = hypot(qx - px, qy - py)
            if (l < 1f) continue
            var mx = -(qy - py) / l
            var my = (qx - px) / l
            if (mx * (cx - px) + my * (cy - py) > 0) { mx = -mx; my = -my }
            pathStrip.reset()
            pathStrip.moveTo(px, py); pathStrip.lineTo(qx, qy); pathStrip.lineTo(qx + mx * w, qy + my * w); pathStrip.lineTo(px + mx * w, py + my * w); pathStrip.close()
            c.save()
            c.clipPath(pathStrip)
            shade.shader = LinearGradient(px, py, px + mx * w, py + my * w, Themes.withAlpha(Color.BLACK, alpha), 0, Shader.TileMode.CLAMP)
            c.drawPaint(shade)
            c.restore()
        }
    }

    private fun blend(a: Int, b: Int, k: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * k).roundToInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * k).roundToInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).roundToInt(),
    )

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelAnim()
    }
}
