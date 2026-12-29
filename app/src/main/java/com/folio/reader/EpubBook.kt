package com.folio.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import kotlin.math.max

/** A problem with the EPUB itself; [res] is the message to show. */
class EpubException(res: Int) : UserError(res)

/**
 * A read-only view of an EPUB (2 or 3) file: metadata, reading order (spine), table of
 * contents and cover. Content files are streamed straight out of the zip.
 */
class EpubBook private constructor(private val zip: ZipFile) : Closeable, FlowSource {

    class SpineItem(val path: String, val size: Long)
    class TocEntry(val title: String, val path: String, val anchor: String?, val depth: Int)

    override var title = ""
        private set
    var author: String? = null
        private set
    override var spine: List<SpineItem> = emptyList()
        private set
    var toc: List<TocEntry> = emptyList()
        private set
    /** The book's language as its metadata gives it ("ar", "en-GB"...), or null. */
    var language: String? = null
        private set
    /** Page progression the book declares ("rtl" or "ltr"), or null when it leaves it open. */
    private var progression: String? = null
    /** Fixed-layout book: every spine item is one designed page. */
    override var fixedLayout = false
        private set
    var coverPath: String? = null
        private set

    private val mediaTypes = HashMap<String, String>()
    private val spineIndex = HashMap<String, Int>()
    private var starts = DoubleArray(0)
    private var totalSize = 1.0

    override fun spineIndexOf(path: String): Int = spineIndex[path] ?: -1
    override fun open(path: String): InputStream? = zip.getEntry(path)?.let { zip.getInputStream(it) }
    override fun mediaType(path: String): String = mediaTypes[path] ?: guessType(path)

    /** Where chapter [i] starts in the book, 0..1, weighted by text size. */
    override fun chapterStart(i: Int): Double = if (i in starts.indices) starts[i] else 1.0
    override fun chapterWeight(i: Int): Double = if (i in spine.indices) spine[i].size / totalSize else 0.0

    /** Overall progress for being on [page] (0-based) of [pages] in chapter [i]. */
    fun progress(i: Int, page: Int, pages: Int): Float =
        (chapterStart(i) + chapterWeight(i) * ((page + 1).toDouble() / pages.coerceAtLeast(1))).toFloat().coerceIn(0f, 1f)

    /** Inverse of [progress]: which chapter and how far into it. */
    fun locate(progress: Float): Pair<Int, Float> {
        if (spine.isEmpty()) return 0 to 0f
        val p = progress.toDouble().coerceIn(0.0, 1.0)
        var i = spine.size - 1
        while (i > 0 && starts[i] > p) i--
        val w = chapterWeight(i)
        return i to (if (w > 0) ((p - starts[i]) / w).toFloat().coerceIn(0f, 0.999f) else 0f)
    }

    /** The entries of the contents that lead into each spine item, in the order of the contents. */
    private var entries: Map<Int, List<TocEntry>> = emptyMap()

    override fun entriesIn(i: Int): List<TocEntry> = entries[i] ?: emptyList()

    /**
     * The entry of the contents being read in chapter [i]. Several can lead into one file, so it
     * goes by where each begins: [starts] has that for each of [entriesIn], in the same measure as
     * [from] and [to], the first and last thing on screen (-1: not there). The first that begins on
     * screen counts, else the last one before it, else the one the earlier chapters end with.
     */
    override fun entryAt(i: Int, starts: List<Int>?, from: Int, to: Int): TocEntry? {
        val here = entriesIn(i)
        if (here.isNotEmpty()) {
            val known = here.indices.filter { (starts?.getOrNull(it) ?: -1) >= 0 }.sortedBy { starts!![it] }
            if (known.isEmpty()) return here[0]
            if (from < 0) return here[known[0]]
            known.firstOrNull { starts!![it] in from..max(from, to) }?.let { return here[it] }
            known.lastOrNull { starts!![it] < from }?.let { return here[it] }
        }
        for (k in i - 1 downTo 0) entries[k]?.let { return it.last() }
        return null
    }

