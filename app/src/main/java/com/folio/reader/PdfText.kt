package com.folio.reader

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The text of [doc] as something [EpubView] can show: one "chapter" for each section of [PdfFlow]. */
class PdfText(
    private val doc: PdfDoc,
    override val title: String,
    known: IntArray?,
    /** The sections worked out before. */
    private val kept: FlowStore,
    /** Where the pictures drawn before are; null: they aren't kept. */
    private val photos: () -> File?,
    private val rtl: () -> Boolean,
) : FlowSource {

    private val flow = PdfFlow(object : PdfPages {
        override val count get() = doc.pageCount
        override fun width(page: Int) = doc.pw[page]
        override fun height(page: Int) = doc.ph[page]
        override fun lines(page: Int) = doc.lines(page)
        override fun pictures(page: Int, words: List<PdfLine>) = doc.pictures(page, words)
        override fun boxes(page: Int, chars: List<Int>) = doc.boxes(page, chars)
    })

    val sections = flow.count
    override val spine = List(sections) { EpubBook.SpineItem("s/$it.html", PdfFlow.SECTION.toLong()) }
    override val fixedLayout get() = false

    /** The PDF page each section starts on, as far as known; the last entry is the number of pages. */
    val starts = known?.takeIf { it.size == sections + 1 } ?: IntArray(sections + 1) { if (it == sections) doc.pageCount else it * PdfFlow.SECTION }

    fun startOf(section: Int) = starts[section.coerceIn(0, sections)]

    override fun spineIndexOf(path: String): Int =
        path.removePrefix("s/").removeSuffix(".html").toIntOrNull()?.takeIf { it in 0 until sections && path == "s/$it.html" } ?: -1

    override fun open(path: String): InputStream? {
        val i = spineIndexOf(path)
        if (i >= 0) return html(i)
        return if (path.startsWith("photo/")) picture(path.removePrefix("photo/").removeSuffix(".jpg")) else null
    }

    private val reader = Executors.newSingleThreadExecutor()
    private val locks = ConcurrentHashMap<Int, Any>()

    fun close() = reader.shutdown()

    private fun html(i: Int): InputStream? {
        val p = section(i) ?: return null
        starts[i] = p.from
        starts[i + 1] = p.to
        val html = if (rtl()) p.html.replaceFirst("<html dir=\"ltr\">", "<html dir=\"rtl\">") else p.html
        return ByteArrayInputStream(html.toByteArray())
    }

    /** Section [i], from what is kept or worked out now (and kept). Not on the render thread. */
    private fun section(i: Int): FlowPack? = synchronized(locks.getOrPut(i) { Any() }) {
        val t = SystemClock.elapsedRealtime()
        kept.get(i)?.let { Log.i(TAG, "section $i kept, ${SystemClock.elapsedRealtime() - t} ms"); return it }
        val a = doc.call { flow.start(i) } ?: return null
        val z = doc.call { flow.start(i + 1) } ?: return null
        // page by page, so other work for the PDF gets its turn in between
        for (p in a until min(z + 1, doc.pageCount)) doc.call { flow.prepare(p) }
        val made = doc.call { flow.pack(i) } ?: return null
        if (!doc.closed) kept.put(i, made)
        Log.i(TAG, "section $i made, ${SystemClock.elapsedRealtime() - t} ms")
        return made
    }

    private fun picture(where: String): InputStream? {
        val (page, box) = parse(where) ?: return null
        val file = photos()?.let { File(it, where.replace('/', '_') + ".jpg") }
        try { if (file != null && file.exists()) return ByteArrayInputStream(file.readBytes()) } catch (_: Exception) {}
        // sharp at the size it has in the text, on any phone
        val scale = min(4f, 1200f / max(box[2] - box[0], box[3] - box[1]))
        val bmp = doc.call { doc.renderPart(page, box, scale) } ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
        bmp.recycle()
        val bytes = out.toByteArray()
        if (file != null && !doc.closed) FlowStore.write(file, bytes)
        return ByteArrayInputStream(bytes)
    }

    /** "page/l_t_r_b" in tenths of a point, as pictures are named in the text. */
    fun parse(where: String): Pair<Int, FloatArray>? {
        val page = where.substringBefore('/').toIntOrNull()?.takeIf { it in 0 until doc.pageCount } ?: return null
        val b = where.substringAfter('/').split('_').mapNotNull { it.toIntOrNull() }
        if (b.size != 4 || b[2] <= b[0] || b[3] <= b[1]) return null
        return page to FloatArray(4) { b[it] / 10f }
    }

    override fun mediaType(path: String) = if (path.endsWith(".jpg")) "image/jpeg" else "text/html"
    override fun chapterStart(i: Int) = startOf(i) / doc.pageCount.coerceAtLeast(1).toDouble()
    override fun chapterWeight(i: Int) = (startOf(i + 1) - startOf(i)) / doc.pageCount.coerceAtLeast(1).toDouble()
    override fun chapterTitle(i: Int): String? = null

    /**
     * Find the section with character [ch] of [page]; [cb] gets it on another thread, and the page
     * and character to go to there (for words in a footnote, where its button is).
     */
    fun locate(page: Int, ch: Int, cb: (Int, Int, Int) -> Unit) = ask({ kept.locate(page, ch, sections) }, {
        val (p, c) = flow.shown(page, ch)
        Triple(flow.sectionOf(p, c), p, c)
    }) { (s, p, c) -> cb(s, p, c) }

    /** The footnotes behind the button "page/number", each with its sign; [cb] gets them on another thread. */
    fun notes(where: String, cb: (List<Pair<String, String>>) -> Unit) {
        val page = where.substringBefore('/').toIntOrNull() ?: return
        val n = where.substringAfter('/').toIntOrNull() ?: return
        ask({ kept.notes(where, sections) }, { flow.notes(page, n) }, cb)
    }

    /** The answer from what is [known], which doesn't wait for the PDF; if it isn't there, [find] it. */
    private fun <T : Any> ask(known: () -> T?, find: () -> T, cb: (T) -> Unit) {
        try {
            reader.execute { known()?.let(cb) ?: doc.submit { cb(find()) } }
        } catch (_: RejectedExecutionException) {
            // the book is closing
        }
    }

    private companion object {
        const val TAG = "PdfText"
    }
}

