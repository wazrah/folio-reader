package com.folio.reader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * One printed line of a PDF page: its words, where its first character is in the page's text
 * ([start], counted as the PDF engine does) and its box in page points, from the top left.
 * [gap]: the widest empty stretch inside the line (a table's row has wide ones). [rects]: the
 * boxes of its pieces, l, t, r, b.
 */
class PdfLine(val text: String, val start: Int, val l: Float, val t: Float, val r: Float, val b: Float, val gap: Float, val rects: List<FloatArray>) {
    companion object {
        /**
         * Where the lines of a page's [text] begin and end (end exclusive, spaces trimmed). The
         * engine breaks lines with \r\n, but where a word is split by a hyphen it only leaves a
         * control character in the hyphen's place.
         */
        fun split(text: String): List<IntRange> {
            val out = ArrayList<IntRange>()
            var a = 0
            fun take(end: Int) {
                var s = a
                var e = end
                while (s < e && text[s].isWhitespace()) s++
                while (e > s && text[e - 1].isWhitespace()) e--
                if (e > s) out += s until e
            }
            for (i in text.indices) when (text[i]) {
                '\r', '\n' -> { take(i); a = i + 1 }
                '\u0002', '\uFFFE' -> { take(i + 1); a = i + 1 }
            }
            take(text.length)
            return out
        }

        private val SPACED = Regex("(\\S ){5,}\\S")

        /**
         * A heading set with wide letters comes as "C H A P T E R T W O": where the words part gets
         * a wider space, so that they can be told apart. [box]: left and right edge of a character.
         */
        fun spaced(text: String, box: (Int) -> FloatArray?): String {
            if (!SPACED.matches(text)) return text
            val at = (text.indices step 2).map { box(it) ?: return text }
            val gaps = at.zipWithNext { a, b -> max(b[0] - a[1], a[0] - b[1]) }
            val usual = gaps.sorted()[gaps.size / 2]
            val out = StringBuilder(text)
            gaps.forEachIndexed { i, g -> if (g > usual * 1.8f + 1) out.setCharAt(i * 2 + 1, '\u2003') }
            return out.toString()
        }

        /** A line from the [rects] (l, t, r, b quadruples, page points) the engine gives for its pieces. */
        fun of(text: String, start: Int, rects: List<FloatArray>): PdfLine? {
            val rs = rects.filter { it[2] > it[0] && it[3] > it[1] }.sortedBy { it[0] }
            if (rs.isEmpty()) return null
            var gap = 0f
            var end = rs[0][2]
            for (r in rs) { gap = max(gap, r[0] - end); end = max(end, r[2]) }
            return PdfLine(text, start, rs[0][0], rs.minOf { it[1] }, end, rs.maxOf { it[3] }, gap, rs)
        }
    }
}

/** Where the text and pictures of the pages come from. Boxes are l, t, r, b in page points. */
interface PdfPages {
    val count: Int
    fun width(page: Int): Float
    fun height(page: Int): Float
    fun lines(page: Int): List<PdfLine>
    /** [words]: the page's lines. A box may have a fifth number: 1 for a ruled table, 0 for a picture with no free corner. */
    fun pictures(page: Int, words: List<PdfLine>): List<FloatArray>
    /** The boxes of single characters of the page's text; null where the engine has none. */
    fun boxes(page: Int, chars: List<Int>): List<FloatArray?>
}

/**
 * A footnote. It is left out of the flowing text: a small button in place of its number there
 * opens it. [mark]: what it is called by ("13", "*"), empty when that isn't known.
 */
class FlowNote(val mark: String, val block: FlowBlock) {
    /** Where its number stands in the text of the same page, and how long that is; -1: not found. */
    var at = -1
    var length = 0
}

/** A paragraph, heading, table row, line of a table of contents, caption, picture or program listing of the flowing text. */
class FlowBlock(val kind: Kind, val page: Int) {
    enum class Kind { TEXT, HEAD, ROW, CONTENTS, CELL, CAPTION, PICTURE, CODE }

    val text = StringBuilder()
    /**
     * Where the text comes from: triples of (position in [text], PDF page, character on that
     * page). From each position on, one character of text is one character of the page.
     */
    val runs = ArrayList<Int>()
    /** The picture's box, or the box of the first line. */
    var box = FloatArray(4)
    var size = 0f
    /** The first line is set in, so a new paragraph starts here for certain. */
    var fresh = false
    /** Paragraphs on this page start with an indent. */
    var indents = false
    /** Room left at the end of the last line, in letter heights. */
    var room = 0f
    /**
     * A cell stands beside the others with the same number on its page: items of a list printed in
     * columns, or ([across]) the parts of one line of a table.
     */
    var set = 0
    var across = false
    /** A line of a glossary: 1 is the word (or short form), 2 its meaning. [level] is the room words need, in letter heights. */
    var pair = 0
    /** A picture that shows a table as it is printed. */
    var table = false
    /** A picture with something drawn or written in the corner where its button would go. */
    var under = false
    /** A line of a table of contents printed without dots: where its page number begins. */
    var cut = 0
    /** A line of a table of contents: how far it is set in, in letter heights. */
    var level = 0f

    /** The printed lines of a listing: pairs of where one begins in [text] and how many letters it is set in. */
    val rows = ArrayList<Int>()
    /** Wider gaps in the lines of a listing: pairs of a position in [text] and how many letters of room go before it. */
    val gaps = ArrayList<Int>()

    fun add(s: String, page: Int, ch: Int) {
        if (s.isEmpty()) return
        runs += text.length; runs += page; runs += ch
        text.append(s)
    }

    fun copyOf(k: Kind = kind): FlowBlock = FlowBlock(k, page).also {
        it.text.append(text); it.runs += runs; it.box = box; it.size = size
        it.fresh = fresh; it.indents = indents; it.room = room; it.level = level; it.set = set; it.across = across; it.pair = pair; it.table = table; it.under = under; it.cut = cut; it.rows += rows; it.gaps += gaps
    }
}

/**
 * Turns the printed lines of a PDF back into paragraphs that can be laid out for any screen.
 *
 * A long book is handled in sections of about [SECTION] pages, each worked out on its own from
 * the pages around it, so any page can be opened without reading the whole book first. Sections
 * begin at a chapter or the start of a paragraph where there is one near.
 *
 * No Android classes here. Not thread safe: use it from one thread.
 */
class PdfFlow(private val pages: PdfPages) {

    companion object {
        const val SECTION = 24
        private const val SHIFT = 6
        /** Pages looked at on each side for running headers and the size of the ordinary text. */
        private const val AROUND = 4

        private val PAGE_NUMBER = Regex("[\\W_]*(page\\s*)?(\\p{Nd}{1,5}|[ivxlc]{1,7})(\\s*(of|/)\\s*\\p{Nd}{1,5})?[\\W_]*", RegexOption.IGNORE_CASE)
        private val DIGITS = Regex("\\p{Nd}+")
        private val SENTENCE_END = Regex("[.!?:\u2026\u061F\u06D4][\"'\u201D\u2019\u00BB)\\]]*$")
        private val BULLET = Regex("^([\u2022\u25CF\u25AA\u25E6\u2023\u2043\u00B7\u25A0\u27A2]|[-\u2013\u2014]\\s|\\(?(\\p{Nd}{1,3}|[a-zA-Z])[.)]\\s).*")
        internal val CAPTION = Regex("^(fig(ure)?s?|table|photo|plate|chart|map|image|illustration|figura|foto|tabla|tableau|carte|\u0634\u0643\u0644|\u0635\u0648\u0631\u0629|\u062C\u062F\u0648\u0644)\\b.*", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val NUMBERED_HEAD = Regex("^\\p{Nd}{1,2}(\\.\\p{Nd}{1,2})+\\.?\\s+\\p{Lu}.{0,70}[^.,;:]$")
        private val FIRST_HEAD = Regex("^\\p{Nd}{1,2}\\.\\s+\\p{Lu}.{0,60}[^.,;:]$")
        private val HEADING = Regex("^(references|bibliography|notes|endnotes|footnotes|works cited|further reading|sources|bibliograf\u00EDa|referencias|notas|r\u00E9f\u00E9rences|bibliographie|\u0627\u0644\u0645\u0631\u0627\u062C\u0639|\u0627\u0644\u0645\u0635\u0627\u062F\u0631)\\s*:?$", RegexOption.IGNORE_CASE)
        private const val STARS = "*\u2217\u2020\u2021\u00A7\u00B6\u2016"
        private const val RAISED = "\u00B9\u00B2\u00B3\u2070\u2074-\u2079"
        // brackets either way round: in Arabic some PDFs hold them mirrored
        private val SIGN = Regex("^\\s*[()\\[\\]]?(\\p{Nd}{1,3}|[$RAISED]{1,3}|[$STARS]{1,4}|[a-z])[()\\[\\].]?\\s*$")
        /** A line that begins like a note: its number (not "3.5" or "1997"), star or letter, then words. */
        private val NOTE = Regex("^\\s*[()\\[\\]]?(?:(\\p{Nd}{1,3}(?![\\p{Nd}%])|[$RAISED]{1,3}|[$STARS]{1,4})[()\\[\\].]?(?![\\p{Nd},])\\s*|([a-z])[)\\].]?\\s+)(?=\\S)")
        private val YEAR = setOf(0, 4)
        private val ADDRESS_END = Regex("(https?://|www\\.)\\S+$")
        private const val DOTS = "[.\u2026\u00B7\u2024\u2027]"
        /** "Introduction ........ 12": words, a row of dots, and usually a page number. */
        private val CONTENTS = Regex("^(.*?)\\s*((?:$DOTS\\s{0,2}){3,})\\s*((?:\\p{Lu}{1,3}[-\u2013.]?)?(?:\\p{Nd}{1,5}|[ivxlc]{1,8}|[IVXLC]{1,8})(?:\\s?[-\u2013,]\\s?\\p{Nd}{1,5})*)?\\s*$")
        private val LAST_NUMBER = Regex("\\s(\\p{Nd}{1,4})$")
        private const val SLIM = " iljftIr.,;:'’!|()[]-\u2003"
        private const val HYPHENS = "-\u00AD\u2010"
        private const val TALL = "bdfhklt()[]{}|/\\\"'\u201C\u201D\u2018\u2019!?&%$#@"
        private const val ALEFS = "\u0627\u0623\u0625\u0622\u0671\u0644\u0643\u06A9\u0637\u0638"
        private const val HAMZA_TOP = "\u0623\u0622"
        private const val MARKS_ABOVE = "\u064B\u064C\u064E\u064F\u0651\u0652"
        private const val TAILS = "\u062C\u062D\u062E\u0686\u0639\u063A\u064A\u06CC\u0649\u0626\u0646\u0642\u0644\u0635\u0636\u0633\u0634\u0645\u0625"
        private const val SHORT_TAILS = "\u0648\u0624\u0631\u0632\u0698\u060C\u061B"
        private const val DEEP = "gjpqy,;()[]{}|Q"
        /** Signs that programs are full of and prose has hardly any. */
        private val CODE_SIGNS = Regex("[{}=<>_;#\\\\]|//|\\w\\(|\\w\\[|\\)\\)|->|::|^\\s*[-$%]\\s?\\w+ ")
        private const val UNLIKE = -1f
    }

    val count = max(1, (pages.count + SECTION / 2) / SECTION)

    private class Lru<T>(private val cap: Int) : LinkedHashMap<Int, T>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, T>?) = size > cap
    }

    private val lineCache = Lru<List<PdfLine>>(160)
    private val blockCache = Lru<List<FlowBlock>>(120)
    private val plainCache = Lru<List<FlowBlock>>(80)
    private val noteCache = Lru<Notes>(160)
    private val starts = HashMap<Int, Int>()

    /** The lines of a page with those in one box taken apart ([apart]). */
    private val partCache = Lru<List<PdfLine>>(80)

    private fun lines(p: Int) = lineCache.getOrPut(p) { pages.lines(p).flatMap { untie(p, it) } }

    /**
     * The engine sometimes runs two lines into one, such as a label in a drawing and the caption
     * under it. Where the pieces of [x] stand clear above one another, each height is a line of its own.
     */
    private fun untie(p: Int, x: PdfLine): List<PdfLine> {
        if (x.rects.size < 2 || x.text.none { it.isWhitespace() }) return listOf(x)
        val levels = ArrayList<FloatArray>() // top and bottom
        var high = 0f
        for (r in x.rects.sortedBy { it[1] }) {
            high = max(high, r[3] - r[1])
            val q = levels.lastOrNull()
            if (q != null && r[1] < q[1] + high * 0.6f) q[1] = max(q[1], r[3]) else levels += floatArrayOf(r[1], r[3])
        }
        if (levels.size < 2) return listOf(x)
        val t = x.text
        val words = t.indices.filter { !t[it].isWhitespace() && (it == 0 || t[it - 1].isWhitespace()) }
        val at = pages.boxes(p, words.map { x.start + it }).map { b ->
            val mid = ((b ?: return listOf(x))[1] + b[3]) / 2
            levels.indices.minBy { abs((levels[it][0] + levels[it][1]) / 2 - mid) }
        }
        val out = ArrayList<PdfLine>()
        var from = 0
        for (i in 1..words.size) {
            if (i < words.size && at[i] == at[from]) continue
            val q = levels[at[from]]
            val end = if (i < words.size) words[i] else t.length
            out += PdfLine.of(t.substring(words[from], end).trimEnd(), x.start + words[from], x.rects.filter { (it[1] + it[3]) / 2 in q[0]..q[1] }) ?: return listOf(x)
            from = i
        }
        return out
    }

    // =====================================================================
    // Sections
    // =====================================================================

    /** The PDF page section [k] begins on. */
    fun start(k: Int): Int = when {
        k <= 0 -> 0
        k >= count -> pages.count
        else -> starts.getOrPut(k) {
            val mid = k * SECTION
            var best = mid
            var top = -100f
            for (p in max(1, mid - SHIFT)..min(pages.count - 1, mid + SHIFT)) {
                val here = plain(p)
                val before = plain(p - 1)
                var s = -abs(p - mid) * 0.1f
                if (here.firstOrNull()?.kind == FlowBlock.Kind.HEAD) s += 5f
                if (!continues(before, here)) s += 2f
                val end = lines(p - 1).maxOfOrNull { it.b } ?: 0f
                if (end < pages.height(p - 1) * 0.7f) s += 3f
                if (s > top) { top = s; best = p }
            }
            best
        }
    }

    /** The section showing character [ch] of [page]. */
    fun sectionOf(page: Int, ch: Int): Int {
        val p = page.coerceIn(0, max(0, pages.count - 1))
        var k = (p / SECTION).coerceIn(0, count - 1)
        while (k < count - 1 && start(k + 1) <= p) k++
        while (k > 0 && start(k) > p) k--
        // the end of a paragraph that began on the page before belongs to the section before
        if (k > 0 && p == start(k) && ch > 0 && leads(p)) {
            val b = blocks(p).first { it.kind == FlowBlock.Kind.TEXT }
            val n = b.runs.size
            val last = b.runs[n - 1] + (b.text.length - b.runs[n - 3])
            if (ch < last) k--
        }
        return k
    }

    /** Works page [p] out ahead of time, so that [section] is quick. */
    fun prepare(p: Int) { blocks(p) }

    /** Section [k], ready to show. */
    fun section(k: Int): List<FlowBlock> {
        val a = start(k)
        val z = start(k + 1)
        val out = ArrayList<FlowBlock>()
        for (p in a until z) append(out, p, first = p == a && k > 0 && leads(p))
        if (k < count - 1 && leads(z)) {
            // finish the paragraph that runs on into the next section
            val tail = blocks(z).first { it.kind == FlowBlock.Kind.TEXT }
            ending(out, unfinished(blocks(z - 1), tail))?.let { join(it, tail) }
        }
        return out
    }

    private fun append(out: ArrayList<FlowBlock>, p: Int, first: Boolean) {
        val here = blocks(p)
        val on = !first && p > 0 && out.isNotEmpty() && continues(blocks(p - 1), here)
        var skip = if (first || on) here.first { it.kind == FlowBlock.Kind.TEXT } else null
        if (on) {
            val open = ending(out, unfinished(blocks(p - 1), skip!!))
            if (open == null) skip = null else join(open, skip)
        }
        for (b in here) if (b !== skip) out += b.copyOf()
    }

    /** The paragraph in [out] that ends with [b], a paragraph of one page. */
    private fun ending(out: List<FlowBlock>, b: FlowBlock?): FlowBlock? {
        val n = b?.runs?.size ?: return null
        return out.lastOrNull { it.kind == FlowBlock.Kind.TEXT && it.runs[it.runs.size - 1] == b.runs[n - 1] && it.runs[it.runs.size - 2] == b.runs[n - 2] }
    }

    /** Page [p], where a section begins, starts with the end of a paragraph from the page before. */
    private fun leads(p: Int): Boolean =
        p in 1 until pages.count && blocks(p).count { it.kind == FlowBlock.Kind.TEXT } >= 2 && continues(blocks(p - 1), blocks(p))

    /** Whether the last paragraph of [before] runs on into the first one of [here], the next page. */
    private fun continues(before: List<FlowBlock>, here: List<FlowBlock>): Boolean {
        val b = here.filterIndexed { i, _ -> stays(here, i) }.firstOrNull() ?: return false
        if (b.kind != FlowBlock.Kind.TEXT || BULLET.matches(b.text)) return false
        val a = unfinished(before, b) ?: return false
        val ended = SENTENCE_END.containsMatchIn(a.text)
        if (!ended && b.text.first().isLowerCase()) return true
        if (b.fresh || short(a.room, b.text)) return false
        return !ended || b.indents
    }

    /** Block [i] is part of the text's own order, not a figure (or a listing with a caption) the text runs around. */
    private fun stays(l: List<FlowBlock>, i: Int) = when (l[i].kind) {
        FlowBlock.Kind.PICTURE, FlowBlock.Kind.CAPTION -> false
        FlowBlock.Kind.CODE -> l.getOrNull(i + 1)?.kind != FlowBlock.Kind.CAPTION
        else -> true
    }

    /** The paragraph of [before] that [b], the first of the next page, could go on with: the last one, footnotes aside. */
    private fun unfinished(before: List<FlowBlock>, b: FlowBlock): FlowBlock? {
        val last = before.filterIndexed { i, _ -> stays(before, i) }.lastOrNull() ?: return null
        if (last.kind == FlowBlock.Kind.TEXT && alike(last.size, b.size)) return last
        if (!b.text.first().isLowerCase()) return null
        return before.lastOrNull { it.kind == FlowBlock.Kind.TEXT && alike(it.size, b.size) }?.takeIf { !SENTENCE_END.containsMatchIn(it.text) }
    }

    /** Two letter sizes that are one and the same (some engines give boxes in whole points). */
    private fun alike(a: Float, b: Float) = a <= 0 || b <= 0 || a / b < 1.09f && b / a < 1.09f || abs(a - b) <= 1.45f && a / b < 1.2f && b / a < 1.2f

    // =====================================================================
    // One page
    // =====================================================================

    private fun blocks(p: Int) = blockCache.getOrPut(p) { page(p, true) }
    /** As [blocks], without looking for pictures (which means drawing the page). */
    private fun plain(p: Int) = blockCache[p] ?: plainCache.getOrPut(p) { page(p, false) }

    /**
     * A line with its start and end counted in reading direction, so Arabic works like English.
     * [more]: pieces of the same printed line the PDF holds separately (a raised number, say).
     */
    private class Row(val line: PdfLine, val s: Float, var e: Float, val size: Float, val base: Float) {
        var text = line.text
        val more = ArrayList<PdfLine>()
        val close = ArrayList<Boolean>()
        var cl = 0f   // where its column starts
        var ce = 0f   // and ends
    }

    private class Look(val size: Float, val tight: Boolean)

    private fun page(p: Int, withPictures: Boolean): List<FlowBlock> {
        val w = pages.width(p)
        val h = pages.height(p)
        val look = look(p)
        val all = partCache.getOrPut(p) { parts(p, look.size) }
        val pictures = if (withPictures) pages.pictures(p, all).let { l -> l.map { f -> if (PictureFinder.isTable(f)) whole(f, all.filter { x -> l.none { it !== f && inside(x, it) } }, look.size, h) else f } } else emptyList()
        // a listing may have rules around it and pass for a table; one inside a larger figure is part of that
        val code = listings(p).filter { c -> pictures.none { f -> f[0] <= c.box[0] + 2 && f[1] <= c.box[1] + 2 && f[2] >= c.box[2] - 2 && f[3] >= c.box[3] - 2 } }
        val figures = pictures.filter { f -> code.none { c -> meet(f, c.box) > (f[2] - f[0]) * (f[3] - f[1]) * 0.4f } }
        val listed = code.flatMapTo(HashSet()) { c -> c.lines.map { it.start } }
        val held = body(p).mapTo(HashSet()) { it.start }
        val kept = rightFirst(all.filter { it.start in held }.filter { x -> x.start !in listed && figures.none { inside(x, it) } }, look.size)
        var rows = ArrayList<Row>()
        for (x in kept) {
            val rtl = TextDir.first(x.text) == true
            val m = measure(level(p, x), look.tight)
            val s = if (rtl) w - x.r else x.l
            val e = if (rtl) w - x.l else x.r
            val q = rows.lastOrNull()
            // a raised star or number may stand almost clear of its line, and so do dots alone
            val dots = q != null && (dotted(x.text) || dotted(q.text))
            val near = if (dots) -1.5f else if (x.text.length <= 3 || q != null && q.line.text.length <= 3) -0.5f else 1f
            val top = if (dots) q!!.top() else q?.line?.t ?: 0f
            val foot = if (dots) q!!.foot() else q?.line?.b ?: 0f
            if (q != null && x.t < foot - near && x.b > top + near && s - q.e > -look.size * 0.5f && s - q.e < look.size * (if (dots) 4f else 1.2f)) {
                q.more += x
                q.close += s - q.e < look.size * 0.14f
                q.text += (if (q.close.last()) "" else " ") + x.text
                q.e = max(q.e, e)
            } else rows += Row(x, s, e, m[0], m[1])
        }
        val notes = footnotes(p, rows, look)
        noteCache[p] = notes
        var size = look.size
        if (notes.rows.isNotEmpty()) {
            rows = rows.filterTo(ArrayList()) { it !in notes.rows }
            // where notes fill much of a book, the ordinary text is larger than the usual line
            val rest = rows.filter { it.text.length >= 12 }.map { it.size }.sorted()
            if (rest.size >= 5) size = max(size, rest[rest.size / 2])
        }
        val out = paragraphs(p, rows, w, Look(size, look.tight), figures + code.map { it.box })
        // notes whose number wasn't found in the text open from the end of the page's last paragraph
        if (notes.list.any { it.at < 0 }) out.lastOrNull { it.kind == FlowBlock.Kind.TEXT }?.let { notes.end = last(it) }
        if (figures.isNotEmpty() || code.isNotEmpty()) place(out, figures, code, p, h, look, all.isEmpty())
        return out
    }

    /**
     * An Arabic line can come in pieces (broken at a vowel mark, say) with the left one first:
     * puts a piece before those it stands directly to the right of.
     */
    private fun rightFirst(lines: List<PdfLine>, size: Float): List<PdfLine> {
        val out = ArrayList<PdfLine>(lines.size)
        for (x in lines) {
            var i = out.size
            if (TextDir.first(x.text) == true) while (i > 0) {
                val q = out[i - 1]
                val level = min(q.b, x.b) - max(q.t, x.t) > min(q.b - q.t, x.b - x.t) * 0.5f
                if (!level || TextDir.first(q.text) != true || x.l < q.r - size * 0.5f) break
                if (i == out.size && x.l > q.r + size * 1.2f) break
                i--
            }
            out.add(i, x)
        }
        return out
    }

    /** How much of [a] and [b] is the same place. */
    private fun meet(a: FloatArray, b: FloatArray) = max(0f, min(a[2], b[2]) - max(a[0], b[0])) * max(0f, min(a[3], b[3]) - max(a[1], b[1]))

    private fun inside(x: PdfLine, f: FloatArray): Boolean {
        val cx = (x.l + x.r) / 2; val cy = (x.t + x.b) / 2
        return cx > f[0] && cx < f[2] && cy > f[1] && cy < f[3]
    }

    // ---- program listings ----

    /** A listing: its box, its lines, and the block that shows it. */
    private class Listing(val box: FloatArray, val lines: Set<PdfLine>, val block: FlowBlock)
    private val codeCache = Lru<List<Listing>>(160)

    /**
     * The program listings of page [p]: lines one under another whose letters all have the same
     * width, with the signs programs are full of. Their line breaks and columns are kept, as
     * laid out like prose (or taken for a table) they can't be read.
     */
    private fun listings(p: Int): List<Listing> = codeCache.getOrPut(p) {
        val all = lines(p)
        val signs = all.map { CODE_SIGNS.containsMatchIn(it.text) && TextDir.first(it.text) != true }
        if (signs.count { it } < 2) return@getOrPut emptyList()
        // only lines near such signs are measured: asking for the places of letters takes time
        val widths = all.indices.map { i -> if ((max(0, i - 2)..min(all.lastIndex, i + 2)).any { signs[it] }) pitch(p, all[i]) else UNLIKE }
        val out = ArrayList<Listing>()
        var i = 0
        while (i < all.size) {
            val own = widths[i]
            if (own <= 0f) { i++; continue }
            fun like(k: Int) = widths[k] > 0f && abs(widths[k] - own) < own * 0.09f
            // a line too short to tell ("}") goes with those around it
            fun near(a: PdfLine, b: PdfLine): Boolean {
                val h = max(own * 1.7f, a.b - a.t)
                return b.t > a.t - h * 0.5f && b.t - a.b < h * 2.2f && b.l < a.r + own * 40 && b.r > a.l - own * 40
            }
            var from = i
            while (from > 0 && widths[from - 1] == 0f && near(all[from - 1], all[from])) from--
            var to = i
            while (to < all.lastIndex && (like(to + 1) || widths[to + 1] == 0f) && near(all[to], all[to + 1])) to++
            // (one line may measure a little off, where the engine gives whole points; not every other one)
            val pitch = (from..to).filter { like(it) }.map { widths[it] }.sorted().let { it[it.size / 2] }
            val sure = (from..to).count { widths[it] > 0f && abs(widths[it] - pitch) < pitch * 0.05f }
            // (pieces beside each other, as formulas come in, are one line)
            val rows = 1 + (from + 1..to).count { all[it].t > all[it - 1].b - (all[it - 1].b - all[it - 1].t) * 0.5f }
            if (rows >= 3 && sure >= 2 && (from..to).count { signs[it] } >= (to - from + 1) * 0.4f) {
                listing(p, all.subList(from, to + 1), pitch)?.let { out += it }
            }
            i = to + 1
        }
        out
    }

    /** The room each letter of [x] takes if that is the same for all of them; 0 when it has too few letters to tell, [UNLIKE] when it isn't. */
    private fun pitch(p: Int, x: PdfLine): Float {
        val words = Regex("\\S{4,}").findAll(x.text).map { it.range }.sortedByDescending { it.last - it.first }.take(4).toList()
        if (words.isEmpty()) return if (x.text.length <= 12) 0f else UNLIKE
        // the middles of letters: what they cover differs, the middle hardly
        val at = pages.boxes(p, words.flatMap { listOf(it.first, (it.first + it.last) / 2, it.last) }.map { x.start + it }).map { b -> b?.let { (it[0] + it[2]) / 2 } ?: return UNLIKE }
        val each = words.indices.map { (at[it * 3 + 2] - at[it * 3]) / (words[it].last - words[it].first) }
        val own = each[0]
        if (own <= 0f) return UNLIKE
        for (i in words.indices) {
            val w = words[i]
            val half = at[i * 3] + own * ((w.first + w.last) / 2 - w.first)
            if (abs(at[i * 3 + 1] - half) > own * 0.3f || abs(each[i] - own) * (w.last - w.first) > own * 0.3f) return UNLIKE
        }
        // letters of one width are about 0.6 of the size of the type
        return if (own > (x.b - x.t) * 0.35f && own < (x.b - x.t) * 1.6f) own else UNLIKE
    }

    private fun listing(p: Int, lines: List<PdfLine>, pitch: Float): Listing? {
        val words = lines.map { x -> x.text.indices.filter { !x.text[it].isWhitespace() && (it == 0 || x.text[it - 1].isWhitespace()) } }
        val at = lines.indices.map { i -> pages.boxes(p, words[i].map { lines[i].start + it }).map { b -> b?.let { (it[0] + it[2]) / 2 } ?: return null } }
        val left = at.minOf { l -> l.min() }
        val b = FlowBlock(FlowBlock.Kind.CODE, p)
        b.box = floatArrayOf(lines.minOf { it.l }, lines.minOf { it.t }, lines.maxOf { it.r }, lines.maxOf { it.b })
        b.size = pitch / 0.6f
        var column = 0
        for ((i, x) in lines.withIndex()) {
            val same = i > 0 && min(x.b, lines[i - 1].b) - max(x.t, lines[i - 1].t) > (x.b - x.t) * 0.5f && at[i][0] > at[i - 1].last()
            for ((k, w) in words[i].withIndex()) {
                val here = Math.round((at[i][k] - left) / pitch)
                if (b.text.isNotEmpty()) { b.runs += b.text.length; b.runs += p; b.runs += max(0, x.start + w - 1); b.text.append(' ') }
                if (k == 0 && !same) { b.rows += b.text.length; b.rows += here }
                else if (here > column + 1) { b.gaps += b.text.length; b.gaps += here - column - 1 }
                val end = words[i].getOrNull(k + 1)?.let { x.text.substring(0, it).trimEnd().length } ?: x.text.length
                b.add(clean(x.text.substring(w, end)), p, x.start + w)
                column = here + end - w
            }
        }
        return Listing(b.box, lines.toHashSet(), b)
    }

    // ---- footnotes ----

    /**
     * The footnotes of a page. [lead]: the end of a note that began on the page before. [rows]: the
     * lines all this takes up. [end]: the character the button of the notes without a number follows.
     */
    private class Notes(val list: List<FlowNote>, val lead: FlowBlock?, val rows: Set<Row>) {
        var end = -1
    }

    private fun notesOf(p: Int): Notes {
        blocks(p)
        return noteCache.getOrPut(p) { page(p, false); noteCache[p] ?: Notes(emptyList(), null, emptySet()) }
    }

    /** The page's character at the end of [b]. */
    private fun last(b: FlowBlock) = b.runs[b.runs.size - 1] + (b.text.length - b.runs[b.runs.size - 3]) - 1

    private fun footnotes(p: Int, rows: List<Row>, look: Look): Notes {
        val taken = LinkedHashSet<Row>()
        val list = ArrayList<FlowNote>()
        var lead: FlowBlock? = null
        if (rows.count { contents(it.text, false) } >= 3) return Notes(list, lead, taken)
        fun over(a: Row, b: Row) = min(a.right(), b.right()) - max(a.line.l, b.line.l) > min(a.right() - a.line.l, b.right() - b.line.l) * 0.3f
        fun middle(l: List<Row>): Float {
            val a = l.filter { it.text.length >= 12 }.ifEmpty { l }.map { it.size }.sorted()
            return a[a.size / 2]
        }
        /** What is printed from [x] down, when that can be notes: small lines under larger ones. */
        fun from(x: Row, limit: Float): List<Row>? {
            val low = rows.filter { it !in taken && it.line.t >= x.line.t - 1 && over(it, x) }
            val above = rows.filter { it !in taken && it.line.t < x.line.t - 1 && over(it, x) }.sortedBy { it.line.t }
            val long = above.filter { it.text.length >= 12 }
            if (long.isEmpty()) return null
            val main = middle(long.takeLast(12))
            if (middle(low) > main * limit || low.any { it.text.length >= 12 && it.size > main * 1.12f }) return null
            // a list of sources under its heading is part of the text
            val over = above.last()
            if (over.size > main * 1.15f && over.text.any { it.isLetter() } || HEADING.matches(over.text) || NUMBERED_HEAD.matches(over.text)) return null
            // so is the rest of a list whose beginning was
            if (above.takeLastWhile { it.text.length < 12 || it.size <= main * 0.97f }.any { mark(it.text) != null }) return null
            return low
        }
        for (x in rows) {
            if (x in taken) continue
            val first = mark(x.text) ?: continue
            val low = from(x, 0.97f) ?: continue
            // cut it up where the next number, or another sign, begins a line
            val parts = ArrayList<Pair<String, ArrayList<Row>>>()
            for (y in low) {
                val m = mark(y.text)
                val before = parts.lastOrNull()?.first
                val next = m != null && (before == null || when {
                    value(m) != null -> !before[0].isLetterOrDigit() || value(m) == (value(before) ?: -9) + 1
                    m[0].isLetter() -> before[0].isLetter() && m[0] == before[0] + 1
                    else -> true
                })
                if (next) parts += m!! to arrayListOf(y) else parts.lastOrNull()?.second?.add(y)
            }
            val main = rows.filter { it !in taken && it !in low }
            var after = -1
            val found = parts.map { (m, r) ->
                val n = FlowNote(m, noteText(r, m, p))
                reference(p, main, m, after, look)?.let { n.at = it.first; n.length = it.second; after = it.first }
                n
            }
            // without a number in the text to belong to, only small print with a raised number is a note
            val known = found.count { it.at >= 0 }
            if (known > 0 && known * 2 < found.size) continue
            if (known == 0 && !(from(x, 0.9f) != null && ownRaised(p, x, first))) continue
            taken += low
            list += found
        }
        // small lines above the first note, or alone at the foot, can go on from the page before
        if (p > 0) {
            var cut: Row? = null
            for (x in rows.asReversed()) {
                if (x in taken) continue
                val under = rows.filter { it in taken && over(it, x) }.minOfOrNull { it.line.t }
                if (under != null && under - x.line.b > x.size * 1.6f) break
                if (from(x, 0.9f) == null) break
                // the last line of the text itself, too short to count there
                val text = rows.filter { it !in taken && it.line.t < x.line.t - 1 && over(it, x) && it.text.length >= 12 }.sortedBy { it.line.t }
                if (x.text.length > 3 && x.size > middle(text.takeLast(12)) * 0.92f) break
                cut = x
            }
            val run = cut?.let { c -> rows.filter { it !in taken && it.line.t >= c.line.t - 1 && over(it, c) } }
            if (run != null && mark(run[0].text) == null && CAPTION.matches(run[0].text).not() && open(p - 1)) {
                lead = noteText(run, "", p)
                taken += run
            }
        }
        // a page of notes alone has nothing to open them from
        if (rows.none { it !in taken && it.text.length > 30 }) return Notes(emptyList(), null, emptySet())
        return Notes(list, lead, taken)
    }

    private fun Row.top() = min(line.t, more.minOfOrNull { it.t } ?: line.t)
    private fun Row.foot() = max(line.b, more.maxOfOrNull { it.b } ?: line.b)

    /** Begins or ends with a row of dots, as in a table of contents. */
    private fun dotted(s: String): Boolean = dots(s) >= 4 || dots(s.reversed()) >= 4

    private fun dots(s: String): Int {
        var n = 0
        for (c in s) if (c in ".\u00B7\u2024\u2027") n++ else if (c == '\u2026') n += 3 else if (c != ' ') break
        return n
    }

    /** Whether [s] is a line of a table of contents, or a line of dots to write on. [many]: there are others on the page. */
    private fun contents(s: String, many: Boolean): Boolean {
        val m = CONTENTS.find(s) ?: return false
        val n = dots(m.groupValues[2])
        return if (m.groupValues[3].isEmpty()) n >= 8 else n >= (if (many) 3 else 5)
    }

    private fun Row.right() = more.maxOfOrNull { it.r }?.let { max(it, line.r) } ?: line.r

    /** The last note of page [p] stops in the middle of a sentence. */
    private fun open(p: Int): Boolean {
        val n = notesOf(p)
        val t = n.list.lastOrNull()?.block?.text ?: return false
        return !SENTENCE_END.containsMatchIn(t) && !ADDRESS_END.containsMatchIn(t)
    }

    /** The sign a line begins with, if it can be that of a note: a number, a star or dagger, a letter. */
    private fun mark(s: String): String? {
        val m = NOTE.find(s) ?: return null
        return m.groupValues[1].ifEmpty { m.groupValues[2] }
    }

    private fun digit(c: Char): Int = when (c) {
        '\u00B9' -> 1
        '\u00B2' -> 2
        '\u00B3' -> 3
        in '\u2070'..'\u2079' -> c - '\u2070'
        else -> Character.digit(c, 10)
    }

    private fun printed(c: Char) = if (digit(c) >= 0) '0' + digit(c) else c

    private fun value(m: String): Int? = if (digit(m[0]) < 0) null else m.fold(0) { a, c -> a * 10 + digit(c) }

    /** The lines of a note as one paragraph, without its sign. */
    private fun noteText(rows: List<Row>, mark: String, p: Int): FlowBlock {
        val b = FlowBlock(FlowBlock.Kind.TEXT, p)
        fun take(x: PdfLine, tight: Boolean) {
            var s = x.text
            var ch = x.start
            if (b.text.isEmpty() && b.runs.isEmpty() && mark.isNotEmpty()) {
                val k = NOTE.find(s)?.value?.length ?: SIGN.find(s)?.value?.length ?: 0
                s = s.substring(k)
                ch += k
                if (s.isEmpty()) return
            }
            if (b.text.isEmpty()) b.add(clean(s), p, ch) else put(b, s, p, ch, tight)
        }
        for (x in rows) {
            take(x.line, false)
            x.more.forEachIndexed { i, m -> take(m, x.close[i]) }
        }
        return b
    }

    /** Where [mark] stands raised in the text of page [p], after character [after]: its place and length. */
    private fun reference(p: Int, rows: List<Row>, mark: String, after: Int, look: Look): Pair<Int, Int>? {
        val plain = String(CharArray(mark.length) { printed(mark[it]) })
        val star = !mark[0].isLetterOrDigit()
        val best = ArrayList<Pair<Int, Int>>()
        for (x in rows) for (piece in listOf(x.line) + x.more) {
            val t = String(CharArray(piece.text.length) { printed(piece.text[it]) })
            var i = t.indexOf(plain)
            while (i >= 0) {
                val z = i + plain.length
                val ch = piece.start + i
                val same = { c: Char? -> c != null && (if (star) c == mark[0] else c.isLetterOrDigit()) }
                val before = t.getOrNull(i - 1)
                val next = t.getOrNull(z)
                val special = piece.text[i] != t[i]
                val framed = before == '(' && next == ')' || before == ')' && next == '(' || before == '[' && next == ']'
                val ok = if (special) piece.text.getOrNull(z)?.let { it != printed(it) } != true && piece.text.getOrNull(i - 1)?.let { it != printed(it) } != true
                else if (star) !same(before) && !same(next) && (i > 0 || piece !== x.line)
                else {
                    // "10²" is a sum, "1997²" can be a year with a note
                    var k = i
                    while (k > 0 && t[k - 1].isDigit()) k--
                    val near = listOf(i - 1, z).filter { it in t.indices && same(t[it]) }
                    val up = raised(p, x, piece, (i until z) + near, look)
                    (up.take(plain.length).all { it } || framed && value(mark) != null) && i - k in YEAR && up.drop(plain.length).none { it }
                }
                if (ok) best += if (framed) ch - 1 to plain.length + 2 else ch to plain.length
                i = t.indexOf(plain, i + 1)
            }
        }
        return best.firstOrNull { it.first > after } ?: best.firstOrNull()
    }

    /** Whether the characters [at] of [piece], part of [x], stand higher than its line does. */
    private fun raised(p: Int, x: Row, piece: PdfLine, at: List<Int>, look: Look): List<Boolean> {
        // the foot of the line itself: a raised number alone on a piece has another
        val base = if (x.line.text.length > 3) x.base else x.more.maxOfOrNull { it.b }?.let { max(it, x.base) } ?: x.base
        return pages.boxes(p, at.map { piece.start + it }).map { b ->
            b != null && b[3] <= base - max(1f, look.size * 0.13f) && b[3] - b[1] < look.size * (if (b[3] <= base - look.size * 0.3f) 0.9f else 0.68f)
        }
    }

    /** The sign that begins line [x] is raised, or smaller than the words after it. */
    private fun ownRaised(p: Int, x: Row, mark: String): Boolean {
        if (digit(mark[0]) >= 0 && !mark[0].isDigit() || !mark[0].isLetterOrDigit()) return true
        val i = x.text.indexOf(mark[0])
        val word = x.line.text.indices.firstOrNull { it > i + mark.length - 1 && (x.line.text[it].isUpperCase() || x.line.text[it].isDigit() || x.line.text[it] in TALL) }
        val at = pages.boxes(p, listOfNotNull(x.line.start + i, word?.let { x.line.start + it } ?: x.more.firstOrNull()?.start))
        val a = at.getOrNull(0) ?: return false
        val b = at.getOrNull(1) ?: return false
        return a[3] < b[3] - 0.9f
    }

    /** What the note button [n] of page [p] opens: each note's sign and words. */
    fun notes(p: Int, n: Int): List<Pair<String, String>> {
        if (p !in 0 until pages.count) return emptyList()
        val all = notesOf(p).list
        val some = if (n >= 0) listOfNotNull(all.getOrNull(n)) else all.filter { it.at < 0 }
        return some.map { x ->
            var b = x.block
            if (x === all.last() && p + 1 < pages.count) notesOf(p + 1).lead?.let { b = b.copyOf(); put(b, it.text.toString(), p + 1, 0) }
            x.mark to b.text.toString()
        }
    }

    /** The place in the flowing text for character [ch] of [p]: itself, or the button of the note it is in. */
    fun shown(p: Int, ch: Int): Pair<Int, Int> {
        if (p !in 0 until pages.count || ch <= 0) return p to ch
        // words in a table shown as a picture: the picture
        lines(p).lastOrNull { it.start <= ch }?.let { x ->
            blocks(p).firstOrNull { it.table && inside(x, it.box) }?.let { return p to it.runs[2] }
        }
        fun has(b: FlowBlock) = (b.runs.indices step 3).any { i ->
            val end = if (i + 3 < b.runs.size) b.runs[i + 3] else b.text.length
            b.runs[i + 1] == p && ch >= b.runs[i + 2] - (if (i == 0) 6 else 0) && ch < b.runs[i + 2] + end - b.runs[i]
        }
        val here = notesOf(p)
        here.list.firstOrNull { has(it.block) }?.let { return p to if (it.at >= 0) it.at else max(0, here.end) }
        if (here.lead?.let { has(it) } == true) {
            val back = notesOf(p - 1)
            back.list.lastOrNull()?.let { return p - 1 to if (it.at >= 0) it.at else max(0, back.end) }
        }
        return p to ch
    }

    /** Section [k] with the answers to all that is asked about it later: [shown], [sectionOf] and [notes]. */
    fun pack(k: Int): FlowPack {
        val a = start(k)
        val z = start(k + 1)
        val moves = ArrayList<Int>()
        val notes = HashMap<String, List<Pair<String, String>>>()
        for (p in a until z) {
            fun move(from: Int, to: Int, page: Int, ch: Int) { moves += p; moves += from; moves += to; moves += page; moves += ch }
            val tables = blocks(p).filter { it.table }
            val all = lines(p)
            if (tables.isNotEmpty()) for ((i, x) in all.withIndex()) {
                val t = tables.firstOrNull { inside(x, it.box) } ?: continue
                move(x.start, all.getOrNull(i + 1)?.start ?: Int.MAX_VALUE, p, t.runs[2])
            }
            fun each(b: FlowBlock, page: Int, ch: Int) {
                for (i in b.runs.indices step 3) {
                    if (b.runs[i + 1] != p) continue
                    val end = if (i + 3 < b.runs.size) b.runs[i + 3] else b.text.length
                    move(b.runs[i + 2] - (if (i == 0) 6 else 0), b.runs[i + 2] + end - b.runs[i], page, ch)
                }
            }
            val here = notesOf(p)
            for (n in here.list) each(n.block, p, if (n.at >= 0) n.at else max(0, here.end))
            here.lead?.let { b ->
                val back = notesOf(p - 1)
                back.list.lastOrNull()?.let { each(b, p - 1, if (it.at >= 0) it.at else max(0, back.end)) }
            }
            for (n in -1..here.list.lastIndex) notes(p, n).let { if (it.isNotEmpty()) notes["$p/$n"] = it }
        }
        val tail = if (k > 0 && leads(a)) blocks(a).first { it.kind == FlowBlock.Kind.TEXT }.let { last(it) + 1 } else 0
        return FlowPack(a, z, tail, html(k, false), moves.toIntArray(), notes)
    }

    /** The lines of [p] without running headers, footers and page numbers. */
    private fun body(p: Int): List<PdfLine> {
        val h = pages.height(p)
        fun edge(x: PdfLine, h: Float) = if (x.b < h * 0.12f) 1 else if (x.t > h * 0.88f) 2 else 0
        val here = lines(p)
        if (here.none { edge(it, h) != 0 }) return here
        val seen = HashMap<String, Int>()
        // a longer line at the very same place, such as who the copy was sold to: once more is enough
        val same = HashSet<PdfLine>()
        for (q in max(0, p - AROUND)..min(pages.count - 1, p + AROUND)) {
            if (q == p) continue
            val hq = pages.height(q)
            for (x in here) if (edge(x, h) != 0 && x !in same) {
                val key = plainKey(x.text)
                if (key.length >= 8 && lines(q).any { edge(it, hq) == edge(x, h) && abs(it.t - x.t) < 1.5f && abs(it.b - x.b) < 1.5f && plainKey(it.text) == key }) same += x
            }
            lines(q).mapNotNull { x -> edge(x, hq).takeIf { it != 0 }?.let { it.toString() + plainKey(x.text) } }
                .toSet().forEach { seen[it] = (seen[it] ?: 0) + 1 }
        }
        return here.filter { x ->
            val e = edge(x, h)
            // the last lines of a table of contents, and their page numbers
            val listed = dotted(x.text) || CONTENTS.matches(x.text) || here.any { it !== x && it.b > x.t - 1 && it.t < x.b + 1 && dotted(it.text) }
            e == 0 || listed || !(PAGE_NUMBER.matches(x.text) || x in same || (seen[e.toString() + plainKey(x.text)] ?: 0) >= 2)
        }
    }

    private fun plainKey(s: String) = DIGITS.replace(s, "#").filter { !it.isWhitespace() }.lowercase()

    /** The lines of page [p], each part of a line with wide gaps in a box of its own. [size]: of the ordinary text. */
    private fun parts(p: Int, size: Float): List<PdfLine> {
        var all = lines(p).map { apart(p, it, size, 1.1f, 0.8f) }
        // on a page with such lines, those with smaller gaps are worth a look too
        if (all.indices.count { all[it] !== lines(p)[it] } >= 2) all = all.map { apart(p, it, size, 0.92f, -2f) }
        // a long line hides its gap: look where two others of the same column have theirs
        val gaps = all.indices.filter { all[it] !== lines(p)[it] }.map { all[it].rects }
        all = all.map { x ->
            val at = x.rects.singleOrNull()
            if (at != null && gaps.count { abs(it[0][0] - at[0]) < 2.6f && it[0][2] < it[1][0] && it[1][0] < at[2] && it[1][0] - it[0][2] < pages.width(p) * 0.2f } >= 2) apart(p, x, size, 0f, -1000f) else x
        }
        return all
    }

    /**
     * The engine may give one box for a line that has wide gaps in it, as the lines of a table do.
     * Where [x] is much wider than its letters need, its characters tell where the gaps are, and
     * each part gets a box of its own. [size]: of the ordinary text. [loose], [spare]: how much
     * wider, as a share of the room needed and in letter heights. Asking for every character's
     * place would take too long.
     */
    private fun apart(p: Int, x: PdfLine, size: Float, loose: Float, spare: Float): PdfLine {
        val t = x.text
        if (t.length < 3 || t.none { it.isWhitespace() }) return x
        val need = t.fold(0f) { a, c -> a + if (c in SLIM) 0.27f else if (c.isUpperCase()) 0.66f else 0.47f } * size
        var wide = 0f
        for (r in x.rects) wide += r[2] - r[0]
        // or it is two lines with a word halfway down between them
        val tall = t.length > 8 && x.rects.any { it[3] - it[1] > size * 1.6f }
        if (!tall && (wide < need * loose || wide - need < size * spare)) return x
        val spaces = t.indices.filter { it > 0 && it < t.length - 1 && t[it].isWhitespace() && !t[it - 1].isWhitespace() }
        val next = spaces.map { i -> (i until t.length).first { !t[it].isWhitespace() } }
        val at = listOf(0) + spaces.map { it - 1 } + next + (t.length - 1)
        val box = at.zip(pages.boxes(p, at.map { x.start + it })).toMap()
        val out = ArrayList<FloatArray>()
        var cut = false
        fun add(i: Int) { box[i]?.let { b -> out.last().let { o -> o[0] = min(o[0], b[0]); o[1] = min(o[1], b[1]); o[2] = max(o[2], b[2]); o[3] = max(o[3], b[3]) } } }
        out += box[0]?.copyOf() ?: return x
        for (k in spaces.indices) {
            val a = box[spaces[k] - 1] ?: return x
            val b = box[next[k]] ?: return x
            add(spaces[k] - 1)
            if (max(b[0] - a[2], a[0] - b[2]) > size * 0.9f) { out += b.copyOf(); cut = true } else add(next[k])
        }
        add(t.length - 1)
        return if (cut) PdfLine.of(t, x.start, out) ?: x else x
    }

    // ---- letter size: boxes hug the ink, so "aces" is less tall than "Apply" in the same type ----

    /**
     * Line [x] as high as its words alone: a raised number, of a footnote say, makes its box
     * taller, and the line would pass for larger print than it is.
     */
    private fun level(p: Int, x: PdfLine): PdfLine {
        val t = x.text
        fun sign(c: Char) = digit(c) >= 0 || c in STARS
        if (t.length < 5 || t.indices.none { sign(t[it]) && (it == 0 || !t[it - 1].isWhitespace() && !sign(t[it - 1])) }) return x
        val letters = t.indices.filter { t[it].isLetter() && t[it].code < 0x250 }
        if (letters.size < 3) return x
        val tall = letters.filter { t[it].isUpperCase() || t[it] in TALL }.take(3)
        val deep = letters.filter { t[it] in DEEP }.take(3)
        val own = pages.boxes(p, (tall + deep + letters.take(2)).map { x.start + it }).filterNotNull()
        if (own.size < 2) return x
        val top = own.minOf { it[1] }
        val foot = own.maxOf { it[3] }
        if (tall.isEmpty() || top < x.t + 0.6f || foot <= top) return x
        // letters alone, so that the number doesn't count as a tall character of the line
        return PdfLine(String(CharArray(t.length) { if (sign(t[it])) '-' else t[it] }), x.start, x.l, top, x.r, max(foot, if (deep.isEmpty()) foot else x.b), x.gap, x.rects)
    }

    private fun measure(x: PdfLine, tight: Boolean): FloatArray {
        val h = x.b - x.t
        if (!tight) return floatArrayOf(h, x.b - h * 0.2f)
        var tall = false
        var deep = false
        var latin = 0
        var other = 0
        for (c in x.text) {
            if (c.isUpperCase() || c.isDigit() || c in TALL) tall = true
            if (c in DEEP) deep = true
            if (c.isLetter()) if (c.code < 0x250) latin++ else other++
        }
        if (other > latin) {
            if (TextDir.first(x.text) != true) return floatArrayOf(h, x.b - h * 0.2f)
            // Arabic: an alef's height, more with a hamza or vowel mark on top, and the tails below the line
            var up = 0.7f
            var top = 0f
            var down = 0f
            for ((i, c) in x.text.withIndex()) {
                if (c in ALEFS || c.isDigit()) up = 1f
                if (c in HAMZA_TOP || c in MARKS_ABOVE && (i > 0 && x.text[i - 1] in ALEFS || i + 1 < x.text.length && x.text[i + 1] in ALEFS)) top = 0.3f
                if (c in TAILS) down = max(down, 0.3f) else if (c in SHORT_TAILS) down = max(down, 0.19f)
            }
            val alef = h / (up + top + down)
            return floatArrayOf(alef / 0.72f, x.b - alef * down)
        }
        val k = if (tall && deep) 0.93f else if (tall) 0.72f else if (deep) 0.7f else 0.5f
        val size = h / k
        return floatArrayOf(size, if (deep) x.b - size * 0.21f else x.b)
    }

    /** The size of the ordinary text around page [p], and which way of measuring it fits this PDF. */
    private fun look(p: Int): Look {
        val near = ArrayList<PdfLine>()
        for (q in max(0, p - AROUND)..min(pages.count - 1, p + AROUND)) near += lines(q).filter { it.text.length >= 12 && it.text.count { c -> c.isLetterOrDigit() } * 3 > it.text.length }
        if (near.isEmpty()) near += lines(p)
        if (near.isEmpty()) return Look(10f, true)
        fun mid(tight: Boolean): FloatArray {
            val a = near.map { measure(it, tight)[0] }.sorted()
            val m = a[a.size / 2]
            return floatArrayOf(m, a.map { abs(it - m) / m }.sorted()[a.size * 3 / 4])
        }
        val t = mid(true)
        val f = mid(false)
        return if (t[1] <= f[1]) Look(t[0], true) else Look(f[0], false)
    }

    /** The next word would have fitted on the line before, which has [room] left: the line was broken on purpose. */
    private fun short(room: Float, next: CharSequence): Boolean {
        var n = 0
        while (n < next.length && !next[n].isWhitespace()) n++
        return min(n, 14) * 0.5f + 0.6f < room
    }

    private fun paragraphs(p: Int, rows: List<Row>, w: Float, look: Look, figures: List<FloatArray>): ArrayList<FlowBlock> {
        val out = ArrayList<FlowBlock>()
        if (rows.isEmpty()) return out
        val body = look.size
        val near = w * 0.06f
        for (x in rows) {
            val col = rows.filter { abs(it.s - x.s) < near }
            x.cl = col.minOf { it.s }
            val ends = col.map { it.e }.sorted()
            x.ce = if (ends.size >= 10) ends[(ends.size - 1) * 9 / 10] else ends.last()
        }
        val steps = ArrayList<Float>()
        for (i in 1 until rows.size) {
            val d = rows[i].base - rows[i - 1].base
            if (abs(rows[i].s - rows[i - 1].s) < near && d > body * 0.8f && d < body * 2.6f) steps += d
        }
        steps.sort()
        val step = if (steps.isEmpty()) body * 1.4f else steps[steps.size / 2]
        fun setIn(x: Row) = x.s - x.cl > max(body * 0.8f, 4f)
        // paragraphs begin with an indent, or (in lists of references) everything but their first line is set in
        var a = 0
        var b = 0
        for (i in 1 until rows.size) if (SENTENCE_END.containsMatchIn(rows[i - 1].text)) if (setIn(rows[i])) a++ else b++
        val inside = rows.count { setIn(it) }
        val hanging = inside > rows.size / 2 && b > a
        val indents = !hanging && a > 0
        fun begins(x: Row) = if (hanging) !setIn(x) else setIn(x)
        val titles = titles(rows, body, step)
        fun head(x: Row) = x.size > body * 1.18f && x.text.any { it.isLetter() } &&
            // the end of a sentence that only looks larger: boxes in whole points are that rough
            !(x.text.first().isLowerCase() && (x.text.length > 40 || SENTENCE_END.containsMatchIn(x.text))) ||
            x.size > body * 1.06f && FIRST_HEAD.matches(x.text) || x in titles

        val numbered = plainContents(rows)
        val pairs = glossaries(p, rows, w, body, step) { it in numbered || contents(it.text, true) || head(it) && it.line.gap < body }
        val sets = sideBySide(rows.filter { it !in pairs }, w, body, step, ::head)
        var setAt = 0
        val wide = pairs.values.toSet().flatMap { g -> g.map { width(it.words) } }.sorted()
        val shownPairs = HashSet<List<Meaning>>()
        val tables = tables(rows.filter { it !in numbered && it !in pairs && sets[it]?.table != false && !contents(it.text, true) }, w, body, step)
        val shownTables = HashSet<FloatArray>()

        val many = rows.count { contents(it.text, false) } >= 3
        val listed = rows.filter { contents(it.text, many) }
        val edge = listed.minOfOrNull { it.s } ?: 0f

        // the first line of a caption, right under its figure, never goes on with the text before it
        fun caption(x: Row) = CAPTION.matches(x.text) && figures.any { f -> x.line.l < f[2] && x.line.r > f[0] && x.line.t > f[3] - body && x.line.t < f[3] + body * 3.5f }

        var prev: Row? = null
        var open: FlowBlock? = null // the paragraph the last line went into
        for (x in rows) {
            val q = prev
            val glossary = pairs[x]
            if (glossary != null) {
                if (shownPairs.add(glossary)) for (e in glossary) {
                    setAt++
                    for ((n, list) in listOf(e.words, e.meaning).withIndex()) {
                        if (list.isEmpty()) continue
                        val b = FlowBlock(FlowBlock.Kind.CELL, p)
                        b.box = floatArrayOf(list[0].l, list[0].t, list.maxOf { it.r }, list[0].b)
                        b.size = x.size
                        b.set = setAt
                        b.pair = n + 1
                        b.level = wide[(wide.size - 1) * 95 / 100]
                        for (c in list) c.parts.forEachIndexed { i, (t, ch) -> if (b.text.isEmpty()) b.add(clean(t), p, ch) else put(b, t, p, ch, i > 0 && c.close[i]) }
                        out += b
                    }
                }
                prev = null
                open = null
                continue
            }
            val table = tables.firstOrNull { inside(x.line, it) }
            if (table != null) {
                if (shownTables.add(table)) {
                    val b = FlowBlock(FlowBlock.Kind.PICTURE, p)
                    b.box = table
                    b.table = true
                    b.runs += 0; b.runs += p; b.runs += x.line.start
                    out += b
                }
                prev = null
                open = null
                continue
            }
            if (x in numbered) {
                val b = FlowBlock(FlowBlock.Kind.CONTENTS, p)
                b.box = floatArrayOf(x.line.l, x.line.t, x.line.r, x.line.b)
                b.size = x.size
                b.level = ((x.s - numbered.minOf { it.s }) / body).coerceIn(0f, 8f)
                b.add(clean(x.line.text), p, x.line.start)
                x.more.forEachIndexed { i, m -> put(b, m.text, p, m.start, x.close[i]) }
                b.cut = b.text.length - LAST_NUMBER.find(b.text)!!.groupValues[1].length
                out += b
                prev = null
                open = null
                continue
            }
            val set = sets[x]
            if (set != null) {
                // the whole list or table goes in where its first line stands
                if (!set.done) {
                    set.done = true
                    for (line in set.lines) {
                        setAt++
                        for (cell in line) {
                            val b = FlowBlock(FlowBlock.Kind.CELL, p)
                            b.box = cell[0].line.let { floatArrayOf(it.l, it.t, it.r, it.b) }
                            b.size = cell[0].size
                            b.set = setAt
                            b.across = set.table
                            for (r in cell) {
                                if (b.text.isEmpty()) b.add(clean(r.line.text), p, r.line.start) else put(b, r.line.text, p, r.line.start)
                                r.more.forEachIndexed { i, m -> put(b, m.text, p, m.start, r.close[i]) }
                            }
                            out += b
                        }
                    }
                }
                prev = null
                open = null
                continue
            }
            if (x in listed) {
                // its words may have begun on the line before
                val d = if (q != null) x.base - q.base else 0f
                val on = q != null && many && open?.kind == FlowBlock.Kind.TEXT && d > body * 0.4f && d < step * 1.4f && q.e - q.s > w * 0.45f && x.s > q.s - body * 0.5f && alike(x.size, q.size)
                val b = if (on) out.removeAt(out.size - 1).copyOf(FlowBlock.Kind.CONTENTS) else FlowBlock(FlowBlock.Kind.CONTENTS, p)
                if (on) put(b, x.line.text, p, x.line.start) else {
                    b.box = floatArrayOf(x.line.l, x.line.t, x.line.r, x.line.b)
                    b.size = x.size
                    b.add(clean(x.line.text), p, x.line.start)
                }
                b.level = (((if (on) q!!.s else x.s) - edge) / body).coerceIn(0f, 8f)
                x.more.forEachIndexed { i, m -> put(b, m.text, p, m.start, x.close[i]) }
                out += b
                prev = null
                open = null
                continue
            }
            val row = x.line.gap > x.size * 2.5f
            val parts = if (row && x.more.isEmpty()) cells(p, x) else emptyList()
            if (parts.size >= 2) {
                setAt++
                for (r in parts) {
                    val b = FlowBlock(FlowBlock.Kind.CELL, p)
                    b.box = floatArrayOf(x.line.l, x.line.t, x.line.r, x.line.b)
                    b.size = x.size
                    b.set = setAt
                    b.across = true
                    b.add(clean(x.line.text.substring(r.first, r.last + 1)), p, x.line.start + r.first)
                    out += b
                }
                prev = null
                open = null
                continue
            }
            var join = false
            var tightJoin = false
            var into: FlowBlock? = null
            if (q != null && !row && q.line.gap <= q.size * 2.5f && !BULLET.matches(x.text) && !caption(x)) {
                val d = x.base - q.base
                val same = abs(x.s - q.s) < near
                val ended = SENTENCE_END.containsMatchIn(q.text)
                val ratio = x.size / q.size
                val runsOn = !ended && x.text.first().isLowerCase()
                if (q.text.length <= 2 && q.size > body * 1.8f && q.text.any { it.isLetter() } && x.text.first().isLowerCase()) {
                    join = true; tightJoin = true // a large first letter
                } else if (head(x) && head(q)) {
                    join = ratio < 1.25f && ratio > 0.8f && d > 0 && d < x.size * 1.9f
                } else if (head(x) != head(q) && x.text.length > 3 && q.text.length > 3) {
                    join = false
                } else if (same && d > body * 0.4f) {
                    join = d < step * 1.4f && (runsOn || !begins(x) && !short((q.ce - q.e) / body, x.text))
                } else if (d < -body) {
                    // on to the next column
                    join = alike(x.size, q.size) && (runsOn || !begins(x) && !short((q.ce - q.e) / body, x.text) && (!ended || indents))
                } else {
                    join = d > 0 && d < step * 1.4f && x.s < q.s && q.s - x.s < w * 0.14f && (runsOn || !ended) && !short((q.ce - q.e) / body, x.text)
                }
                if (!join && !head(x) && (d < -body || SENTENCE_END.containsMatchIn(q.text)) && x.text.first().isLowerCase()) {
                    // a figure's words or a footnote came between: go back to the sentence they interrupted
                    into = out.lastOrNull { it.kind == FlowBlock.Kind.TEXT && it.text.length > 60 && alike(it.size, x.size) && !SENTENCE_END.containsMatchIn(it.text) }
                    join = into != null
                }
            }
            var cur = into ?: open
            if (join && cur != null) {
                put(cur, x.line.text, p, x.line.start, tightJoin)
            } else {
                val kind = if (row) FlowBlock.Kind.ROW else if (head(x) || NUMBERED_HEAD.matches(x.text)) FlowBlock.Kind.HEAD else FlowBlock.Kind.TEXT
                val n = FlowBlock(kind, p)
                n.box = floatArrayOf(x.line.l, x.line.t, x.line.r, x.line.b)
                n.size = x.size
                n.fresh = begins(x)
                n.indents = indents
                n.add(clean(x.line.text), p, x.line.start)
                out += n
                cur = n
            }
            x.more.forEachIndexed { i, m -> put(cur, m.text, p, m.start, x.close[i]) }
            cur.room = (x.ce - x.e) / body
            open = cur
            prev = x
        }
        for (i in out.indices) if (out[i].kind == FlowBlock.Kind.HEAD && out[i].text.length > 180) out[i] = out[i].copyOf(FlowBlock.Kind.TEXT)
        return out
    }

    /**
     * Titles only a little larger than the text. A letter's height, in whole points, can't tell
     * them for sure, but such a line stands alone and is also wider than its words need in the text.
     */
    private fun titles(rows: List<Row>, body: Float, step: Float): Set<Row> {
        fun room(x: Row) = (x.right() - x.line.l) / x.text.fold(0f) { a, c -> a + if (c in SLIM) 0.27f else if (c in "MWmw") 0.8f else if (c.isUpperCase()) 0.66f else 0.47f }
        val full = rows.filter { it.text.length >= 25 && it.line.gap < body }.map { room(it) }.sorted()
        if (full.size < 3) return emptySet()
        val usual = full[full.size / 2]
        return rows.indices.filter { i ->
            val x = rows[i]
            val t = x.text
            val below = rows.getOrNull(i + 1)?.let { it.base - x.base } ?: 0f
            val above = if (i == 0) step * 2 else x.base - rows[i - 1].base
            t.length in 3..60 && t.count { it.isLetter() } * 3 > t.length * 2 && (t[0].isUpperCase() || t[0].isDigit()) && t.last() !in ".,;:-\u2010" &&
                x.line.gap < body && below > step * 1.15f && (above > step * 1.35f || above < -body) &&
                x.size > body * 1.04f && room(x) > usual * 1.1f
        }.mapTo(HashSet()) { rows[it] }
    }

    /** The parts of a line with wide gaps in it, such as a row of a table: where each begins and ends. */
    private fun cells(p: Int, x: Row, gap: Float = x.size * 1.6f): List<IntRange> {
        val t = x.line.text
        val spaces = t.indices.filter { it > 0 && it < t.length - 1 && t[it].isWhitespace() && !t[it - 1].isWhitespace() }
        val next = spaces.map { i -> (i until t.length).first { !t[it].isWhitespace() } }
        val before = pages.boxes(p, spaces.map { x.line.start + it - 1 })
        val after = pages.boxes(p, next.map { x.line.start + it })
        val out = ArrayList<IntRange>()
        var from = 0
        for (k in spaces.indices) {
            val a = before[k] ?: continue
            val b = after[k] ?: continue
            if (max(b[0] - a[2], a[0] - b[2]) < gap) continue
            out += from until spaces[k]
            from = next[k]
        }
        if (out.isNotEmpty()) out += from until t.length
        return out
    }

    /** A stretch of a printed line: its box, and its text in [parts] with the character each begins at. */
    private class Piece(val l: Float, var r: Float, val t: Float, val b: Float) {
        val parts = ArrayList<Pair<String, Int>>()
        val close = ArrayList<Boolean>()
        val mid get() = (t + b) / 2
        fun text() = parts.joinToString(" ") { it.first }
    }

    /** A word of a glossary and what it means. */
    private class Meaning(val words: ArrayList<Piece> = ArrayList(), val meaning: ArrayList<Piece> = ArrayList())

    /** Room the words need beside their meaning, in letter heights. */
    private fun width(words: List<Piece>): Float =
        words.maxOfOrNull { c -> c.text().fold(0f) { a, ch -> a + if (ch in "MW") 0.95f else if (ch.isUpperCase()) 0.76f else if (ch.isLetterOrDigit()) 0.58f else 0.4f } } ?: 0f

    private fun pieces(p: Int, x: Row, body: Float): List<Piece> {
        // a line with words halfway down two others looks twice as tall
        val gap = min(x.size, body) * 1.1f
        val out = ArrayList<Piece>()
        val t = x.line.text
        val ranges = if (x.line.gap > gap) cells(p, x, gap) else emptyList()
        if (ranges.size < 2) out += Piece(x.line.l, x.line.r, x.line.t, x.line.b).also { it.parts += t to x.line.start; it.close += false }
        else {
            val a = pages.boxes(p, ranges.map { x.line.start + it.first })
            val z = pages.boxes(p, ranges.map { x.line.start + it.last })
            for ((i, r) in ranges.withIndex()) {
                val l = a[i] ?: return emptyList()
                val e = z[i] ?: return emptyList()
                val mid = (l[1] + l[3]) / 2
                val own = x.line.rects.filter { it[0] < e[2] - 0.5f && it[2] > l[0] + 0.5f && it[1] <= mid && it[3] >= mid }
                out += Piece(l[0], e[2], own.minOfOrNull { it[1] } ?: x.line.t, own.maxOfOrNull { it[3] } ?: x.line.b).also { it.parts += t.substring(r.first, r.last + 1) to x.line.start + r.first; it.close += false }
            }
        }
        x.more.forEachIndexed { i, m ->
            val q = out.last()
            if (m.l - q.r > gap) out += Piece(m.l, m.r, m.t, m.b).also { it.parts += m.text to m.start; it.close += false }
            else { q.r = max(q.r, m.r); q.parts += m.text to m.start; q.close += x.close[i] }
        }
        return out
    }

    /**
     * Glossaries and lists of short forms: words at one edge, what they mean at another, often in
     * two such columns to a page. A meaning may take several lines, with its word beside the first
     * one or halfway down. Each word stays beside its meaning, as text.
     */
    private fun glossaries(p: Int, rows: List<Row>, w: Float, body: Float, step: Float, not: (Row) -> Boolean): Map<Row, List<Meaning>> {
        val out = HashMap<Row, List<Meaning>>()
        if (rows.count { it.line.gap > body || it.more.isNotEmpty() } < 3) return out
        val all = rows.map { x -> if (not(x) || TextDir.first(x.text) == true) emptyList() else pieces(p, x, body) }
        val shapes = ArrayList<Float>()
        var i = 0
        while (i < rows.size) {
            // (the meaning may come before its word)
            val two = all[i].sortedBy { it.l }
            if (two.size != 2 || two[1].l < two[0].r) { i++; continue }
            val a = two[0].l
            val b = two[1].l
            fun word(c: Piece) = abs(c.l - a) < 2.6f && c.r < b - body * 0.3f
            fun meaning(c: Piece) = c.l > b - 2.6f && c.l < b + body * 1.6f
            // (a word halfway down two lines can come as one line with both)
            fun fits(k: Int) = all[k].let { l -> l.isNotEmpty() && l.all { word(it) || meaning(it) } && l.count { word(it) } <= 1 }
            var from = i
            while (from > 0 && rows[from - 1] !in out && all[from - 1].size == 1 && fits(from - 1) && abs(rows[from - 1].base - rows[from].base) < step * 2.5f) from--
            // a title over the list is no word of it
            while (from < i && word(all[from][0]) && all[from + 1].any { word(it) }) from++
            var k = i + 1
            var foot = rows[i].foot()
            while (k < rows.size && fits(k) && rows[k].top() > foot - step * 5 && rows[k].top() < foot + step * 4) { foot = max(foot, rows[k].foot()); k++ }
            val part = (from until k).toList()
            val full = part.filter { all[it].size > 1 }
            val words = part.flatMap { all[it] }.filter { word(it) }
            val told = part.flatMap { all[it] }.filter { !word(it) }
            val known = shapes.any { abs(it - (b - a)) < 3f }
            // something further along the same lines: a table
            val more = full.count { n -> (max(0, n - 4)..min(rows.size - 1, n + 4)).any { m -> m !in part && abs(rows[m].base - rows[n].base) < body * 0.3f && rows[m].line.l > all[n].maxOf { it.r } && rows[m].line.l < all[n].maxOf { it.r } + w * 0.2f && all[m].size == 1 } }
            fun figures(l: List<Piece>) = l.count { c -> c.text().let { t -> t.count { it.isDigit() } * 2 > t.length } }
            val fine = b - a > body * 2 && b - a < w * 0.36f && full.size >= (if (known) 1 else 3) && full.size * 4 > part.size && more * 4 < full.size &&
                figures(told) * 4 < told.size && (known || words.count { c -> c.text().count { it.isLetter() } >= 2 } * 2 >= words.size)
            if (!fine) { i++; continue }
            shapes += b - a
            val list = pair(part.flatMap { all[it] }.map { it to word(it) }, step)
            part.forEach { out[rows[it]] = list }
            i = k
        }
        return out
    }

    /** Puts each word of a glossary with the lines of its meaning. The words are the pieces marked true. */
    private fun pair(pieces: List<Pair<Piece, Boolean>>, step: Float): List<Meaning> {
        val out = ArrayList<Meaning>()
        for ((c, word) in pieces) {
            val q = out.lastOrNull()
            // a word on two lines
            val on = q != null && q.meaning.isEmpty() && q.words.isNotEmpty() && c.t - q.words.last().b < step * 0.45f
            if (word) { if (on) q!!.words += c else out += Meaning(arrayListOf(c)) }
            else if (q == null) out += Meaning(meaning = arrayListOf(c))
            else q.meaning += c
        }
        // a PDF may hold the meaning before its word: a line beside or under a word is not of the word before
        for (k in 0 until out.size - 1) {
            val f = out[k + 1]
            val at = f.words.firstOrNull() ?: continue
            val told = out[k].meaning
            var n = told.indexOfFirst { it.mid > at.mid - step * 0.3f }
            if (n < 0 || at.t < (out[k].words.firstOrNull()?.t ?: 0f)) continue
            // the word may stand halfway down: then more lines above it are its own, up to a wider gap
            fun off(m: Int) = abs((told[m].t + told.last().b) / 2 - at.mid)
            val top = (min(n, if (out[k].words.isEmpty()) 0 else 1)..n).minBy { off(it) }
            if (top < n && off(top) < off(n) - step * 0.2f && (top == 0 || told[top].mid - told[top - 1].mid > (told[n].mid - told[top].mid) / (n - top) * 1.12f)) n = top
            val move = told.subList(n, told.size).toList()
            repeat(move.size) { out[k].meaning.removeAt(out[k].meaning.size - 1) }
            f.meaning.addAll(0, move)
        }
        // a word broken by a hyphen, each half on a line with a part of the meaning
        for (k in out.size - 2 downTo 0) {
            val e = out[k]
            val f = out[k + 1]
            if (e.words.lastOrNull()?.text()?.last()?.let { it in HYPHENS } != true || f.words.isEmpty() || f.words[0].t - e.words.last().b !in 0f..step * 0.45f) continue
            e.words += f.words
            e.meaning += f.meaning
            out.removeAt(k + 1)
        }
        // two words one after the other, the first with no meaning of its own
        var n = 0
        while (n < out.size) {
            val e = out[n]
            if (e.words.size > 1 && e.words.last().b - e.words.first().t > (e.meaning.maxOfOrNull { it.b } ?: 0f) - (e.meaning.minOfOrNull { it.t } ?: 0f) + step * 0.6f) {
                out.add(n, Meaning(arrayListOf(e.words.removeAt(0))))
            }
            n++
        }
        // words halfway down their meaning, in a PDF that holds the lines from top to bottom: the first lines come before the word
        val halfway = out.any { e -> e.words.size == 1 && e.meaning.isNotEmpty() && e.meaning.none { abs(it.mid - e.words[0].mid) < step * 0.25f } } ||
            out.any { e -> e.meaning.any { it.mid < (e.words.firstOrNull()?.mid ?: 0f) - step * 0.7f } }
        if (halfway) for (k in 0 until out.size - 1) {
            val e = out[k]
            if (e.meaning.isEmpty()) continue
            val mid = if (e.words.isEmpty()) null else (e.words.first().t + e.words.last().b) / 2
            fun off(n: Int): Float = if (mid == null || n == 0) step * 0.5f else abs((e.meaning[0].t + e.meaning[n - 1].b) / 2 - mid)
            val all = e.meaning.size
            if (mid != null && off(all) < step * 0.4f) continue
            val best = if (mid == null) {
                // before the first word: as many of the last lines as balance those after it
                val f = out[k + 1]
                val at = f.words.firstOrNull()?.mid ?: continue
                (0..all).minBy { n -> abs(((e.meaning.getOrNull(n)?.t ?: f.meaning.firstOrNull()?.t ?: at) + (f.meaning.firstOrNull()?.b ?: e.meaning.last().b)) / 2 - at) }
            } else (1..all).minBy { off(it) }
            val rest = e.meaning.subList(best, all).toList()
            if (rest.isEmpty() || rest.first().t < e.meaning[0].t) continue
            repeat(rest.size) { e.meaning.removeAt(e.meaning.size - 1) }
            out[k + 1].meaning.addAll(0, rest)
        }
        return out.filter { it.words.isNotEmpty() || it.meaning.isNotEmpty() }
    }

    /** The stretches of a printed line with wide gaps between them: left and right edges. */
    private fun stretches(lines: List<PdfLine>, body: Float): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        for (r in lines.flatMap { it.rects }.sortedBy { it[0] }) {
            val q = out.lastOrNull()
            if (q != null && r[0] - q[1] < body * 1.2f) q[1] = max(q[1], r[2]) else out += floatArrayOf(r[0], r[2])
        }
        return out
    }

    private fun stretches(x: Row, body: Float) = stretches(x.more + x.line, body)

    /** A ruled table [f] with the lines of cells that stand right above its first rule or below its last. */
    private fun whole(f: FloatArray, all: List<PdfLine>, body: Float, h: Float): FloatArray {
        val out = f.copyOf()
        val near = all.filter { it.l > f[0] - body && it.r < f[2] + body }
        for (up in listOf(true, false)) for (n in 0 until 4) {
            val next = near.filter { x -> !inside(x, out) && if (up) x.b < out[1] + body * 0.5f && x.b > out[1] - body * 0.9f else x.t > out[3] - body * 0.5f && x.t < out[3] + body * 0.9f }
            if (stretches(next, body).size < 2) break
            if (up) out[1] = max(0f, next.minOf { it.t } - 5) else out[3] = min(h, next.maxOf { it.b } + 5)
        }
        return out
    }

    /** A table of contents without dots: at least three lines that end in a page number standing apart, none lower than the one before. */
    private fun plainContents(rows: List<Row>): Set<Row> {
        val out = LinkedHashSet<Row>()
        val run = ArrayList<Row>()
        var last = -1
        fun close() { if (run.size >= 3) out += run; run.clear(); last = -1 }
        for (x in rows) {
            val n = if (stretches(x, x.size).size == 2) LAST_NUMBER.find(x.text)?.groupValues?.get(1) else null
            val v = n?.fold(0) { a, c -> a * 10 + max(0, digit(c)) } ?: -1
            val words = x.text.length - (n?.length ?: 0)
            if (n != null && words > 4 && x.text.first().isLetterOrDigit() && (run.size >= 3 || v < pages.count + 60 + max(last, 0)) && x.line.r - x.line.l > x.size * 14) {
                if (v < last) close()
                run += x
                last = v
            } else if (n != null || x.text.length > 90) close()
        }
        close()
        return if (out.map { it.line.r }.let { r -> r.isNotEmpty() && r.max() - r.min() > 3f * out.first().size }) emptySet() else out
    }

    /**
     * The tables among [rows], as boxes on the page: three lines or more with cells that stand under
     * each other. They are shown as printed, since their cells mean little without the lines and columns.
     */
    private fun tables(rows: List<Row>, w: Float, body: Float, step: Float): List<FloatArray> {
        class Line(val parts: ArrayList<Row>, var t: Float, var b: Float) {
            fun cells() = parts.flatMap { stretches(it, body) }.sortedBy { it[0] }
        }
        val out = ArrayList<FloatArray>()
        var i = 0
        while (i < rows.size) {
            val lines = ArrayList<Line>()
            var k = i
            while (k < rows.size) {
                val x = rows[k]
                val t = x.top()
                val b = x.foot()
                val on = lines.takeLast(8).lastOrNull { min(it.b, b) - max(it.t, t) > min(it.b - it.t, b - t) * 0.5f }
                if (on != null) {
                    // beside what is on that line already, not over it
                    if (on.parts.any { it.line.l < x.right() - 1 && it.right() > x.line.l + 1 }) break
                    on.parts += x; on.t = min(on.t, t); on.b = max(on.b, b)
                } else {
                    val q = lines.lastOrNull()
                    if (q != null && (t < q.t || t - q.b > step * 1.7f)) break
                    if (stretches(x, body).size == 1 && x.right() - x.line.l > w * 0.5f) break
                    lines += Line(arrayListOf(x), t, b)
                }
                k++
            }
            // from the first line with cells to the last
            // (and the rest of a cell there that takes more lines)
            val starts = lines.flatMap { it.cells().drop(1) }.map { it[0] }
            fun rest(n: Int) = n > 0 && lines[n].t - lines[n - 1].b < step * 0.6f && lines[n].cells().all { c -> starts.count { abs(it - c[0]) < 2.5f } >= 2 }
            while (lines.isNotEmpty() && lines.last().cells().size < 2 && !rest(lines.size - 1)) lines.removeAt(lines.size - 1)
            while (lines.isNotEmpty() && lines.first().cells().size < 2) lines.removeAt(0)
            val full = lines.map { it.cells() }.filter { it.size >= 2 }
            if (full.size >= 3 && full.size * 2 > lines.size && !prose(full, w, body) && !names(lines.flatMap { it.parts }, full, body) && aligned(full, body)) {
                val all = lines.flatMap { it.parts }
                out += floatArrayOf(max(0f, all.minOf { it.line.l } - 5), max(0f, lines.minOf { it.t } - 5), min(w, all.maxOf { it.right() } + 5), lines.maxOf { it.b } + 5)
                i = rows.indexOfLast { it in all } + 1
            } else i++
        }
        return out
    }

    /** Ordinary text in columns: every column wide, with lines that fill it. */
    private fun prose(lines: List<List<FloatArray>>, w: Float, body: Float): Boolean {
        val n = lines.groupBy { it.size }.maxBy { it.value.size }.key
        val same = lines.filter { it.size == n }
        return (0 until n).all { c ->
            val a = same.map { it[c][1] - it[c][0] }.sorted()
            a[a.size / 2] > a.last() * 0.85f && a.last() > max(body * 11, w * 0.15f)
        }
    }

    /** Names or words listed in columns equally far apart: no table, they are read as text. */
    private fun names(rows: List<Row>, lines: List<List<FloatArray>>, body: Float): Boolean {
        val n = lines.maxOf { it.size }
        if (n < 3 || rows.any { x -> x.text.any { it.isDigit() } }) return false
        val at = (0 until n).map { c -> lines.filter { it.size == n }.map { it[c][0] }.sorted().let { it[it.size / 2] } }
        val apart = at.zipWithNext { a, b -> b - a }
        return apart.max() - apart.min() < body * 0.7f
    }

    /** Whether the cells after the first stand in columns: many begin, end or are centred at the same place. */
    private fun aligned(lines: List<List<FloatArray>>, body: Float): Boolean {
        val cells = lines.flatMap { it.drop(1) }
        fun shared(at: (FloatArray) -> Float) = cells.count { c -> lines.count { l -> l.drop(1).any { abs(at(it) - at(c)) < body * 0.5f } } >= max(3f, lines.size * 0.5f) }
        return maxOf(shared { it[0] }, shared { it[1] }, shared { (it[0] + it[1]) / 2 }) >= cells.size * 0.6f
    }

    /** Short items printed side by side. [lines]: what goes together, cell by cell; a cell can have several rows. */
    private class SideBySide(val lines: List<List<List<Row>>>, val table: Boolean) { var done = false }

    /**
     * Finds lists printed in columns (names, say) and small tables, whose items the PDF holds one
     * column after the other or line by line. Ordinary text in columns has long, full lines and
     * sentences that run from one to the next, so it is left alone.
     */
    private fun sideBySide(rows: List<Row>, w: Float, body: Float, step: Float, head: (Row) -> Boolean): Map<Row, SideBySide> {
        val out = HashMap<Row, SideBySide>()
        fun short(x: Row) = x.e - x.s < w * 0.4f && x.text.length <= 48 && x.line.gap < x.size * 2.5f && !head(x) && !dotted(x.text) && !CONTENTS.matches(x.text)
        var i = 0
        while (i < rows.size) {
            if (!short(rows[i])) { i++; continue }
            val n = down(rows, i, ::short, body, step)
            if (n != null) {
                n.first.lines.forEach { l -> l.forEach { c -> c.forEach { out[it] = n.first } } }
                i = n.second
                continue
            }
            // line by line: the parts of a line follow each other from left to right
            val line = ArrayList<Row>()
            line += rows[i]
            var k = i + 1
            while (k < rows.size && short(rows[k]) && abs(rows[k].base - line.last().base) < body * 0.4f && rows[k].s > line.last().e + body) line += rows[k++]
            if (line.size >= 2) {
                val s = SideBySide(listOf(line.map { listOf(it) }), true)
                line.forEach { out[it] = s }
            }
            i = k
        }
        return out
    }

    /** A list that begins at row [i] and is held column by column, and the row after it. */
    private fun down(rows: List<Row>, i: Int, short: (Row) -> Boolean, body: Float, step: Float): Pair<SideBySide, Int>? {
        val cols = ArrayList<ArrayList<ArrayList<Row>>>()
        cols += arrayListOf(arrayListOf(rows[i]))
        var k = i + 1
        while (k < rows.size && short(rows[k])) {
            val x = rows[k]
            val q = rows[k - 1]
            val col = cols.last()
            val left = col[0][0].s
            val d = x.base - q.base
            if (d > body * 0.4f && d < step * 2.1f && abs(x.s - left) < body * 0.6f) col += arrayListOf(x)
            // set in under an item: the rest of it
            else if (d > body * 0.4f && d < step * 1.4f && x.s > left && x.s < left + body * 7) col.last() += x
            else if (d < -body * 0.4f && x.s > left + body * 3 && x.s > col.maxOf { c -> c.maxOf { it.e } }) cols += arrayListOf(arrayListOf(x))
            else break
            k++
        }
        if (cols.size < 2) return null
        // lines above the list that only happened to be short
        val top = cols.drop(1).minOf { it[0][0].base }
        if (cols[0].any { it[0].base < top - step * 0.7f }) return null
        val items = cols.flatten()
        val texts = items.map { c -> c.joinToString(" ") { it.text } }
        if (cols.dropLast(1).any { it.size < 2 } || items.size < 5) return null
        if (texts.count { it.first().isLowerCase() } > texts.size * 0.2f || texts.count { SENTENCE_END.containsMatchIn(it) } > texts.size * 0.3f) return null
        // lines that fill their column are running text
        val pitch = cols.zipWithNext { a, b -> b[0][0].s - a[0][0].s }
        val fill = cols.flatMapIndexed { c, l -> l.map { (it[0].e - it[0].s) / pitch[min(c, pitch.size - 1)] } }.sorted()
        if (fill[fill.size / 2] > 0.8f) return null
        // a column of figures belongs to the words on the same lines: keep those together
        val figures = cols.any { l -> l.count { c -> c[0].text.count { it.isDigit() } * 2 > c[0].text.length } > l.size * 0.6f }
        if (figures) {
            val lines = ArrayList<ArrayList<List<Row>>>()
            for (c in items.sortedBy { it[0].base }) {
                val l = lines.lastOrNull()
                if (l != null && abs(l[0][0].base - c[0].base) < body * 0.4f) l += c else lines += arrayListOf<List<Row>>(c)
            }
            return SideBySide(lines.map { l -> l.sortedBy { it[0].s } }, true) to k
        }
        return SideBySide(listOf(items), false) to k
    }

    /**
     * Control characters would be lost or changed on the way to the screen, and the count with
     * them. The engine marks some line-end hyphens with one: those become soft hyphens.
     */
    private fun clean(s: String): String {
        if (s.none { odd(it) }) return s
        return String(CharArray(s.length) { if (!odd(s[it])) s[it] else if (it == s.length - 1) '\u00AD' else ' ' })
    }

    private fun odd(c: Char) = c < ' ' || c == '\uFFFE' || c == '\uFFFF'

    /** Adds the next line to a paragraph: with a space, or mending a word split by a hyphen. */
    private fun put(b: FlowBlock, s: String, page: Int, ch: Int, tight: Boolean = false) {
        val t = b.text
        val last = t.last()
        val first = s.first()
        when {
            tight -> {}
            last in HYPHENS && t.length > 1 && t[t.length - 2].isLetter() -> {
                // "exam-" + "ple" loses its hyphen, "Anglo-" + "Saxon" keeps it
                if (first.isUpperCase() && t[t.length - 2].isUpperCase()) t.setCharAt(t.length - 1, '-')
                else if (first.isLowerCase() || last != '-') t.setLength(t.length - 1)
            }
            wide(last) && wide(first) -> {}
            else -> { b.runs += t.length; b.runs += page; b.runs += max(0, ch - 1); t.append(' ') }
        }
        b.add(clean(s), page, ch)
    }

    /** Chinese, Japanese and the like: no space between lines. */
    private fun wide(c: Char) = c.code in 0x2E80..0x9FFF || c.code in 0xF900..0xFAFF || c.code in 0xFF00..0xFF60

    private fun join(a: FlowBlock, b: FlowBlock) {
        val runs = b.runs
        put(a, b.text.substring(0, if (runs.size > 3) runs[3] else b.text.length), runs[1], runs[2])
        var i = 3
        while (i < runs.size) {
            val end = if (i + 3 < runs.size) runs[i + 3] else b.text.length
            a.add(b.text.substring(runs[i], end), runs[i + 1], runs[i + 2])
            i += 3
        }
        a.room = b.room
    }

    // =====================================================================
    // Pictures
    // =====================================================================

    /** Puts [pictures] and listings after the paragraph they are printed next to, each with its caption under it. */
    private fun place(out: ArrayList<FlowBlock>, pictures: List<FloatArray>, code: List<Listing>, p: Int, h: Float, look: Look, noText: Boolean) {
        for (f in (pictures + code.map { it.box }).sortedBy { it[1] }) {
            val text = code.firstOrNull { it.box === f }?.block
            val pic = text?.copyOf() ?: FlowBlock(FlowBlock.Kind.PICTURE, p).also { b ->
                b.box = f.copyOf(4)
                b.table = PictureFinder.isTable(f)
                b.under = f.size > 4 && !b.table
                // a table stands for the words in it
                val first = if (b.table) lines(p).filter { inside(it, f) }.minOfOrNull { it.start } ?: 0 else 0
                b.runs += 0; b.runs += p; b.runs += first
            }
            fun across(b: FlowBlock) = b.box[0] < f[2] && b.box[2] > f[0]
            // the last paragraph that begins above it, in its own column
            var at = out.indexOfLast { it.kind != FlowBlock.Kind.CAPTION && across(it) && it.box[1] < f[1] + 2 } + 1
            // the caption of the picture before goes with that one
            while (at in 1 until out.size && out[at].kind == FlowBlock.Kind.CAPTION) at++
            if (at == 0) {
                val below = out.indexOfFirst { across(it) && it.box[1] > f[1] }
                at = if (below >= 0) below else if (noText || f[1] < h / 2) 0 else out.size
            }
            // stay with the paragraph, not between a heading and its text
            if (at > 0 && at < out.size && out[at - 1].kind == FlowBlock.Kind.HEAD && out[at - 1].box[3] < f[1] && out[at].box[1] < f[1]) at++
            val cap = out.indexOfFirst { b ->
                (b.kind == FlowBlock.Kind.TEXT) && across(b) && b.box[1] > f[3] - look.size && b.box[1] < f[3] + look.size * 3.5f &&
                    (CAPTION.matches(b.text) || b.text.length < 220 && b.size < look.size * 0.93f)
            }
            if (cap >= 0) {
                val c = out.removeAt(cap)
                if (cap < at) at--
                // the first characters lead back to the caption's own place on the page
                if (text == null) pic.runs[2] = c.runs[2]
                out.add(at, c.copyOf(FlowBlock.Kind.CAPTION))
            } else if (text == null) {
                val anchor = out.getOrNull(at) ?: out.getOrNull(at - 1)
                if (anchor != null) pic.runs[2] = anchor.runs[2]
            }
            out.add(at, pic)
        }
    }

    // =====================================================================
    // HTML
    // =====================================================================

    /** Section [k] as a page for the reading view. [rtl]: columns run from right to left. */
    fun html(k: Int, rtl: Boolean): String {
        val sb = StringBuilder(80_000)
        sb.append("<!DOCTYPE html><html dir=\"").append(if (rtl) "rtl" else "ltr").append("\"><head><meta charset=\"utf-8\"><title></title><style>").append(CSS).append("</style></head><body>\n")
        val list = section(k)
        var n = 0
        for ((i, b) in list.withIndex()) {
            when (b.kind) {
                FlowBlock.Kind.PICTURE -> picture(sb, b, n++)
                FlowBlock.Kind.CONTENTS -> contents(sb, b)
                FlowBlock.Kind.CODE -> code(sb, b)
                FlowBlock.Kind.CELL -> {
                    fun with(o: FlowBlock?) = o != null && o.kind == FlowBlock.Kind.CELL && o.page == b.page && o.set == b.set
                    if (!with(list.getOrNull(i - 1))) {
                        // as many columns as fit the usual item (two even on a folded phone); a longer one takes two lines
                        val all = list.subList(i, list.size).takeWhile { with(it) }.map { it.text.length }.sorted()
                        val usual = all[(all.size - 1) * 3 / 4] * 0.47f + 0.5f
                        val em = if (usual < 8.5f) usual.coerceIn(5.8f, 6.9f) else min(usual, 24f)
                        if (b.pair > 0) sb.append("<div class=\"gl\" style=\"grid-template-columns:minmax(min-content,min(").append(Math.round((b.level + 0.2f).coerceIn(2.5f, 9f) * 10) / 10f).append("em,42%)) minmax(0,1fr)\">")
                        else if (b.across) sb.append("<div class=\"w\">")
                        else sb.append("<div class=\"g\" style=\"grid-template-columns:repeat(auto-fill,minmax(min(100%,").append(Math.round(em * 10) / 10f).append("em),1fr))\">")
                    }
                    sb.append(if (b.pair == 2) "<p class=\"m\" dir=\"auto\"" else "<p dir=\"auto\"")
                    source(sb, b)
                    sb.append('>')
                    words(sb, b)
                    sb.append("</p>")
                    if (!with(list.getOrNull(i + 1))) sb.append("</div>\n")
                }
                else -> {
                    val tag = if (b.kind == FlowBlock.Kind.HEAD) "h2" else "p"
                    sb.append('<').append(tag)
                    if (b.kind == FlowBlock.Kind.ROW) sb.append(" class=\"r\"")
                    if (b.kind == FlowBlock.Kind.CAPTION) sb.append(" class=\"c\"")
                    sb.append(" dir=\"auto\"")
                    source(sb, b)
                    sb.append('>')
                    words(sb, b)
                    sb.append("</").append(tag).append(">\n")
                }
            }
        }
        if (list.isEmpty()) sb.append("<p data-m=\"0,").append(start(k)).append(",0\">\u200B</p>\n")
        return sb.append("</body></html>").toString()
    }

    private val CSS = "body{font-size:1.1em}p{margin:0 0 .85em}h2{font-size:1.3em;line-height:1.3;margin:1.3em 0 .6em;break-after:avoid;break-inside:avoid}" +
        "body>h2:first-child{margin-top:0}.r{margin:0 0 .35em;font-size:.92em}.c{font-size:.85em;text-align:center;margin:0 0 1.2em}" +
        ".ph{text-align:center;margin:.9em 0 .5em;break-inside:avoid;break-after:avoid;line-height:1 !important}.ph svg{display:inline-block;vertical-align:bottom}.$TABLE_CLASS{margin-bottom:.9em;break-after:auto}.$TABLE_CLASS .t{max-height:calc(100vh - 7em) !important}.$TABLE_CLASS .b,.under .b{display:block;margin:4px 0 0;margin-inline-start:auto}.under .b{margin:6px auto 0}" +
        ".g{display:grid;column-gap:1em;margin:0 0 .85em}.g p{margin:0 0 .25em;padding-inline-start:.8em;text-indent:-.8em}.w{display:flex;flex-wrap:wrap;column-gap:.8em;margin:0 0 .35em;break-inside:avoid}.w p{flex:1 1 4em;min-width:0;margin:0}" +
        ".gl{display:grid;column-gap:.9em;margin:0 0 .4em;break-inside:avoid}.gl p{margin:0}.gl .m{grid-column:2}.gl+p{margin-top:.85em}" +
        ".t{display:flex;align-items:flex-end;margin:0 0 .3em;break-inside:avoid}.t span{min-width:0}.t .n{flex:none;padding-inline-start:.4em}" +
        ".t .d{flex:1 1 1.6em;min-width:1.6em;position:relative;overflow:hidden;margin-inline-start:.4em}.t i{font-size:0}" +
        ".t .d::after{content:\"${".".repeat(300)}\";position:absolute;bottom:0;inset-inline-end:0;white-space:nowrap;letter-spacing:.14em;opacity:.55}" +
        // the number stays, unseen, so the count of characters does too; the button is drawn over it
        ".cd{margin:.3em 0 1em;font-size:.76em;line-height:1.4 !important}.cd>code{display:block;text-indent:-2ch;overflow-wrap:anywhere}.cd code code{text-indent:0}" +
        ".fn{position:relative;font-size:.5em;line-height:0;vertical-align:.72em;padding:0 .5em;margin:0 .16em;color:transparent !important;text-decoration:none;white-space:nowrap}.fe{padding:0 1em}" +
        ".fn::after{content:\"?\";position:absolute;left:50%;top:50%;width:1.45em;height:1.45em;margin:-.74em 0 0 -.725em;box-sizing:border-box;border:1px solid;border-radius:50%;" +
        "color:var(--link);font:600 1.32em/1.4em sans-serif;text-align:center;text-indent:0;pointer-events:none}"

    /** The words of [b], with a small "?" button over the number of each footnote. */
    private fun words(sb: StringBuilder, b: FlowBlock) {
        var done = 0
        val t = b.text
        for (i in b.runs.indices step 3) {
            val at = b.runs[i]
            val p = b.runs[i + 1]
            val ch = b.runs[i + 2]
            val end = if (i + 3 < b.runs.size) b.runs[i + 3] else t.length
            val notes = notesOf(p)
            for (n in notes.list.filter { it.at >= ch && it.at + it.length <= ch + end - at && it.length > 0 }.sortedBy { it.at }) {
                val from = at + n.at - ch
                if (from < done) continue
                escape(sb, t.subSequence(done, from))
                done = from + n.length
                sb.append("<a class=\"fn\" tabindex=\"-1\" href=\"").append(NOTE_LINK).append(p).append('/').append(notes.list.indexOf(n)).append("\">")
                escape(sb, t.subSequence(from, done))
                sb.append("</a>")
            }
            if (notes.end in ch until ch + end - at) {
                val upTo = at + notes.end - ch + 1
                if (upTo > done) { escape(sb, t.subSequence(done, upTo)); done = upTo }
                sb.append("<a class=\"fn fe\" tabindex=\"-1\" href=\"").append(NOTE_LINK).append(p).append("/-1\"></a>")
            }
        }
        escape(sb, t.subSequence(done, t.length))
    }

    /**
     * A line of a table of contents: as many dots as fit between the words and the page number.
     * The dots of the PDF stay in it without a size, so the count of characters stays right.
     */
    private fun contents(sb: StringBuilder, b: FlowBlock) {
        val m = if (b.cut > 0) null else CONTENTS.find(b.text)
        val dots = if (b.cut > 0) b.cut - 1 until b.cut else m?.groups?.get(2)?.range
        sb.append("<p class=\"t\" dir=\"auto\"")
        if (b.level >= 0.5f) sb.append(" style=\"padding-inline-start:").append(Math.round(b.level * 7) / 10f).append("em\"")
        source(sb, b)
        sb.append('>')
        if (dots == null) escape(sb, b.text) else {
            val end = if (m == null) b.cut else if (m.groupValues[3].isEmpty()) b.text.length else m.groups[3]!!.range.first
            if (dots.first > 0) { sb.append("<span>"); escape(sb, b.text.subSequence(0, dots.first)); sb.append("</span>") }
            sb.append("<span class=\"d\"><i>"); escape(sb, b.text.subSequence(dots.first, end)); sb.append("</i></span>")
            if (end < b.text.length) { sb.append("<span class=\"n\">"); escape(sb, b.text.subSequence(end, b.text.length)); sb.append("</span>") }
        }
        sb.append("</p>\n")
    }

    /** A listing, line by line. Room is made without spaces, so the count of characters stays right; a line that is too long goes on set in. */
    private fun code(sb: StringBuilder, b: FlowBlock) {
        sb.append("<div class=\"cd\" dir=\"ltr\"")
        source(sb, b)
        sb.append('>')
        for (i in b.rows.indices step 2) {
            var at = b.rows[i]
            val end = if (i + 2 < b.rows.size) b.rows[i + 2] else b.text.length
            sb.append("<code style=\"padding-left:").append(b.rows[i + 1] + 2).append("ch\">")
            for (g in b.gaps.indices step 2) if (b.gaps[g] in at until end) {
                escape(sb, b.text.subSequence(at, b.gaps[g]))
                sb.append("<code style=\"padding-left:").append(b.gaps[g + 1]).append("ch\"></code>")
                at = b.gaps[g]
            }
            escape(sb, b.text.subSequence(at, end))
            sb.append("</code>")
        }
        sb.append("</div>\n")
    }

    private fun source(sb: StringBuilder, b: FlowBlock) {
        sb.append(" data-m=\"")
        for (i in b.runs.indices) { if (i > 0) sb.append(if (i % 3 == 0) ';' else ','); sb.append(b.runs[i]) }
        sb.append('"')
    }

    private fun escape(sb: StringBuilder, s: CharSequence) {
        for (c in s) when (c) { '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;"); else -> sb.append(c) }
    }

    /**
     * A small copy of the picture with a round "enlarge" button on its corner. Drawn as an SVG,
     * whose size is known before the picture itself has been drawn from the PDF.
     */
    private fun picture(sb: StringBuilder, b: FlowBlock, n: Int) {
        val f = b.box
        val bw = max(1f, f[2] - f[0])
        val bh = max(1f, f[3] - f[1])
        val where = b.page.toString() + "/" + f.joinToString("_") { Math.round(it * 10).toString() }
        val link = "<a tabindex=\"-1\" href=\"$PICTURE_LINK$where\">"
        if (b.table) {
            // as wide as there is room for, up to a little over its printed size, with the button under it, clear of the cells
            val iw = Math.round(max(bw * 1.4f, 160f))
            val ih = max(1, Math.round(iw * bh / bw))
            sb.append("<div class=\"ph $TABLE_CLASS\"")
            source(sb, b)
            sb.append(">\u200B").append(link).append("<svg class=\"t\" style=\"width:min(100%,${iw}px);height:auto\" viewBox=\"0 0 $iw $ih\">")
                .append("<image width=\"$iw\" height=\"$ih\" preserveAspectRatio=\"none\" data-h=\"/photo/").append(where).append(".jpg\"/></svg>")
                .append("<svg class=\"b\" width=\"34\" height=\"34\" viewBox=\"0 0 34 34\">")
            enlarge(sb, 17, 17)
            sb.append("</svg></a></div>\n")
            return
        }
        val w = PictureFinder.small(bw, bh)
        val h = max(48f, w * bh / bw)
        val iw = Math.round(w); val ih = Math.round(h)
        // words in the corner where the button goes: it stands under the picture then
        val corner = 38f * bw / iw
        val under = b.under || lines(b.page).any { x -> x.rects.any { it[2] > f[2] - corner && it[0] < f[2] && it[3] > f[3] - corner && it[1] < f[3] } }
        sb.append(if (under) "<div class=\"ph under\"" else "<div class=\"ph\"")
        source(sb, b)
        // a drawing has things in its corners that a rounder edge would cut
        val rx = if (under) 4 else 10
        sb.append(">\u200B").append(link).append("<svg width=\"$iw\" height=\"$ih\" viewBox=\"0 0 $iw $ih\">")
            .append("<clipPath id=\"k$n\"><rect width=\"$iw\" height=\"$ih\" rx=\"$rx\"/></clipPath>")
            .append("<rect width=\"$iw\" height=\"$ih\" rx=\"$rx\" fill=\"currentColor\" fill-opacity=\".05\"/>")
            .append("<image clip-path=\"url(#k$n)\" width=\"$iw\" height=\"$ih\" preserveAspectRatio=\"none\" data-h=\"/photo/").append(where).append(".jpg\"/>")
        if (under) sb.append("</svg><svg class=\"b\" width=\"34\" height=\"34\" viewBox=\"0 0 34 34\">")
        if (under) enlarge(sb, 17, 17) else enlarge(sb, iw - 21, ih - 21)
        sb.append("</svg></a></div>\n")
    }

    private fun enlarge(sb: StringBuilder, x: Int, y: Int) {
        sb.append("<g transform=\"translate($x $y)\"><circle r=\"15\" fill=\"#F9F6F1\" fill-opacity=\".94\" stroke=\"#1E2A22\" stroke-opacity=\".14\"/>")
            .append("<path d=\"M1.5 -5.5H5.5V-1.5M5.5 -5.5L1 -1M-1.5 5.5H-5.5V1.5M-5.5 5.5L-1 1\" fill=\"none\" stroke=\"#1E2A22\" stroke-width=\"1.6\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/></g>")
    }
}