    /** How long each chapter's text is and where in it the entries of the contents begin, once [readChapter] has read it. */
    private val starting = java.util.concurrent.ConcurrentHashMap<Int, Pair<Int, List<Int>>>()

    /** The chapters [findStarts] needs to look into: those that several entries, or one with a place of its own, lead into. */
    fun chaptersToSearch(): List<Int> = entries.filter { (_, l) -> l.size > 1 || l[0].anchor != null }.keys.sorted()

    /** Find where the entries of chapter [i] begin, for [titleAt]. Reads the chapter: not for the main thread. */
    fun findStarts(i: Int) {
        if (!starting.containsKey(i)) readChapter(i)
    }

    /** Title of the part of the book [share] (0..1) of the way through chapter [i], or null. */
    fun titleAt(i: Int, share: Float): String? = titleOf(i, ((starting[i]?.first ?: 0) * share.coerceIn(0f, 1f)).toInt())

    /** Title of the part of the book that character [ch] of [chapterText] of [i] is in, or null. */
    fun titleOf(i: Int, ch: Int): String? = entryAt(i, starting[i]?.second, ch, ch)?.title

    /** For chapter [i] as a whole; [titleAt] is closer when several entries begin in it. */
    override fun chapterTitle(i: Int): String? = entryAt(i, null, 0, 0)?.title

