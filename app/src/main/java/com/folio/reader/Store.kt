package com.folio.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One PDF in the library. Per-book reading options live here too. */
class Book(
    val id: String,
    var title: String,
    var addedAt: Long,
    var lastOpenedAt: Long = 0,
    var pageCount: Int = 0,
    var page: Int = 0,
    var pageOffset: Float = 0f,
    var encrypted: Boolean = false,
    var rtl: Boolean = false,
    /**
     * The page direction has been settled: Folio looked at the book's language and text once
     * (and turned [rtl] on for an Arabic book), or the reader set it. Never guessed again after.
     */
    var rtlChecked: Boolean = false,
    var coverAlone: Boolean = true,
    /** White margins: 0 = keep, 1 = trim, 2 = tight (also headers, page numbers, footers). */
    var trimLevel: Int = 0,
    /**
     * Trim boxes: 8 floats (l,t,r,b for even pages, then odd pages), all 0/1 when there is
     * nothing to trim, or null if not measured yet. Older 4-float values get re-measured.
     */
    var crop: FloatArray? = null,
    /** Which trim level [crop] was measured for. */
    var cropLevel: Int = 0,
    /** "pdf" or "epub". For EPUB, [page] is the chapter, [pageOffset] how far into it. */
    var format: String = "pdf",
    /** EPUB: overall progress through the book, 0..1. */
    var progressValue: Float = 0f,
    var chapterTitle: String? = null,
    var author: String? = null,
    /** PDF: last page that was on screen (the right page of a spread, the bottom in scroll mode). */
    var endPage: Int = -1,
    /**
     * The word being read, which stays the same however the text is laid out: how many characters
     * into the text of the chapter ([page]) of an EPUB it is, or into page [textPage] of a PDF in
     * Text view. -1 when not known (books last read before 1.9.0).
     */
    var place: Int = -1,
    var textPage: Int = -1,
    /** The reader changed the title or author: the book's own are not put back when it opens. */
    var named: Boolean = false,
    /**
     * This book's own layout, set when the reader changes it while reading: continuous scroll on/off
     * and pages side by side (the same values as [Settings.pages] / [Settings.epubPages]).
     * null = follow the default layout in Settings. The two are always set and cleared together.
     */
    var scrollOverride: Boolean? = null,
    var pagesOverride: Int? = null,
    /**
     * This book's own reading settings from Aa (page colour, warmth, dim, page turn, e-ink, texture,
     * EPUB text), keyed like the [Settings] they stand in for. A missing key follows the default.
     * Values are Int, Boolean or String. Read and changed through [BookSettings].
     */
    val own: MutableMap<String, Any> = mutableMapOf(),
) {
    /** The book keeps some reading settings of its own instead of following the defaults. */
    val ownSettings get() = scrollOverride != null || pagesOverride != null || own.isNotEmpty()

    /** Back to following every default in Settings (the caller saves the book). */
    fun useDefaults() {
        scrollOverride = null
        pagesOverride = null
        own.clear()
    }

    val trim get() = trimLevel > 0
    val isEpub get() = format == "epub"
    val progress: Float get() = if (isEpub) progressValue else if (pageCount <= 0) 0f else (maxOf(page, endPage) + 1f) / pageCount
    val finished: Boolean get() = if (isEpub) progressValue >= 0.995f else pageCount > 0 && maxOf(page, endPage) >= pageCount - 1

    fun toJson(): String = JSONObject().apply {
        put("id", id); put("title", title); put("addedAt", addedAt); put("lastOpenedAt", lastOpenedAt)
        put("pageCount", pageCount); put("page", page); put("pageOffset", pageOffset.toDouble())
        put("encrypted", encrypted); put("rtl", rtl); put("rtlChecked", rtlChecked); put("coverAlone", coverAlone)
        put("trimLevel", trimLevel); put("cropLevel", cropLevel)
        crop?.let { c -> put("crop", JSONArray().apply { c.forEach { put(it.toDouble()) } }) }
        put("format", format); put("progressValue", progressValue.toDouble()); put("endPage", endPage)
        chapterTitle?.let { put("chapterTitle", it) }
        author?.let { put("author", it) }
        if (place >= 0) put("place", place)
        if (textPage >= 0) put("textPage", textPage)
        if (named) put("named", true)
        scrollOverride?.let { put("scrollOverride", it) }
        pagesOverride?.let { put("pagesOverride", it) }
        if (own.isNotEmpty()) put("own", JSONObject().apply { for ((k, v) in own) put(k, v) })
    }.toString()

    companion object {
        fun fromJson(s: String): Book? = try {
            val o = JSONObject(s)
            Book(
                id = o.getString("id"),
                title = o.optString("title", "Untitled"),
                addedAt = o.optLong("addedAt"),
                lastOpenedAt = o.optLong("lastOpenedAt"),
                pageCount = o.optInt("pageCount"),
                page = o.optInt("page"),
                pageOffset = o.optDouble("pageOffset", 0.0).toFloat(),
                encrypted = o.optBoolean("encrypted"),
                rtl = o.optBoolean("rtl"),
                rtlChecked = o.optBoolean("rtlChecked"),
                coverAlone = o.optBoolean("coverAlone", true),
                // older versions stored a plain on/off "trim"
                trimLevel = o.optInt("trimLevel", if (o.optBoolean("trim")) 1 else 0),
                crop = o.optJSONArray("crop")?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } },
                cropLevel = o.optInt("cropLevel", if (o.has("crop")) 1 else 0),
                format = o.optString("format", "pdf"),
                progressValue = o.optDouble("progressValue", 0.0).toFloat(),
                chapterTitle = o.optString("chapterTitle").ifEmpty { null },
                author = o.optString("author").ifEmpty { null },
                endPage = o.optInt("endPage", -1),
                place = o.optInt("place", -1),
                textPage = o.optInt("textPage", -1),
                named = o.optBoolean("named"),
                scrollOverride = if (o.has("scrollOverride")) o.optBoolean("scrollOverride") else null,
                pagesOverride = if (o.has("pagesOverride")) o.optInt("pagesOverride") else null,
                own = o.optJSONObject("own")?.let { j ->
                    j.keys().asSequence().mapNotNull { k ->
                        when (val v = j.opt(k)) {
                            is Boolean, is String -> k to v
                            is Number -> k to v.toInt()
                            else -> null
                        }
                    }.toMap(mutableMapOf())
                } ?: mutableMapOf(),
            )
        } catch (e: Exception) {
            null
        }
    }
}