/** Links from the numbers of footnotes in the flowing text: this, then "page/number of the note there". */
const val NOTE_LINK = "folio-note:"

/** The class of tables shown as pictures: they take the colour of the paper. */
const val TABLE_CLASS = "folio-table"

/** Links from pictures in the flowing text: this, then "page/l_t_r_b" in tenths of a point. */
const val PICTURE_LINK = "folio-picture:"

/**
 * Finds the pictures on a drawn page: ink that is not text. The PDF engine says where words are
 * but not where pictures are, so the page is drawn small, the words are taken away, and what is
 * left is gathered into boxes.
 */
object PictureFinder {
    private const val CELL = 4

    /**
     * [px]: the page drawn [w] by [h] pixels, [k] pixels to the point. [words]: the boxes of its
     * lines, in points. Returns boxes in points.
     */
    fun find(px: IntArray, w: Int, h: Int, k: Float, words: List<PdfLine>): List<FloatArray> {
        val bg = background(px, w, h)
        val ink = BooleanArray(w * h)
        for (i in px.indices) ink[i] = differs(px[i], bg)
        if (words.isEmpty()) {
            // no words at all: a full-page picture, or a scanned page
            val b = bounds(ink, w, 0, 0, w, h) ?: return emptyList()
            if ((b[2] - b[0]) * (b[3] - b[1]) < w * h * 0.02f) return emptyList()
            return listOf(floatArrayOf(b[0] / k, b[1] / k, b[2] / k, b[3] / k))
        }
        val drawn = ink.copyOf()
        for (x in words) for (q in x.rects) if (!loose(x, q)) {
            val x1 = min(w, (q[2] * k).toInt() + 3)
            for (y in max(0, (q[1] * k).toInt() - 2) until min(h, (q[3] * k).toInt() + 3)) for (c in max(0, (q[0] * k).toInt() - 2) until x1) ink[y * w + c] = false
        }
        // Diagrams have long lines with words between them too. So the drawings are found first, whole, and
        // each is judged once: what looks like a table inside a larger drawing is a part of that drawing.
        val found = tables(ink, w, h, k, words).filter { !blocks(drawn, w, it, k) }
        val figures = if (found.isEmpty()) emptyList() else drawings(ink, w, h, k, words)
        val tables = found.filter { t -> figures.none { partOf(ink, drawn, w, k, t, it, found) } }
        for (f in tables) for (y in max(0, (f[1] * k).toInt() - 2) until min(h, (f[3] * k).toInt() + 3)) for (c in max(0, (f[0] * k).toInt() - 2) until min(w, (f[2] * k).toInt() + 3)) ink[y * w + c] = false
        val out = drawings(ink, w, h, k, words)
        val shapes = shapes(ink, w, h, k)
        val whole = stacked(merge(out, 0f), words)
        for (f in whole) flank(f, words, drawn, w, h, k)
        for (f in whole) for (left in listOf(true, false)) for (x in beside(f, words, left)) {
            f[0] = max(0f, min(f[0], x.l - 1)); f[1] = max(0f, min(f[1], x.t - 1)); f[2] = min(w / k, max(f[2], x.r + 1)); f[3] = min(h / k, max(f[3], x.b + 1))
        }
        // the labels of the columns of a diagram, right over it in one line
        for (f in whole) for (x in words) {
            if (label(x) && x.b <= f[1] + 2 && f[1] - x.b < (x.b - x.t) * 1.2f && x.l > f[0] - 12 && x.r < f[2] + 12 && !PdfFlow.CAPTION.matches(x.text)) {
                f[0] = max(0f, min(f[0], x.l - 1)); f[1] = max(0f, x.t - 1); f[2] = min(w / k, max(f[2], x.r + 1))
            }
        }
        for (f in whole) for (x in above(f, words)) {
            f[0] = max(0f, min(f[0], x.l - 1)); f[2] = min(w / k, max(f[2], x.r + 1)); f[3] = min(h / k, max(f[3], x.b + 1))
        }
        // an edge that a name or a label has moved cuts through no shape
        for (f in whole) for (b in shapes) {
            if (area(common(b, f)) > 0f && maxOf(f[0] - b[0], f[1] - b[1], b[2] - f[2], b[3] - f[3]) < 40) join(f, b)
        }
        // whatever the edges took in, no part of the page shows twice
        val figs = merge(whole, 0f)
        return figs.map { if (busyCorner(drawn, w, k, it)) it + 0f else it } + tables.filter { t -> figs.none { area(common(t, it)) > area(t) * 0.5f } }
    }

