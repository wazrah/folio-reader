package com.folio.reader

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Reads a book's text files in the encoding they were written in. EPUBs should use UTF-8, but
 * older ones, Arabic ones above all, come in windows-1256 and the like.
 */
object TextCode {
    private val XML_DECL = Regex("^\\s*<\\?xml[^>]*?\\bencoding\\s*=\\s*[\"']([\\w.:-]+)[\"']", RegexOption.IGNORE_CASE)
    private val META = Regex("<meta\\b[^>]*?\\bcharset\\s*=\\s*[\"']?\\s*([\\w.:-]+)", RegexOption.IGNORE_CASE)
    /** Languages written in the Arabic script, whose old files are windows-1256. */
    private val ARABIC = setOf("ar", "fa", "ur", "ps", "ckb", "ku", "ug", "sd")

    /** The encoding of [b]; [language] ("ar", "fr-CA"...) helps when the file doesn't say. */
    fun of(b: ByteArray, language: String?): Charset {
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
        if (at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) return Charsets.UTF_8
        if (at(0) == 0xFE && at(1) == 0xFF || at(0) == 0 && at(1) == '<'.code) return Charsets.UTF_16BE
        if (at(0) == 0xFF && at(1) == 0xFE || at(0) == '<'.code && at(1) == 0) return Charsets.UTF_16LE
        val head = String(b, 0, minOf(b.size, 2048), Charsets.ISO_8859_1)
        val said = (XML_DECL.find(head) ?: META.find(head))?.groupValues?.get(1)?.let(::named)
        // what is valid UTF-8 beyond plain letters is UTF-8, whatever the file says
        val valid = utf8(b)
        if (valid == true) return Charsets.UTF_8
        if (said != null && said != Charsets.UTF_8) return said
        if (said != null || valid == null) return Charsets.UTF_8
        val lang = language?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')
        return named(if (lang in ARABIC) "windows-1256" else "windows-1252") ?: Charsets.UTF_8
    }

    /** By name; the ISO names stand for the Windows sets that hold them, as in browsers. */
    private fun named(name: String): Charset? = try {
        when (val n = name.lowercase()) {
            "iso-8859-1", "latin1", "us-ascii", "ascii" -> Charset.forName("windows-1252")
            "iso-8859-9" -> Charset.forName("windows-1254")
            // a file whose words "utf-16" can be read one byte at a time isn't in UTF-16
            "utf-16", "utf-16le", "utf-16be", "unicode" -> Charsets.UTF_8
            else -> Charset.forName(n)
        }
    } catch (e: Exception) {
        null
    }

    /** True: [b] has UTF-8 letters beyond ASCII and no mistakes; null: only ASCII; false: not UTF-8. */
    private fun utf8(b: ByteArray): Boolean? {
        if (b.none { it < 0 }) return null
        // the last character may be cut off when only the start of a file was read
        var end = b.size
        var back = 0
        while (end > 0 && back < 3 && b[end - 1].toInt() and 0xC0 == 0x80) { end--; back++ }
        if (end > 0 && b[end - 1].toInt() and 0xC0 == 0xC0) {
            val lead = b[end - 1].toInt() and 0xFF
            val need = if (lead >= 0xF0) 3 else if (lead >= 0xE0) 2 else 1
            end = if (back < need) end - 1 else b.size
        } else end = b.size
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b, 0, end))
            true
        } catch (e: CharacterCodingException) {
            false
        }
    }

    fun decode(b: ByteArray, language: String?): String = String(b, of(b, language)).removePrefix("\uFEFF")

    /** [b] as UTF-8, with its XML declaration saying so. UTF-8 files come back as they are. */
    fun toUtf8(b: ByteArray, language: String?): ByteArray {
        val c = of(b, language)
        if (c == Charsets.UTF_8) return b
        var s = decode(b, language)
        XML_DECL.find(s)?.groups?.get(1)?.let { s = s.replaceRange(it.range, "utf-8") }
        return s.toByteArray(Charsets.UTF_8)
    }
}
