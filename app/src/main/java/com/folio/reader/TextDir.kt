package com.folio.reader

/**
 * Which way text runs, judged from its letters: Arabic, Hebrew and the like read right to left;
 * Latin, Cyrillic, Greek, CJK... left to right. Digits, spaces and punctuation have no say.
 */
object TextDir {
    /** Below this many letters a sample says too little to judge a whole book by. */
    private const val MIN_LETTERS = 40

    /** Languages written right to left (primary subtag of a language tag such as "ar-SA"). */
    private val RTL_LANGUAGES = setOf("ar", "arc", "ckb", "dv", "fa", "he", "iw", "ji", "ks", "prs", "ps", "sd", "syr", "ug", "ur", "yi")

    private fun isRtlLetter(cp: Int): Boolean {
        val d = Character.getDirectionality(cp)
        return d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    }

    private fun isLtrLetter(cp: Int) = Character.getDirectionality(cp) == Character.DIRECTIONALITY_LEFT_TO_RIGHT

    /** Direction of the first letter in [s]: true = right to left, false = left to right, null = no letters. */
    fun first(s: CharSequence): Boolean? {
        var i = 0
        while (i < s.length) {
            val cp = Character.codePointAt(s, i)
            if (isRtlLetter(cp)) return true
            if (isLtrLetter(cp)) return false
            i += Character.charCount(cp)
        }
        return null
    }

    /** Direction of the last letter in [s], as for [first]. */
    fun last(s: CharSequence): Boolean? {
        var i = s.length
        while (i > 0) {
            val cp = Character.codePointBefore(s, i)
            if (isRtlLetter(cp)) return true
            if (isLtrLetter(cp)) return false
            i -= Character.charCount(cp)
        }
        return null
    }

    /** Right-to-left letters, then left-to-right letters, in [s]. */
    private fun count(s: CharSequence): IntArray {
        val n = IntArray(2)
        var i = 0
        while (i < s.length) {
            val cp = Character.codePointAt(s, i)
            if (isRtlLetter(cp)) n[0]++ else if (isLtrLetter(cp)) n[1]++
            i += Character.charCount(cp)
        }
        return n
    }

    /** True if [language] (such as "ar" or "fa-IR") is written right to left. */
    fun isRtlLanguage(language: String?): Boolean {
        val primary = language?.trim()?.lowercase()?.split('-', '_')?.firstOrNull() ?: return false
        return primary in RTL_LANGUAGES
    }

    /**
     * Whether a book reads right to left, judged from a [sample] of its text: most of its letters
     * are Arabic (or another right-to-left script). When the sample has too few letters to tell,
     * as in a scanned book, the [title] decides instead.
     */
    fun bookLooksRtl(sample: CharSequence?, title: String?): Boolean {
        val n = count(sample ?: "")
        if (n[0] + n[1] >= MIN_LETTERS) return n[0] > n[1]
        val t = count(title ?: "")
        return t[0] > t[1]
    }

    private fun isMark(c: Char) = Character.getType(c).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() }

    /**
     * Some PDFs hold (parts of) right-to-left words back to front, as they are painted, and the
     * PDF engine hands them on like that. Puts the letters of such words in reading order: each
     * further to the left than the one before. [box] gives the left and right edge of a character
     * of [text]. Words stay where they are, and words already in order are left alone.
     */
    fun mendWords(text: String, box: (Int) -> FloatArray?): String {
        var out: StringBuilder? = null
        // a line broken inside a word can begin with the vowel mark of its first letter
        if (text.length > 1 && isMark(text[0]) && isRtlLetter(text[1].code)) {
            out = StringBuilder(text)
            out.setCharAt(0, text[1])
            out.setCharAt(1, text[0])
        }
        var i = 0
        while (i < text.length) {
            if (!isRtlLetter(text[i].code)) { i++; continue }
            val from = i
            while (i < text.length && (isRtlLetter(text[i].code) || isMark(text[i]))) i++
            if (i - from < 2) continue
            val at = (from until i).map { box(it) ?: return@map null }
            if (at.any { it == null }) continue
            fun mid(k: Int) = at[k]!!.let { (it[0] + it[1]) / 2 }
            val letters = at.indices.filter { !isMark(text[from + it]) }
            // a letter wholly to the right of the one before it
            val wrong = (1 until letters.size).any { k ->
                val a = at[letters[k - 1]]!!
                val b = at[letters[k]]!!
                b[0] >= a[1] - minOf(a[1] - a[0], b[1] - b[0]) * 0.3f && mid(letters[k]) > mid(letters[k - 1]) + 0.5f
            }
            if (!wrong) continue
            val word = StringBuilder()
            val marks = at.indices.filter { isMark(text[from + it]) }.groupBy { m -> letters.minBy { kotlin.math.abs(mid(it) - mid(m)) } }
            // letters drawn as one shape keep the order they came in
            for (k in letters.sortedByDescending { mid(it) }) {
                word.append(text[from + k])
                marks[k]?.forEach { word.append(text[from + it]) }
            }
            if (out == null) out = StringBuilder(text)
            out.replace(from, i, word.toString())
        }
        return out?.toString() ?: text
    }

    /** Whether [s] has any right-to-left letters. */
    fun hasRtl(s: CharSequence) = s.any { isRtlLetter(it.code) }
}