    /** How wide a picture of [bw] by [bh] points is in the text. */
    fun small(bw: Float, bh: Float): Float {
        var w = min(if (bw > bh * 1.8f) 260f else 200f, bw * 1.34f)
        if (w * bh / bw > 250f) w = 250f * bw / bh
        return max(w, 72f)
    }

    fun isTable(f: FloatArray) = f.size > 4 && f[4] == 1f

    /** Whether the corner of [f] where the button goes holds a part of a drawing: lines or letters on paper, not just paper or a photo. */
    private fun busyCorner(drawn: BooleanArray, w: Int, k: Float, f: FloatArray): Boolean {
        val bw = f[2] - f[0]
        val side = 38f * bw / small(bw, f[3] - f[1])
        var on = 0
        var all = 0
        for (y in (max(f[1], f[3] - side) * k).toInt() until (f[3] * k).toInt()) for (x in (max(f[0], f[2] - side) * k).toInt() until (f[2] * k).toInt()) {
            all++
            if (drawn[y * w + x]) on++
        }
        return on > all * 0.02f && on < all * 0.9f
    }

    /** The drawings in [ink], whole, with the words on their edges; boxes in points. Text in a frame or on a tint is none. */
    private fun drawings(ink: BooleanArray, w: Int, h: Int, k: Float, words: List<PdfLine>): List<FloatArray> {
        // connected pieces of a coarse grid, then pieces close together count as one
        val gw = (w + CELL - 1) / CELL
        val gh = (h + CELL - 1) / CELL
        val grid = BooleanArray(gw * gh)
        for (y in 0 until h) for (x in 0 until w) if (ink[y * w + x]) grid[y / CELL * gw + x / CELL] = true
        var boxes = pieces(grid, gw, gh)
        // the labels in a diagram hold its parts together
        val labels = words.filter { it.text.length <= 25 && !PdfFlow.CAPTION.matches(it.text) }
            .map { floatArrayOf(it.l * k, it.t * k, it.r * k, it.b * k) }
            .filter { x -> boxes.any { it[0] - 4 * k < x[2] && it[2] + 4 * k > x[0] && it[1] - 4 * k < x[3] && it[3] + 4 * k > x[1] } }
        boxes = boxes + labels
        val reach = 10 * k
        while (true) {
            val n = boxes.size
            boxes = merge(boxes, reach)
            if (boxes.size == n) break
        }
        val out = ArrayList<FloatArray>()
        for (g in boxes) {
            val b = bounds(ink, w, max(0, g[0].toInt()), max(0, g[1].toInt()), min(w, g[2].toInt()), min(h, g[3].toInt())) ?: continue
            val f = floatArrayOf(b[0] / k, b[1] / k, b[2] / k, b[3] / k)
            val fw = f[2] - f[0]
            val fh = f[3] - f[1]
            if (fw < 36 || fh < 36 || fw * fh * k * k < w * h * 0.01f) continue
            // a tinted box or a frame with writing in it is text, not a picture
            var covered = 0f
            var letters = 0
            for (x in words) {
                var o = 0f
                for (q in x.rects) if (!loose(x, q)) o += max(0f, min(f[2], q[2]) - max(f[0], q[0])) * max(0f, min(f[3], q[3]) - max(f[1], q[1]))
                if (o <= 0f) continue
                letters += x.text.length
                // short words are the labels of a chart or the cells of a ruled table
                if (x.text.length >= 12 && x.r - x.l > fw * 0.5f) covered += o
            }
            if (covered > fw * fh * 0.14f || letters > 900 || letters > 250 && fw * fh * k * k > w * h * 0.5f) continue
            // letters on the edge of a chart belong to it
            val edge = f.copyOf()
            for (x in words) {
                if (!label(x) && (x.text.length > 25 || x.r - x.l > fw * 0.6f)) continue
                if (x.r > f[0] - 4 && x.l < f[2] + 4 && x.b > f[1] - 4 && x.t < f[3] + 4) {
                    edge[0] = min(edge[0], x.l); edge[1] = min(edge[1], x.t); edge[2] = max(edge[2], x.r); edge[3] = max(edge[3], x.b)
                }
            }
            out += floatArrayOf(max(0f, edge[0] - 1), max(0f, edge[1] - 1), min(w / k, edge[2] + 1), min(h / k, edge[3] + 1))
        }
        return out
    }

