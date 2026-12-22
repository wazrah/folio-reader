package com.folio.reader

import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Some PDFs carry a note next to a letter or a word that says what it reads as (/ActualText: for a
 * ligature like "fl", or around every Arabic word). The phone's PDF engine loses letters at every
 * such note, for reading, searching and picking text alike. The letters themselves are complete
 * without them, so the text is read from a copy of the file with the notes taken out.
 *
 * The copy keeps every byte where it was: a changed part is packed again into the room it had.
 */
object PlainPdf {
    private val STREAM = "stream".toByteArray()
    private val END_STREAM = "endstream".toByteArray()
    private val NOTE = "/ActualText".toByteArray()
    private val NO_NOTE = "/ActualTexX".toByteArray()
    private val LENGTH = Regex("/Length\\s+(\\d+)(?!\\s+\\d+\\s+R)(?!\\d)")
    private val NOT_WORDS = Regex("/Subtype\\s*/(Image|XML|Type1C|CIDFontType0C|OpenType)|/Length1\\b|/Type\\s*/(XRef|Metadata)")
    private val OTHER_CODING = Regex("/(ASCII85Decode|ASCIIHexDecode|LZWDecode|RunLengthDecode|DCTDecode|JPXDecode|JBIG2Decode|CCITTFaxDecode|Crypt|A85|AHx|LZW|RL|DCT|CCF)\\b|/Predictor\\s*[2-9]|/Predictor\\s*1\\d")
    private val FLATE = Regex("/(FlateDecode|Fl)\\b")
    private const val DICT = 4096
    private const val BIGGEST = 64 shl 20
    private const val KEPT = 6

    /** The copy for [pdf], made now or before; null when the file has no such notes. Any thread. */
    fun of(pdf: File, dir: File): File? {
        val id = pdf.nameWithoutExtension
        val key = "$id-${pdf.length()}-${pdf.lastModified()}"
        val out = File(dir, "$key.pdf")
        val none = File(dir, "$key.none")
        if (none.exists()) return null
        if (out.exists()) { out.setLastModified(System.currentTimeMillis()); return out }
        dir.mkdirs()
        remove(id, dir)
        val made = FileInputStream(pdf).use { make(it.channel, out) }
        if (!made) { none.createNewFile(); return null }
        dir.listFiles { f -> f.name.endsWith(".pdf") }?.sortedByDescending { it.lastModified() }?.drop(KEPT)?.forEach { it.delete() }
        return out
    }

    fun remove(id: String, dir: File) {
        dir.listFiles { f -> f.name.startsWith("$id-") }?.forEach { it.delete() }
    }

    /** Writes [src] without its notes to [out]; false (and no file) when it has none. */
    fun make(src: FileChannel, out: File): Boolean {
        val size = src.size()
        if (size < 32 || size > Int.MAX_VALUE) return false
        val b = src.map(FileChannel.MapMode.READ_ONLY, 0, size)
        val n = size.toInt()
        val tail = ByteArray(minOf(n, DICT)).also { b.position(n - it.size); b.get(it) }
        // everything in a locked file is scrambled
        if (find(tail, "/Encrypt".toByteArray(), 0, tail.size) >= 0) return false
        val tmp = File(out.path + ".tmp")
        var to: RandomAccessFile? = null
        val work = Work()
        try {
            var i = 0
            while (true) {
                i = find(b, STREAM, i, n)
                if (i < 0) break
                var from = i + STREAM.size
                if (from + 1 < n && b[from] == '\r'.code.toByte() && b[from + 1] == '\n'.code.toByte()) from += 2
                else if (from < n && b[from] == '\n'.code.toByte()) from++
                else { i = from; continue }
                val dict = dictBefore(b, i)
                if (dict == null) { i = from; continue }
                val said = LENGTH.find(dict)?.groupValues?.get(1)?.toIntOrNull()
                var end = -1
                if (said != null && from.toLong() + said <= n) {
                    val near = find(b, END_STREAM, from + said, minOf(n, from + said + 32))
                    if (near >= 0) end = from + said
                }
                if (end < 0) end = find(b, END_STREAM, from, n)
                if (end < 0) end = n
                if (!NOT_WORDS.containsMatchIn(dict) && !OTHER_CODING.containsMatchIn(dict)) {
                    val packed = FLATE.containsMatchIn(dict)
                    val fixed = work.fix(b, from, end, packed, !dict.contains("/ObjStm"))
                    if (fixed != null) {
                        val f = to ?: RandomAccessFile(tmp, "rw").also {
                            to = it
                            it.setLength(0)
                            b.position(0)
                            while (b.hasRemaining()) it.channel.write(b)
                        }
                        f.seek(from.toLong())
                        f.write(fixed)
                    }
                }
                i = end + if (end < n) END_STREAM.size else 0
            }
            val f = to ?: return false
            f.close()
            to = null
            return tmp.renameTo(out)
        } finally {
            work.close()
            try { to?.close() } catch (_: Exception) {}
            tmp.delete()
        }
    }

