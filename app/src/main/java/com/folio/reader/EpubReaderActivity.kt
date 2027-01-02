package com.folio.reader

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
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
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt

/** Reader for reflowable (and fixed-layout) EPUB books. */
class EpubReaderActivity : Activity(), EpubView.Listener {

    companion object {
        const val EXTRA_ID = "book_id"
        /** The text sizes the A- / A+ buttons step through, in percent (Settings uses them too). */
        val ZOOMS = intArrayOf(70, 80, 90, 100, 110, 120, 135, 150, 170, 200)
        /** When what draws the pages last went away while a book was being read, and in which book. */
        private var goneAt = 0L
        private var goneFrom = ""
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var settings: Settings
    private lateinit var saver: Saver
    private val whileSeen = WhileSeen()
    private lateinit var book: Book
    /** This book's reading settings: what Aa changes is kept for this book only. */
    private lateinit var reading: BookSettings
    private lateinit var look: Look
    private lateinit var c: CalmColors

    private lateinit var root: FrameLayout
    private lateinit var epub: EpubView
    private lateinit var search: BookSearch
    private lateinit var keys: ReaderKeys
    /** Where the focus goes when the menu is opened with the keyboard, and when the "Aa" sheet closes. */
    private var searchButton: View? = null
    private var aaButton: View? = null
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
    /** Copy / Translate / Ask for picked words. */
    private var pickCard: View? = null
    private val picked by lazy { PickedText(this, c, settings, book) { notice(it) } }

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
        saver = Saver(this, settings) { onSaver() }
        book = intent.getStringExtra(EXTRA_ID)?.let { Library.get(this, it) } ?: run { finish(); return }
        reading = settings.forBook(this, book)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        look = Themes.look(reading)
        c = CalmColors(look.dark)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)

        root = FrameLayout(this)
        epub = EpubView(this).also { it.listener = this }
        root.addView(epub, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        keys = ReaderKeys(this, root, keyHost)
        search = BookSearch(this, c, root, finder)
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
        // books added before Folio judged the direction itself get it judged once, here
        val judge = !book.rtlChecked && !book.rtl
        io.execute {
            val result = try { Result.success(EpubBook.open(file)) } catch (e: Exception) { Result.failure(e) }
            val rtl = judge && result.getOrNull()?.let { b -> try { b.readsRtl() } catch (e: Exception) { false } } == true
            runOnUiThread {
                if (isDestroyed) { result.getOrNull()?.close(); return@runOnUiThread }
                result.onSuccess { onOpened(it, rtl) }
                result.onFailure { onFailed(if (it is UserError) getString(it.res) else getString(R.string.couldnt_open_book)) }
            }
        }
    }

    private fun onOpened(b: EpubBook, looksRtl: Boolean) {
        doc = b
        if (!book.rtlChecked) {
            // Arabic books turn their pages right to left. Judged once; the switch in the
            // reading settings has the last word.
            book.rtlChecked = true
            if (looksRtl && !book.rtl) {
                book.rtl = true
                configure() // the chrome is rebuilt just below, slider and switch included
            }
        }
        book.pageCount = b.spine.size
        book.lastOpenedAt = System.currentTimeMillis()
        if (!book.named) {
            // the book's own title and author, unless the reader has renamed it
            if (b.title.isNotBlank() && book.title != b.title) book.title = b.title
            if (b.author != null) book.author = b.author
        }
        Library.save(this, book)
        topBar?.let { buildChrome() } // refresh title
        epub.open(b, book.page, book.pageOffset, book.place)
        makeThumb(b)
        // where the entries of the contents begin, chapter by chapter, for the title over the slider
        for (i in b.chaptersToSearch()) io.execute { if (doc === b) b.findStarts(i) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !menuShown) hideSystemBars()
        if (hasFocus) keepAwake()
    }

    override fun onStart() {
        super.onStart()
        if (::saver.isInitialized) saver.start()
        whileSeen.start()
    }

    override fun onStop() {
        super.onStop()
        whileSeen.stop()
        if (::saver.isInitialized) saver.stop()
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        if (renew) { renew = false; recreate(); return }
        if (::epub.isInitialized) epub.onResume()
    }

    override fun onPause() {
        super.onPause()
        inFront = false
        if (::epub.isInitialized) epub.onPause()
        savePosition()
    }

