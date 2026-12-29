package com.folio.reader

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One square of a page, drawn at [level] (an index into [TilePlan.LEVELS]). */
data class TileKey(val level: Int, val page: Int, val col: Int, val row: Int)

/**
 * Which sharp squares the quick preview needs, and in what order. Pages are drawn sharp at a few
 * fixed sizes instead of at the exact zoom, so a square stays good while the zoom changes, and the
 * size a zoom is about to need can be drawn before the fingers get there.
 *
 * Everything here is in content units: the pages as laid out at zoom 1. Plain Kotlin, no Android.
 */
class TilePlan(
    /** Left edge and width of every page, and the top and height of each. */
    private val left: Float,
    private val width: Float,
    private val tops: FloatArray,
    private val heights: FloatArray,
) {
    companion object {
        /** Sizes the pages are drawn sharp at, as times the fit-width size. The last is the largest zoom. */
        val LEVELS = floatArrayOf(2.5f, 4f, 6f)
        /** Below this zoom the fit-width pages are sharp enough. */
        const val MIN_ZOOM = 1.15f
        /** A size is used until it would be stretched by more than this. */
        private const val STRETCH = 1.05f
        /** A size is drawn ahead once it covers at most this many screens of pixels. */
        private const val AHEAD = 6.5f
        /** Side of a square, with a border of one pixel all round so that neighbours meet without a seam. */
        const val SIDE = 768
        const val INNER = SIDE - 2

        /** The size to show at [zoom], or -1 for the fit-width pages. */
        fun levelFor(zoom: Float): Int {
            if (zoom < MIN_ZOOM) return -1
            val i = LEVELS.indexOfFirst { zoom <= it * STRETCH }
            return if (i < 0) LEVELS.size - 1 else i
        }
    }

    /** Size of page [p] in pixels at [level]. */
    fun pageW(level: Int) = max(1, (width * LEVELS[level]).roundToInt())
    fun pageH(level: Int, p: Int) = max(1, (heights[p] * LEVELS[level]).roundToInt())

    /** The part of its page that [k] shows, in that page's pixels: left, top, right, bottom. */
    fun cell(k: TileKey): IntArray {
        val x = k.col * INNER
        val y = k.row * INNER
        return intArrayOf(x, y, min(x + INNER, pageW(k.level)), min(y + INNER, pageH(k.level, k.page)))
    }

    /** Bytes of the bitmap for [k], border included. */
    fun bytes(k: TileKey): Long = cell(k).let { (it[2] - it[0] + 2L) * (it[3] - it[1] + 2L) * 4L }

    /** Pages touching the content rows [t] to [b]. */
    private fun pages(t: Float, b: Float): IntRange {
        if (tops.isEmpty()) return IntRange.EMPTY
        var lo = 0; var hi = tops.size - 1
        while (lo < hi) { val mid = (lo + hi) / 2; if (tops[mid] + heights[mid] < t) lo = mid + 1 else hi = mid }
        var last = lo
        while (last + 1 < tops.size && tops[last + 1] < b) last++
        return lo..last
    }

    /** The squares of [level] that touch a box, nearest to its middle first. */
    fun inside(level: Int, l: Float, t: Float, r: Float, b: Float): List<TileKey> {
        val found = ArrayList<Pair<Float, TileKey>>()
        val w = pageW(level)
        for (p in pages(t, b)) {
            val h = pageH(level, p)
            val kx = w / width
            val ky = h / heights[p]
            val x0 = max(0f, (l - left) * kx); val x1 = min(w.toFloat(), (r - left) * kx)
            val y0 = max(0f, (t - tops[p]) * ky); val y1 = min(h.toFloat(), (b - tops[p]) * ky)
            if (x1 <= x0 || y1 <= y0) continue
            val mx = ((l + r) / 2 - left) * kx
            val my = ((t + b) / 2 - tops[p]) * ky
            for (row in floor(y0 / INNER).toInt() until ceil(y1 / INNER).toInt())
                for (col in floor(x0 / INNER).toInt() until ceil(x1 / INNER).toInt())
                    found += hypot((col + 0.5f) * INNER - mx, (row + 0.5f) * INNER - my) to TileKey(level, p, col, row)
        }
        found.sortBy { it.first }
        return found.map { it.second }
    }

    /** Squares worth having, the most needed first; the first [urgent] of them are on screen now. */
    class Want(val all: LinkedHashSet<TileKey>, val urgent: Int) {
        /**
         * The square to draw next, or null when all are there. Squares of [page], the one drawn from
         * last, go first among those equally needed: going to another page and back means reading both
         * again, which for a scan takes far longer than the squares themselves. With [now] only what
         * is on screen counts.
         */
        fun next(page: Int, now: Boolean, there: (TileKey) -> Boolean): TileKey? {
            var first: TileKey? = null
            var i = 0
            for (k in all) {
                if (i++ == urgent) { if (first != null || now) return first }
                if (there(k)) continue
                if (k.page == page) return k
                if (first == null) first = k
            }
            return first
        }
    }

    /**
     * Every square worth having while the box [l], [t], [r], [b] is on screen at [zoom], cut off
     * where [budget] bytes are full. Only pages on screen count.
     */
    fun wanted(l: Float, t: Float, r: Float, b: Float, zoom: Float, budget: Long): Want {
        val out = LinkedHashSet<TileKey>()
        var room = budget
        val shown = pages(t, b)
        fun add(level: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
            for (k in inside(level, x0, y0, x1, y1)) {
                if (room <= 0 || k.page !in shown || k in out) continue
                room -= bytes(k)
                if (room >= 0) out += k
            }
        }
        val now = levelFor(zoom)
        // on screen: the coarsest size first, as it is few squares and already far better than nothing
        if (now >= 0) add(0, l, t, r, b)
        if (now >= 0) add(now, l, t, r, b)
        val urgent = out.size
        // half a screen around it, for moving about
        val hw = (r - l) / 2
        val hh = (b - t) / 2
        if (now >= 0) add(now, l - hw, t - hh, r + hw, b + hh)
        // the size the next zoom in will need
        fun ahead(level: Int) {
            if (level < LEVELS.size && (LEVELS[level] / zoom).let { it * it } <= AHEAD) add(level, l, t, r, b)
        }
        ahead(now + 1)
        // what zooming out from here goes past
        for (i in 1 until now) add(i, l, t, r, b)
        val cx = (l + r) / 2
        val cy = (t + b) / 2
        add(0, cx - hw * zoom, cy - hh * zoom, cx + hw * zoom, cy + hh * zoom)
        // and a zoom in that goes further at once
        ahead(now + 2)
        return Want(out, urgent)
    }
}