    /** What stands between "obj" and the stream that begins at [at]. */
    private fun dictBefore(b: ByteBuffer, at: Int): String? {
        val from = maxOf(0, at - DICT)
        val s = StringBuilder(at - from)
        for (k in from until at) s.append((b[k].toInt() and 0xFF).toChar())
        val o = s.lastIndexOf("obj")
        return if (o < 0) null else s.substring(o)
    }

    private fun find(b: ByteBuffer, what: ByteArray, from: Int, to: Int): Int {
        val first = what[0]
        var i = from
        val last = to - what.size
        while (i <= last) {
            if (b[i] == first) {
                var k = 1
                while (k < what.size && b[i + k] == what[k]) k++
                if (k == what.size) return i
            }
            i++
        }
        return -1
    }

    private fun find(b: ByteArray, what: ByteArray, from: Int, to: Int) = find(ByteBuffer.wrap(b), what, from, to)

    private class Work {
        private val inflater = Inflater()
        private val deflater = Deflater(Deflater.BEST_COMPRESSION)
        private var plain = ByteArray(1 shl 18)

        /** The bytes to put over the stream at [from] until [end], or null when it can stay as it is. */
        fun fix(b: ByteBuffer, from: Int, end: Int, packed: Boolean, drop: Boolean): ByteArray? {
            val raw = b.duplicate()
            raw.position(from)
            raw.limit(end)
            var n = 0
            var room = end - from
            if (packed) {
                inflater.reset()
                inflater.setInput(raw)
                try {
                    while (!inflater.finished()) {
                        if (n == plain.size) {
                            if (n >= BIGGEST) return null
                            plain = plain.copyOf(n * 2)
                        }
                        val got = inflater.inflate(plain, n, plain.size - n)
                        if (got == 0 && (inflater.needsInput() || inflater.needsDictionary())) return null
                        n += got
                    }
                } catch (_: java.util.zip.DataFormatException) {
                    return null
                }
                room = inflater.totalIn
            } else {
                if (room > BIGGEST) return null
                if (plain.size < room) plain = ByteArray(room)
                raw.get(plain, 0, room)
                n = room
            }
            if (find(plain, NOTE, 0, n) < 0) return null
            // a stream that isn't packed, or that holds numbered objects, must keep its length
            val m = if (packed && drop) drop(n) else { rename(n); n }
            if (!packed) return plain.copyOf(n)
            deflater.reset()
            deflater.setInput(plain, 0, m)
            deflater.finish()
            val out = ByteArray(room)
            val made = deflater.deflate(out)
            return if (deflater.finished()) out.copyOf(made) else null
        }

        private fun rename(n: Int) {
            var i = 0
            while (true) {
                i = find(plain, NOTE, i, n)
                if (i < 0) return
                NO_NOTE.copyInto(plain, i)
                i += NOTE.size
            }
        }

        /** Takes the notes out of the first [n] bytes of [plain]; gives the new length. */
        private fun drop(n: Int): Int {
            var r = 0
            var w = 0
            while (true) {
                val at = find(plain, NOTE, r, n).let { if (it < 0) n else it }
                plain.copyInto(plain, w, r, at)
                w += at - r
                if (at == n) return w
                val end = valueEnd(at + NOTE.size, n)
                if (end < 0) {
                    NO_NOTE.copyInto(plain, w)
                    w += NO_NOTE.size
                    r = at + NOTE.size
                } else {
                    r = end
                }
            }
        }