    override fun onDestroy() {
        super.onDestroy()
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        // it would keep the closed book in memory until its time is up
        if (::root.isInitialized) { root.removeCallbacks(letScreenSleep); root.removeCallbacks(seekSoon) }
        if (::search.isInitialized) search.release()
        if (::epub.isInitialized) epub.release()
        val d = doc
        doc = null
        io.execute { d?.close() }
        io.shutdown()
    }

    /**
     * Back closes what is open (the settings sheet, the menu, the search bar), and
     * otherwise the book. Android 16 no longer calls onBackPressed, so this is a back callback.
     */
    private val back = OnBackInvokedCallback { goBack() }

    private fun goBack() {
        when {
            pickCard != null || epub.hasPick() -> epub.clearPick()
            panelShown -> setPanel(false)
            menuShown -> setMenu(false)
            ::search.isInitialized && search.active -> search.close()
            else -> finish()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (doc != null && !panelShown && settings.volumeKeys) when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> { epub.next(); return true }
            KeyEvent.KEYCODE_VOLUME_UP -> { epub.prev(); return true }
        }
        return ::keys.isInitialized && keys.down(keyCode, event) || super.onKeyDown(keyCode, event)
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        if (::keys.isInitialized) data += keys.list(textSize = doc?.fixedLayout != true, epub = true)
    }

    private val keyHost = object : ReaderKeys.Host {
        override val keysReady get() = doc != null
        override val keysRtl get() = book.rtl
        override val menuIsOpen get() = menuShown
        override val panelIsOpen get() = panelShown
        override val cardIsOpen get() = pickCard != null || returnPill != null || search.active
        override fun goBack() = this@EpubReaderActivity.goBack()
        override fun turn(d: Int) = if (d > 0) epub.next() else epub.prev()
        override fun toEdge(end: Boolean) {
            val b = doc ?: return
            val (ch, f) = b.locate(if (end) 1f else 0f)
            epub.goTo(ch, f)
        }
        override fun openSearch() = search.open()
        override fun nextFound(d: Int) = search.next(d)
        /** An EPUB has chapters instead of page numbers. */
        override fun openGoTo() = showContents()
        override fun toggleBookmark() {}
        override fun copyPicked(): Boolean {
            val words = pickedWords ?: return false
            epub.clearPick()
            picked.copy(words)
            return true
        }
        override fun pickAll() {
            if (menuShown) setMenu(false)
            epub.pickScreen()
        }
        override fun zoom(d: Int) { if (!epub.zoomStep(d)) onTextSize(d) }
        override fun menuByKey(open: Boolean) {
            setMenu(open)
            if (open) searchButton?.requestFocus()
        }
        override fun nextMark(d: Int, none: () -> Unit) = epub.nextMark(d, none)
        override fun openMark() = epub.openMark()
    }

    /** The words the card on the page is about, for Ctrl+C. */
    private var pickedWords: String? = null

    /** The slider was moved with the keyboard: go there once it stops. */
    private val seekSoon = Runnable { seek?.let { goToSeek(it.progress) } }

    private fun goToSeek(at: Int) {
        val (ch, f) = (doc ?: return).locate(at / 1000f)
        epub.goTo(ch, f)
    }

    /** A size up (1) or down (-1), or back to the usual one (0). */
    override fun onTextSize(d: Int) {
        if (!reading.stepTextSize(d)) return
        recolourSoon()
        val y = panel?.scrollY ?: 0
        rebuildPanel()
        panel?.post { panel?.scrollTo(0, y) }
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

    override fun onPosition(chapter: Int, startFrac: Float, endFrac: Float, page: Int, pages: Int, place: Int, seen: EpubView.Seen?) {
        val b = doc ?: return
        curChapter = chapter; curPage = page; curPages = pages
        progress = (b.chapterStart(chapter) + b.chapterWeight(chapter) * endFrac).toFloat().coerceIn(0f, 1f)
        book.page = chapter
        book.pageOffset = startFrac
        book.place = place
        book.progressValue = progress
        book.chapterTitle = epub.entry?.title
        book.lastOpenedAt = System.currentTimeMillis()
        Library.save(this, book)
        updateLabels()
    }

    override fun onMenuTap() = setMenu(!menuShown)

    override fun onExternalLink(url: String) {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.INFO)
            .title(getString(R.string.open_link))
            .message(url)
            .actions(getString(R.string.cancel), primary = getString(R.string.open)) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
            .show()
    }