/** How many screens each section of a PDF's text takes, remembered per book for the layouts used lately. */
object PageCounts {
    private const val KEEP = 6
    /** Goes up when [PdfFlow] or the page's styles change enough to move words to other pages. */
    private const val VERSION = 12

    private fun file(c: Context, id: String) = File(File(c.filesDir, "flow").apply { mkdirs() }, "$id.json")

    private fun all(c: Context, id: String): JSONObject = try {
        JSONObject(file(c, id).readText()).takeIf { it.optInt("version") == VERSION } ?: JSONObject()
    } catch (e: Exception) {
        JSONObject()
    }

    private fun read(c: Context, id: String): JSONArray = all(c, id).optJSONArray("layouts") ?: JSONArray()

    /** The PDF page each section starts on, once found. */
    fun starts(c: Context, id: String): IntArray? = all(c, id).optJSONArray("starts")?.let { a -> IntArray(a.length()) { a.optInt(it) } }

    fun load(c: Context, id: String, key: String, size: Int): IntArray? {
        val a = read(c, id)
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val n = o.optJSONArray("screens") ?: continue
            if (o.optString("key") == key && n.length() == size) return IntArray(size) { n.optInt(it) }
        }
        return null
    }

    fun save(c: Context, id: String, key: String, counts: IntArray, starts: IntArray) {
        val old = read(c, id)
        val out = JSONArray().put(JSONObject().put("key", key).put("screens", JSONArray(counts.toList())))
        for (i in 0 until old.length()) {
            val o = old.optJSONObject(i) ?: continue
            if (o.optString("key") != key && out.length() < KEEP) out.put(o)
        }
        try { file(c, id).writeText(JSONObject().put("version", VERSION).put("starts", JSONArray(starts.toList())).put("layouts", out).toString()) } catch (_: Exception) {}
    }

    fun remove(c: Context, id: String) {
        file(c, id).delete()
        Sizes.file(c, id).delete()
        removeText(c, id)
    }

    // ---- the text itself and its pictures, so that opening the book again needs none of the work ----

    /** Pictures of all books together may take this much; they can be drawn again. */
    private const val MOST = 120L shl 20

    private fun textDir(c: Context, id: String) = File(File(c.filesDir, "flow"), id)
    private fun photoRoot(c: Context) = File(c.cacheDir, "flow")

    fun removeText(c: Context, id: String) {
        textDir(c, id).deleteRecursively()
        photoRoot(c).listFiles { f -> f.name.startsWith("$id-") }?.forEach { it.deleteRecursively() }
    }

    /** Nothing of a locked book is written down, unless its password is remembered too. */
    private fun mayKeep(c: Context, b: Book) = !b.encrypted || Secrets.has(c, b.id)

    private fun stamp(c: Context, b: Book) = Library.file(c, b.id).length() * 1000 + VERSION

    fun text(c: Context, b: Book) = FlowStore({ if (mayKeep(c, b)) textDir(c, b.id) else null }, stamp(c, b))

    fun photos(c: Context, b: Book): File? = if (mayKeep(c, b)) File(photoRoot(c), "${b.id}-${stamp(c, b)}") else null

    /** Makes room when the pictures take too much: those of the books read longest ago go first, [now] stays. */
    fun tidy(c: Context, now: File?) {
        now?.setLastModified(System.currentTimeMillis())
        val dirs = photoRoot(c).listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        var sum = 0L
        for (d in dirs) {
            val old = now != null && d != now && d.name.substringBeforeLast('-') == now.name.substringBeforeLast('-')
            sum += d.listFiles()?.sumOf { it.length() } ?: 0L
            if (old || sum > MOST && d != now) d.deleteRecursively()
        }
    }
}

