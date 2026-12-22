package com.folio.reader

import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * One place the words were found. [at]: the PDF page, or the EPUB chapter. [nth]: which of the
 * [of] matches on that page / in that chapter. [pos]: how far into the page or chapter's text it
 * is (0..1). [before] / [match] / [after]: the passage to show in the results. [rects]: PDF only,
 * the boxes it covers as l,t,r,b quadruples normalized to the whole page (may be empty), and
 * [start] until [end], its characters on the page.
 */
class Hit(
    val at: Int,
    val nth: Int,
    val of: Int,
    val pos: Float,
    val before: String,
    val match: String,
    val after: String,
    val rects: FloatArray? = null,
    val start: Int = -1,
    val end: Int = -1,
)

/**
 * Matching text the way a reader expects: capitals, accents and Arabic vowel marks don't count,
 * nor do the shapes an Arabic letter takes in old PDFs, alef with or without hamza, final yaa /
 * alef maqsura or taa marbuta / haa; curly and straight quotes are the same, and any run of spaces
 * or line breaks is one space.
 *
 * The same folding is done in JavaScript inside the EPUB page (EpubView), so that "the 3rd match
 * in this chapter" means the same match on both sides. Change one, change the other.
 */
object Find {
    /** [text] folded for matching; [map] gives, for each of its chars, where it came from in the original. */
    class Folded(val text: String, val map: IntArray)

    /** A match: [start] until [end] (exclusive) in the original text, and [at] where it begins in the folded text. */
    class Spot(val start: Int, val end: Int, val at: Int)

    private val cache = arrayOfNulls<String>(0x10000)

    /** What to look for: the typed words folded, without spaces at either end. */
    fun key(typed: String): String = fold(typed).text.trim()

    fun fold(s: CharSequence): Folded {
        val out = StringBuilder(s.length)
        var map = IntArray(s.length + 16)
        var space = true // spaces at the very start are dropped
        var i = 0
        while (i < s.length) {
            val cp = Character.codePointAt(s, i)
            val piece: CharSequence = when {
                cp in 'A'.code..'Z'.code -> (cp + 32).toChar().toString()
                cp < 0x80 -> cp.toChar().toString()
                else -> piece(cp)
            }
            for (ch in piece) {
                val c = if (isSpace(ch)) {
                    if (space) continue
                    space = true
                    ' '
                } else {
                    space = false
                    ch
                }
                if (out.length == map.size) map = map.copyOf(map.size * 2)
                map[out.length] = i
                out.append(c)
            }
            i += Character.charCount(cp)
        }
        return Folded(out.toString(), map.copyOf(out.length))
    }

    /** Where [key] is in [f] (not overlapping), at most [max] of them. */
    fun spots(f: Folded, original: CharSequence, key: String, max: Int): List<Spot> {
        if (key.isEmpty() || max <= 0) return emptyList()
        val out = ArrayList<Spot>()
        var from = 0
        while (out.size < max) {
            val k = f.text.indexOf(key, from)
            if (k < 0) break
            val last = f.map[k + key.length - 1]
            var end = last + Character.charCount(Character.codePointAt(original, last))
            // take the vowel marks (and the like) on the last letter too, so they aren't cut off
            while (end < original.length && ignorable(original[end])) end++
            out += Spot(f.map[k], end, k)
            from = k + key.length
        }
        return out
    }

    /** The passage around [s] for the results list: a little before it, the match, a little more after. */
    fun passage(text: String, s: Spot): Array<String> {
        var from = max(0, s.start - 60)
        if (from > 0) {
            // start on a whole word
            val sp = indexOfSpace(text, from, s.start)
            if (sp >= 0) from = sp + 1
        }
        var to = min(text.length, s.end + 120)
        if (to < text.length) {
            val sp = lastIndexOfSpace(text, s.end, to)
            if (sp >= 0) to = sp
        }
        val before = squeeze(text.substring(from, s.start)).trimStart()
        val after = squeeze(text.substring(s.end, to)).trimEnd()
        return arrayOf(
            if (from > 0) "…$before" else before,
            squeeze(text.substring(s.start, s.end)),
            if (to < text.length) "$after…" else after,
        )
    }

    private fun piece(cp: Int): String {
        if (cp < 0x10000) cache[cp]?.let { return it }
        val d = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFKD)
        val sb = StringBuilder(d.length)
        var i = 0
        while (i < d.length) {
            val x = d.codePointAt(i)
            i += Character.charCount(x)
            val t = Character.getType(x)
            // accents and vowel marks, invisible format marks, the Arabic stretching dash
            if (t == Character.NON_SPACING_MARK.toInt() || t == Character.FORMAT.toInt() || x == 0x0640) continue
            sb.appendCodePoint(x)
        }
        val lower = sb.toString().lowercase(Locale.ROOT)
        val r = buildString(lower.length) {
            for (ch in lower) append(
                when (ch) {
                    'ٱ' -> 'ا'             // alef wasla -> alef (hamza forms fold above)
                    'ى', 'ی' -> 'ي'   // alef maqsura, Persian yeh -> yeh
                    'ة' -> 'ه'             // taa marbuta -> haa
                    'ک' -> 'ك'             // Persian kaf -> kaf
                    '‘', '’', 'ʼ' -> '\''
                    '“', '”' -> '"'
                    else -> ch
                }
            )
        }
        if (cp < 0x10000) cache[cp] = r
        return r
    }

    private fun isSpace(ch: Char) = Character.isWhitespace(ch) || Character.isSpaceChar(ch)

    private fun ignorable(ch: Char): Boolean {
        val t = Character.getType(ch)
        return t == Character.NON_SPACING_MARK.toInt() || t == Character.FORMAT.toInt() || ch == '\u0640'
    }

    private fun squeeze(s: String): String {
        val sb = StringBuilder(s.length)
        var space = false
        for (ch in s) {
            if (isSpace(ch)) {
                if (!space) sb.append(' ')
                space = true
            } else {
                sb.append(ch)
                space = false
            }
        }
        return sb.toString()
    }

    private fun indexOfSpace(s: String, from: Int, until: Int): Int {
        for (i in from until until) if (isSpace(s[i])) return i
        return -1
    }

    private fun lastIndexOfSpace(s: String, from: Int, until: Int): Int {
        for (i in until - 1 downTo from) if (isSpace(s[i])) return i
        return -1
    }
}
