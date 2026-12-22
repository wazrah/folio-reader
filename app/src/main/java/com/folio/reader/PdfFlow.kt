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
    /** [words]: the page's lines. */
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

/** A paragraph, heading, table row, line of a table of contents, caption or picture of the flowing text. */
class FlowBlock(val kind: Kind, val page: Int) {
    enum class Kind { TEXT, HEAD, ROW, CONTENTS, CAPTION, PICTURE }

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
    /** A line of a table of contents: how far it is set in, in letter heights. */
    var level = 0f

    fun add(s: String, page: Int, ch: Int) {
        if (s.isEmpty()) return
        runs += text.length; runs += page; runs += ch
        text.append(s)
    }

    fun copyOf(k: Kind = kind): FlowBlock = FlowBlock(k, page).also {
        it.text.append(text); it.runs += runs; it.box = box; it.size = size
        it.fresh = fresh; it.indents = indents; it.room = room; it.level = level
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
        private const val HYPHENS = "-\u00AD\u2010"
        private const val TALL = "bdfhklt()[]{}|/\\\"'\u201C\u201D\u2018\u2019!?&%$#@"
        private const val ALEFS = "\u0627\u0623\u0625\u0622\u0671\u0644\u0643\u06A9\u0637\u0638"
        private const val HAMZA_TOP = "\u0623\u0622"
        private const val MARKS_ABOVE = "\u064B\u064C\u064E\u064F\u0651\u0652"
        private const val TAILS = "\u062C\u062D\u062E\u0686\u0639\u063A\u064A\u06CC\u0649\u0626\u0646\u0642\u0644\u0635\u0636\u0633\u0634\u0645\u0625"
        private const val SHORT_TAILS = "\u0648\u0624\u0631\u0632\u0698\u060C\u061B"
        private const val DEEP = "gjpqy,;()[]{}|Q"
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

    private fun lines(p: Int) = lineCache.getOrPut(p) { pages.lines(p) }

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
        val b = here.firstOrNull { it.kind != FlowBlock.Kind.PICTURE && it.kind != FlowBlock.Kind.CAPTION } ?: return false
        if (b.kind != FlowBlock.Kind.TEXT || BULLET.matches(b.text)) return false
        val a = unfinished(before, b) ?: return false
        val ended = SENTENCE_END.containsMatchIn(a.text)
        if (!ended && b.text.first().isLowerCase()) return true
        if (b.fresh || short(a.room, b.text)) return false
        return !ended || b.indents
    }

