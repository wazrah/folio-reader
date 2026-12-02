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
}
