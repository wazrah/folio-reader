package com.folio.reader

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Reader for reflowable (and fixed-layout) EPUB books. */
class EpubReaderActivity : Activity(), EpubView.Listener {

    companion object {
        const val EXTRA_ID = "book_id"
        private val ZOOMS = intArrayOf(70, 80, 90, 100, 110, 120, 135, 150, 170, 200)
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var settings: Settings
    private lateinit var book: Book
    private lateinit var look: Look
    private lateinit var c: CalmColors

    private lateinit var root: FrameLayout
    private lateinit var epub: EpubView
    private var doc: EpubBook? = null

    private var topBar: LinearLayout? = null
    private var bottomBar: LinearLayout? = null
    private var panel: CappedScrollView? = null
    private var panelBody: LinearLayout? = null
    private var subView: TextView? = null
    private var chapterLabel: TextView? = null
    private var pctLabel: TextView? = null
    private var seek: SeekBar? = null
    private var returnPill: View? = null

    private var menuShown = false
    private var panelShown = false
    private var seekTracking = false
    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0
    private var curChapter = 0
    private var curPage = 0
    private var curPages = 0
    private var progress = 0f

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CalmType.init(this)
        settings = Settings(this)
        book = intent.getStringExtra(EXTRA_ID)?.let { Library.get(this, it) } ?: run { finish(); return }
        look = Themes.look(settings)
        c = CalmColors(look.dark)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)

        root = FrameLayout(this)
        epub = EpubView(this).also { it.listener = this }
        root.addView(epub, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val cut = insets.getInsets(WindowInsets.Type.displayCutout())
            insetL = bars.left; insetT = bars.top; insetR = bars.right; insetB = bars.bottom
            placeChrome()
            epub.setSafeInsets(cut.left, cut.top, cut.right, cut.bottom)
            insets
        }

        configure()
        buildChrome()
        setMenu(false, animate = false)
        applyWindowColors()
        applyKeepScreen()

        val file = Library.file(this, book)
        io.execute {
            val result = try { Result.success(EpubBook.open(file)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                if (isDestroyed) { result.getOrNull()?.close(); return@runOnUiThread }
                result.onSuccess { onOpened(it) }
                result.onFailure { onFailed(it.message ?: "Couldn't open this book.") }
            }
        }
    }