        /** Where the string after a note's name ends, or -1. */
        private fun valueEnd(from: Int, n: Int): Int {
            var i = from
            while (i < n && plain[i].toInt() in WHITE) i++
            if (i >= n) return -1
            if (plain[i] == '<'.code.toByte()) {
                if (i + 1 < n && plain[i + 1] == '<'.code.toByte()) return -1
                while (i < n) if (plain[i++] == '>'.code.toByte()) return i
                return -1
            }
            if (plain[i] != '('.code.toByte()) return -1
            var deep = 0
            while (i < n) {
                when (plain[i++].toInt().toChar()) {
                    '\\' -> i++
                    '(' -> deep++
                    ')' -> if (--deep == 0) return i
                }
            }
            return -1
        }

        fun close() {
            inflater.end()
            deflater.end()
        }
    }

    private val WHITE = setOf(0, 9, 10, 12, 13, 32)
}

/**
 * A page's text as the engine gives it, and how the engine numbers its characters when asked for a
 * part of it: a hyphen and the line break after it, which are three characters of the text, count
 * as one there. [piece] is what the engine has for its character i, null for one it gives nothing for.
 */
class PageText(val text: String, piece: (Int) -> String?) {
    /** Offsets of the hyphens that swallowed their line break. */
    private val joined = ArrayList<Int>()
    /** Offset to number, when counting hyphens isn't enough. */
    private var walked: IntArray? = null

    init {
        var i = text.indexOf("-\r\n")
        while (i >= 0) {
            val p = piece(number(i))
            if (p != null && p.length == 3) joined += i
            i = text.indexOf("-\r\n", i + 3)
        }
        // the last few letters tell whether that was all
        val ends = text.indices.reversed().asSequence().filter { !text[it].isWhitespace() }.take(4).toList()
        if (ends.any { k -> piece(number(k))?.firstOrNull().let { it != null && it != text[k] } }) walk(piece)
    }

    private fun walk(piece: (Int) -> String?) {
        val at = IntArray(text.length + 1)
        var o = 0
        var i = 0
        while (o < text.length) {
            val p = piece(i)
            val long = if (p != null && p.length > 1 && text.startsWith(p, o)) p.length else 1
            for (k in 0 until long) at[o + k] = i + if (k > 0) 1 else 0
            o += long
            i++
        }
        at[text.length] = i
        walked = at
    }

    /** The engine's number for the character at [offset] of [text]; one past the last for its length. */
    fun number(offset: Int): Int {
        walked?.let { return it[offset.coerceIn(0, text.length)] }
        var n = offset
        for (j in joined) {
            if (j >= offset) break
            n -= minOf(2, offset - j - 1)
        }
        return n
    }

    /**
     * The part of the page that [words], picked with the boxes [rects] (l, t, r, b in page points),
     * stand for, as offsets (end exclusive); null when nothing of it is there. [box] is a character's.
     */
    fun locate(words: String, rects: List<FloatArray>, box: (Int) -> FloatArray?): IntRange? {
        var a = -1
        var b = -1
        for (o in text.indices) {
            if (text[o].isWhitespace()) continue
            val r = box(number(o)) ?: continue
            val x = (r[0] + r[2]) / 2
            val y = (r[1] + r[3]) / 2
            if (rects.none { x >= it[0] && x <= it[2] && y >= it[1] && y <= it[3] }) continue
            if (a < 0) a = o
            b = o
        }
        if (a < 0) return null
        // the words themselves, where the boxes took in a little more
        val want = words.filterNot { it.isWhitespace() }
        val at = (a..b).filter { !text[it].isWhitespace() }
        val k = if (want.isEmpty()) -1 else String(CharArray(at.size) { text[at[it]] }).indexOf(want)
        return if (k < 0) a until b + 1 else at[k] until at[k + want.length - 1] + 1
    }
}