/**
 * A PDF shown as flowing text: the reading surface, where it is in the PDF, and its own page
 * numbers. The reader screen puts the menus around it.
 */
class PdfTextPane(
    private val act: Activity,
    private val doc: PdfDoc,
    private val book: Book,
    private val host: Host,
) : EpubView.Listener {

    interface Host {
        /** Another place is on screen ([moved]), or the page numbers have become more exact. */
        fun onTextMoved(moved: Boolean)
        fun onMenuTap()
        fun onTextPick(text: String?, anchor: RectF?)
        fun onTextMark(id: String, anchor: RectF)
        /** The page number in the footer was tapped, or ([icon]) the icon beside it. */
        fun onTextFooter(icon: Boolean)
        fun onTextPicture(page: Int, box: FloatArray)
        /** Footnotes to show, each with its sign (empty if unknown). */
        fun onTextNotes(notes: List<Pair<String, String>>)
        fun onTextFailed()
        /** Larger text (1) or smaller (-1) was asked for on the page itself. */
        fun onTextSize(d: Int)
        /** The view can't go on (see [EpubView.Listener.onGone]): it needs a new pane. */
        fun onTextGone()
    }

    val view = EpubView(act).also { it.listener = this }
    private val text = PdfText(doc, book.title, PageCounts.starts(act, book.id), PageCounts.text(act, book), { PageCounts.photos(act, book) }) { book.rtl }

    // where the reader is: the word to come back to, and the PDF pages on screen
    var page = 0; private set
    var ch = 0; private set
    var firstPage = 0; private set
    var lastPage = 0; private set
    /** Something is on screen, so the numbers above mean something. */
    var shown = false; private set

    private var section = 0
    private var counts = IntArray(text.sections)
    private var countKey = ""
    private var marks: List<Bookmark> = emptyList()
    private var onScreen: List<Bookmark> = emptyList()

    // ---- moving about ----

    private var asked = 0

    /** Finds character [ch] of PDF page [page] and does [then] with its section, page and character, unless another place was asked for since. */
    private fun find(page: Int, ch: Int, then: (Int, Int, Int) -> Unit) {
        val n = ++asked
        text.locate(page, ch) { s, p, c ->
            act.runOnUiThread { if (!act.isDestroyed && n == asked) then(s, p, c) }
        }
    }

    fun open(page: Int, ch: Int) = find(page, ch) { s, p, c -> view.openAt(text, s, p, c) }

    fun goTo(page: Int, ch: Int = 0) = find(page, ch) { s, p, c -> view.goToSource(s, p, c) }

    /** The reading direction changed: write the text again. */
    fun reload() {
        if (shown) view.openAt(text, section, page, ch)
    }

    fun showFind(h: Hit, key: String) = find(h.at, h.start) { s, p, c ->
        // found in a footnote: its button stands for it
        view.goToSource(s, p, c, if (p == h.at && c == h.start) h.end else c + 1, key)
    }

    /** Go to text page [n] (from 1). */
    fun goToTextPage(n: Int) {
        val cols = view.columns
        var left = (n - 1).coerceAtLeast(0) / cols
        for (i in counts.indices) {
            val k = screens(i)
            if (left < k || i == counts.size - 1) { view.goToPage(i, min(left, k - 1), k); return }
            left -= k
        }
    }

    // ---- page numbers ----

    /** Screens in section [i]: counted, or judged from the sections that are. */
    private fun screens(i: Int): Int {
        if (counts[i] > 0) return counts[i]
        var pages = 0
        var n = 0
        for (k in counts.indices) if (counts[k] > 0) { n += counts[k]; pages += text.startOf(k + 1) - text.startOf(k) }
        val per = if (pages > 0) n / pages.toFloat() else 2f
        return max(1, (per * (text.startOf(i + 1) - text.startOf(i))).roundToInt())
    }

    val total: Int get() = counts.indices.sumOf { screens(it) } * view.columns
    /** Every section has been counted, so the numbers are exact and not "about". */
    val exact: Boolean get() = counts.all { it > 0 }

    /** The text page on screen (from 1); with two columns, the first of the two. */
    val textPage: Int get() = ((0 until section).sumOf { screens(it) } + view.screen().first) * view.columns + 1

    /** Roughly the text page PDF page [p] (from 0) is on. */
    fun textPageNear(p: Int): Int {
        if (shown && p in firstPage..lastPage) return textPage
        var before = 0
        for (i in counts.indices) {
            val a = text.startOf(i); val z = text.startOf(i + 1); val n = screens(i)
            if (p < z || i == counts.size - 1) return ((before + n * (p - a).coerceAtLeast(0) / max(1, z - a).toFloat()).toInt() * view.columns + 1).coerceIn(1, total)
            before += n
        }
        return 1
    }

    /** Roughly the PDF page (from 0) text page [n] (from 1) comes from. */
    fun pdfPageNear(n: Int): Int {
        if (shown && n in textPage until textPage + view.columns) return firstPage
        var left = (n - 1).coerceAtLeast(0) / view.columns
        for (i in counts.indices) {
            val k = screens(i)
            if (left < k || i == counts.size - 1) {
                val a = text.startOf(i); val z = text.startOf(i + 1)
                return (a + (z - a) * min(left, k - 1) / k).coerceIn(0, doc.pageCount - 1)
            }
            left -= k
        }
        return 0
    }

    private val count = Runnable {
        val missing = counts.indices.filter { counts[it] == 0 && (!lean || abs(it - section) <= 1) }
        // its neighbours first, so turning on or back finds them ready; then the ones before: they
        // decide the number of the page being read
        view.countPages(missing.sortedBy { if (abs(it - section) <= 1) 0 else if (it < section) 1 else 2 })
    }

    /** The layout changed: start from the counts kept for it, or from nothing. */
    private fun recount() {
        val key = view.layoutKey() + "_" + book.rtl
        if (key != countKey) {
            countKey = key
            view.stopCounting()
            counts = PageCounts.load(act, book.id, key, text.sections) ?: IntArray(text.sections)
            countSoon()
        }
    }

    private fun countSoon() {
        view.removeCallbacks(count)
        if (!exact) view.postDelayed(count, 500)
    }

    /**
     * To save battery: only the sections beside the one being read are counted, and the page numbers
     * stay "about". Counting a whole book means working out the text of every page of it.
     */
    var lean = false
        set(v) {
            if (v == field) return
            field = v
            if (shown) countSoon()
        }

    fun pause() {
        view.removeCallbacks(count)
        view.stopCounting()
        if (countKey.isNotEmpty() && counts.any { it > 0 }) PageCounts.save(act, book.id, countKey, counts, text.starts)
        countKey = ""
    }

    fun resume() {
        if (shown) { recount(); host.onTextMoved(false) }
    }

    fun release() {
        pause()
        view.release()
        text.close()
        val c = act.applicationContext
        val photos = PageCounts.photos(c, book)
        Thread { PageCounts.tidy(c, photos) }.start()
    }

    // ---- bookmarks and highlights ----

    fun setNotes(n: BookNotes) {
        marks = n.bookmarks.toList()
        view.setNotes(
            n.highlights.filter { it.start >= 0 && it.stop >= 0 }.map { arrayOf(it.id, it.color, it.page, min(it.start, it.stop), max(it.start, it.stop)) },
            marks.map { intArrayOf(it.page, it.ch) },
        )
    }

    /** The bookmarks on the words on screen. */
    fun bookmarksHere() = onScreen

    /** A bookmark on the words being read: the first ones on the screen last turned to. */
    fun newBookmark(cb: (Bookmark) -> Unit) = view.firstWords(80) { words ->
        if (shown) cb(Bookmark(page, System.currentTimeMillis(), ch, words))
    }

    // ---- EpubView.Listener ----

    override fun onPosition(chapter: Int, startFrac: Float, endFrac: Float, page: Int, pages: Int, place: Int, seen: EpubView.Seen?) {
        val turned = section != chapter
        section = chapter
        if (seen != null && seen.page >= 0) {
            firstPage = min(seen.page, seen.lastPage)
            lastPage = max(seen.page, seen.lastPage)
            onScreen = seen.shown.mapNotNull { marks.getOrNull(it) }
            // the word being read stays the same after a change of layout, wherever on the screen it is now
            this.page = seen.placePage
            ch = seen.placeCh
        }
        shown = true
        recount()
        val k = view.screen().second
        if (counts[chapter] != k) counts[chapter] = k
        if (lean && turned) countSoon()
        host.onTextMoved(true)
    }

    override fun onCounted(chapter: Int, screens: Int) {
        if (chapter != section) counts[chapter] = screens
        if (exact) PageCounts.save(act, book.id, countKey, counts, text.starts)
        host.onTextMoved(false)
    }

    override fun onMenuTap() = host.onMenuTap()
    override fun onPick(text: String?, anchor: RectF?) = host.onTextPick(text, anchor)
    override fun onMarkTap(id: String, anchor: RectF) = host.onTextMark(id, anchor)
    override fun onFooterTap(icon: Boolean) = host.onTextFooter(icon)
    override fun onPicture(where: String) { text.parse(where)?.let { host.onTextPicture(it.first, it.second) } }
    override fun onNote(where: String) = text.notes(where) { l ->
        act.runOnUiThread { if (!act.isDestroyed && l.isNotEmpty()) host.onTextNotes(l) }
    }
    override fun onExternalLink(url: String) {}
    override fun onLinkJump() {}
    override fun onFailed(message: String) = host.onTextFailed()
    override fun onGone() = host.onTextGone()
    override fun onTextSize(d: Int) = host.onTextSize(d)
}