    private fun onOpened(b: EpubBook) {
        doc = b
        book.pageCount = b.spine.size
        book.lastOpenedAt = System.currentTimeMillis()
        if (b.title.isNotBlank() && book.title != b.title) book.title = b.title
        if (book.author == null) book.author = b.author
        Library.save(this, book)
        topBar?.let { buildChrome() } // refresh title
        epub.open(b, book.page, book.pageOffset)
        makeThumb(b)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !menuShown) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        if (::epub.isInitialized) epub.onResume()
    }

    override fun onPause() {
        super.onPause()
        if (::epub.isInitialized) epub.onPause()
        savePosition()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::epub.isInitialized) epub.release()
        val d = doc
        doc = null
        io.execute { d?.close() }
        io.shutdown()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            panelShown -> setPanel(false)
            menuShown -> setMenu(false)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (doc != null && !panelShown) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> if (settings.volumeKeys) { epub.next(); return true }
                KeyEvent.KEYCODE_VOLUME_UP -> if (settings.volumeKeys) { epub.prev(); return true }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_SPACE -> { epub.next(); return true }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP -> { epub.prev(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (book.rtl) epub.prev() else epub.next(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (book.rtl) epub.next() else epub.prev(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) &&
            settings.volumeKeys && doc != null && !panelShown
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    // =====================================================================
    // EpubView.Listener
    // =====================================================================

    override fun onPosition(chapter: Int, startFrac: Float, endFrac: Float, page: Int, pages: Int) {
        val b = doc ?: return
        curChapter = chapter; curPage = page; curPages = pages
        progress = (b.chapterStart(chapter) + b.chapterWeight(chapter) * endFrac).toFloat().coerceIn(0f, 1f)
        book.page = chapter
        book.pageOffset = startFrac
        book.progressValue = progress
        book.chapterTitle = b.chapterTitle(chapter)
        book.lastOpenedAt = System.currentTimeMillis()
        Library.save(this, book)
        updateLabels()
    }

    override fun onMenuTap() = setMenu(!menuShown)

    override fun onExternalLink(url: String) {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.INFO)
            .title("Open this link?")
            .message(url)
            .actions("Cancel", primary = "Open") {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
            .show()
    }

    override fun onLinkJump() {
        returnPill?.let { root.removeView(it) }
        val pill = primaryButton(c, "Back to where I was", LineIcon.Kind.BACK) {
            epub.returnFromLink()
            returnPill?.let { root.removeView(it) }
            returnPill = null
        }.apply { soften(c, 8f) }
        root.addView(pill, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = insetB + dp(48)
        })
        returnPill = pill
        pill.postDelayed({ if (returnPill === pill) { root.removeView(pill); returnPill = null } }, 12000)
    }

    override fun onFailed(message: String) {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.INFO)
            .title("Can't open this book")
            .message(message)
            .actions(null, primary = "Back to library", primaryIcon = null) { finish() }
            .apply { dialog.setOnCancelListener { finish() } }
            .show()
    }

    // =====================================================================
    // Settings -> view
    // =====================================================================

    private fun configure() {
        look = Themes.look(settings)
        epub.cfg.apply {
            zoom = settings.epubZoom
            font = settings.epubFont
            spacing = settings.epubSpacing
            margins = settings.epubMargins
            scroll = settings.epubScroll
            pagesSetting = settings.epubPages
            rtl = book.rtl
            turnStyle = settings.turnStyle
            paper = look.paper
            ink = look.ink
            dark = look.dark
            link = if (look.dark) 0xFF9DB4A0.toInt() else 0xFF5E7462.toInt()
            grayscale = settings.grayscale
            texture = settings.texture
        }
    }

    private fun reconfigure() {
        configure()
        epub.relayout()
    }

    private fun savePosition() {
        if (doc == null) return
        val (ch, f) = epub.position()
        book.page = ch
        book.pageOffset = f
        book.lastOpenedAt = System.currentTimeMillis()
        Library.save(this, book)
    }

    private fun makeThumb(b: EpubBook) {
        val f = Library.thumb(this, book.id)
        if (f.exists()) return
        io.execute {
            val bmp = b.coverBitmap(360) ?: return@execute
            try { FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) } } catch (_: Exception) {}
        }
    }

    // =====================================================================
    // Chrome
    // =====================================================================

    private fun updateLabels() {
        val b = doc ?: return
        val title = b.chapterTitle(curChapter) ?: "Chapter ${curChapter + 1}"
        val pct = "${(progress * 100).roundToInt()}%"
        chapterLabel?.text = title
        pctLabel?.text = pct
        subView?.text = if (curPages > 0) "$title  ·  page ${curPage + 1} of $curPages" else title
        if (!seekTracking) seek?.progress = (progress * 1000).roundToInt()
    }

    private fun buildChrome() {
        topBar?.let { root.removeView(it) }
        bottomBar?.let { root.removeView(it) }
        panel?.let { root.removeView(it) }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            isClickable = true
        }
        top.addView(circleButton(c, LineIcon.Kind.BACK, raised = false) { finish() }.apply {
            background = null; contentDescription = "Back to library"
        })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), 0, dp(10), 0) }
        col.addView(calmText(book.title, 16f, c.text, CalmType.semibold).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        subView = calmText("", 12.5f, c.text2).apply { setPadding(0, dp(3), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        col.addView(subView)
        top.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(circleButton(c, LineIcon.Kind.LIST, raised = false) { showContents() }.apply {
            background = null; contentDescription = "Contents"
        })
        top.addView(circleButton(c, null, "Aa", raised = false) { setPanel(!panelShown) }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            contentDescription = "Reading settings"
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4) })
        root.addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        topBar = top

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPadding(dp(20), dp(14), dp(20), dp(10))
            isClickable = true
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        chapterLabel = calmText("", 15f, c.text, CalmType.medium).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        pctLabel = calmText("", 13.5f, c.text2, CalmType.medium).apply { setPadding(dp(12), 0, 0, 0) }
        row.addView(chapterLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(pctLabel)
        bottom.addView(row)
        val sb = SeekBar(this).apply {
            calm(c)
            layoutDirection = if (book.rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            max = 1000
            progress = (this@EpubReaderActivity.progress * 1000).roundToInt()
            setPadding(dp(10), dp(14), dp(10), dp(8))
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val b = doc ?: return
                val (ch, _) = b.locate(p / 1000f)
                chapterLabel?.text = b.chapterTitle(ch) ?: "Chapter ${ch + 1}"
                pctLabel?.text = "${p / 10}%"
            }
            override fun onStartTrackingTouch(s: SeekBar) { seekTracking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                seekTracking = false
                val b = doc ?: return
                val (ch, f) = b.locate(s.progress / 1000f)
                epub.goTo(ch, f)
            }
        })
        bottom.addView(sb, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        bottomBar = bottom
        seek = sb

        val sheet = CappedScrollView(this, 0.74f, dp(620)).apply {
            isVerticalScrollBarEnabled = false
            isClickable = true
            val r = dpf(30f)
            background = GradientDrawable().apply { setColor(c.card); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            soften(c, 14f)
            clipToOutline = true
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sheet.addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        panel = sheet
        panelBody = body
        rebuildPanel()

        updateLabels()
        placeChrome()
        top.visibility = if (menuShown) View.VISIBLE else View.GONE
        bottom.visibility = if (menuShown && !panelShown) View.VISIBLE else View.GONE
        sheet.visibility = if (panelShown) View.VISIBLE else View.GONE
    }

    private fun placeChrome() {
        topBar?.let {
            val lp = it.layoutParams as FrameLayout.LayoutParams
            lp.setMargins(insetL + dp(12), insetT + dp(8), insetR + dp(12), 0)
            it.layoutParams = lp
        }
        bottomBar?.let {
            val lp = it.layoutParams as FrameLayout.LayoutParams
            lp.setMargins(insetL + dp(12), 0, insetR + dp(12), insetB + dp(12))
            it.layoutParams = lp
        }
        panelBody?.setPadding(dp(22), dp(12), dp(22), insetB + dp(24))
    }

    private fun applyWindowColors() {
        window.decorView.setBackgroundColor(look.paper)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (look.dark) 0 else mask, mask)
    }

    private fun applyKeepScreen() {
        if (settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(WindowInsets.Type.systemBars())
        }
    }

    private fun setMenu(show: Boolean, animate: Boolean = true) {
        menuShown = show
        epub.menuOpen = show
        if (!show && panelShown) setPanel(false)
        topBar?.let { fade(it, show, animate, fromTop = true) }
        bottomBar?.let { fade(it, show && !panelShown, animate, fromTop = false) }
        if (show) window.insetsController?.show(WindowInsets.Type.systemBars()) else hideSystemBars()
    }

    private fun setPanel(show: Boolean) {
        panelShown = show
        if (show && !menuShown) setMenu(true)
        panel?.let { fade(it, show, true, fromTop = false) }
        bottomBar?.let { fade(it, !show && menuShown, true, fromTop = false) }
        if (show) { panel?.scrollTo(0, 0); scrollToChosenSwatch() }
    }

    private fun fade(v: View, show: Boolean, animate: Boolean, fromTop: Boolean) {
        v.animate().cancel()
        val dy = dpf(if (fromTop) -16f else 16f)
        if (!animate) {
            v.alpha = 1f; v.translationY = 0f
            v.visibility = if (show) View.VISIBLE else View.GONE
            return
        }
        if (show) {
            if (v.visibility != View.VISIBLE) { v.alpha = 0f; v.translationY = dy; v.visibility = View.VISIBLE }
            v.animate().alpha(1f).translationY(0f).setDuration(170).start()
        } else if (v.visibility == View.VISIBLE) {
            v.animate().alpha(0f).translationY(dy).setDuration(140).withEndAction { v.visibility = View.GONE }.start()
        }
    }

    // =====================================================================
    // Contents
    // =====================================================================

    private fun showContents() {
        val b = doc ?: return
        val dlg = CalmDialog(this, c, sheet = true).label("Contents")
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val entries = b.toc.ifEmpty {
            b.spine.mapIndexed { i, s -> EpubBook.TocEntry("Section ${i + 1}", s.path, null, 0) }
        }
        val currentPath = b.spine.getOrNull(curChapter)?.path
        var currentRow: View? = null
        for (e in entries) {
            val here = e.path == currentPath
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8 + 18 * e.depth.coerceAtMost(3)), dp(13), dp(8), dp(13))
                if (here) background = roundRect(c.mist, dpf(14f))
                pressable(c, dpf(14f))
                setOnClickListener { dlg.dismiss(); setMenu(false); epub.goToEntry(e) }
            }
            row.addView(calmText(e.title, if (e.depth == 0) 15.5f else 14.5f, if (here) c.accent else c.text, if (here || e.depth == 0) CalmType.medium else CalmType.regular).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (here) row.addView(icon(LineIcon.Kind.BOOK, c.accent, 18))
            list.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (here && currentRow == null) currentRow = row
        }
        val scroll = CappedScrollView(this, 0.62f, 0).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        dlg.add(scroll, 0)
        dlg.show()
        scroll.post { currentRow?.let { scroll.scrollTo(0, (it.top - dp(80)).coerceAtLeast(0)) } }
    }

    // =====================================================================
    // "Aa" sheet
    // =====================================================================

    private fun rebuildPanel() {
        val col = panelBody ?: return
        col.removeAllViews()
        col.addView(View(this).apply { background = roundRect(c.line, dpf(2f)) }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6)
        })

        section(col, "01.  Page colour")
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var selected: View? = null
        for (p in Themes.presets.filter { it.id != "custom" }) swatches.addView(swatch(p).also { if (p.id == settings.theme) selected = it })
        val sw = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; addView(swatches) }
        col.addView(sw)
        swatchRow = sw
        chosenSwatch = selected
        scrollToChosenSwatch()

        section(col, "02.  Text")
        col.addView(sizeStepper())
        col.addView(Segmented(this, c, listOf(null to "Publisher", null to "Serif", null to "Sans"), settings.epubFont) {
            settings.epubFont = it; reconfigure()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        col.addView(Segmented(this, c, listOf(null to "Tight", null to "Normal", null to "Loose"), settings.epubSpacing) {
            settings.epubSpacing = it; reconfigure()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        col.addView(Segmented(this, c, listOf(null to "Narrow", null to "Normal", null to "Wide"), settings.epubMargins) {
            settings.epubMargins = it; reconfigure()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        col.addView(note("Font, line spacing and page margins. “Publisher” keeps the book's own font."))

        section(col, "03.  Layout")
        col.addView(Segmented(this, c, listOf(LineIcon.Kind.BOOK to "Pages", LineIcon.Kind.SCROLL to "Scroll"), if (settings.epubScroll) 1 else 0) {
            settings.epubScroll = it == 1; reconfigure()
        })
        section(col, "04.  Columns")
        col.addView(Segmented(this, c, listOf(null to "Auto", null to "One", null to "Two"), settings.epubPages.coerceIn(0, 2)) {
            settings.epubPages = it; reconfigure()
        })
        col.addView(note("Auto shows two columns, like an open book, when the phone is unfolded."))

        section(col, "05.  Page turn")
        col.addView(Segmented(this, c, listOf(null to "Curl", null to "Slide", null to "None"), (2 - settings.turnStyle).coerceIn(0, 2)) {
            settings.turnStyle = 2 - it
            epub.cfg.turnStyle = 2 - it
        })

        section(col, "06.  This book")
        val g1 = toggleGroup(col)
        toggleRow(g1, "Right-to-left pages", "For Arabic books", book.rtl) { v ->
            book.rtl = v; Library.save(this, book); reconfigure()
            seek?.layoutDirection = if (v) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }

        section(col, "07.  Display")
        val g2 = toggleGroup(col)
        toggleRow(g2, "E-ink look", "Grayscale pictures", settings.grayscale) { settings.grayscale = it; reconfigure() }
        toggleRow(g2, "Paper texture", null, settings.texture) { settings.texture = it; reconfigure() }
        toggleRow(g2, "Volume keys turn pages", null, settings.volumeKeys) { settings.volumeKeys = it }
        toggleRow(g2, "Keep screen on", null, settings.keepScreenOn) { settings.keepScreenOn = it; applyKeepScreen() }
    }

    private var swatchRow: HorizontalScrollView? = null
    private var chosenSwatch: View? = null

    /** Keep the chosen colour in view (the row may not be laid out yet, so wait for it). */
    private fun scrollToChosenSwatch() {
        val row = swatchRow ?: return
        val sel = chosenSwatch ?: return
        val go = { row.scrollTo((sel.left - dp(24)).coerceAtLeast(0), 0) }
        if (row.isLaidOut && sel.width > 0) go()
        else row.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (sel.width == 0) return
                v.removeOnLayoutChangeListener(this)
                go()
            }
        })
    }

    private fun sizeStepper(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(c.bg, dpf(20f), c.line, dp(1))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val value = calmText("${settings.epubZoom}%", 15f, c.text, CalmType.medium).apply { gravity = Gravity.CENTER }
        fun change(d: Int) {
            val i = ZOOMS.indexOfFirst { it >= settings.epubZoom }.let { if (it < 0) ZOOMS.size - 1 else it }
            val n = ZOOMS[(i + d).coerceIn(0, ZOOMS.size - 1)]
            if (n == settings.epubZoom) return
            settings.epubZoom = n
            value.text = "$n%"
            reconfigure()
        }
        row.addView(circleButton(c, null, "A", sizeDp = 44, raised = false) { change(-1) }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            (getChildAt(0) as? TextView)?.textSize = 13f
            contentDescription = "Smaller text"
        })
        row.addView(value, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(circleButton(c, null, "A", sizeDp = 44, raised = false) { change(1) }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            (getChildAt(0) as? TextView)?.textSize = 21f
            contentDescription = "Bigger text"
        })
        return row
    }

    private fun section(col: LinearLayout, title: String) {
        col.addView(sectionLabel(c, title), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(24); bottomMargin = dp(14) })
    }

    private fun note(text: String): View = calmText(text, 13f, c.text2).apply { setPadding(dp(4), dp(10), dp(4), 0) }

    private fun swatch(p: Preset): View {
        val sel = settings.theme == p.id
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            pressable(c, dpf(16f))
            setOnClickListener {
                settings.theme = p.id
                val wasDark = look.dark
                configure()
                applyWindowColors()
                epub.relayout()
                if (look.dark != wasDark) { c = CalmColors(look.dark); buildChrome() } else rebuildPanel()
            }
        }
        val circle = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(p.paper)
                setStroke(if (sel) dp(3) else dp(1), if (sel) c.accent else c.line)
            }
            soften(c, 2f)
            if (sel) addView(icon(LineIcon.Kind.CHECK, if (p.dark) 0xFFD2D6CF.toInt() else c.accent, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        box.addView(circle, LinearLayout.LayoutParams(dp(52), dp(52)).apply { setMargins(dp(4), dp(4), dp(4), dp(8)) })
        box.addView(calmText(p.label, 13f, if (sel) c.text else c.text2, if (sel) CalmType.semibold else CalmType.regular))
        return box
    }

    private fun toggleGroup(col: LinearLayout): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(c.bg, dpf(20f), c.line, dp(1))
            setPadding(dp(16), dp(4), dp(12), dp(4))
        }
        col.addView(g, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return g
    }

    private fun toggleRow(group: LinearLayout, label: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit) {
        if (group.childCount > 0) group.addView(View(this).apply { setBackgroundColor(c.line) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
        val toggle = CalmToggle(this, c).apply { setInitial(value); this.onChange = onChange }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(13), 0, dp(13))
            setOnClickListener { toggle.performClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(calmText(label, 15.5f, c.text))
        if (sub != null) texts.addView(calmText(sub, 12.5f, c.text2).apply { setPadding(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(toggle)
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}
