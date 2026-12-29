package com.folio.reader

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.min

/** Brings a PDF or EPUB from another app into the library (shared by the library and the quick preview). */
object Importer {
    fun looksLikeBook(head: String) = head.startsWith("PK") || head.contains("%PDF")

    /** Copies the PDF / EPUB into private storage (so it can always be reopened) and returns its id. */
    fun importOne(ctx: Context, uri: Uri): String {
        val name = displayName(ctx, uri)?.replace(Regex("\\.(pdf|epub)$", RegexOption.IGNORE_CASE), "")?.takeIf { it.isNotBlank() } ?: "Untitled"
        val dir = Library.booksDir(ctx)
        val tmp = File(dir, "import-${System.nanoTime()}.tmp")
        copying += tmp.name
        val md = MessageDigest.getInstance("SHA-256")
        val head = ByteArray(1024)
        var headLen = 0
        try {
            val input = ctx.contentResolver.openInputStream(uri) ?: throw UserError(R.string.err_read_file)
            input.use { inp ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (headLen < head.size) {
                            val k = min(n, head.size - headLen)
                            System.arraycopy(buf, 0, head, headLen, k)
                            headLen += k
                            // a file sent as just "data" that is plainly not a book: stop before copying it all
                            if (headLen == head.size && !looksLikeBook(String(head, 0, headLen, Charsets.ISO_8859_1))) throw UserError(R.string.err_not_supported)
                        }
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            val headStr = String(head, 0, headLen, Charsets.ISO_8859_1)
            val format = when {
                headStr.startsWith("PK") && EpubBook.looksLikeEpub(tmp) -> "epub"
                headStr.contains("%PDF") -> "pdf"
                else -> throw UserError(R.string.err_not_supported)
            }
            val id = md.digest().take(8).joinToString("") { "%02x".format(it) }
            val dest = Library.file(ctx, id, format)
            if (dest.exists()) tmp.delete() else if (!tmp.renameTo(dest)) throw UserError(R.string.err_save_file)
            fun saveCover(e: EpubBook) {
                e.coverBitmap(360)?.let { bmp ->
                    try { FileOutputStream(Library.thumb(ctx, id)).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) } } catch (_: Exception) {}
                }
            }
            if (Library.get(ctx, id) == null) {
                var title = name
                var author: String? = null
                var rtl = false
                if (format == "epub") {
                    try {
                        EpubBook.open(dest).use { e ->
                            if (e.title.isNotBlank()) title = e.title
                            author = e.author
                            rtl = try { e.readsRtl() } catch (_: Exception) { false }
                            saveCover(e)
                        }
                    } catch (e: EpubException) {
                        dest.delete()
                        throw e
                    }
                }
                // a PDF's direction is judged from its text the first time it is opened
                Library.save(ctx, Book(id = id, title = title, addedAt = System.currentTimeMillis(), format = format, author = author, rtl = rtl, rtlChecked = format == "epub"))
                // the cover shows in the library straight away (a locked PDF's comes when it is opened)
                if (format == "pdf") PdfDoc.drawCover(dest, Library.thumb(ctx, id))
            } else if (!Library.thumb(ctx, id).exists()) {
                // Added again after a restore: the backup kept its place, highlights and settings,
                // but not the book or its cover, so draw the cover again.
                if (format == "epub") {
                    try { EpubBook.open(dest).use { saveCover(it) } } catch (_: Exception) {}
                } else {
                    PdfDoc.drawCover(dest, Library.thumb(ctx, id))
                }
            }
            return id
        } finally {
            if (tmp.exists()) tmp.delete()
            copying -= tmp.name
        }
    }

    /** The copies being made right now. */
    private val copying: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Copies left half made when Folio was closed in the middle of adding a book: they only take up room. */
    fun sweep(ctx: Context) {
        Library.booksDir(ctx).listFiles { f -> f.name.startsWith("import-") && f.name.endsWith(".tmp") }
            ?.forEach { if (it.name !in copying) it.delete() }
    }

    fun displayName(ctx: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
                if (cur.moveToFirst()) cur.getString(0) else null
            }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment
    }
}

/**
 * Books being added to the library. It goes on by itself, so the library screen may be made anew
 * meanwhile (the phone goes over to dark mode) or be out of sight: the outcome waits for it.
 */
object Adding {
    /** What came of adding [asked] files: the ids of the [added] ones, and what went wrong with another. */
    class Outcome(val asked: Int, val added: List<String>, val error: Int?)

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var running = 0
    /** Goes up when the library is left. */
    private var left = 0
    private val waiting = ArrayList<Outcome>()

    /** Gets the outcomes, on the main thread. Everything here but the copying happens there. */
    var taker: ((Outcome) -> Unit)? = null
        set(v) {
            field = v
            if (v != null) hand()
        }

    val busy get() = running > 0

    fun start(ctx: Context, uris: List<Uri>) {
        val app = ctx.applicationContext
        running++
        val mine = left
        io.execute {
            val added = ArrayList<String>()
            var error: Int? = null
            for (u in uris) {
                try {
                    added += Importer.importOne(app, u)
                } catch (e: UserError) {
                    error = e.res
                } catch (e: Exception) {
                    error = R.string.err_read_file
                }
            }
            main.post {
                running--
                if (mine == left) waiting += Outcome(uris.size, added, error)
                hand()
            }
        }
    }

    private fun hand() {
        while (waiting.isNotEmpty()) (taker ?: return)(waiting.removeAt(0))
    }

    /** The library was left for good: the books are still added, but nothing opens or is said later. */
    fun forget() { waiting.clear(); left++ }
}