/** Library index + the private copies of imported PDFs. */
object Library {
    private fun prefs(c: Context) = c.getSharedPreferences("library", Context.MODE_PRIVATE)
    fun booksDir(c: Context) = File(c.filesDir, "books").apply { mkdirs() }
    fun thumbsDir(c: Context) = File(c.filesDir, "thumbs").apply { mkdirs() }
    fun file(c: Context, id: String, format: String = "pdf") = File(booksDir(c), "$id.$format")
    fun file(c: Context, b: Book) = file(c, b.id, b.format)
    fun thumb(c: Context, id: String) = File(thumbsDir(c), "$id.jpg")

    /** The books as last read by [all], each with the words it was read from. */
    private var read: Map<String, Pair<String, Book>> = emptyMap()

    /** [all] has been asked before, so it is quick now. */
    @Volatile var warm = false
        private set

    /**
     * Every book, the latest first. A book that hasn't changed is the same object as the last time:
     * look, don't change it ([get] gives one to change).
     */
    @Synchronized
    fun all(c: Context): List<Book> {
        val files = booksDir(c).list()?.toHashSet() ?: HashSet()
        val now = HashMap<String, Pair<String, Book>>()
        for ((id, v) in prefs(c).all) {
            val json = v as? String ?: continue
            now[id] = read[id]?.takeIf { it.first == json } ?: (json to (Book.fromJson(json) ?: continue))
        }
        read = now
        warm = true
        return now.values.map { it.second }
            .filter { "${it.id}.${it.format}" in files }
            .sortedByDescending { maxOf(it.lastOpenedAt, it.addedAt) }
    }

    fun get(c: Context, id: String): Book? = prefs(c).getString(id, null)?.let(Book::fromJson)

    fun save(c: Context, b: Book) {
        prefs(c).edit().putString(b.id, b.toJson()).apply()
    }

    fun remove(c: Context, id: String) {
        prefs(c).edit().remove(id).apply()
        file(c, id, "pdf").delete()
        file(c, id, "epub").delete()
        thumb(c, id).delete()
        Notes.remove(c, id)
        PageCounts.remove(c, id)
        PlainPdf.remove(id, PdfDoc.plainDir(c))
        Secrets.forget(c, id)
        Session.passwords.remove(id)
    }
}

