package com.folio.reader

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LibraryActivity : Activity() {

    private companion object {
        const val REQ_OPEN = 7
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var c: CalmColors
    private lateinit var settings: Settings

    private lateinit var root: FrameLayout
    private lateinit var content: LinearLayout
    private lateinit var countLabel: TextView
    private lateinit var search: InputPill
    private lateinit var continueHost: FrameLayout
    private lateinit var tabs: Segmented
    private lateinit var gridLabel: TextView
    private lateinit var grid: LinearLayout
    private lateinit var emptyHost: FrameLayout
    private lateinit var openButton: View

    private var books: List<Book> = emptyList()
    private var query = ""
    private val thumbs = object : android.util.LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 10).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private var lastOpenAt = 0L
    private var statusScrim: View? = null
    private val loading = HashSet<String>()
    /** Cover views currently on screen, so a thumbnail can be dropped in when it loads. */
    private val coverViews = HashMap<String, MutableList<Pair<ImageView, View>>>()
    private var busy: CalmDialog? = null
    private var bottomInset = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CalmType.init(this)
        settings = Settings(this)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        c = CalmColors(night)
        window.setDecorFitsSystemWindows(false)
        window.decorView.setBackgroundColor(c.bg)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        buildUi()
        window.insetsController?.setSystemBarsAppearance(if (night) 0 else mask, mask)
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (c.dark) 0 else mask, mask)
        refresh()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // folding / unfolding changes how many books fit in a row
        content.post { renderGrid() }
    }

    override fun onDestroy() {
        super.onDestroy()
        busy?.dismiss()
        io.shutdown()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_OPEN || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let(uris::add) }
        if (uris.isEmpty()) data.data?.let(uris::add)
        if (uris.isNotEmpty()) importUris(uris)
    }

    // =====================================================================
    // Layout
    // =====================================================================

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(c.bg) }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            // no fillViewport: the content keeps its natural height even when it is shorter than the screen
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(120))
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        statusScrim = View(this).apply { setBackgroundColor(Themes.withAlpha(c.bg, 0xEB)) }
        root.addView(statusScrim, FrameLayout.LayoutParams(MATCH_PARENT, 0, Gravity.TOP))

        // header: spaced caption, big light title, count
        content.addView(calmText("F O L I O", 12f, c.text2, CalmType.medium).apply { letterSpacing = 0.3f })
        content.addView(calmText("Library", 38f, c.text, CalmType.light).apply {
            setPadding(0, dp(10), 0, 0)
        })
        countLabel = calmText("", 14f, c.text2).apply { setPadding(0, dp(8), 0, 0) }
        content.addView(countLabel)

        // search pill with a sort button
        search = InputPill(this, c, LineIcon.Kind.SEARCH, "Search your books…", LineIcon.Kind.TUNE) { showSort() }
        search.edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim() ?: ""
                content.removeCallbacks(searchTask)
                content.postDelayed(searchTask, 180)
            }
        })
        content.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })

        continueHost = FrameLayout(this).apply { clipChildren = false }
        content.addView(continueHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        tabs = Segmented(
            this, c,
            listOf(LineIcon.Kind.GRID to "All", LineIcon.Kind.BOOK to "Reading", LineIcon.Kind.CHECK_CIRCLE to "Finished"),
            settings.libTab.coerceIn(0, 2),
        ) { settings.libTab = it; renderGrid() }
        content.addView(tabs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(24) })

        gridLabel = sectionLabel(c, "")
        content.addView(gridLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(28); bottomMargin = dp(14) })

        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        content.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        emptyHost = FrameLayout(this)
        content.addView(emptyHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        openButton = primaryButton(c, "Open book", LineIcon.Kind.PLUS) { pickPdf() }.apply { soften(c, 8f) }
        root.addView(openButton, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))

        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            content.setPadding(b.left + dp(20), b.top + dp(24), b.right + dp(20), b.bottom + dp(120))
            statusScrim?.let { v -> v.layoutParams = (v.layoutParams as FrameLayout.LayoutParams).apply { height = b.top } }
            bottomInset = b.bottom
            (openButton.layoutParams as FrameLayout.LayoutParams).apply {
                rightMargin = b.right + dp(20)
                bottomMargin = b.bottom + dp(20)
                openButton.layoutParams = this
            }
            insets
        }
    }

    private val searchTask = Runnable { renderGrid() }

    private fun notice(title: String, message: String? = null, ok: Boolean = true) {
        Notice.show(root, c, title, message, ok, offsetPx = bottomInset + dp(76))
    }

    // =====================================================================
    // Data
    // =====================================================================

    private fun isFinished(b: Book) = b.finished

    /** "Page 12 of 300" for PDFs; the chapter for EPUBs. */
    private fun whereLine(b: Book): String = when {
        b.isEpub -> b.chapterTitle ?: "${(b.progressValue * 100).roundToInt()}% read"
        else -> "Page ${b.page + 1} of ${b.pageCount}"
    }
    private fun isReading(b: Book) = b.lastOpenedAt > 0 && !isFinished(b)

    private fun refresh() {
        books = Library.all(this)
        val reading = books.count(::isReading)
        countLabel.text = when (books.size) {
            0 -> "No books yet"
            1 -> if (reading == 1) "1 book · reading it now" else "1 book"
            else -> "${books.size} books" + if (reading > 0) " · $reading in progress" else ""
        }
        renderGrid()
    }

    private fun renderContinue() {
        continueHost.removeAllViews()
        val b = books.filter(::isReading).maxByOrNull { it.lastOpenedAt } ?: return
        if (query.isNotEmpty()) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBackground(c, 24f)
            soften(c, 3f)
            setPadding(dp(14), dp(14), dp(16), dp(14))
            pressable(c, dpf(24f))
            setOnClickListener { openBook(b.id) }
            setOnLongClickListener { bookOptions(b); true }
        }
        card.addView(cover(b, 12f), LinearLayout.LayoutParams(dp(64), dp(92)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(12), 0) }
        col.addView(calmText("CONTINUE READING", 10.5f, c.accent, CalmType.semibold).apply { letterSpacing = 0.16f })
        col.addView(calmText(b.title, 17f, c.text, CalmType.semibold).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(6), 0, 0)
        })
        col.addView(calmText(whereLine(b), 13f, c.text2).apply { setPadding(0, dp(5), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        col.addView(progressRow(b.progress), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        card.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        card.addView(circleButton(c, LineIcon.Kind.ARROW_RIGHT, filled = true, raised = false) { openBook(b.id) })
        continueHost.addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })
    }

    private fun renderGrid() {
        if (!::grid.isInitialized) return
        val tab = tabs.selected
        val q = query.lowercase()
        var list = books.filter { q.isEmpty() || it.title.lowercase().contains(q) }
        list = when (tab) {
            1 -> list.filter(::isReading)
            2 -> list.filter(::isFinished)
            else -> list
        }
        list = when (settings.sort) {
            1 -> list.sortedBy { it.title.lowercase() }
            2 -> list.sortedByDescending { it.progress }
            else -> list.sortedByDescending { max(it.lastOpenedAt, it.addedAt) }
        }
        gridLabel.text = (when (tab) { 1 -> "Reading"; 2 -> "Finished"; else -> "All books" } + "  ·  ${list.size}").uppercase()
        coverViews.clear()
        renderContinue()

        grid.removeAllViews()
        emptyHost.removeAllViews()
        openButton.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        gridLabel.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        tabs.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        search.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        if (books.isEmpty()) { emptyHost.addView(emptyCard()); return }
        if (list.isEmpty()) {
            emptyHost.addView(calmText(
                if (query.isNotEmpty()) "No books match “$query”." else if (tab == 1) "Nothing in progress." else "No finished books yet.",
                15f, c.text2,
            ).apply { gravity = Gravity.CENTER; setPadding(dp(16), dp(32), dp(16), dp(32)) })
            return
        }
        val widthDp = (resources.configuration.screenWidthDp - 40).coerceAtLeast(200)
        val cols = (widthDp / 168).coerceIn(2, 8)
        val gap = dp(14)
        var row: LinearLayout? = null
        list.forEachIndexed { i, b ->
            if (i % cols == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
                grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (i > 0) topMargin = gap })
            }
            row!!.addView(bookCard(b), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (i % cols != 0) marginStart = gap
            })
        }
        // keep the last row's cards the same width as the others
        val rest = list.size % cols
        if (rest != 0) for (k in rest until cols) row!!.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = gap })
    }

    private fun progressRow(progress: Float): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(CalmProgress(context, c, 6).apply { this.progress = progress }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(calmText("${(progress * 100).roundToInt()}%", 12f, c.text2, CalmType.medium).apply { setPadding(dp(10), 0, 0, 0) })
    }

    private fun bookCard(b: Book): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 22f)
            soften(c, 3f)
            setPadding(dp(10), dp(10), dp(10), dp(14))
            pressable(c, dpf(22f))
            setOnClickListener { openBook(b.id) }
            setOnLongClickListener { bookOptions(b); true }
        }
        val frame = AspectFrame(this, 1.42f)
        val coverView = cover(b, 14f)
        frame.addView(coverView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (b.encrypted) {
            val lock = FrameLayout(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(c.card) }
                soften(c, 2f)
                addView(icon(LineIcon.Kind.LOCK, c.accent, 15), FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER))
            }
            frame.addView(lock, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
        }
        card.addView(frame, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), 0, dp(4), 0) }
        inner.addView(calmText(b.title, 14.5f, c.text, CalmType.medium).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(12), 0, 0)
        })
        val meta = when {
            b.lastOpenedAt == 0L -> if (b.isEpub) (b.author ?: "EPUB") else if (b.pageCount == 0) "New" else "${b.pageCount} pages"
            b.pageCount == 0 -> "New"
            isFinished(b) -> "Finished"
            else -> whereLine(b)
        }
        inner.addView(calmText(meta, 12.5f, c.text2).apply { setPadding(0, dp(4), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (b.pageCount > 0 && b.lastOpenedAt > 0) {
            inner.addView(progressRow(b.progress), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        card.addView(inner)
        return card
    }

    /** Rounded cover: the rendered first page, or a soft colour block with the title. */
    private fun cover(b: Book, radiusDp: Float): FrameLayout {
        val f = FrameLayout(this).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpf(radiusDp))
                }
            }
            clipToOutline = true
        }
        val palette = intArrayOf(c.accent, c.moss, c.sand, 0xFF8E9F90.toInt(), 0xFFB5A898.toInt())
        val bg = palette[(b.id.hashCode() and 0x7fffffff) % palette.size]
        val placeholder = calmText(b.title, 14f, if (bg == c.accent || bg == 0xFF8E9F90.toInt()) Color.WHITE else 0xFF2A2620.toInt(), CalmType.medium).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(bg)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        f.addView(placeholder, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        f.addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val bm = thumbFor(b)
        if (bm != null) img.setImageBitmap(bm) else img.visibility = View.GONE
        coverViews.getOrPut(b.id) { ArrayList() }.add(img to placeholder)
        return f
    }

    private fun emptyCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBackground(c, 26f)
            soften(c, 3f)
            setPadding(dp(24), dp(32), dp(24), dp(28))
        }
        card.addView(iconBadge(c, LineIcon.Kind.BOOK, 64), LinearLayout.LayoutParams(dp(64), dp(64)))
        card.addView(calmText("Your library is empty", 20f, c.text, CalmType.semibold).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(18), 0, 0)
        })
        card.addView(calmText(
            "Open a PDF or EPUB to start reading — or choose Folio from “Open with” in Files, email or WhatsApp.",
            14.5f, c.text2,
        ).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) })
        card.addView(primaryButton(c, "Open a book", LineIcon.Kind.ARROW_RIGHT) { pickPdf() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(24) })
        return FrameLayout(this).apply {
            setPadding(0, dp(28), 0, 0)
            addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    // =====================================================================
    // Actions
    // =====================================================================

    private fun openBook(id: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastOpenAt < 800) return
        lastOpenAt = now
        val epub = Library.get(this, id)?.isEpub == true
        val cls = if (epub) EpubReaderActivity::class.java else ReaderActivity::class.java
        startActivity(Intent(this, cls).putExtra(ReaderActivity.EXTRA_ID, id))
    }

    private fun showSort() {
        val s = settings.sort
        CalmDialog(this, c, sheet = true)
            .label("Sort books by")
            .row(LineIcon.Kind.CLOCK, "Recently read", selected = s == 0) { settings.sort = 0; renderGrid() }
            .row(LineIcon.Kind.SORT, "Title", "A to Z", selected = s == 1) { settings.sort = 1; renderGrid() }
            .row(LineIcon.Kind.CHECK_CIRCLE, "Progress", "Furthest along first", selected = s == 2) { settings.sort = 2; renderGrid() }
            .show()
    }

    private fun bookOptions(b: Book) {
        val d = CalmDialog(this, c, sheet = true)
            .title(b.title)
            .message(if (b.lastOpenedAt > 0 && b.pageCount > 0) whereLine(b) else "Not opened yet")
        d.row(LineIcon.Kind.BOOK, "Open") { openBook(b.id) }
        if (Secrets.has(this, b.id)) {
            d.row(LineIcon.Kind.KEY, "Forget saved password", "You'll be asked for it next time") {
                Secrets.forget(this, b.id)
                Session.passwords.remove(b.id)
                notice("Password forgotten", "Folio will ask for it next time.")
            }
        }
        d.row(LineIcon.Kind.TRASH, "Remove from library", "Your original file is not touched") { confirmRemove(b) }
        d.show()
    }

    private fun confirmRemove(b: Book) {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.TRASH)
            .title("Remove “${b.title}”?")
            .message("Folio's copy, your reading position and the saved password will be deleted. The original file stays where it is.")
            .actions("Cancel", primary = "Remove", primaryIcon = null) {
                Library.remove(this, b.id)
                thumbs.remove(b.id)
                refresh()
                notice("Removed", "“${b.title}” is no longer in your library.")
            }
            .show()
    }

    private fun pickPdf() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "application/epub+zip"))
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_OPEN)
    }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri != null) {
            importUris(listOf(uri))
            setIntent(Intent(Intent.ACTION_MAIN)) // don't import it again if the activity is recreated
        }
    }

    private fun importUris(uris: List<Uri>) {
        showBusy()
        io.execute {
            val added = ArrayList<String>()
            var error: String? = null
            for (u in uris) {
                try {
                    added += importOne(u)
                } catch (e: Exception) {
                    error = e.message ?: e.toString()
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                hideBusy()
                refresh()
                if (error != null) notice("Couldn't add that file", error, ok = false)
                if (added.size == 1) openBook(added[0])
                else if (added.size > 1) notice("All set!", "${added.size} books were added to your library.")
            }
        }
    }

    /** Copies the PDF / EPUB into private storage (so it can always be reopened) and returns its id. */
    private fun importOne(uri: Uri): String {
        val name = displayName(uri)?.replace(Regex("\\.(pdf|epub)$", RegexOption.IGNORE_CASE), "")?.takeIf { it.isNotBlank() } ?: "Untitled"
        val dir = Library.booksDir(this)
        val tmp = File(dir, "import-${System.nanoTime()}.tmp")
        val md = MessageDigest.getInstance("SHA-256")
        val head = ByteArray(1024)
        var headLen = 0
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("Can't read the file.")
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
                else -> throw IOException("Folio opens PDF and EPUB files.")
            }
            val id = md.digest().take(8).joinToString("") { "%02x".format(it) }
            val dest = Library.file(this, id, format)
            if (dest.exists()) tmp.delete() else if (!tmp.renameTo(dest)) throw IOException("Couldn't save the file.")
            if (Library.get(this, id) == null) {
                var title = name
                var author: String? = null
                var rtl = false
                if (format == "epub") {
                    try {
                        EpubBook.open(dest).use { e ->
                            if (e.title.isNotBlank()) title = e.title
                            author = e.author
                            rtl = e.rtl
                            e.coverBitmap(360)?.let { bmp ->
                                try { FileOutputStream(Library.thumb(this, id)).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) } } catch (_: Exception) {}
                            }
                        }
                    } catch (e: EpubException) {
                        dest.delete()
                        throw IOException(e.message)
                    }
                }
                Library.save(this, Book(id = id, title = title, addedAt = System.currentTimeMillis(), format = format, author = author, rtl = rtl))
            }
            return id
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
                if (cur.moveToFirst()) cur.getString(0) else null
            }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment
    }

    private fun showBusy() {
        if (busy != null) return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ProgressBar(this@LibraryActivity).apply { indeterminateTintList = ColorStateList.valueOf(c.accent) }, LinearLayout.LayoutParams(dp(34), dp(34)))
            addView(calmText("Adding to your library…", 16f, c.text, CalmType.medium).apply { setPadding(dp(18), 0, 0, 0) })
        }
        busy = CalmDialog(this, c).add(row, 0).apply { dialog.setCancelable(false) }.show()
    }

    private fun hideBusy() {
        busy?.dismiss()
        busy = null
    }

    private fun thumbFor(b: Book): Bitmap? {
        thumbs.get(b.id)?.let { return it }
        val f = Library.thumb(this, b.id)
        if (f.exists() && loading.add(b.id)) {
            io.execute {
                val bm = BitmapFactory.decodeFile(f.path)
                runOnUiThread {
                    loading.remove(b.id)
                    if (bm != null && !isDestroyed) {
                        thumbs.put(b.id, bm)
                        coverViews[b.id]?.forEach { (img, _) -> img.setImageBitmap(bm); img.visibility = View.VISIBLE }
                    }
                }
            }
        }
        return null
    }
}