    fun coverBitmap(maxWidth: Int): Bitmap? {
        val path = coverPath ?: return null
        if (mediaType(path).contains("svg")) return null
        return try {
            // (a bounds-only decode always returns null; the size lands in `bounds`)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val s = open(path) ?: return null
            s.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
            open(path)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Whether pages should turn right to left (Arabic, Hebrew, manga). The direction the book
     * declares wins. Many Arabic EPUBs declare none, so then the book's language decides, and
     * failing that its text. Reads a few chapters, so call it off the main thread.
     */
    fun readsRtl(): Boolean {
        progression?.let { return it == "rtl" }
        if (TextDir.isRtlLanguage(language)) return true
        return TextDir.bookLooksRtl(textSample(), title)
    }

    /** Plain text from a few chapters spread through the book, markup stripped. */
    private fun textSample(): String {
        val n = spine.size
        val picks = (listOf(0, 1, 2) + listOf(n / 3, n / 2, 2 * n / 3)).filter { it in 0 until n }.distinct()
        val sb = StringBuilder()
        for (i in picks) {
            if (sb.length > 12000) break
            val raw = try {
                open(spine[i].path)?.use { s ->
                    val buf = ByteArray(32 * 1024)
                    var len = 0
                    while (len < buf.size) {
                        val k = s.read(buf, len, buf.size - len)
                        if (k < 0) break
                        len += k
                    }
                    buf.copyOf(len).let { TextCode.decode(it, language) }
                }
            } catch (e: Exception) {
                null
            } ?: continue
            sb.append(
                raw.replace(MARKUP_SKIP, " ")
                    .replace(MARKUP_TAG, " ")
                    .replace(MARKUP_ENTITY, " ")
            ).append(' ')
        }
        return sb.toString()
    }

    /**
     * The text of spine item [i] as the reader sees it, for search: the markup, styles and
     * scripts left out and character references decoded. Tags are dropped without a space,
     * as a page's text joins across them (EpubView counts matches in the page the same way).
     */
    fun chapterText(i: Int): String = readChapter(i).first

    /** [chapterText], and where in it each of [entriesIn] begins (-1: its place isn't in the file). */
    fun readChapter(i: Int): Pair<String, List<Int>> {
        val none = "" to emptyList<Int>()
        if (i !in spine.indices) return none
        val raw = try {
            open(spine[i].path)?.use { TextCode.decode(it.readBytes(), language) }
        } catch (e: Exception) {
            null
        } ?: return none
        val marked = raw.replace(MARKUP_COMMENT, "").replace(TEXT_SKIP_EMPTY, "").replace(TEXT_SKIP, "")
        val here = entriesIn(i)
        val ids = here.mapNotNullTo(HashSet()) { it.anchor }
        if (ids.isEmpty()) return decodeEntities(marked.replace(MARKUP_TAG, "")) to here.map { 0 }.also { starting[i] = 1 to it }
        val found = HashMap<String, Int>()
        val sb = StringBuilder(marked.length)
        var last = 0
        for (m in MARKUP_TAG.findAll(marked)) {
            sb.append(decodeEntities(marked.substring(last, m.range.first)))
            last = m.range.last + 1
            for (a in TAG_ID.findAll(m.value)) {
                val id = decodeEntities(a.groupValues[1].ifEmpty { a.groupValues[2] })
                if (id in ids) found.putIfAbsent(id, sb.length)
            }
        }
        sb.append(decodeEntities(marked.substring(last)))
        val at = fromTop(here.map { e -> if (e.anchor == null) 0 else found[e.anchor] ?: -1 })
        starting[i] = sb.length to at
        return sb.toString() to at
    }

    /** A chapter's file as the page is given it: always UTF-8, whatever the book was written in. */
    override fun chapterBytes(path: String): ByteArray? = open(path)?.use { TextCode.toUtf8(it.readBytes(), language) }

    override fun close() {
        try { zip.close() } catch (_: Exception) {}
    }

    // =====================================================================
    // Parsing
    // =====================================================================

    private class Item(val id: String, val path: String, val type: String, val props: String)

    private fun parse() {
        checkDrm()
        var opfPath: String? = null
        val container = open("META-INF/container.xml") ?: throw EpubException(R.string.epub_damaged)
        container.use { xml(it) { p -> if (p.eventType == XmlPullParser.START_TAG && p.name == "rootfile" && opfPath == null) opfPath = p.getAttributeValue(null, "full-path") } }
        val opf = opfPath?.let { normalize(it) } ?: throw EpubException(R.string.epub_damaged)
        val base = dirOf(opf)

        val items = LinkedHashMap<String, Item>()
        val spineIds = ArrayList<String>()
        var tocId: String? = null
        var coverId: String? = null
        var t: String? = null
        val authors = ArrayList<StringBuilder>()
        val roles = ArrayList<String?>()
        var lang: String? = null
        var inTitle = false
        var inCreator = false
        var inLanguage = false
        var inLayoutMeta = false
        val opfStream = open(opf) ?: throw EpubException(R.string.epub_damaged)
        opfStream.use {
            xml(it) { p ->
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "title" -> if (t == null) inTitle = true
                        "creator" -> {
                            inCreator = true
                            authors += StringBuilder()
                            roles += p.getAttributeValue("http://www.idpf.org/2007/opf", "role")?.trim()?.lowercase()
                        }
                        "language" -> if (lang == null) inLanguage = true
                        "meta" -> {
                            if (p.getAttributeValue(null, "name") == "cover") coverId = p.getAttributeValue(null, "content")
                            if (p.getAttributeValue(null, "property") == "rendition:layout") inLayoutMeta = true
                        }
                        "item" -> {
                            val id = p.getAttributeValue(null, "id") ?: ""
                            val href = p.getAttributeValue(null, "href")
                            if (href != null) {
                                val path = resolve(base, href)
                                val type = p.getAttributeValue(null, "media-type") ?: guessType(path)
                                items[id] = Item(id, path, type, p.getAttributeValue(null, "properties") ?: "")
                                mediaTypes[path] = type
                            }
                        }
                        "spine" -> {
                            tocId = p.getAttributeValue(null, "toc")
                            progression = p.getAttributeValue(null, "page-progression-direction")?.trim()?.lowercase()
                                ?.takeIf { it == "rtl" || it == "ltr" }
                        }
                        "itemref" -> p.getAttributeValue(null, "idref")?.let { id -> spineIds += id }
                    }
                    XmlPullParser.TEXT -> {
                        if (inTitle) t = (t ?: "") + p.text
                        if (inCreator) authors.last().append(p.text)
                        if (inLanguage) lang = (lang ?: "") + p.text
                        if (inLayoutMeta && p.text.trim() == "pre-paginated") fixedLayout = true
                    }
                    XmlPullParser.END_TAG -> when (p.name) {
                        "title" -> inTitle = false
                        "creator" -> inCreator = false
                        "language" -> inLanguage = false
                        "meta" -> inLayoutMeta = false
                    }
                }
            }
        }
        title = t?.trim()?.replace(Regex("\\s+"), " ") ?: ""
        author = authorLine(authors.map { it.toString() }, roles)
        language = lang?.trim()?.takeIf { it.isNotEmpty() }

        val sp = ArrayList<SpineItem>()
        for (id in spineIds) {
            val item = items[id] ?: continue
            val entry = zip.getEntry(item.path) ?: continue
            if (!(item.type.contains("html") || item.type.contains("xml") || item.type.contains("svg"))) continue
            spineIndex[item.path] = sp.size
            sp += SpineItem(item.path, entry.size.coerceAtLeast(512))
        }
        if (sp.isEmpty()) throw EpubException(R.string.epub_no_chapters)
        spine = sp
        totalSize = sp.sumOf { it.size.toDouble() }.coerceAtLeast(1.0)
        starts = DoubleArray(sp.size)
        var acc = 0.0
        for (i in sp.indices) { starts[i] = acc / totalSize; acc += sp[i].size }

        coverPath = items.values.firstOrNull { "cover-image" in it.props.split(' ') }?.path
            ?: coverId?.let { items[it] }?.takeIf { it.type.startsWith("image/") }?.path
            ?: items.values.firstOrNull { it.type.startsWith("image/") && (it.id.contains("cover", true) || it.path.contains("cover", true)) }?.path

        val nav = items.values.firstOrNull { "nav" in it.props.split(' ') }
        toc = try {
            when {
                nav != null -> parseNav(nav.path).ifEmpty { tocId?.let { items[it] }?.let { parseNcx(it.path) } ?: emptyList() }
                tocId != null && items[tocId] != null -> parseNcx(items[tocId]!!.path)
                else -> items.values.firstOrNull { it.type.contains("ncx") }?.let { parseNcx(it.path) } ?: emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
        toc = mend(toc)
        val byChapter = LinkedHashMap<Int, ArrayList<TocEntry>>()
        for (e in toc) spineIndex[e.path]?.let { byChapter.getOrPut(it) { ArrayList() } += e }
        entries = byChapter
    }

    /** Entries whose file name differs from the real one only in capitals or folder still find it. */
    private fun mend(toc: List<TocEntry>): List<TocEntry> {
        if (toc.all { it.path in spineIndex }) return toc
        val whole = spine.groupBy { it.path.lowercase() }
        val names = spine.groupBy { it.path.substringAfterLast('/').lowercase() }
        return toc.map { e ->
            if (e.path in spineIndex) return@map e
            val low = e.path.lowercase()
            // a file that is there but not in the reading order is another matter: see [reachable]
            val real = whole[low]?.singleOrNull() ?: if (zip.getEntry(e.path) == null) names[low.substringAfterLast('/')]?.singleOrNull() else null
            if (real == null) e else TocEntry(e.title, real.path, e.anchor, e.depth)
        }
    }

    /**
     * [e] itself, or for an entry that leads to no page of the book (a file left out of the
     * reading order) the next one that does, else the one before.
     */
    fun reachable(e: TocEntry): TocEntry? {
        if (e.path in spineIndex) return e
        val at = toc.indexOf(e)
        if (at < 0) return null
        return toc.drop(at + 1).firstOrNull { it.path in spineIndex } ?: toc.take(at).lastOrNull { it.path in spineIndex }
    }

    /** EPUB 3 navigation document: the <nav epub:type="toc"> list. */
    private fun parseNav(path: String): List<TocEntry> {
        val dir = dirOf(path)
        val out = ArrayList<TocEntry>()
        val stream = open(path) ?: return out
        var navDepth = 0
        var inToc = false
        var tocNavDepth = -1
        var olDepth = 0
        var href: String? = null
        val text = StringBuilder()
        var inA = false
        stream.use {
            xml(it) { p ->
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "nav" -> {
                            navDepth++
                            val type = p.getAttributeValue("http://www.idpf.org/2007/ops", "type") ?: p.getAttributeValue(null, "type") ?: ""
                            if (!inToc && out.isEmpty() && ("toc" in type.split(' ') || type.isEmpty())) { inToc = true; tocNavDepth = navDepth }
                        }
                        "ol" -> if (inToc) olDepth++
                        "a" -> if (inToc) { inA = true; href = p.getAttributeValue(null, "href"); text.setLength(0) }
                    }
                    XmlPullParser.TEXT -> if (inA) text.append(p.text)
                    XmlPullParser.END_TAG -> when (p.name) {
                        "a" -> if (inA) {
                            inA = false
                            val h = href
                            val label = text.toString().trim().replace(Regex("\\s+"), " ")
                            if (h != null && label.isNotEmpty() && !h.startsWith("http")) {
                                out += TocEntry(label, resolve(dir, h), h.substringAfter('#', "").ifEmpty { null }, (olDepth - 1).coerceAtLeast(0))
                            }
                        }
                        "ol" -> if (inToc) olDepth--
                        "nav" -> { if (inToc && navDepth == tocNavDepth) inToc = false; navDepth-- }
                    }
                }
            }
        }
        return out
    }