    /** The paragraph of [before] that [b], the first of the next page, could go on with: the last one, footnotes aside. */
    private fun unfinished(before: List<FlowBlock>, b: FlowBlock): FlowBlock? {
        val last = before.lastOrNull { it.kind != FlowBlock.Kind.PICTURE && it.kind != FlowBlock.Kind.CAPTION } ?: return null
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
        val all = lines(p)
        val pictures = if (withPictures) pages.pictures(p, all) else emptyList()
        val look = look(p)
        val kept = rightFirst(body(p).filter { x -> pictures.none { inside(x, it) } }, look.size)
        var rows = ArrayList<Row>()
        for (x in kept) {
            val rtl = TextDir.first(x.text) == true
            val m = measure(x, look.tight)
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
        val out = paragraphs(p, rows, w, Look(size, look.tight))
        // notes whose number wasn't found in the text open from the end of the page's last paragraph
        if (notes.list.any { it.at < 0 }) out.lastOrNull { it.kind == FlowBlock.Kind.TEXT }?.let { notes.end = last(it) }
        if (pictures.isNotEmpty()) place(out, pictures, p, h, look, all.isEmpty())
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

    private fun inside(x: PdfLine, f: FloatArray): Boolean {
        val cx = (x.l + x.r) / 2; val cy = (x.t + x.b) / 2
        return cx > f[0] && cx < f[2] && cy > f[1] && cy < f[3]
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
            b != null && b[3] <= base - max(1f, look.size * 0.13f) && b[3] - b[1] < look.size * 0.68f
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

    /** The lines of [p] without running headers, footers and page numbers. */
    private fun body(p: Int): List<PdfLine> {
        val h = pages.height(p)
        fun edge(x: PdfLine, h: Float) = if (x.b < h * 0.12f) 1 else if (x.t > h * 0.88f) 2 else 0
        val here = lines(p)
        if (here.none { edge(it, h) != 0 }) return here
        val seen = HashMap<String, Int>()
        for (q in max(0, p - AROUND)..min(pages.count - 1, p + AROUND)) {
            if (q == p) continue
            val hq = pages.height(q)
            lines(q).mapNotNull { x -> edge(x, hq).takeIf { it != 0 }?.let { it.toString() + plainKey(x.text) } }
                .toSet().forEach { seen[it] = (seen[it] ?: 0) + 1 }
        }
        return here.filter { x ->
            val e = edge(x, h)
            // the last lines of a table of contents, and their page numbers
            val listed = dotted(x.text) || CONTENTS.matches(x.text) || here.any { it !== x && it.b > x.t - 1 && it.t < x.b + 1 && dotted(it.text) }
            e == 0 || listed || !(PAGE_NUMBER.matches(x.text) || (seen[e.toString() + plainKey(x.text)] ?: 0) >= 2)
        }
    }

    private fun plainKey(s: String) = DIGITS.replace(s, "#").filter { !it.isWhitespace() }.lowercase()

    // ---- letter size: boxes hug the ink, so "aces" is less tall than "Apply" in the same type ----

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

    private fun paragraphs(p: Int, rows: List<Row>, w: Float, look: Look): ArrayList<FlowBlock> {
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
        fun head(x: Row) = x.size > body * 1.18f && x.text.any { it.isLetter() } &&
            // the end of a sentence that only looks larger: boxes in whole points are that rough
            !(x.text.first().isLowerCase() && (x.text.length > 40 || SENTENCE_END.containsMatchIn(x.text))) ||
            x.size > body * 1.06f && FIRST_HEAD.matches(x.text)

        val many = rows.count { contents(it.text, false) } >= 3
        val listed = rows.filter { contents(it.text, many) }
        val edge = listed.minOfOrNull { it.s } ?: 0f

        var prev: Row? = null
        var open: FlowBlock? = null // the paragraph the last line went into
        for (x in rows) {
            val q = prev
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
            var join = false
            var tightJoin = false
            var into: FlowBlock? = null
            if (q != null && !row && q.line.gap <= q.size * 2.5f && !BULLET.matches(x.text)) {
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
                if (first.isLowerCase() || last != '-') t.setLength(t.length - 1)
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

    /** Puts [pictures] after the paragraph they are printed next to, each with its caption under it. */
    private fun place(out: ArrayList<FlowBlock>, pictures: List<FloatArray>, p: Int, h: Float, look: Look, noText: Boolean) {
        for (f in pictures.sortedBy { it[1] }) {
            val pic = FlowBlock(FlowBlock.Kind.PICTURE, p)
            pic.box = f
            pic.runs += 0; pic.runs += p; pic.runs += 0
            fun across(b: FlowBlock) = b.box[0] < f[2] && b.box[2] > f[0]
            // the last paragraph that begins above it, in its own column
            var at = out.indexOfLast { it.kind != FlowBlock.Kind.CAPTION && across(it) && it.box[1] < f[1] + 2 } + 1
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
                pic.runs[2] = c.runs[2]
                out.add(at, c.copyOf(FlowBlock.Kind.CAPTION))
            } else {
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
        for (b in list) {
            when (b.kind) {
                FlowBlock.Kind.PICTURE -> picture(sb, b, n++)
                FlowBlock.Kind.CONTENTS -> contents(sb, b)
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
        ".ph{text-align:center;margin:.9em 0 .5em;break-inside:avoid;break-after:avoid;line-height:1 !important}.ph svg{display:inline-block;vertical-align:bottom}" +
        ".t{display:flex;align-items:flex-end;margin:0 0 .3em;break-inside:avoid}.t span{min-width:0}.t .n{flex:none;padding-inline-start:.4em}" +
        ".t .d{flex:1 1 1.6em;min-width:1.6em;position:relative;overflow:hidden;margin-inline-start:.4em}.t i{font-size:0}" +
        ".t .d::after{content:\"${".".repeat(300)}\";position:absolute;bottom:0;inset-inline-end:0;white-space:nowrap;letter-spacing:.14em;opacity:.55}" +
        // the number stays, unseen, so the count of characters does too; the button is drawn over it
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
        val m = CONTENTS.find(b.text)
        val dots = m?.groups?.get(2)?.range
        sb.append("<p class=\"t\" dir=\"auto\"")
        if (b.level >= 0.5f) sb.append(" style=\"padding-inline-start:").append(Math.round(b.level * 7) / 10f).append("em\"")
        source(sb, b)
        sb.append('>')
        if (dots == null) escape(sb, b.text) else {
            val end = if (m.groupValues[3].isEmpty()) b.text.length else m.groups[3]!!.range.first
            if (dots.first > 0) { sb.append("<span>"); escape(sb, b.text.subSequence(0, dots.first)); sb.append("</span>") }
            sb.append("<span class=\"d\"><i>"); escape(sb, b.text.subSequence(dots.first, end)); sb.append("</i></span>")
            if (end < b.text.length) { sb.append("<span class=\"n\">"); escape(sb, b.text.subSequence(end, b.text.length)); sb.append("</span>") }
        }
        sb.append("</p>\n")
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
        var w = min(if (bw > bh * 1.8f) 260f else 200f, bw * 1.34f)
        if (w * bh / bw > 250f) w = 250f * bw / bh
        w = max(w, 72f)
        val h = max(48f, w * bh / bw)
        val iw = Math.round(w); val ih = Math.round(h)
        val where = b.page.toString() + "/" + f.joinToString("_") { Math.round(it * 10).toString() }
        sb.append("<div class=\"ph\"")
        source(sb, b)
        sb.append(">\u200B<a tabindex=\"-1\" href=\"").append(PICTURE_LINK).append(where).append("\"><svg width=\"$iw\" height=\"$ih\" viewBox=\"0 0 $iw $ih\">")
            .append("<clipPath id=\"k$n\"><rect width=\"$iw\" height=\"$ih\" rx=\"10\"/></clipPath>")
            .append("<image clip-path=\"url(#k$n)\" width=\"$iw\" height=\"$ih\" preserveAspectRatio=\"none\" href=\"/photo/").append(where).append(".jpg\"/>")
            .append("<g transform=\"translate(${iw - 21} ${ih - 21})\"><circle r=\"15\" fill=\"#F9F6F1\" fill-opacity=\".94\" stroke=\"#1E2A22\" stroke-opacity=\".14\"/>")
            .append("<path d=\"M1.5 -5.5H5.5V-1.5M5.5 -5.5L1 -1M-1.5 5.5H-5.5V1.5M-5.5 5.5L-1 1\" fill=\"none\" stroke=\"#1E2A22\" stroke-width=\"1.6\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/></g></svg></a></div>\n")
    }
}

/** Links from the numbers of footnotes in the flowing text: this, then "page/number of the note there". */
const val NOTE_LINK = "folio-note:"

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
        for (x in words) for (q in x.rects) {
            val x1 = min(w, (q[2] * k).toInt() + 3)
            for (y in max(0, (q[1] * k).toInt() - 2) until min(h, (q[3] * k).toInt() + 3)) for (c in max(0, (q[0] * k).toInt() - 2) until x1) ink[y * w + c] = false
        }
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
                for (q in x.rects) o += max(0f, min(f[2], q[2]) - max(f[0], q[0])) * max(0f, min(f[3], q[3]) - max(f[1], q[1]))
                if (o <= 0f) continue
                letters += x.text.length
                // short words are the labels of a chart or the cells of a ruled table
                if (x.text.length >= 12 && x.r - x.l > fw * 0.5f) covered += o
            }
            if (covered > fw * fh * 0.14f || letters > 900 || letters > 250 && fw * fh * k * k > w * h * 0.5f) continue
            // letters on the edge of a chart belong to it
            val edge = f.copyOf()
            for (x in words) {
                if (x.text.length > 25 || x.r - x.l > fw * 0.6f) continue
                if (x.r > f[0] - 4 && x.l < f[2] + 4 && x.b > f[1] - 4 && x.t < f[3] + 4) {
                    edge[0] = min(edge[0], x.l); edge[1] = min(edge[1], x.t); edge[2] = max(edge[2], x.r); edge[3] = max(edge[3], x.b)
                }
            }
            out += floatArrayOf(max(0f, edge[0] - 1), max(0f, edge[1] - 1), min(w / k, edge[2] + 1), min(h / k, edge[3] + 1))
        }
        return merge(out, 0f)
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