/** App-wide reading preferences. */
class Settings(c: Context) {
    private val p = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var theme: String
        get() = p.getString("theme", "paper")!!
        set(v) = p.edit().putString("theme", v).apply()
    var warmth: Int
        get() = p.getInt("warmth", 45)
        set(v) = p.edit().putInt("warmth", v).apply()
    var dim: Int
        get() = p.getInt("dim", 4)
        set(v) = p.edit().putInt("dim", v).apply()
    var scrollMode: Boolean
        get() = p.getBoolean("scrollMode", false)
        set(v) = p.edit().putBoolean("scrollMode", v).apply()
    /** 0 = auto (two pages when unfolded), 1 = always one, 2 = always two. */
    var pages: Int
        get() = p.getInt("pages", 0)
        set(v) = p.edit().putInt("pages", v).apply()
    var grayscale: Boolean
        get() = p.getBoolean("grayscale", false)
        set(v) = p.edit().putBoolean("grayscale", v).apply()
    var texture: Boolean
        get() = p.getBoolean("texture", false)
        set(v) = p.edit().putBoolean("texture", v).apply()
    /** 2 = paper curl, 1 = slide, 0 = none (instant, e-ink style). */
    var turnStyle: Int
        get() = p.getInt("turnStyle", if (p.getBoolean("animate", true)) 2 else 0)
        set(v) = p.edit().putInt("turnStyle", v).apply()
    var volumeKeys: Boolean
        get() = p.getBoolean("volumeKeys", true)
        set(v) = p.edit().putBoolean("volumeKeys", v).apply()
    var keepScreenOn: Boolean
        get() = p.getBoolean("keepScreenOn", true)
        set(v) = p.edit().putBoolean("keepScreenOn", v).apply()
    /** Do less while the phone's Battery Saver is on (see [Saver]). */
    var saveBattery: Boolean
        get() = p.getBoolean("saveBattery", true)
        set(v) = p.edit().putBoolean("saveBattery", v).apply()
    // ---- EPUB text settings ----
    /** Text size in percent. */
    var epubZoom: Int
        get() = p.getInt("epubZoom", 100)
        set(v) = p.edit().putInt("epubZoom", v).apply()
    /** 0 = publisher's font, 1 = serif, 2 = sans. */
    var epubFont: Int
        get() = p.getInt("epubFont", 1)
        set(v) = p.edit().putInt("epubFont", v).apply()
    /** 0 = tight, 1 = normal, 2 = loose. */
    var epubSpacing: Int
        get() = p.getInt("epubSpacing", 1)
        set(v) = p.edit().putInt("epubSpacing", v).apply()
    /** 0 = narrow, 1 = normal, 2 = wide. */
    var epubMargins: Int
        get() = p.getInt("epubMargins", 1)
        set(v) = p.edit().putInt("epubMargins", v).apply()
    var epubScroll: Boolean
        get() = p.getBoolean("epubScroll", false)
        set(v) = p.edit().putBoolean("epubScroll", v).apply()
    /** 0 = auto, 1 = one column, 2 = two columns. */
    var epubPages: Int
        get() = p.getInt("epubPages", 0)
        set(v) = p.edit().putInt("epubPages", v).apply()

    // ---- Layout per book ----
    /** Continuous scroll for this book: its own choice, or the default for its format. */
    fun scrollFor(b: Book): Boolean = b.scrollOverride ?: if (b.isEpub) epubScroll else scrollMode
    /** Pages side by side (PDF) or columns (EPUB) for this book: its own choice, or the default. */
    fun pagesFor(b: Book): Int = b.pagesOverride ?: if (b.isEpub) epubPages else pages

    /** Keep [scroll] and [pages] as this book's own layout (the caller saves the book). */
    fun pin(b: Book, scroll: Boolean = scrollFor(b), pages: Int = pagesFor(b)) {
        b.scrollOverride = scroll
        b.pagesOverride = pages
    }

    /** The reading settings for [b]: its own where it has them, the defaults otherwise. */
    fun forBook(c: Context, b: Book) = BookSettings(c, this, b)

    /** Which app "Ask" hands picked text to: an [AiApp] ordinal (0 Claude, 1 ChatGPT, 2 Gemini). */
    var aiApp: Int
        get() = p.getInt("aiApp", 0)
        set(v) = p.edit().putInt("aiApp", v).apply()

    /** "Open with" from another app shows a quick preview sheet first (on by default). */
    var quickPreview: Boolean
        get() = p.getBoolean("quickPreview", true)
        set(v) = p.edit().putBoolean("quickPreview", v).apply()

    /** App colours: 0 = light, 1 = dark, 2 = follow the system. */
    var appTheme: Int
        get() = p.getInt("appTheme", 2)
        set(v) = p.edit().putInt("appTheme", v).apply()