    /** Whether box [q] is far larger than its words: turned writing the engine joined with words elsewhere, say. It says nothing about where they are. */
    private fun loose(x: PdfLine, q: FloatArray): Boolean {
        val n = x.text.length / x.rects.size.coerceAtLeast(1) + 1
        return area(q) > 400f * n && q[2] - q[0] < (q[3] - q[1]) * n * 0.2f
    }

    /** The connected shapes in [ink], boxes in points. */
    private fun shapes(ink: BooleanArray, w: Int, h: Int, k: Float): List<FloatArray> {
        val gw = (w + CELL - 1) / CELL
        val gh = (h + CELL - 1) / CELL
        val grid = BooleanArray(gw * gh)
        for (y in 0 until h) for (x in 0 until w) if (ink[y * w + x]) grid[y / CELL * gw + x / CELL] = true
        return pieces(grid, gw, gh).mapNotNull { g -> bounds(ink, w, g[0].toInt(), g[1].toInt(), min(w, g[2].toInt()), min(h, g[3].toInt()))?.let { b -> FloatArray(4) { b[it] / k } } }
    }

    private fun join(f: FloatArray, b: FloatArray) {
        f[0] = min(f[0], b[0]); f[1] = min(f[1], b[1]); f[2] = max(f[2], b[2]); f[3] = max(f[3], b[3])
    }

