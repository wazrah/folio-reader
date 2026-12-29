package com.folio.reader

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * One section of a PDF's flowing text, worked out: the page to show, and what is asked about it
 * later. With this, the PDF itself isn't needed any more to read the section.
 */
class FlowPack(
    /** The PDF pages of the section, [to] not included. */
    val from: Int,
    val to: Int,
    /** Characters of page [from] before this one end a paragraph shown in the section before. */
    val tail: Int,
    val html: String,
    /** Words that aren't in the text themselves (in a footnote, or a table shown as a picture): page, first and last character + 1, and the page and character that stand for them. */
    val moves: IntArray,
    /** Footnotes by "page/number" of their button, each with its sign. */
    val notes: Map<String, List<Pair<String, String>>>,
) {
    /** The place in the flowing text for character [ch] of [page]. */
    fun shown(page: Int, ch: Int): Pair<Int, Int> {
        if (ch > 0) for (i in moves.indices step 5) {
            if (moves[i] == page && ch >= moves[i + 1] && ch < moves[i + 2]) return moves[i + 3] to moves[i + 4]
        }
        return page to ch
    }

    fun bytes(stamp: Long): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(out)).use { s ->
            fun words(t: String) { val b = t.toByteArray(); s.writeInt(b.size); s.write(b) }
            s.writeLong(stamp)
            s.writeInt(from); s.writeInt(to); s.writeInt(tail)
            words(html)
            s.writeInt(moves.size)
            moves.forEach { s.writeInt(it) }
            s.writeInt(notes.size)
            for ((where, list) in notes) {
                words(where)
                s.writeInt(list.size)
                for ((mark, text) in list) { words(mark); words(text) }
            }
        }
        return out.toByteArray()
    }

    companion object {
        /** What [bytes] made; null when it was made with another [stamp], or is damaged. */
        fun of(bytes: ByteArray, stamp: Long): FlowPack? = try {
            DataInputStream(GZIPInputStream(ByteArrayInputStream(bytes)).buffered()).use { s ->
                fun words(): String { val b = ByteArray(s.readInt()); s.readFully(b); return String(b) }
                if (s.readLong() != stamp) return null
                val from = s.readInt(); val to = s.readInt(); val tail = s.readInt()
                val html = words()
                val moves = IntArray(s.readInt()) { s.readInt() }
                val notes = HashMap<String, List<Pair<String, String>>>()
                repeat(s.readInt()) { val where = words(); notes[where] = List(s.readInt()) { words() to words() } }
                FlowPack(from, to, tail, html, moves, notes)
            }
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * The sections of one book's flowing text, kept once worked out, so that opening the book again
 * needs none of that work. [dir] null keeps them only while the book is open. [stamp]: changes
 * with the file and with the way the text is made. Any thread.
 */
class FlowStore(private val dir: () -> File?, private val stamp: Long) {
    private val near = object : LinkedHashMap<Int, FlowPack>(16, 0.75f, true) {
        // without a folder, everything has to stay here
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, FlowPack>?) = dir() != null && size > 6
    }

    fun get(k: Int): FlowPack? {
        synchronized(near) { near[k] }?.let { return it }
        val f = File(dir() ?: return null, "$k.gz")
        val p = try { if (f.exists()) FlowPack.of(f.readBytes(), stamp) else null } catch (e: Exception) { null } ?: return null
        synchronized(near) { near[k] = p }
        return p
    }

    fun put(k: Int, p: FlowPack) {
        synchronized(near) { near[k] = p }
        dir()?.let { write(File(it, "$k.gz"), p.bytes(stamp)) }
    }

    /** The section showing character [ch] of [page], and the page and character to go to there; null when that part isn't kept yet. */
    fun locate(page: Int, ch: Int, count: Int): Triple<Int, Int, Int>? {
        val k = sectionWith(page, count) ?: return null
        val (p, c) = get(k)!!.shown(page, ch)
        val s = if (p == page) k else sectionWith(p, count) ?: return null
        val q = get(s) ?: return null
        return Triple(if (s > 0 && p == q.from && c > 0 && c < q.tail) s - 1 else s, p, c)
    }

    fun notes(where: String, count: Int): List<Pair<String, String>>? {
        val page = where.substringBefore('/').toIntOrNull() ?: return null
        return get(sectionWith(page, count) ?: return null)?.let { it.notes[where] ?: emptyList() }
    }

    private fun sectionWith(page: Int, count: Int): Int? {
        val mid = page / PdfFlow.SECTION
        return listOf(mid, mid - 1, mid + 1).firstOrNull { k -> k in 0 until count && get(k)?.let { page >= it.from && page < it.to } == true }
    }

    companion object {
        /** Writes [f] whole or not at all. */
        fun write(f: File, b: ByteArray) {
            val tmp = File(f.path + "." + Thread.currentThread().id + ".tmp")
            try {
                f.parentFile?.mkdirs()
                tmp.writeBytes(b)
                if (!tmp.renameTo(f)) tmp.delete()
            } catch (e: Exception) {
                tmp.delete()
            }
        }
    }
}