    /** Library sort: 0 = recently read, 1 = title, 2 = progress. */
    var sort: Int
        get() = p.getInt("sort", 0)
        set(v) = p.edit().putInt("sort", v).apply()
    /** Library tab: 0 = all, 1 = reading, 2 = finished. */
    var libTab: Int
        get() = p.getInt("libTab", 0)
        set(v) = p.edit().putInt("libTab", v).apply()
}

/**
 * One book's reading settings, as the Aa panel sees them. Reading gives the book's own value or the
 * default from [Settings]; changing a value keeps it for this book only (and saves the book), so
 * other books go on following the defaults. Volume keys and keeping the screen on are about the
 * phone, not the book, so they stay in [Settings] for every book.
 */
class BookSettings(private val c: Context, private val s: Settings, val book: Book) {
    private inline fun <reified T : Any> own(key: String, default: T): T = book.own[key] as? T ?: default
    private fun keep(key: String, v: Any) {
        book.own[key] = v
        Library.save(c, book)
    }

    var theme: String
        get() = own("theme", s.theme)
        set(v) {
            // a Custom paper keeps its own tone too, so a later default warmth or dim can't change it
            if (v == "custom") {
                if ("warmth" !in book.own) book.own["warmth"] = s.warmth
                if ("dim" !in book.own) book.own["dim"] = s.dim
            }
            keep("theme", v)
        }
    var warmth: Int
        get() = own("warmth", s.warmth)
        set(v) = keep("warmth", v)
    var dim: Int
        get() = own("dim", s.dim)
        set(v) = keep("dim", v)
    var turnStyle: Int
        get() = own("turnStyle", s.turnStyle)
        set(v) = keep("turnStyle", v)
    var grayscale: Boolean
        get() = own("grayscale", s.grayscale)
        set(v) = keep("grayscale", v)
    var texture: Boolean
        get() = own("texture", s.texture)
        set(v) = keep("texture", v)
    var epubZoom: Int
        get() = own("epubZoom", s.epubZoom)
        set(v) = keep("epubZoom", v)
    var epubFont: Int
        get() = own("epubFont", s.epubFont)
        set(v) = keep("epubFont", v)
    var epubSpacing: Int
        get() = own("epubSpacing", s.epubSpacing)
        set(v) = keep("epubSpacing", v)
    var epubMargins: Int
        get() = own("epubMargins", s.epubMargins)
        set(v) = keep("epubMargins", v)
    /** PDF: shown as flowing text instead of its printed pages. */
    var pdfText: Boolean
        get() = own("pdfText", false)
        set(v) = keep("pdfText", v)
    /** Text view: one long page instead of pages to turn. */
    var textScroll: Boolean
        get() = own("textScroll", false)
        set(v) = keep("textScroll", v)
    /** Text view: 1 or 2 pages at a time, 0 = two when the phone is unfolded. */
    var textPages: Int
        get() = own("textPages", s.pagesFor(book).let { if (it in 1..2) it else 0 })
        set(v) = keep("textPages", v)
    /** In Text view the PDF's page numbers lead, instead of those of the text. */
    var pdfNumbers: Boolean
        get() = own("pdfNumbers", false)
        set(v) = keep("pdfNumbers", v)
}

/** Passwords typed during this app session (not persisted unless the user asked). */
object Session {
    val passwords = HashMap<String, String>()
}

/**
 * Remembered PDF passwords, encrypted with an AES-256-GCM key that lives in the
 * Android Keystore (hardware-backed on Samsung phones) and never leaves it.
 */
object Secrets {
    private const val ALIAS = "folio_password_key"
    private fun prefs(c: Context) = c.getSharedPreferences("secrets", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun has(c: Context, id: String) = prefs(c).contains(id)

    /** Returns false if the Keystore refused (then nothing is remembered). */
    fun put(c: Context, id: String, password: String): Boolean {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val ct = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
            val v = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs(c).edit().putString(id, v).apply()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun get(c: Context, id: String): String? {
        val v = prefs(c).getString(id, null) ?: return null
        return try {
            val (iv, ct) = v.split(":").let { Base64.decode(it[0], Base64.NO_WRAP) to Base64.decode(it[1], Base64.NO_WRAP) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    fun forget(c: Context, id: String) {
        // nor may the text of the locked book stay readable on the phone
        if (has(c, id)) PageCounts.removeText(c, id)
        prefs(c).edit().remove(id).apply()
    }
}

/** An error the user should see; [res] is a string resource with the message. */
open class UserError(val res: Int) : Exception()