    /** Takes the tall narrow shapes right beside figure [f] into it, such as an arrow along its side. */
    private fun flank(f: FloatArray, words: List<PdfLine>, drawn: BooleanArray, w: Int, h: Int, k: Float) {
        val high = f[3] - f[1]
        for (b in shapes(drawn, w, h, k)) {
            val gap = max(f[0] - b[2], b[0] - f[2])
            if (b[2] - b[0] !in 5f..60f || b[3] - b[1] < high * 0.5f || gap !in 0f..28f || min(b[3], f[3]) - max(b[1], f[1]) < (b[3] - b[1]) * 0.8f) continue
            // a narrow column of text is tall too
            if (words.sumOf { x -> x.rects.sumOf { if (loose(x, it)) 0.0 else area(common(it, b)).toDouble() } } < area(b) * 0.35f) join(f, b)
        }
    }

    private fun area(f: FloatArray) = max(0f, f[2] - f[0]) * max(0f, f[3] - f[1])

    private fun common(a: FloatArray, b: FloatArray) = floatArrayOf(max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3]))

    /**
     * Whether [t], which looks like a table, is a part of the drawing [f]: the drawing goes on past
     * it, and has slanting lines inside [t] or shapes outside. [all]: everything that looks like a table.
     */
    private fun partOf(ink: BooleanArray, drawn: BooleanArray, w: Int, k: Float, t: FloatArray, f: FloatArray, all: List<FloatArray>): Boolean {
        if (area(common(t, f)) < area(t) * 0.7f) return false
        val past = maxOf(t[0] - f[0], t[1] - f[1], f[2] - t[2], f[3] - t[3])
        if (past > 5 && slanting(ink, drawn, w, t, k)) return true
        val own = all.filter { area(common(it, f)) > area(it) * 0.5f }
        val rest = area(f) - own.sumOf { area(common(it, f)).toDouble() }.toFloat()
        if (rest < area(f) * 0.1f) return false
        var n = 0
        for (y in (f[1] * k).toInt() until (f[3] * k).toInt()) for (x in (f[0] * k).toInt() until (f[2] * k).toInt()) {
            if (ink[y * w + x] && own.none { x >= it[0] * k - 2 && x <= it[2] * k + 2 && y >= it[1] * k - 2 && y <= it[3] * k + 2 }) n++
        }
        return n > rest * k * k * 0.08f
    }

    /**
     * Whether shapes in [t] change from top to bottom, as slanting lines and round ones do. In a table
     * each column looks the same all the way down from one line across to the next.
     */
    private fun slanting(ink: BooleanArray, drawn: BooleanArray, w: Int, t: FloatArray, k: Float): Boolean {
        val x0 = (t[0] * k).toInt() + 3; val x1 = (t[2] * k).toInt() - 3
        var sum = 0
        var mixed = 0
        var y = (t[1] * k).toInt()
        val end = (t[3] * k).toInt()
        fun line(y: Int) = (x0 until x1).count { drawn[y * w + it] } > (x1 - x0) * 0.9f
        while (y < end) {
            while (y < end && line(y)) y++
            val a = y
            while (y < end && !line(y)) y++
            if (y - a < 10) continue
            for (x in x0 until x1) {
                var on = 0
                var off = 0
                // where ink was taken away with a word there is nothing to tell
                for (r in a + 2 until y - 2) if (ink[r * w + x]) on++ else if (!drawn[r * w + x]) off++
                sum++
                if (on > (on + off) * 0.15f && off > (on + off) * 0.15f) mixed++
            }
        }
        return mixed > sum * 0.08f
    }

    /** Whether [t] is made of filled blocks with empty paper between the rows: the blocks of a diagram, not the shaded rows of a table. */
    private fun blocks(drawn: BooleanArray, w: Int, t: FloatArray, k: Float): Boolean {
        val x0 = (t[0] * k).toInt() + 4; val x1 = (t[2] * k).toInt() - 4
        if (x1 <= x0) return false
        val full = IntArray((t[3] * k).toInt() - (t[1] * k).toInt() + 1) { r -> (x0 until x1).count { drawn[((t[1] * k).toInt() + r) * w + it] } }
        // the bands from top to bottom: filled, empty (0) or neither (-1), each with its height
        val bands = ArrayList<IntArray>()
        for (n in full) {
            val kind = if (n > (x1 - x0) * 0.6f) 1 else if (n <= (x1 - x0) * 0.02f) 0 else -1
            if (bands.lastOrNull()?.get(0) == kind) bands.last()[1]++ else bands += intArrayOf(kind, 1)
        }
        // the soft edge of a block, and the writing in it, are no bands of their own
        bands.removeAll { it[0] == -1 && it[1] <= 3 }
        val solid = bands.indices.filter { bands[it][0] == 1 && bands[it][1] >= 8 * k }
        val between = solid.zipWithNext().filter { (a, b) -> b - a > 1 }
        val empty = between.count { (a, b) -> b - a == 2 && bands[a + 1][0] == 0 && bands[a + 1][1] >= 4 * k }
        return empty > 0 && empty * 2 >= between.size
    }

    /**
     * Ruled tables: lines across of the same length under each other, with lines down between them
     * or words that stand in cells. Boxes with a fifth number, 1, to tell them from pictures.
     */
    private fun tables(ink: BooleanArray, w: Int, h: Int, k: Float, words: List<PdfLine>): List<FloatArray> {
        // [left, right, y] of each line across
        val rules = ArrayList<IntArray>()
        for (y in 0 until h) {
            var x = 0
            while (x < w) {
                if (!ink[y * w + x]) { x++; continue }
                val a = x
                var end = x
                var n = 0
                while (x < w && x - end <= 2) { if (ink[y * w + x]) { end = x; n++ }; x++ }
                // a line of small print has gaps, a rule has none to speak of
                if (end - a > w * 0.2f && n > (end - a) * 0.93f) {
                    val q = rules.lastOrNull { y - it[2] <= 3 && abs(it[0] - a) < 8 && abs(it[1] - end) < 8 }
                    if (q != null) { q[0] = min(q[0], a); q[1] = max(q[1], end); q[2] = y } else rules += intArrayOf(a, end, y)
                }
            }
        }
        fun cells(x0: Int, x1: Int, y0: Int, y1: Int): Boolean {
            val high = y1 - y0 - 3
            if (high < 4) return false
            for (x in x0 + 8 until x1 - 8) {
                var n = 0
                for (y in y0 + 2 until y1 - 1) if (ink[y * w + x] || ink[y * w + x + 1]) n++
                if (n >= high * 0.8f) return true
            }
            val within = words.filter { (it.t + it.b) / 2 * k > y0 && (it.t + it.b) / 2 * k < y1 && it.r * k > x0 && it.l * k < x1 }
            if (within.isEmpty()) return false
            val split = within.count { a -> a.gap > (a.b - a.t) * 1.6f || within.any { b -> b !== a && min(a.b, b.b) - max(a.t, b.t) > (a.b - a.t) * 0.5f && (b.l > a.r + 6 || b.r < a.l - 6) } }
            return split * 2 > within.size
        }
        val out = ArrayList<FloatArray>()
        val used = HashSet<IntArray>()
        for (r in rules) {
            if (r in used) continue
            val alike = rules.filter { it !in used && abs(it[0] - r[0]) < 8 && abs(it[1] - r[1]) < 8 }
            var from = 0
            while (from < alike.size - 1) {
                var to = from
                while (to < alike.size - 1 && cells(alike[to][0], alike[to][1], alike[to][2], alike[to + 1][2])) to++
                val a = alike[from]
                val z = alike[to]
                // lines in a photo or a chart have few words between them
                val filled = (from until to).count { n -> words.any { x -> val y = (x.t + x.b) / 2 * k; y > alike[n][2] && y < alike[n + 1][2] && x.r * k > a[0] && x.l * k < a[1] } }
                if (to - from >= 2 && filled >= 2 && filled * 2 >= to - from && !reaches(ink, w, a[0], a[1], a[2], z[2])) {
                    val f = floatArrayOf(max(0f, (a[0] - 3) / k), max(0f, (a[2] - 4) / k), min(w.toFloat(), a[1] + 4f) / k, min(h.toFloat(), z[2] + 4f) / k, 1f)
                    // rules that reach only part of the way across belong to the table around them
                    for (o in out.filter { it[0] < f[2] && it[2] > f[0] && it[1] < f[3] - 8 && it[3] > f[1] + 8 }) {
                        out.remove(o)
                        f[0] = min(f[0], o[0]); f[1] = min(f[1], o[1]); f[2] = max(f[2], o[2]); f[3] = max(f[3], o[3])
                    }
                    out += f
                }
                from = max(to, from + 1)
            }
            used += alike
        }
        return out
    }

    /**
     * Whether the ink between lines [y0] and [y1] goes on past [x0] or [x1]: a table ends at its
     * edges, but the large coloured shapes of a diagram, which look like lines too, may not.
     */
    private fun reaches(ink: BooleanArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int): Boolean {
        fun past(from: Int, to: Int) = from >= 0 && to < w && (y0..y1).count { y -> (from..to).all { ink[y * w + it] } } > (y1 - y0) * 0.1f
        return past(x0 - 7, x0 + 1) || past(x1 - 1, x1 + 7)
    }

    /**
     * The words that stand beside figure [f] and name its rows: a few short lines, each on its own.
     * A column of text beside a picture has long lines, or many close together.
     */
    private fun beside(f: FloatArray, words: List<PdfLine>, left: Boolean): List<PdfLine> {
        val near = words.filter { x ->
            min(x.b, f[3]) - max(x.t, f[1]) > (x.b - x.t) * 0.5f && if (left) x.r <= f[0] + 2 && x.r > f[0] - 30 else x.l >= f[2] - 2 && x.l < f[2] + 30
        }.sortedBy { it.t }
        if (near.isEmpty() || near.any { it.text.length > 25 || it.r - it.l > (f[2] - f[0]) * 0.4f || PdfFlow.CAPTION.matches(it.text) }) return emptyList()
        var run = 1
        for ((a, b) in near.zipWithNext()) {
            run = if (b.t - a.b < (a.b - a.t) * 0.9f) run + 1 else 1
            if (run > 3) return emptyList()
        }
        return near
    }

    /** Several labels the PDF engine gives as one line, wide gaps between them. */
    private fun label(x: PdfLine) = x.text.length <= 60 && x.gap > (x.b - x.t) * 1.5f

    /** The short lines between figure [f] and the caption under it, "(a)" and "(b)" say, are part of the figure. */
    private fun above(f: FloatArray, words: List<PdfLine>): List<PdfLine> {
        val under = words.filter { it.r > f[0] && it.l < f[2] && (it.t + it.b) / 2 > f[3] }
        val caption = under.filter { PdfFlow.CAPTION.matches(it.text) }.minByOrNull { it.t } ?: return emptyList()
        val between = under.filter { it.b < caption.t + 2 }
        if (caption.t - f[3] > 70 || between.any { !label(it) && (it.text.length > 25 || it.r - it.l > (f[2] - f[0]) * 0.6f) }) return emptyList()
        return between
    }

    /** Rows of labelled shapes above each other are one diagram, unless words of the text come between. */
    private fun stacked(all: List<FloatArray>, words: List<PdfLine>): List<FloatArray> {
        val out = ArrayList(all.sortedBy { it[1] })
        fun within(f: FloatArray) = words.filter { x -> x.r > f[0] && x.l < f[2] && (x.t + x.b) / 2 > f[1] && (x.t + x.b) / 2 < f[3] }
        var i = 0
        while (i < out.size - 1) {
            val a = out[i]
            val k = (i + 1 until out.size).firstOrNull { n ->
                val b = out[n]
                val f = floatArrayOf(min(a[0], b[0]), min(a[1], b[1]), max(a[2], b[2]), max(a[3], b[3]))
                b[1] - a[3] < 32 && min(a[2], b[2]) - max(a[0], b[0]) > min(a[2] - a[0], b[2] - b[0]) * 0.6f &&
                    within(a).isNotEmpty() && within(b).isNotEmpty() && within(f).none { it.text.length > 40 || PdfFlow.CAPTION.matches(it.text) }
            }
            if (k == null) { i++; continue }
            val b = out.removeAt(k)
            a[0] = min(a[0], b[0]); a[1] = min(a[1], b[1]); a[2] = max(a[2], b[2]); a[3] = max(a[3], b[3])
        }
        return out
    }

    private fun differs(c: Int, bg: Int): Boolean {
        val r = (c shr 16 and 255) - (bg shr 16 and 255)
        val g = (c shr 8 and 255) - (bg shr 8 and 255)
        val b = (c and 255) - (bg and 255)
        return abs(r) + abs(g) + abs(b) > 42
    }

    /** The paper: the colour most of the page's edge has. */
    private fun background(px: IntArray, w: Int, h: Int): Int {
        val n = HashMap<Int, Int>()
        fun add(c: Int) { val q = c and 0xF8F8F8; n[q] = (n[q] ?: 0) + 1 }
        for (x in 0 until w step 3) { add(px[w + x]); add(px[(h - 2) * w + x]) }
        for (y in 0 until h step 3) { add(px[y * w + 1]); add(px[y * w + w - 2]) }
        val top = n.maxByOrNull { it.value } ?: return 0xFFFFFF
        // a picture bleeding off the page fills its edge with many colours: assume white paper then
        return if (top.value * 3 >= n.values.sum()) top.key or 0x040404 else 0xFFFFFF
    }

    private fun bounds(ink: BooleanArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): IntArray? {
        var l = x1; var t = y1; var r = -1; var b = -1
        for (y in y0 until y1) for (x in x0 until x1) if (ink[y * w + x]) {
            if (x < l) l = x
            if (x > r) r = x
            if (y < t) t = y
            b = y
        }
        return if (r < 0) null else intArrayOf(l, t, r + 1, b + 1)
    }

    private fun pieces(grid: BooleanArray, w: Int, h: Int): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        val stack = IntArray(w * h)
        for (i in grid.indices) {
            if (!grid[i]) continue
            var n = 0
            stack[n++] = i
            grid[i] = false
            var l = w; var t = h; var r = 0; var b = 0
            while (n > 0) {
                val c = stack[--n]
                val x = c % w; val y = c / w
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx; val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val j = ny * w + nx
                    if (grid[j]) { grid[j] = false; stack[n++] = j }
                }
            }
            out += floatArrayOf(l * CELL.toFloat(), t * CELL.toFloat(), (r + 1f) * CELL, (b + 1f) * CELL)
        }
        return out
    }

    private fun merge(boxes: List<FloatArray>, reach: Float): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        for (b in boxes.sortedBy { it[1] }) {
            val o = out.firstOrNull { it[0] - reach < b[2] && it[2] + reach > b[0] && it[1] - reach < b[3] && it[3] + reach > b[1] }
            if (o == null) out += b.copyOf()
            else { o[0] = min(o[0], b[0]); o[1] = min(o[1], b[1]); o[2] = max(o[2], b[2]); o[3] = max(o[3], b[3]) }
        }
        return out
    }
}
