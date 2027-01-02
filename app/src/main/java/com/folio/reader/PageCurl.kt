package com.folio.reader

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.hypot

/**
 * Draws [shade], whose gradient begins at the crease through ([x], [y]) and has faded out [w]
 * further on in the direction ([nx], [ny]), only as far as it can be seen. The rest of the page would
 * be painted with nothing, in every frame of a turn.
 */
fun Canvas.drawCreaseShade(x: Float, y: Float, nx: Float, ny: Float, w: Float, shade: Paint, path: Path) {
    val far = 2f * hypot(width.toFloat(), height.toFloat())
    val ux = -ny * far
    val uy = nx * far
    path.reset()
    path.moveTo(x + ux - nx * far, y + uy - ny * far)
    path.lineTo(x - ux - nx * far, y - uy - ny * far)
    path.lineTo(x - ux + nx * w, y - uy + ny * w)
    path.lineTo(x + ux + nx * w, y + uy + ny * w)
    path.close()
    drawPath(path, shade)
}

/**
 * Geometry of a sheet being peeled back from one corner.
 *
 * Canonical frame: the sheet occupies [0,W] x [0,H] and is lifted by its corner f = (W,H).
 * (a.x, a.y) is where that corner currently is (it follows the finger). The crease is the
 * perpendicular bisector of a-f; two quadratic curves either side of it fake the paper's bend.
 *
 *   c, e, b : start, control and end of the lower curl curve (c, e on the bottom edge)
 *   j, h, k : start, control and end of the upper curl curve (j, h on the right edge)
 *   d, i    : points on those curves where the visible back of the sheet begins
 *
 * kappa controls how round the curl is (0 = sharp crease). It is eased to 0 at the start and
 * end of a turn so a fully turned page lands exactly flat.
 */
class CurlGeometry {
    var valid = false
    var ax = 0f; var ay = 0f
    var gx = 0f; var gy = 0f
    var cx = 0f; var cy = 0f
    var ex = 0f; var ey = 0f
    var bx = 0f; var by = 0f
    var jx = 0f; var jy = 0f
    var hx = 0f; var hy = 0f
    var kx = 0f; var ky = 0f
    var dx = 0f; var dy = 0f
    var ix = 0f; var iy = 0f

    private var dcx = 0.0

    fun compute(ax0: Float, ay0: Float, w: Float, h: Float, kappa: Float) {
        val W = w.toDouble()
        val H = h.toDouble()
        var x = ax0.toDouble()
        var y = ay0.toDouble()
        if (W - x < 0.5 || W <= 1.0 || H <= 1.0) { valid = false; return }
        // Keep the crease from becoming numerically vertical (keeps coordinates sane).
        val half = (W - x) / 2.0
        val minLift = maxOf(1.0, 2.0 * half * half / 1.0e6)
        if (H - y < minLift) y = H - minLift
        solve(x, y, W, H, kappa.toDouble())
        if (dcx < 0.0) {
            // The sheet would tear away from its spine: pull the corner back along a-f.
            val s = W / (W - dcx)
            x = W + (x - W) * s
            y = H + (y - H) * s
            solve(x, y, W, H, kappa.toDouble())
        }
        valid = true
    }

    private fun solve(x: Double, y: Double, fx: Double, fy: Double, k: Double) {
        val gX = (x + fx) / 2.0
        val gY = (y + fy) / 2.0
        val eX = gX - (fy - gY) * (fy - gY) / (fx - gX)
        val eY = fy
        val hX = fx
        val hY = gY - (fx - gX) * (fx - gX) / (fy - gY)
        val cX = eX - (fx - eX) * k
        val cY = fy
        val jX = fx
        val jY = hY - (fy - hY) * k
        val b = intersect(x, y, eX, eY, cX, cY, jX, jY, eX, eY)
        val kk = intersect(x, y, hX, hY, cX, cY, jX, jY, hX, hY)
        dcx = cX
        ax = x.toFloat(); ay = y.toFloat()
        gx = gX.toFloat(); gy = gY.toFloat()
        cx = cX.toFloat(); cy = cY.toFloat()
        ex = eX.toFloat(); ey = eY.toFloat()
        bx = b[0].toFloat(); by = b[1].toFloat()
        jx = jX.toFloat(); jy = jY.toFloat()
        hx = hX.toFloat(); hy = hY.toFloat()
        kx = kk[0].toFloat(); ky = kk[1].toFloat()
        dx = ((cX + 2 * eX + b[0]) / 4.0).toFloat()
        dy = ((2 * eY + cY + b[1]) / 4.0).toFloat()
        ix = ((jX + 2 * hX + kk[0]) / 4.0).toFloat()
        iy = ((2 * hY + jY + kk[1]) / 4.0).toFloat()
    }

    /** Intersection of line p1-p2 with line p3-p4 (falls back to (fx,fy) if parallel). */
    private fun intersect(
        x1: Double, y1: Double, x2: Double, y2: Double,
        x3: Double, y3: Double, x4: Double, y4: Double,
        fbx: Double, fby: Double,
    ): DoubleArray {
        val den = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4)
        if (kotlin.math.abs(den) < 1e-9) return doubleArrayOf(fbx, fby)
        val t = ((x1 - x3) * (y3 - y4) - (y1 - y3) * (x3 - x4)) / den
        return doubleArrayOf(x1 + t * (x2 - x1), y1 + t * (y2 - y1))
    }
}
