package com.folio.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * A page the reader wants to come back to. One made in a PDF's Text view is on a word: [ch], its
 * character on the page (-1 for the page as a whole), with [text], the words that follow it.
 */
class Bookmark(val page: Int, val createdAt: Long, val ch: Int = -1, val text: String = "")

/**
 * Marked text on one PDF page. Words marked across two pages are one highlight on each, with
 * the same [id].
 * [rects] holds l,t,r,b quadruples normalized to the whole (untrimmed) page, 0..1, so a
 * highlight stays in place whatever the margins are set to.
 */
class Highlight(
    val id: String,
    val page: Int,
    var color: Int,
    val text: String,
    val rects: FloatArray,
    val createdAt: Long,
    /** Which characters of the page's text (end exclusive; -1 if not known yet): for the Text view, and to merge highlights. */
    var start: Int = -1,
    var stop: Int = -1,
) {
    fun overlaps(a: Int, b: Int) = start >= 0 && stop >= 0 && a >= 0 && b >= 0 && minOf(start, stop) <= maxOf(a, b) && minOf(a, b) <= maxOf(start, stop)

    fun contains(u: Float, v: Float, slop: Float = 0f): Boolean {
        var i = 0
        while (i + 3 < rects.size) {
            if (u >= rects[i] - slop && u <= rects[i + 2] + slop && v >= rects[i + 1] - slop && v <= rects[i + 3] + slop) return true
            i += 4
        }
        return false
    }
}

/** Bookmarks and highlights of one book, kept in their own small JSON file. */
class BookNotes(
    val bookmarks: MutableList<Bookmark> = ArrayList(),
    val highlights: MutableList<Highlight> = ArrayList(),
) {
    fun isBookmarked(page: Int) = bookmarks.any { it.page == page }
    fun bookmarkedIn(first: Int, last: Int) = bookmarks.filter { it.page in first..last }

    fun sortedBookmarks() = bookmarks.sortedWith(compareBy({ it.page }, { it.ch }))
    fun sortedHighlights() = highlights.sortedWith(compareBy<Highlight>({ it.page }, { it.rects.getOrElse(1) { 0f } }, { it.rects.getOrElse(0) { 0f } }))

    fun toJson(): String = JSONObject().apply {
        put("version", 1)
        put("bookmarks", JSONArray().apply {
            bookmarks.forEach { b -> put(JSONObject().apply { put("page", b.page); put("createdAt", b.createdAt); if (b.ch >= 0) { put("ch", b.ch); put("text", b.text) } }) }
        })
        put("highlights", JSONArray().apply {
            highlights.forEach { h ->
                put(JSONObject().apply {
                    put("id", h.id); put("page", h.page); put("color", h.color); put("text", h.text)
                    put("createdAt", h.createdAt); put("start", h.start); put("stop", h.stop)
                    put("rects", JSONArray().apply { h.rects.forEach { put(it.toDouble()) } })
                })
            }
        })
    }.toString()

    companion object {
        fun fromJson(s: String): BookNotes {
            val n = BookNotes()
            val o = try { JSONObject(s) } catch (e: Exception) { return n }
            o.optJSONArray("bookmarks")?.let { a ->
                for (i in 0 until a.length()) {
                    val b = a.optJSONObject(i) ?: continue
                    n.bookmarks += Bookmark(b.optInt("page"), b.optLong("createdAt"), b.optInt("ch", -1), b.optString("text"))
                }
            }
            o.optJSONArray("highlights")?.let { a ->
                for (i in 0 until a.length()) {
                    val h = a.optJSONObject(i) ?: continue
                    val r = h.optJSONArray("rects") ?: continue
                    val rects = FloatArray(r.length()) { r.optDouble(it, 0.0).toFloat() }
                    if (rects.size < 4) continue
                    n.highlights += Highlight(
                        id = h.optString("id").ifEmpty { UUID.randomUUID().toString() },
                        page = h.optInt("page"),
                        color = h.optInt("color").coerceIn(0, Notes.COLORS.size - 1),
                        text = h.optString("text"),
                        rects = rects,
                        createdAt = h.optLong("createdAt"),
                        start = h.optInt("start", -1),
                        stop = h.optInt("stop", -1),
                    )
                }
            }
            return n
        }
    }
}

/** Per-book bookmarks and highlights, stored next to the library in the app's private files. */
object Notes {
    /** Highlighter colours: yellow, green, blue, pink. Stored by index. */
    val COLORS = intArrayOf(0xFFF5D547.toInt(), 0xFF9ED38C.toInt(), 0xFF8CC4F2.toInt(), 0xFFF2A0C4.toInt())
    val COLOR_NAMES = intArrayOf(R.string.hl_yellow, R.string.hl_green, R.string.hl_blue, R.string.hl_pink)

    private fun dir(c: Context) = File(c.filesDir, "notes").apply { mkdirs() }
    private fun file(c: Context, id: String) = File(dir(c), "$id.json")

    fun load(c: Context, id: String): BookNotes {
        val f = file(c, id)
        if (!f.exists()) return BookNotes()
        return try { BookNotes.fromJson(f.readText()) } catch (e: Exception) { BookNotes() }
    }

    /**
     * Written to a temporary file first, so a crash mid-write never loses what was there. False
     * when it couldn't be written (the phone's storage is full): what was saved before stands.
     */
    fun save(c: Context, id: String, n: BookNotes): Boolean {
        val f = file(c, id)
        val tmp = File(f.path + ".tmp")
        return try {
            tmp.writeText(n.toJson())
            tmp.renameTo(f) || run { tmp.delete(); false }
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    fun remove(c: Context, id: String) {
        file(c, id).delete()
    }

    fun newId(): String = UUID.randomUUID().toString()
}