    /** EPUB 2 NCX table of contents. */
    private fun parseNcx(path: String): List<TocEntry> {
        val dir = dirOf(path)
        val out = ArrayList<TocEntry>()
        val stream = open(path) ?: return out
        var depth = 0
        var inText = false
        var inNavMap = false
        var label = StringBuilder()
        stream.use {
            xml(it) { p ->
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "navMap" -> inNavMap = true
                        "navPoint" -> if (inNavMap) { depth++; label = StringBuilder() }
                        "text" -> if (inNavMap) inText = true
                        "content" -> if (inNavMap) {
                            val src = p.getAttributeValue(null, "src")
                            val l = label.toString().trim().replace(Regex("\\s+"), " ")
                            if (src != null && l.isNotEmpty()) out += TocEntry(l, resolve(dir, src), src.substringAfter('#', "").ifEmpty { null }, (depth - 1).coerceAtLeast(0))
                        }
                    }
                    XmlPullParser.TEXT -> if (inText) label.append(p.text)
                    XmlPullParser.END_TAG -> when (p.name) {
                        "text" -> inText = false
                        "navPoint" -> if (inNavMap) depth--
                        "navMap" -> inNavMap = false
                    }
                }
            }
        }
        return out
    }

    /** Refuse DRM-protected books up front (font obfuscation alone is fine). */
    private fun checkDrm() {
        if (zip.getEntry("META-INF/rights.xml") != null || zip.getEntry("META-INF/sinf.xml") != null) {
            throw EpubException(R.string.epub_drm)
        }
        val enc = open("META-INF/encryption.xml") ?: return
        val fontOnly = setOf("http://www.idpf.org/2008/embedding", "http://ns.adobe.com/pdf/enc#RC")
        var drm = false
        try {
            enc.use {
                xml(it) { p ->
                    if (p.eventType == XmlPullParser.START_TAG && p.name == "EncryptionMethod") {
                        val alg = p.getAttributeValue(null, "Algorithm") ?: ""
                        if (alg !in fontOnly) drm = true
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (drm) throw EpubException(R.string.epub_drm)
    }

    companion object {
        private val TAG_ID = Regex("\\s(?:id|name|xml:id)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')", RegexOption.IGNORE_CASE)

        /** An entry that begins within the first few lines (after a picture, or a line with the book's name) has the chapter from its top. */
        fun fromTop(starts: List<Int>): List<Int> {
            val first = starts.filter { it >= 0 }.minOrNull() ?: return starts
            return if (first in 1..300) starts.map { if (it == first) 0 else it } else starts
        }

        /**
         * The authors in one line. Translators, illustrators and others named beside an author
         * (by their role) are left out.
         */
        fun authorLine(names: List<String>, roles: List<String?>): String? {
            val all = names.mapIndexed { i, s -> s.trim().replace(Regex("\\s+"), " ") to roles.getOrNull(i) }.filter { it.first.isNotEmpty() }
            val main = all.filter { it.second.isNullOrEmpty() || it.second == "aut" }.ifEmpty { all }
            return main.map { it.first }.distinct().joinToString(", ").ifEmpty { null }
        }

        /** The <head> (title, styles) and any scripts or styles: not part of the readable text. */
        private val MARKUP_SKIP = Regex("<(head|style|script)\\b.*?</\\1\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val MARKUP_TAG = Regex("<[^>]*>")
        private val MARKUP_ENTITY = Regex("&#?\\w{1,10};")
        // for search: head, styles and scripts (written out, or as empty tags), and comments
        private val TEXT_SKIP_EMPTY = Regex("<(head|style|script|noscript)\\b[^>]*/>", RegexOption.IGNORE_CASE)
        private val TEXT_SKIP = Regex("<(head|style|script|noscript)\\b.*?</\\1\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val MARKUP_COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
        private val NAMED = mapOf(
            "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0",
            "shy" to "\u00AD", "mdash" to "\u2014", "ndash" to "\u2013", "hellip" to "\u2026",
            "lsquo" to "\u2018", "rsquo" to "\u2019", "ldquo" to "\u201C", "rdquo" to "\u201D",
            "laquo" to "\u00AB", "raquo" to "\u00BB", "copy" to "\u00A9", "reg" to "\u00AE",
            "trade" to "\u2122", "middot" to "\u00B7", "bull" to "\u2022", "deg" to "\u00B0",
            "zwnj" to "\u200C", "zwj" to "\u200D", "lrm" to "\u200E", "rlm" to "\u200F",
        )

        /** Character references (&amp;amp;, &amp;#1575;, &amp;#x627;) to the characters they stand for. */
        fun decodeEntities(s: String): String = if ('&' !in s) s else MARKUP_ENTITY.replace(s) { m ->
            val v = m.value
            val body = v.substring(1, v.length - 1)
            val cp = when {
                body.startsWith("#x") || body.startsWith("#X") -> body.substring(2).toIntOrNull(16)
                body.startsWith("#") -> body.substring(1).toIntOrNull()
                else -> null
            }
            when {
                cp != null && Character.isValidCodePoint(cp) -> String(Character.toChars(cp))
                cp != null -> v
                else -> NAMED[body] ?: v
            }
        }

        fun open(file: File): EpubBook {
            val zip = try { ZipFile(file) } catch (e: Exception) { throw EpubException(R.string.epub_invalid) }
            try {
                val b = EpubBook(zip)
                b.parse()
                return b
            } catch (e: EpubException) {
                zip.close(); throw e
            } catch (e: Exception) {
                zip.close(); throw EpubException(R.string.epub_unreadable)
            }
        }

        /** True if [file] is a zip that looks like an EPUB. */
        fun looksLikeEpub(file: File): Boolean = try {
            ZipFile(file).use { z -> z.getEntry("META-INF/container.xml") != null }
        } catch (e: Exception) {
            false
        }

        fun resolve(baseDir: String, href: String): String {
            val decoded = Uri.decode(href.substringBefore('#').substringBefore('?'))
            if (decoded.startsWith("/")) return normalize(decoded)
            return normalize(if (baseDir.isEmpty()) decoded else "$baseDir/$decoded")
        }

        fun normalize(path: String): String {
            val out = ArrayList<String>()
            for (seg in path.split('/')) when (seg) {
                "", "." -> {}
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out += seg
            }
            return out.joinToString("/")
        }

        fun dirOf(path: String) = path.substringBeforeLast('/', "")

        fun guessType(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "xhtml", "xht", "xml" -> "application/xhtml+xml"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ncx" -> "application/x-dtbncx+xml"
            "js" -> "text/javascript"
            else -> "application/octet-stream"
        }

        private inline fun xml(input: InputStream, handle: (XmlPullParser) -> Unit) {
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
            p.setInput(input, null)
            while (true) {
                handle(p)
                if (p.eventType == XmlPullParser.END_DOCUMENT) break
                try {
                    p.next()
                } catch (e: Exception) {
                    break // keep whatever was parsed before the error
                }
            }
        }
    }
}
