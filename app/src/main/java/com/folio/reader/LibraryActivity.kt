package com.folio.reader

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Point
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.Collator
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LibraryActivity : Activity() {

    private companion object {
        const val REQ_OPEN = 7
        const val STATE_QUERY = "query"
        const val STATE_SCROLL = "scroll"
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var c: CalmColors
    private lateinit var settings: Settings

    private lateinit var root: FrameLayout
    private lateinit var scroll: RoomyScrollView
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
        if (savedInstanceState == null) handleIntent(intent) else restore(savedInstanceState)
    }

    /** The screen is made anew when the phone goes dark, say: the words searched for and the place come back. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_QUERY, search.edit.text.toString())
        outState.putInt(STATE_SCROLL, scroll.scrollY)
    }

    private fun restore(state: Bundle) {
        val typed = state.getString(STATE_QUERY).orEmpty()
        if (typed.isNotEmpty()) {
            search.edit.setText(typed)
            search.edit.setSelection(typed.length)
            query = typed.trim()
        }
        val y = state.getInt(STATE_SCROLL)
        if (y <= 0) return
        // the books are put in a little at a time: wait until they reach that far, or are all there
        content.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (b - t - scroll.height < y && !filled) return
                content.removeOnLayoutChangeListener(this)
                scroll.post { scroll.scrollTo(0, y) }
            }
        })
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
        if (Adding.busy) showBusy()
        Adding.taker = ::onAdded
    }

    override fun onPause() {
        super.onPause()
        Adding.taker = null
    }

    /** Out of sight and memory is wanted: the covers go, and come back from their files with [refresh]. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) return
        thumbs.evictAll()
        for (l in coverViews.values) for ((img, _) in l) { img.setImageDrawable(null); img.visibility = View.GONE }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // folding / unfolding changes how many books fit in a row
        content.post { renderGrid() }
    }

    override fun onDestroy() {
        super.onDestroy()
        busy?.dismiss()
        if (isFinishing) Adding.forget()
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
        scroll = RoomyScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            // no fillViewport: the content keeps its natural height even when it is shorter than the screen
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(20), dp(24), dp(20), dp(120))
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        statusScrim = View(this).apply { setBackgroundColor(Themes.withAlpha(c.bg, 0xEB)) }
        root.addView(statusScrim, FrameLayout.LayoutParams(MATCH_PARENT, 0, Gravity.TOP))

        // header: spaced caption, big light title, count
        // first row: the spaced-out brand on one side, the settings button on the other
        val brandRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        brandRow.addView(calmText("F O L I O", 12f, c.text2, CalmType.medium).apply { letterSpacing = 0.3f }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        brandRow.addView(circleButton(c, LineIcon.Kind.SETTINGS) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }.apply { contentDescription = getString(R.string.settings) })
        content.addView(brandRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(calmText(getString(R.string.library), 38f, c.text, CalmType.light).apply {
            setPaddingRelative(0, dp(10), 0, 0)
        })
        countLabel = calmText("", 14f, c.text2).apply { setPaddingRelative(0, dp(8), 0, 0) }
        content.addView(countLabel)

        // search pill with a sort button
        search = InputPill(this, c, LineIcon.Kind.SEARCH, getString(R.string.search_books), LineIcon.Kind.TUNE) { showSort() }
        search.edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim() ?: ""
                content.removeCallbacks(searchTask)
                content.postDelayed(searchTask, 180)
            }
        })
        search.maxWidthPx = dp(520)
        search.getChildAt(search.childCount - 1).contentDescription = getString(R.string.sort_by)
        search.onEscape = { escape(); true }
        content.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })
        // Once the search box is scrolled out of sight it lets go of the cursor (and the keyboard goes):
        // Android brings the box with the cursor back into sight when a keyboard is connected, which
        // threw the list back to the top.
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            if (y > search.bottom && search.edit.hasFocus()) {
                root.holdFocus()
                window.insetsController?.hide(WindowInsets.Type.ime())
            }
        }

        continueHost = MaxWidthFrame(this, dp(640)).apply { clipChildren = false }
        content.addView(continueHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        tabs = Segmented(
            this, c,
            listOf(LineIcon.Kind.GRID to getString(R.string.tab_all), LineIcon.Kind.BOOK to getString(R.string.tab_reading), LineIcon.Kind.CHECK_CIRCLE to getString(R.string.tab_finished)),
            settings.libTab.coerceIn(0, 2),
        ) { settings.libTab = it; renderGrid() }
        tabs.maxWidthPx = dp(520)
        content.addView(tabs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(24) })

        gridLabel = sectionLabel(c, "")
        content.addView(gridLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(28); bottomMargin = dp(14) })

        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        content.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        emptyHost = FrameLayout(this)
        content.addView(emptyHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        openButton = primaryButton(c, getString(R.string.open_book), LineIcon.Kind.PLUS) { pickPdf() }.apply { soften(c, 8f) }
        root.addView(openButton, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))

        setContentView(root)
        root.holdFocus()
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            content.setPadding(b.left + dp(20), b.top + dp(24), b.right + dp(20), b.bottom + dp(120))
            statusScrim?.let { v -> v.layoutParams = (v.layoutParams as FrameLayout.LayoutParams).apply { height = b.top } }
            bottomInset = b.bottom
            scroll.above = b.top + dp(8)
            scroll.below = b.bottom + dp(20 + 56 + 12) // the button over the list
            (openButton.layoutParams as FrameLayout.LayoutParams).apply {
                // the button sits at the END corner: right in English, left in Arabic
                leftMargin = b.left + dp(20)
                rightMargin = b.right + dp(20)
                bottomMargin = b.bottom + dp(20)
                openButton.layoutParams = this
            }
            insets
        }
    }

    private val searchTask = Runnable { renderGrid() }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val ctrl = event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
        when {
            ctrl && keyCode == KeyEvent.KEYCODE_F && search.visibility == View.VISIBLE -> {
                scroll.smoothScrollTo(0, 0)
                search.focusByKey()
            }
            ctrl && keyCode == KeyEvent.KEYCODE_O -> if (event.repeatCount == 0) pickPdf()
            keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_F10 && event.isShiftPressed -> currentFocus?.takeIf { it.isLongClickable && it !== search.edit }?.performLongClick()
            keyCode == KeyEvent.KEYCODE_ESCAPE -> escape()
            // nothing has the focus yet: start at the top of what is on screen
            (keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_TAB && event.hasNoModifiers()) &&
                currentFocus.let { it == null || it === root } -> if (!root.focusFirst()) return super.onKeyDown(keyCode, event)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    /**
     * Esc takes back what is under way: first the words searched for, then the place of the cursor.
     * It doesn't leave the app: Back does that.
     */
    private fun escape() { if (search.edit.text.isNotEmpty()) search.edit.setText("") else root.holdFocus() }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        data += KeyboardShortcutGroup(getString(R.string.app_name), listOf(
            KeyboardShortcutInfo(getString(R.string.search_books), KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON),
            KeyboardShortcutInfo(getString(R.string.open_book), KeyEvent.KEYCODE_O, KeyEvent.META_CTRL_ON),
            KeyboardShortcutInfo(getString(R.string.clear_search), KeyEvent.KEYCODE_ESCAPE, 0),
        ))
    }

    private fun notice(title: String, message: String? = null, ok: Boolean = true) {
        Notice.show(root, c, title, message, ok, offsetPx = bottomInset + dp(76))
    }

    // =====================================================================
    // Data
    // =====================================================================

    private fun isFinished(b: Book) = b.finished

    /** "Page 12 of 300" for PDFs; the chapter for EPUBs. */
    private fun whereLine(b: Book): String = when {
        b.isEpub -> b.chapterTitle ?: getString(R.string.percent_read, (b.progressValue * 100).roundToInt())
        else -> getString(R.string.page_of, b.page + 1, b.pageCount)
    }
    private fun isReading(b: Book) = b.lastOpenedAt > 0 && !isFinished(b)

    private var loaded = false

    /** Read the library again and show what changed. The first time it is read in the background, as that takes a moment. */
    private fun refresh() {
        if (loaded || Library.warm) { show(Library.all(this)); return }
        val app = applicationContext
        Thread {
            val all = Library.all(app)
            runOnUiThread { if (!isDestroyed) show(all) }
            Importer.sweep(app)
        }.start()
    }

    private fun show(all: List<Book>) {
        loaded = true
        books = all
        cards.keys.retainAll(all.mapTo(HashSet()) { it.id })
        val reading = books.count(::isReading)
        countLabel.text = when (books.size) {
            0 -> getString(R.string.no_books_yet)
            1 -> if (reading == 1) getString(R.string.one_book_reading) else resources.getQuantityString(R.plurals.books, 1, 1)
            else -> resources.getQuantityString(R.plurals.books, books.size, books.size) + if (reading > 0) getString(R.string.in_progress_suffix, reading) else ""
        }
        renderGrid()
    }

    /** A book's card in the grid, kept for as long as the book stays as it is, and its cover. */
    private class Card(val book: Book, val view: View, val cover: Pair<ImageView, View>)
    private val cards = HashMap<String, Card>()
    /** The book in the "Continue reading" card, and its cover. */
    private var goingOn: Pair<Book, Pair<ImageView, View>>? = null
    /** What the grid shows, and in how many columns. */
    private var shown: List<Book> = emptyList()
    private var shownCols = 0
    private var fillGen = 0
    /** Every book is in the grid. */
    private var filled = false

    private fun same(a: List<Book>, b: List<Book>) = a.size == b.size && a.indices.all { a[it] === b[it] }

    /** The cover of a card that is kept: it may have been drawn, or dropped to save memory, since. */
    private fun renewCover(b: Book, cover: Pair<ImageView, View>) {
        if (cover.first.visibility == View.VISIBLE) return
        thumbFor(b)?.let { cover.first.setImageBitmap(it); cover.first.visibility = View.VISIBLE }
    }

    private fun renderContinue() {
        val b = if (query.isNotEmpty()) null else books.filter(::isReading).maxByOrNull { it.lastOpenedAt }
        val was = goingOn
        if (b != null && b === was?.first) { renewCover(b, was.second); return }
        continueHost.removeAllViews()
        was?.let { coverViews[it.first.id]?.remove(it.second) }
        goingOn = null
        if (b == null) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBackground(c, 24f)
            soften(c, 3f)
            setPaddingRelative(dp(14), dp(14), dp(16), dp(14))
            pressable(c, dpf(24f))
            setOnClickListener { openBook(b.id) }
            bookMenu(this, b)
        }
        card.addView(cover(b, 12f) { goingOn = b to it }, LinearLayout.LayoutParams(dp(64), dp(92)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(16), 0, dp(12), 0) }
        col.addView(calmText(getString(R.string.continue_reading), 10.5f, c.accent, CalmType.semibold).apply { letterSpacing = spacing(0.16f) })
        col.addView(calmText(b.title, 17f, c.text, CalmType.semibold).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPaddingRelative(0, dp(6), 0, 0)
        })
        col.addView(calmText(whereLine(b), 13f, c.text2).apply { setPaddingRelative(0, dp(5), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        col.addView(progressRow(b.progress), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        card.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        card.addView(circleButton(c, LineIcon.Kind.ARROW_RIGHT, filled = true, raised = false) { openBook(b.id) }.apply {
            // it does what the whole card does: no second stop for the keyboard or a screen reader
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        continueHost.addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })
    }

    private fun renderGrid() {
        if (!::grid.isInitialized || !loaded) return
        val tab = tabs.selected
        // the same matching as search inside a book: capitals, accents and Arabic vowel marks don't count
        val q = Find.key(query)
        var list = books.filter { q.isEmpty() || Find.fold(it.title).text.contains(q) || (it.author?.let { a -> Find.fold(a).text.contains(q) } == true) }
        list = when (tab) {
            1 -> list.filter(::isReading)
            2 -> list.filter(::isFinished)
            else -> list
        }
        list = when (settings.sort) {
            // as a dictionary has it: É with E, and capitals make no difference
            1 -> Collator.getInstance().let { order -> list.map { order.getCollationKey(it.title) to it }.sortedBy { it.first }.map { it.second } }
            2 -> list.sortedByDescending { it.progress }
            else -> list.sortedByDescending { max(it.lastOpenedAt, it.addedAt) }
        }
        gridLabel.text = getString(R.string.grid_label, getString(when (tab) { 1 -> R.string.tab_reading; 2 -> R.string.tab_finished; else -> R.string.all_books }), list.size).uppercase()
        renderContinue()

        emptyHost.removeAllViews()
        openButton.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        gridLabel.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        tabs.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        search.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
        if (list.isEmpty()) {
            fillGen++
            clearRows()
            shown = emptyList()
            filled = true
        }
        if (books.isEmpty()) { emptyHost.addView(emptyCard()); return }
        if (list.isEmpty()) {
            emptyHost.addView(calmText(
                if (query.isNotEmpty()) getString(R.string.no_match, query) else if (tab == 1) getString(R.string.nothing_in_progress) else getString(R.string.no_finished),
                15f, c.text2,
            ).apply { gravity = Gravity.CENTER; setPaddingRelative(dp(16), dp(32), dp(16), dp(32)) })
            return
        }
        val widthDp = (resources.configuration.screenWidthDp - 40).coerceAtLeast(200)
        val cols = (widthDp / 168).coerceIn(2, 8)
        if (cols == shownCols && same(list, shown)) {
            for (b in list) cards[b.id]?.let { renewCover(b, it.cover) }
            return
        }
        shown = list
        shownCols = cols
        clearRows()
        fill(list, cols, 0, ++fillGen)
    }

    /** Empty the grid; the cards let go of their rows, to be put into others. */
    private fun clearRows() {
        for (i in 0 until grid.childCount) (grid.getChildAt(i) as LinearLayout).removeAllViews()
        grid.removeAllViews()
    }

    /**
     * Put the books from number [from] on into rows. Cards that aren't made yet take their time, so
     * after the first screenful it stops every few milliseconds to let the screen move.
     */
    private fun fill(list: List<Book>, cols: Int, from: Int, gen: Int) {
        if (gen != fillGen || isDestroyed) return
        val gap = dp(14)
        val until = android.os.SystemClock.uptimeMillis() + 8
        var i = from
        while (i < list.size) {
            if (i >= max(12, cols * 4) && android.os.SystemClock.uptimeMillis() > until) {
                val next = i
                content.post { fill(list, cols, next, gen) }
                return
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
            for (k in 0 until cols) {
                // keep the last row's cards the same width as the others
                val b = list.getOrNull(i + k)
                row.addView(if (b == null) View(this) else cardFor(b), LinearLayout.LayoutParams(0, if (b == null) 1 else WRAP_CONTENT, 1f).apply {
                    if (k > 0) marginStart = gap
                })
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (i > 0) topMargin = gap })
            i += cols
        }
        filled = true
    }

    private fun cardFor(b: Book): View {
        val old = cards[b.id]
        if (old != null && old.book === b) { renewCover(b, old.cover); return old.view }
        old?.let { coverViews[b.id]?.remove(it.cover) }
        lateinit var cover: Pair<ImageView, View>
        val v = bookCard(b) { cover = it }
        cards[b.id] = Card(b, v, cover)
        return v
    }

    private fun progressRow(progress: Float): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(CalmProgress(context, c, 6).apply { this.progress = progress }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(calmText(getString(R.string.percent, (progress * 100).roundToInt()), 12f, c.text2, CalmType.medium).apply { setPaddingRelative(dp(10), 0, 0, 0) })
    }

    private fun bookCard(b: Book, made: (Pair<ImageView, View>) -> Unit): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 22f)
            soften(c, 3f)
            setPaddingRelative(dp(10), dp(10), dp(10), dp(14))
            pressable(c, dpf(22f))
            setOnClickListener { openBook(b.id) }
            bookMenu(this, b)
        }
        val frame = AspectFrame(this, 1.42f)
        val coverView = cover(b, 14f, made)
        frame.addView(coverView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (b.encrypted) {
            val lock = FrameLayout(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(c.card) }
                soften(c, 2f)
                addView(icon(LineIcon.Kind.LOCK, c.accent, 15), FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER))
            }
            frame.addView(lock, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.END).apply { setMargins(dp(8), dp(8), dp(8), 0) })
        }
        card.addView(frame, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(4), 0, dp(4), 0) }
        inner.addView(calmText(b.title, 14.5f, c.text, CalmType.medium).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPaddingRelative(0, dp(12), 0, 0)
        })
        val meta = when {
            b.lastOpenedAt == 0L -> if (b.isEpub) (b.author ?: getString(R.string.epub_label)) else if (b.pageCount == 0) getString(R.string.new_book) else resources.getQuantityString(R.plurals.pages_count, b.pageCount, b.pageCount)
            b.pageCount == 0 -> getString(R.string.new_book)
            isFinished(b) -> getString(R.string.finished)
            else -> whereLine(b)
        }
        inner.addView(calmText(meta, 12.5f, c.text2).apply { setPaddingRelative(0, dp(4), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (b.pageCount > 0 && b.lastOpenedAt > 0) {
            inner.addView(progressRow(b.progress), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        card.addView(inner)
        return card
    }

    /** Rounded cover: the rendered first page, or a soft colour block with the title. */
    private fun cover(b: Book, radiusDp: Float, made: (Pair<ImageView, View>) -> Unit): FrameLayout {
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
            setPaddingRelative(dp(10), dp(10), dp(10), dp(10))
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        f.addView(placeholder, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        f.addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val bm = thumbFor(b)
        if (bm != null) img.setImageBitmap(bm) else img.visibility = View.GONE
        val pair = img to (placeholder as View)
        coverViews.getOrPut(b.id) { ArrayList() }.add(pair)
        made(pair)
        return f
    }

    private fun emptyCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBackground(c, 26f)
            soften(c, 3f)
            setPaddingRelative(dp(24), dp(32), dp(24), dp(28))
        }
        card.addView(iconBadge(c, LineIcon.Kind.BOOK, 64), LinearLayout.LayoutParams(dp(64), dp(64)))
        card.addView(calmText(getString(R.string.empty_title), 20f, c.text, CalmType.semibold).apply {
            gravity = Gravity.CENTER; setPaddingRelative(0, dp(18), 0, 0)
        })
        card.addView(calmText(
            getString(R.string.empty_body),
            14.5f, c.text2,
        ).apply { gravity = Gravity.CENTER; setPaddingRelative(0, dp(8), 0, 0) })
        card.addView(primaryButton(c, getString(R.string.open_a_book), LineIcon.Kind.ARROW_RIGHT) { pickPdf() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(24) })
        return FrameLayout(this).apply {
            setPaddingRelative(0, dp(28), 0, 0)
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
            .label(getString(R.string.sort_by))
            .row(LineIcon.Kind.CLOCK, getString(R.string.sort_recent), selected = s == 0) { settings.sort = 0; renderGrid() }
            .row(LineIcon.Kind.SORT, getString(R.string.sort_title), getString(R.string.sort_title_sub), selected = s == 1) { settings.sort = 1; renderGrid() }
            .row(LineIcon.Kind.CHECK_CIRCLE, getString(R.string.sort_progress), getString(R.string.sort_progress_sub), selected = s == 2) { settings.sort = 2; renderGrid() }
            .show()
    }

    /** Where the finger or the pointer last was, in the window, and when. */
    private val pointer = Point()
    private var pointerAt = 0L

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean { follow(ev); return super.dispatchTouchEvent(ev) }
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean { follow(ev); return super.dispatchGenericMotionEvent(ev) }
    private fun follow(ev: MotionEvent) {
        pointer.set(ev.x.roundToInt(), ev.y.roundToInt())
        pointerAt = android.os.SystemClock.uptimeMillis()
    }

    /**
     * The menu of [b] on its [card]: with a right click beside the pointer; and when it is held down
     * (or the Menu key pressed) a sheet from below, or on a large screen beside the book.
     */
    private fun bookMenu(card: View, b: Book) {
        card.setOnContextClickListener { bookOptions(b, Point(pointer)); true }
        card.setOnLongClickListener {
            val wide = resources.configuration.let { it.screenWidthDp >= 600 && it.screenHeightDp >= 480 }
            val held = android.os.SystemClock.uptimeMillis() - pointerAt < 1500
            val at = IntArray(2).also(card::getLocationInWindow)
            bookOptions(b, if (!wide) null else if (held) Point(pointer) else Point(at[0] + card.width / 2, at[1] + card.height / 3))
            true
        }
    }

    private fun bookOptions(b: Book, beside: Point?) {
        val d = CalmDialog(this, c, sheet = beside == null, beside = beside)
            .title(b.title)
            .message(listOfNotNull(b.author, if (b.lastOpenedAt > 0 && b.pageCount > 0) whereLine(b) else getString(R.string.not_opened)).joinToString("  ·  "))
        d.row(LineIcon.Kind.BOOK, getString(R.string.open)) { openBook(b.id) }
        d.row(LineIcon.Kind.PEN, getString(R.string.edit_details), getString(R.string.edit_details_sub)) { editDetails(b) }
        if (Secrets.has(this, b.id)) {
            d.row(LineIcon.Kind.KEY, getString(R.string.forget_pw), getString(R.string.forget_pw_sub)) {
                Secrets.forget(this, b.id)
                Session.passwords.remove(b.id)
                notice(getString(R.string.pw_forgotten), getString(R.string.pw_forgotten_body))
            }
        }
        if (b.ownSettings) {
            // page colour, layout, text and the rest that were changed in Aa for this book only
            d.row(LineIcon.Kind.SETTINGS, getString(R.string.book_use_defaults), getString(R.string.book_use_defaults_sub)) {
                val fresh = Library.get(this, b.id) ?: return@row
                fresh.useDefaults()
                Library.save(this, fresh)
                notice(getString(R.string.own_reset_one, b.title))
                refresh()
            }
        }
        d.row(LineIcon.Kind.TRASH, getString(R.string.remove_from_library), getString(R.string.remove_sub)) { confirmRemove(b) }
        d.show()
    }

    /** Rename a book and set its author. Kept even when the book's own say otherwise. */
    private fun editDetails(b: Book) {
        val title = InputPill(this, c, LineIcon.Kind.BOOK, getString(R.string.book_title), null)
        title.edit.setText(b.title)
        title.edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        title.edit.imeOptions = EditorInfo.IME_ACTION_NEXT
        val author = InputPill(this, c, LineIcon.Kind.PERSON, getString(R.string.book_author), null)
        author.edit.setText(b.author ?: "")
        author.edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        author.edit.imeOptions = EditorInfo.IME_ACTION_DONE
        // each box says what it is for, also once it has text in it
        fun label(s: String) = calmText(s, 12.5f, c.text2, CalmType.medium).apply { setPaddingRelative(dp(6), 0, 0, dp(8)) }
        val dlg = CalmDialog(this, c).badge(LineIcon.Kind.PEN).title(getString(R.string.edit_details))
        dlg.add(label(getString(R.string.book_title)), 20)
        dlg.add(title, 0)
        dlg.add(label(getString(R.string.book_author)), 16)
        dlg.add(author, 0)
        val save = save@{
            val t = title.edit.text.toString().trim().replace(Regex("\\s+"), " ")
            if (t.isEmpty()) { title.edit.error = getString(R.string.title_needed); title.edit.requestFocus(); return@save }
            val a = author.edit.text.toString().trim().replace(Regex("\\s+"), " ").ifEmpty { null }
            dlg.dismiss()
            // read it again: the book may have moved on since the sheet was opened
            val now = Library.get(this, b.id) ?: return@save
            if (now.title == t && now.author == a) return@save
            now.title = t; now.author = a; now.named = true
            Library.save(this, now)
            refresh()
            notice(getString(R.string.details_saved))
        }
        dlg.actions(getString(R.string.cancel), primary = getString(R.string.save), primaryIcon = null, autoDismiss = false) { save() }
        author.edit.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { save(); true } else false }
        dlg.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.show()
        title.edit.requestFocus()
        title.edit.setSelection(title.edit.text.length)
    }

    private fun confirmRemove(b: Book) {
        val d = CalmDialog(this, c)
            .badge(LineIcon.Kind.TRASH)
            .title(getString(R.string.remove_title, b.title))
            .message(getString(R.string.remove_body))
        // Highlights and bookmarks go with the book, so say how many will be lost.
        val n = Notes.load(this, b.id)
        val hl = n.highlights.size
        val bm = n.bookmarks.size
        if (hl > 0 || bm > 0) {
            val hls = resources.getQuantityString(R.plurals.n_highlights, hl, hl)
            val bms = resources.getQuantityString(R.plurals.n_bookmarks, bm, bm)
            val what = when {
                hl > 0 && bm > 0 -> getString(R.string.notes_and, hls, bms)
                hl > 0 -> hls
                else -> bms
            }
            d.add(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundRect(c.mist, dpf(14f))
                setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
                addView(icon(LineIcon.Kind.INFO, c.accent, 18))
                addView(calmText(getString(R.string.remove_notes_warning, what), 13.5f, c.text).apply { setPaddingRelative(dp(10), 0, 0, 0) })
            }, 16)
        }
        d.actions(getString(R.string.cancel), primary = getString(R.string.remove), primaryIcon = null) {
            Library.remove(this, b.id)
            thumbs.remove(b.id)
            refresh()
            notice(getString(R.string.removed), getString(R.string.removed_body, b.title))
        }.show()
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
        val uris: List<Uri> = when (i.action) {
            Intent.ACTION_VIEW -> listOfNotNull(i.data)
            Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: i.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri)
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.filterNotNull()
                ?: i.clipData?.let { cd -> (0 until cd.itemCount).mapNotNull { cd.getItemAt(it).uri } }
                ?: emptyList()
            else -> emptyList()
        }
        if (uris.isNotEmpty()) {
            importUris(uris.distinct())
            setIntent(Intent(Intent.ACTION_MAIN)) // don't import it again if the activity is recreated
        }
    }

    private fun importUris(uris: List<Uri>) {
        showBusy()
        Adding.start(this, uris)
    }

    private fun onAdded(r: Adding.Outcome) {
        if (!Adding.busy) hideBusy()
        refresh()
        val error = r.error?.let { getString(it) }
        when {
            r.added.isEmpty() -> if (error != null) notice(getString(R.string.couldnt_add), error, ok = false)
            r.asked == 1 -> openBook(r.added[0])
            error == null -> notice(getString(R.string.all_set), resources.getQuantityString(R.plurals.books_added, r.added.size, r.added.size))
            // some went in, some didn't: say both
            else -> notice(getString(R.string.couldnt_add_some), resources.getQuantityString(R.plurals.books_added, r.added.size, r.added.size) + " " + error, ok = false)
        }
    }

    private fun showBusy() {
        if (busy != null) return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ProgressBar(this@LibraryActivity).apply { indeterminateTintList = ColorStateList.valueOf(c.accent) }, LinearLayout.LayoutParams(dp(34), dp(34)))
            addView(calmText(getString(R.string.adding), 16f, c.text, CalmType.medium).apply { setPaddingRelative(dp(18), 0, 0, 0) })
        }
        busy = CalmDialog(this, c).add(row, 0).apply {
            dialog.setCancelable(false)
            // Android closes a dialog on Esc even when Back can't
            dialog.setOnKeyListener { _, code, _ -> code == KeyEvent.KEYCODE_ESCAPE }
        }.show()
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