    override fun onDeadLink() = notice(getString(R.string.link_outside), ok = false)

    /** Set while Folio wasn't in front: the book is opened anew when it comes back. */
    private var renew = false
    private var inFront = false

    /**
     * Android took away what draws the pages, most often to free memory while another app is in
     * front. The book opens again at the same words. If that keeps happening on the same
     * chapter, say so instead of trying for ever.
     */
    override fun onGone() {
        if (isDestroyed || isFinishing) return
        if (!inFront) { renew = true; return }
        val now = SystemClock.elapsedRealtime()
        if (goneFrom == book.id && now - goneAt < 20_000) {
            goneAt = 0L
            failed(getString(R.string.reader_stopped), getString(R.string.reader_stopped_body))
            return
        }
        goneAt = now
        goneFrom = book.id
        recreate()
    }

    override fun onLinkJump() {
        returnPill?.let { root.removeView(it) }
        val pill = primaryButton(c, getString(R.string.back_where_i_was), LineIcon.Kind.BACK) {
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

    override fun onPick(text: String?, anchor: RectF?) {
        hidePickCard()
        if (text == null || anchor == null) return
        pickedWords = text
        pickCard = picked.showCard(root, anchor, insetL, insetT, insetR, insetB, text) { epub.clearPick() }
    }

    private fun hidePickCard() {
        pickedWords = null
        val card = pickCard ?: return
        pickCard = null
        PickedText.remove(root, card)
    }

    private fun notice(title: String, ok: Boolean = true) {
        Notice.show(root, c, title, null, ok, top = true, offsetPx = insetT + if (menuShown) (topBar?.height?.takeIf { it > 0 } ?: dp(68)) + dp(8) else 0)
    }

    override fun onFailed(message: String) = failed(getString(R.string.cant_open_book), message)

    private fun failed(title: String, message: String) {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.INFO)
            .title(title)
            .message(message)
            .actions(null, primary = getString(R.string.back_to_library), primaryIcon = null) { finish() }
            .apply { dialog.setOnCancelListener { finish() } }
            .show()
    }

    // =====================================================================
    // Settings -> view
    // =====================================================================

    private fun configure() {
        look = Themes.look(reading)
        epub.cfg.apply {
            zoom = reading.epubZoom
            font = reading.epubFont
            spacing = reading.epubSpacing
            margins = reading.epubMargins
            scroll = settings.scrollFor(book)
            pagesSetting = settings.pagesFor(book)
            rtl = book.rtl
            turnStyle = saver.turn(reading.turnStyle)
            paper = look.paper
            ink = look.ink
            dark = look.dark
            link = if (look.dark) 0xFF9DB4A0.toInt() else 0xFF5E7462.toInt()
            grayscale = reading.grayscale
            texture = reading.texture
        }
    }

    private fun reconfigure() {
        configure()
        epub.relayout()
    }

    private fun savePosition() {
        // nothing to note while a chapter is still loading: the place saved before stands
        if (doc == null || !epub.isReady) return
        val (ch, f) = epub.position()
        book.page = ch
        book.pageOffset = f
        book.place = epub.place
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
        val title = epub.entry?.title ?: getString(R.string.chapter_n, curChapter + 1)
        val pct = getString(R.string.percent, (progress * 100).roundToInt())
        chapterLabel?.text = title
        pctLabel?.text = pct
        subView?.text = if (curPages > 0) getString(R.string.chapter_page, title, curPage + 1, curPages) else title
        if (!seekTracking) seek?.progress = (progress * 1000).roundToInt()
    }

    private fun buildChrome() {
        val inPanel = panel?.focusedPlace() ?: -1
        topBar?.let { root.removeView(it) }
        bottomBar?.let { root.removeView(it) }
        panel?.let { root.removeView(it) }

        // on a narrow screen (a foldable's cover screen) the title gets its own line under the buttons
        val card = TopCard(this, dp(CHROME_WIDTH)).apply {
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPaddingRelative(dp(8), dp(8), dp(8), dp(8))
            swallowTaps()
        }
        val buttons = card.row
        buttons.addView(circleButton(c, LineIcon.Kind.BACK, raised = false) { finish() }.apply {
            background = null; contentDescription = getString(R.string.back_to_library)
        })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(6), 0, dp(10), 0) }
        col.addView(calmText(book.title, 16f, c.text, CalmType.semibold).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        subView = calmText("", 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        col.addView(subView)
        card.addTitle(col)
        buttons.addView(circleButton(c, LineIcon.Kind.SEARCH, raised = false) { if (doc != null) search.open() }.apply {
            searchButton = this
            background = null
            contentDescription = getString(R.string.search_in_book)
        })
        buttons.addView(circleButton(c, LineIcon.Kind.LIST, raised = false) { showContents() }.apply {
            background = null; contentDescription = getString(R.string.contents)
        })
        buttons.addView(circleButton(c, null, "Aa", raised = false) { setPanel(!panelShown) }.apply {
            aaButton = this
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            contentDescription = getString(R.string.reading_settings)
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        root.addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        topBar = card

        val bottom = CappedCard(this, dp(CHROME_WIDTH)).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPaddingRelative(dp(20), dp(14), dp(20), dp(10))
            swallowTaps()
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        chapterLabel = calmText("", 15f, c.text, CalmType.medium).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        pctLabel = calmText("", 13.5f, c.text2, CalmType.medium).apply { setPaddingRelative(dp(12), 0, 0, 0) }
        row.addView(chapterLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(pctLabel)
        bottom.addView(row)
        val sb = SeekBar(this).apply {
            calm(c)
            layoutDirection = if (book.rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            contentDescription = getString(R.string.place_in_book)
            max = 1000
            progress = (this@EpubReaderActivity.progress * 1000).roundToInt()
            setPaddingRelative(dp(10), dp(14), dp(10), dp(8))
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                root.removeCallbacks(seekSoon)
                if (!seekTracking) root.postDelayed(seekSoon, 350)
                val b = doc ?: return
                val (ch, f) = b.locate(p / 1000f)
                chapterLabel?.text = b.titleAt(ch, f) ?: getString(R.string.chapter_n, ch + 1)
                pctLabel?.text = getString(R.string.percent, p / 10)
            }
            override fun onStartTrackingTouch(s: SeekBar) { seekTracking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                seekTracking = false
                goToSeek(s.progress)
            }
        })
        bottom.addView(sb, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)))
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        bottomBar = bottom
        seek = sb

        val sheet = CappedScrollView(this, 0.74f, dp(620)).apply {
            onSwipeDown = { closeSheetBySwipe() }
            isVerticalScrollBarEnabled = false
            swallowTaps()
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
        card.visibility = if (menuShown) View.VISIBLE else View.GONE
        bottom.visibility = if (menuShown && !panelShown) View.VISIBLE else View.GONE
        sheet.visibility = if (panelShown) View.VISIBLE else View.GONE
        if (panelShown) sheet.focusPlace(inPanel)
        search.restyle(c)
        liftSearchBar()
    }

    /** The search bar sits above the bottom card while the menu is open, and hides behind the "Aa" sheet. */
    private fun liftSearchBar() {
        if (!::search.isInitialized) return
        fun lift() = if (menuShown && !panelShown) (bottomBar?.height ?: 0) + dp(10) else 0
        search.setChrome(lift(), panelShown)
        if (menuShown && !panelShown && (bottomBar?.height ?: 0) == 0) bottomBar?.post { search.setChrome(lift(), panelShown) }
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
        panelBody?.setPaddingRelative(dp(22), dp(12), dp(22), insetB + dp(24))
        panel?.below = insetB + dp(12)
        if (::search.isInitialized) search.place(insetL, insetR, insetB)
    }

    private fun applyWindowColors() {
        window.decorView.setBackgroundColor(look.paper)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (look.dark) 0 else mask, mask)
    }

    /**
     * "Keep screen on" holds the screen on while you read: every touch, page turn or key press
     * starts the time again, and after [Saver.awakeMinutes] without one the phone's own screen
     * timeout takes over, so a book left open doesn't keep the screen lit until the battery runs out.
     */
    private fun applyKeepScreen() {
        screenHeld = false
        root.removeCallbacks(letScreenSleep)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        keepAwake()
    }

    private var screenHeld = false
    private val letScreenSleep = Runnable {
        screenHeld = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun keepAwake() {
        if (!::settings.isInitialized || !::root.isInitialized || !settings.keepScreenOn) return
        if (!screenHeld) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            screenHeld = true
        }
        root.removeCallbacks(letScreenSleep)
        root.postDelayed(letScreenSleep, saver.awakeMinutes * 60_000L)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        keepAwake()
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
        if (show) epub.clearPick()
        if (!show && panelShown) setPanel(false)
        // no key is lost on a button that is on its way out
        if (!show) keys.backToPage(topBar, bottomBar, panel)
        topBar?.let { fade(it, show, animate, fromTop = true) }
        bottomBar?.let { fade(it, show && !panelShown, animate, fromTop = false) }
        if (show) window.insetsController?.show(WindowInsets.Type.systemBars()) else hideSystemBars()
        liftSearchBar()
    }

    /** The sheet was swiped down: it has already slid away, so hide it at once and go back to reading. */
    private fun closeSheetBySwipe() {
        panelShown = false
        panel?.place(false)
        setMenu(false)
    }

    private fun setPanel(show: Boolean) {
        panelShown = show
        if (show && !menuShown) setMenu(true)
        panel?.slide(show)
        bottomBar?.let { fade(it, !show && menuShown, true, fromTop = false) }
        if (show) { panel?.scrollTo(0, 0); scrollToChosenSwatch() }
        // opened or closed with the keyboard: it goes on in the sheet, and back at the button
        if (!root.isInTouchMode) { if (show) panelBody?.requestFocus() else if (menuShown) aaButton?.requestFocus() }
        liftSearchBar()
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
    // Search
    // =====================================================================

    /** Looks through the book chapter by chapter on the background thread, in the file's own text. */
    private val finder = object : BookSearch.Engine {
        override fun start(key: String, typed: String, job: BookSearch.Run) {
            val b = doc
            if (b == null || b.spine.isEmpty()) { job.finish(); return }
            val n = b.spine.size
            var total = 0
            lateinit var chapter: (Int) -> Unit
            chapter = { i ->
                try {
                    io.execute {
                        if (job.cancelled) return@execute
                        val text = b.chapterText(i)
                        val f = Find.fold(text)
                        val spots = Find.spots(f, text, key, BookSearch.MAX - total)
                        val hits = spots.mapIndexed { k, sp ->
                            val p = Find.passage(text, sp)
                            Hit(i, k, spots.size, sp.at / f.text.length.coerceAtLeast(1).toFloat(), p[0], p[1], p[2], start = sp.start, end = sp.end)
                        }
                        total += hits.size
                        job.add(hits, i + 1, n)
                        if (i + 1 < n && total < BookSearch.MAX) whileSeen.run { chapter(i + 1) } else job.finish()
                    }
                } catch (_: RejectedExecutionException) {
                    // the book is closing
                }
            }
            chapter(0)
        }

        override fun place(h: Hit): String = doc?.titleOf(h.at, h.start) ?: getString(R.string.chapter_n, h.at + 1)

        override fun show(h: Hit, all: List<Hit>, key: String) {
            if (menuShown) setMenu(false)
            returnPill?.let { root.removeView(it) }
            returnPill = null
            epub.showFind(key, h.at, h.nth, h.of, h.pos)
        }

        override fun unmark() = epub.clearFind()
    }

    // =====================================================================
    // Contents
    // =====================================================================

    private fun showContents() {
        val b = doc ?: return
        val dlg = CalmDialog(this, c, sheet = true).label(getString(R.string.contents))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // (contents that lead to none of the book's chapters are of no use)
        val entries = b.toc.takeIf { l -> l.any { b.spineIndexOf(it.path) >= 0 } } ?: run {
            b.spine.mapIndexed { i, s -> EpubBook.TocEntry(getString(R.string.section_n, i + 1), s.path, null, 0) }
        }
        val current = epub.entry
        val currentPath = b.spine.getOrNull(curChapter)?.path
        var currentRow: View? = null
        for (e in entries) {
            val here = if (entries === b.toc) e === current else e.path == currentPath
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPaddingRelative(dp(8 + 18 * e.depth.coerceAtMost(3)), dp(13), dp(8), dp(13))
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
        val at = col.focusedPlace()
        fillPanel(col)
        col.focusPlace(at)
    }

    private fun applyTurn() {
        epub.cfg.turnStyle = saver.turn(reading.turnStyle)
        showTurnNote()
    }

    /** Battery Saver went on or off, or "Save battery" did. */
    private fun onSaver() {
        applyTurn()
        applyKeepScreen()
        root.post {
            if (isDestroyed) return@post
            val y = panel?.scrollY ?: 0
            rebuildPanel()
            panel?.post { panel?.scrollTo(0, y) }
        }
    }

    /** Under the page turn: why pages slide although Curl is chosen. */
    private var turnNote: View? = null

    private fun turnNote() = note(getString(R.string.save_battery_turn)).also { turnNote = it; showTurnNote() }

    private fun showTurnNote() {
        turnNote?.visibility = if (saver.turn(reading.turnStyle) != reading.turnStyle) View.VISIBLE else View.GONE
    }

    private fun fillPanel(col: LinearLayout) {
        col.removeAllViews()
        col.addView(View(this).apply { background = roundRect(c.line, dpf(2f)) }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6)
        })

        section(col, getString(R.string.s_page_colour))
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var selected: View? = null
        for (p in Themes.presets) swatches.addView(swatch(p).also { if (p.id == reading.theme) selected = it })
        val sw = HorizontalScrollView(this).apply { isFocusable = false; isHorizontalScrollBarEnabled = false; clipToPadding = false; addView(swatches) }
        col.addView(sw)
        swatchRow = sw
        chosenSwatch = selected
        scrollToChosenSwatch()
        if (reading.theme == "custom") {
            // the same paper as in PDFs: from white to a warm front-light, and dimmer
            col.addView(slider(getString(R.string.warmth), 100, reading.warmth) { reading.warmth = it; recolourSoon() })
            col.addView(slider(getString(R.string.dim), 40, reading.dim) { reading.dim = it; recolourSoon() })
        }

        section(col, getString(R.string.e_s_text))
        textControls(col, c, reading) { reconfigure() }

        section(col, getString(R.string.e_s_layout))
        // Layout and columns are kept for this book (the default lives in Settings).
        // Columns and the page turn only mean something in Pages, so they are hidden in Scroll.
        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (settings.scrollFor(book)) View.GONE else View.VISIBLE
        }
        col.addView(Segmented(this, c, listOf(LineIcon.Kind.BOOK to getString(R.string.pages), LineIcon.Kind.SCROLL to getString(R.string.scroll)), if (settings.scrollFor(book)) 1 else 0) {
            settings.pin(book, scroll = it == 1); Library.save(this, book); reconfigure()
            columns.visibility = if (it == 1) View.GONE else View.VISIBLE
        })
        col.addView(columns, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        section(columns, getString(R.string.e_s_columns))
        columns.addView(Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two)), settings.pagesFor(book).coerceIn(0, 2)) {
            settings.pin(book, pages = it); Library.save(this, book); reconfigure()
        })
        columns.addView(note(getString(R.string.columns_note)))

        // Pages don't turn in Scroll either, so the page turn hides with the columns.
        section(columns, getString(R.string.e_s_page_turn))
        columns.addView(Segmented(this, c, listOf(null to getString(R.string.curl), null to getString(R.string.slide), null to getString(R.string.none)), (2 - reading.turnStyle).coerceIn(0, 2)) {
            reading.turnStyle = 2 - it
            applyTurn()
        })
        columns.addView(turnNote())

        section(col, getString(R.string.e_s_this_book))
        val g1 = toggleGroup(col)
        toggleRow(g1, getString(R.string.rtl_pages), getString(R.string.rtl_pages_sub), book.rtl) { v ->
            book.rtl = v; book.rtlChecked = true; Library.save(this, book); reconfigure()
            seek?.layoutDirection = if (v) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }

        section(col, getString(R.string.e_s_display))
        val g2 = toggleGroup(col)
        toggleRow(g2, getString(R.string.eink), getString(R.string.eink_sub_epub), reading.grayscale) { reading.grayscale = it; reconfigure() }
        toggleRow(g2, getString(R.string.texture), null, reading.texture) { reading.texture = it; reconfigure() }
        toggleRow(g2, getString(R.string.volume_keys), null, settings.volumeKeys) { settings.volumeKeys = it }
        toggleRow(g2, getString(R.string.keep_screen_on), getString(R.string.keep_screen_on_sub, saver.awakeMinutes), settings.keepScreenOn) { settings.keepScreenOn = it; applyKeepScreen() }
        toggleRow(g2, getString(R.string.save_battery), getString(R.string.save_battery_sub_epub, KEEP_AWAKE_MINUTES_SAVING), settings.saveBattery) { settings.saveBattery = it; saver.look() }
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

    private fun section(col: LinearLayout, title: String) {
        col.addView(sectionLabel(c, title), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(24); bottomMargin = dp(14) })
    }

    private fun note(text: String): View = calmText(text, 13f, c.text2).apply { setPaddingRelative(dp(4), dp(10), dp(4), 0) }

    /** The Custom paper follows its sliders: the page is laid out again once they pause. */
    private val recolour = Runnable { configure(); applyWindowColors(); epub.relayout() }

    private fun recolourSoon() {
        epub.removeCallbacks(recolour)
        epub.postDelayed(recolour, 120)
    }

    private fun slider(label: String, maxValue: Int, value: Int, onChange: (Int) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, dp(8), 0, 0)
        }
        row.addView(calmText(label, 14.5f, c.text, CalmType.medium), LinearLayout.LayoutParams(dp(72), WRAP_CONTENT))
        val valueText = calmText(getString(R.string.number, value), 13f, c.text2, CalmType.medium)
        val sb = SeekBar(this).apply { calm(c); max = maxValue; progress = value; contentDescription = label }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                valueText.text = getString(R.string.number, p)
                if (fromUser) onChange(p)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {
                // the Custom swatch shows the new colour
                val y = panel?.scrollY ?: 0
                rebuildPanel()
                panel?.post { panel?.scrollTo(0, y) }
            }
        })
        row.addView(sb, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(valueText, LinearLayout.LayoutParams(dp(34), WRAP_CONTENT))
        return row
    }

    private fun swatch(p: Preset): View {
        val sel = reading.theme == p.id
        val paper = if (p.id == "custom") Themes.customPaper(reading.warmth, reading.dim) else p.paper
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(6), dp(4), dp(6), dp(7))
            pressable(c, dpf(16f))
            setOnClickListener {
                reading.theme = p.id
                val wasDark = look.dark
                configure()
                applyWindowColors()
                epub.relayout()
                if (look.dark != wasDark) { c = CalmColors(look.dark); buildChrome() } else {
                    val y = panel?.scrollY ?: 0
                    rebuildPanel()
                    panel?.post { panel?.scrollTo(0, y) }
                }
            }
        }
        val circle = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paper)
                setStroke(if (sel) dp(3) else dp(1), if (sel) c.accent else c.line)
            }
            soften(c, 2f)
            if (sel) addView(icon(LineIcon.Kind.CHECK, if (p.dark) 0xFFD2D6CF.toInt() else c.accent, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        box.addView(circle, LinearLayout.LayoutParams(dp(52), dp(52)).apply { setMargins(dp(2), dp(2), dp(2), dp(8)) })
        box.addView(calmText(getString(p.labelRes), 13f, if (sel) c.text else c.text2, if (sel) CalmType.semibold else CalmType.regular))
        return box
    }

    private fun toggleGroup(col: LinearLayout): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(c.bg, dpf(20f), c.line, dp(1))
            setPaddingRelative(dp(4), dp(4), dp(4), dp(4))
        }
        col.addView(g, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return g
    }

    private fun toggleRow(group: LinearLayout, label: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit) {
        if (group.childCount > 0) group.addView(View(this).apply { setBackgroundColor(c.line) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { marginStart = dp(12); marginEnd = dp(8) })
        val toggle = CalmToggle(this, c).apply { setInitial(value); this.onChange = onChange }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(12), dp(13), dp(8), dp(13))
            switchRow(c, toggle, dpf(16f), android.widget.Switch::class.java, { toggle.checked }) { toggle.performClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(calmText(label, 15.5f, c.text))
        if (sub != null) texts.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(toggle)
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}
