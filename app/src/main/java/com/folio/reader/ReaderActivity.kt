package com.folio.reader

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.FileOutputStream
import java.text.DateFormat
import java.util.Date
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ReaderActivity : Activity(), ReaderView.Listener, PdfTextPane.Host {

    companion object {
        const val EXTRA_ID = "book_id"
        private val NO_TRIM = floatArrayOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f)
        /** What the highlight card hands back besides a colour index. */
        private const val PICK_COPY = -1
        private const val PICK_REMOVE = -2
        private const val PICK_TRANSLATE = -3
        private const val PICK_ASK = -4
        private const val PICK_MORE = -5
    }

    private lateinit var settings: Settings
    private lateinit var saver: Saver
    private val whileSeen = WhileSeen()
    private lateinit var book: Book
    /** This book's reading settings: what Aa changes is kept for this book only. */
    private lateinit var reading: BookSettings
    private lateinit var look: Look
    private lateinit var c: CalmColors

    private lateinit var root: FrameLayout
    private lateinit var reader: ReaderView
    /** The book as flowing text, while Text is chosen in Aa instead of Page. */
    private var pane: PdfTextPane? = null
    private var topBar: LinearLayout? = null
    private var bottomBar: LinearLayout? = null
    private var panel: CappedScrollView? = null
    private var panelBody: LinearLayout? = null
    private var titleView: TextView? = null
    private var subView: TextView? = null
    private var pageLabel: TextView? = null
    /** Under the page number in Text view: the same place in the other numbering. */
    private var hintLabel: TextView? = null
    private var numberBox: View? = null
    private var pctLabel: TextView? = null
    private var seek: SeekBar? = null
    private var customBox: LinearLayout? = null
    private var bookmarkButton: FrameLayout? = null
    /** Floating colour / copy / remove actions for picked text or a tapped highlight. */
    private var markCard: LinearLayout? = null
    private var returnPill: View? = null
    private var viewer: PictureViewer? = null
    private var noteCard: CalmDialog? = null

    private lateinit var notes: BookNotes
    private lateinit var search: BookSearch
    private lateinit var keys: ReaderKeys
    /** Where the focus goes when the menu is opened with the keyboard, and when the "Aa" sheet closes. */
    private var searchButton: View? = null
    private var aaButton: View? = null

    private var doc: PdfDoc? = null
    private var menuShown = false
    private var panelShown = false
    private var seekTracking = false
    private var pwDialog: CalmDialog? = null
    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0
    private var first = 0
    private var last = 0
    private var count = 0

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CalmType.init(this)
        settings = Settings(this)
        saver = Saver(this, settings) { onSaver() }
        val id = intent.getStringExtra(EXTRA_ID)
        book = id?.let { Library.get(this, it) } ?: run { finish(); return }
        reading = settings.forBook(this, book)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        look = Themes.look(reading)
        c = CalmColors(look.dark)
        notes = Notes.load(this, book.id)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)

        root = FrameLayout(this)
        reader = ReaderView(this).also { it.listener = this }
        root.addView(reader, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        keys = ReaderKeys(this, root, keyHost)
        search = BookSearch(this, c, root, finder)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val cut = insets.getInsets(WindowInsets.Type.displayCutout())
            insetL = bars.left; insetT = bars.top; insetR = bars.right; insetB = bars.bottom
            placeChrome()
            reader.setSafeInsets(cut.left, cut.top, cut.right, cut.bottom)
            safe = intArrayOf(cut.left, cut.top, cut.right, cut.bottom)
            pane?.view?.setSafeInsets(cut.left, cut.top, cut.right, cut.bottom)
            insets
        }

        buildChrome()
        applyAll()
        setMenu(false, animate = false)

        val saved = Session.passwords[book.id] ?: Secrets.get(this, book.id)
        open(saved, remember = false, fromSaved = saved != null)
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
        if (textGone) { textGone = false; onTextGone(); return }
        pane?.let { it.view.onResume(); it.resume() }
    }

    override fun onPause() {
        super.onPause()
        inFront = false
        savePosition()
        pane?.let { it.pause(); it.view.onPause() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && ::reader.isInitialized) reader.trim()
    }

    override fun onDestroy() {
        super.onDestroy()
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        // it would keep the closed book in memory until its time is up
        if (::root.isInitialized) { root.removeCallbacks(letScreenSleep); root.removeCallbacks(seekSoon) }
        pwDialog?.dismiss()
        viewer?.dismiss()
        noteCard?.dismiss()
        pane?.release()
        pane = null
        if (::search.isInitialized) search.release()
        if (::reader.isInitialized) reader.release()
        doc?.close()
        doc = null
    }

    /**
     * Back closes what is open (picked text, the settings sheet, the menu, the search bar), and
     * otherwise the book. Android 16 no longer calls onBackPressed, so this is a back callback.
     */
    private val back = OnBackInvokedCallback { goBack() }

    private fun goBack() {
        when {
            markCard != null || pane?.view?.hasPick() == true -> clearPick()
            panelShown -> setPanel(false)
            menuShown -> setMenu(false)
            ::search.isInitialized && search.active -> search.close()
            else -> finish()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (doc != null && !panelShown && settings.volumeKeys) when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> { turn(1); return true }
            KeyEvent.KEYCODE_VOLUME_UP -> { turn(-1); return true }
        }
        return ::keys.isInitialized && keys.down(keyCode, event) || super.onKeyDown(keyCode, event)
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        if (::keys.isInitialized) data += keys.list(textSize = pane != null, epub = false)
    }

    private val keyHost = object : ReaderKeys.Host {
        override val keysReady get() = doc != null
        override val keysRtl get() = book.rtl
        override val menuIsOpen get() = menuShown
        override val panelIsOpen get() = panelShown
        override val cardIsOpen get() = markCard != null || returnPill != null || search.active
        override fun goBack() = this@ReaderActivity.goBack()
        override fun turn(d: Int) = this@ReaderActivity.turn(d)
        override fun toEdge(end: Boolean) {
            val t = pane
            clearPick()
            if (t == null) reader.goTo(if (end) max(0, count - 1) else 0) else t.goToTextPage(if (end) t.total else 1)
        }
        override fun openSearch() = search.open()
        override fun nextFound(d: Int) = search.next(d)
        override fun openGoTo() = goToDialog()
        override fun toggleBookmark() = this@ReaderActivity.toggleBookmark()
        override fun copyPicked(): Boolean {
            val words = pickedWords ?: return false
            clearPick()
            copy(words)
            return true
        }
        override fun pickAll() {
            if (menuShown) setMenu(false)
            pane?.view?.pickScreen() ?: reader.pickPage()
        }
        override fun zoom(d: Int) { if (pane != null) onTextSize(d) else reader.zoomStep(d) }
        override fun menuByKey(open: Boolean) {
            setMenu(open)
            if (open) searchButton?.requestFocus()
        }
        override fun nextMark(d: Int, none: () -> Unit) {
            val v = pane?.view
            if (v != null) v.nextMark(d, none) else if (!reader.nextMark(d)) none()
        }
        override fun openMark() = pane?.view?.openMark() ?: reader.openMark()
    }

    /** The words the card on the page is about, for Ctrl+C. */
    private var pickedWords: String? = null

    /** The slider was moved with the keyboard: go there once it stops. */
    private val seekSoon = Runnable { seek?.let { goToSeek(it.progress) } }

    private fun goToSeek(at: Int) {
        val t = pane
        when {
            t == null -> reader.goTo(at)
            reading.pdfNumbers -> t.goTo(at)
            else -> t.goToTextPage(at + 1)
        }
    }

    /** Text view: a size up (1) or down (-1), or back to the usual one (0). */
    override fun onTextSize(d: Int) {
        if (!reading.stepTextSize(d)) return
        root.removeCallbacks(restyleSoon)
        root.postDelayed(restyleSoon, 120)
        if (panelShown) rebuildPanelKeepingScroll() else rebuildPanel()
    }

    private fun turn(d: Int) {
        val v = pane?.view
        if (v != null) { if (d > 0) v.next() else v.prev() } else if (d > 0) reader.next() else reader.prev()
    }

    /** Puts picked text down, in whichever view it was picked. */
    private fun clearPick() {
        hideMarkCard()
        reader.clearSelection()
        pane?.view?.clearPick()
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) &&
            settings.volumeKeys && doc != null && !panelShown
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    // =====================================================================
    // Opening (with password)
    // =====================================================================

    private fun open(pw: String?, remember: Boolean, fromSaved: Boolean) {
        reader.message = getString(R.string.opening)
        // the first time, read a little of the text to tell whether this is an Arabic book
        val sample = !book.rtlChecked && !book.rtl
        PdfDoc.open(Library.file(this, book.id), pw, PdfDoc.plainDir(this), Sizes.file(this, book.id), sampleText = sample) { res ->
            if (isFinishing || isDestroyed) {
                res.getOrNull()?.close()
                return@open
            }
            res.onSuccess { onOpened(it, pw, remember) }
            res.onFailure { e ->
                if (e is PasswordException) {
                    reader.message = ""
                    val msg = when {
                        fromSaved -> getString(R.string.pw_saved_stale)
                        e.wrong -> getString(R.string.pw_wrong)
                        else -> null
                    }
                    if (fromSaved) {
                        Secrets.forget(this, book.id)
                        Session.passwords.remove(book.id)
                    }
                    book.encrypted = true
                    Library.save(this, book)
                    askPassword(msg)
                } else {
                    reader.message = getString(R.string.cant_open_pdf)
                    CalmDialog(this, c)
                        .badge(LineIcon.Kind.INFO)
                        .title(getString(R.string.cant_open_pdf))
                        .message(getString(R.string.cant_open_pdf_body))
                        .actions(null, primary = getString(R.string.back_to_library), primaryIcon = null) { finish() }
                        .apply { dialog.setOnCancelListener { finish() } }
                        .show()
                }
            }
        }
    }

    private fun onOpened(d: PdfDoc, pw: String?, remember: Boolean) {
        doc = d
        var savedOk = false
        if (pw != null) {
            Session.passwords[book.id] = pw
            book.encrypted = true
            if (remember) savedOk = Secrets.put(this, book.id, pw)
        }
        book.pageCount = d.pageCount
        book.lastOpenedAt = System.currentTimeMillis()
        if (!book.rtlChecked) {
            // Arabic books turn their pages right to left from the start. Judged once; the
            // switch in the reading settings has the last word.
            book.rtlChecked = true
            if (!book.rtl && TextDir.bookLooksRtl(d.textSample, book.title)) {
                book.rtl = true
                reader.setBookOptions(book.rtl, book.coverAlone)
                seek?.layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
        }
        Library.save(this, book)
        seek?.max = max(0, d.pageCount - 1)
        reader.setDocument(d, cropFor(book), book.page, book.pageOffset)
        reader.setNotes(notes.highlights, notes.bookmarks.map { it.page })
        if (book.trim && (book.crop?.size != 8 || book.cropLevel != book.trimLevel)) computeCrop(d)
        makeThumb(d)
        if (reading.pdfText) showText(max(0, if (book.textPage >= 0) book.textPage else book.page), if (book.textPage >= 0) max(0, book.place) else 0)
        rebuildPanel()
        if (pw != null && remember) {
            if (savedOk) notice(getString(R.string.all_set), getString(R.string.pw_saved))
            else notice(getString(R.string.pw_save_failed), getString(R.string.pw_save_failed_body), ok = false)
        }
    }

    private fun askPassword(error: String?) {
        var visible = false
        lateinit var pill: InputPill
        pill = InputPill(this, c, LineIcon.Kind.KEY, getString(R.string.password), LineIcon.Kind.EYE) {
            visible = !visible
            val pos = pill.edit.selectionEnd
            pill.edit.inputType = InputType.TYPE_CLASS_TEXT or
                if (visible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
            pill.edit.typeface = CalmType.regular
            pill.edit.setSelection(pos.coerceAtLeast(0))
            pill.setTrailing(if (visible) LineIcon.Kind.EYE_OFF else LineIcon.Kind.EYE)
        }
        pill.edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        pill.getChildAt(pill.childCount - 1).contentDescription = getString(R.string.show_password)
        pill.edit.typeface = CalmType.regular
        pill.edit.imeOptions = EditorInfo.IME_ACTION_DONE

        val check = CalmCheck(this, c).apply { checked = true }
        val rememberRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(check)
            addView(calmText(getString(R.string.remember_pw), 15f, c.text).apply { setPaddingRelative(dp(12), 0, 0, 0) })
            switchRow(c, check, dpf(14f), android.widget.CheckBox::class.java, { check.checked }) { check.checked = !check.checked }
        }

        val dlg = CalmDialog(this, c).badge(LineIcon.Kind.LOCK).title(getString(R.string.pdf_protected)).message(book.title)
        if (error != null) {
            dlg.add(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundRect(c.mist, dpf(14f))
                setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
                addView(icon(LineIcon.Kind.INFO, c.accent, 18))
                addView(calmText(error, 13.5f, c.text).apply { setPaddingRelative(dp(10), 0, 0, 0) })
            }, 16)
        }
        dlg.add(pill, 20)
        dlg.add(rememberRow, 16)
        val submit = {
            val pw = pill.edit.text.toString()
            if (pw.isNotEmpty()) {
                dlg.dialog.setOnCancelListener(null)
                dlg.dismiss()
                open(pw, check.checked, fromSaved = false)
            }
        }
        dlg.actions(getString(R.string.cancel), { finish() }, primary = getString(R.string.open), autoDismiss = false) { submit() }
        dlg.dialog.setCanceledOnTouchOutside(false)
        dlg.dialog.setOnCancelListener { finish() }
        pill.edit.onAction(EditorInfo.IME_ACTION_DONE) { submit() }
        dlg.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        dlg.show()
        pill.edit.requestFocus()
        pwDialog = dlg
    }

    private fun cropFor(b: Book): FloatArray? {
        val cr = b.crop ?: return null
        if (!b.trim || cr.size != 8 || b.cropLevel != b.trimLevel) return null
        val nothingToTrim = (0 until 8).all { cr[it] == NO_TRIM[it] }
        return if (nothingToTrim) null else cr
    }

    private fun computeCrop(d: PdfDoc) {
        notice(getString(R.string.measuring), getString(R.string.measuring_body))
        val level = book.trimLevel
        d.submit {
            val cr = d.computeCrop(tight = level == 2)
            runOnUiThread {
                if (doc !== d || isDestroyed || book.trimLevel != level) return@runOnUiThread
                book.crop = cr ?: NO_TRIM.copyOf()
                book.cropLevel = level
                Library.save(this, book)
                if (cr == null) notice(getString(R.string.nothing_to_trim), getString(R.string.nothing_to_trim_body), ok = false)
                else notice(getString(R.string.all_set), getString(R.string.margins_trimmed))
                reader.setCrop(cropFor(book))
            }
        }
    }

    private fun makeThumb(d: PdfDoc) {
        val f = Library.thumb(this, book.id)
        if (f.exists() || d.pageCount == 0) return
        d.submit {
            val b = d.renderWhole(0, 360) ?: return@submit
            val tmp = java.io.File(f.path + ".tmp")
            try {
                FileOutputStream(tmp).use { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                if (!tmp.renameTo(f)) tmp.delete()
            } catch (_: Exception) {
                tmp.delete()
            }
        }
    }

    private fun savePosition() {
        if (doc == null) return
        val t = pane
        if (t != null) {
            // nothing to note while the text is still loading: the place saved before stands
            if (!t.shown || !t.view.isReady) return
            book.page = t.page
            book.pageOffset = 0f
            book.endPage = t.lastPage
            book.textPage = t.page
            book.place = t.ch
        } else {
            val (p, f) = reader.position()
            book.page = p
            book.pageOffset = f
            book.endPage = reader.lastVisiblePage()
        }
        book.lastOpenedAt = System.currentTimeMillis()
        Library.save(this, book)
    }

    private fun notice(title: String, message: String? = null, ok: Boolean = true) {
        Notice.show(root, c, title, message, ok, top = true, offsetPx = insetT + if (menuShown) (topBar?.height?.takeIf { it > 0 } ?: dp(68)) + dp(8) else 0)
    }

    // =====================================================================
    // ReaderView.Listener
    // =====================================================================

    override fun onPageChanged(first: Int, last: Int, count: Int) {
        this.first = first; this.last = last; this.count = count
        if (pane != null) return // the pages are only waiting behind the text
        updateLabels()
        updateBookmarkButton()
        savePosition()
    }

    /** The slider follows the numbering that leads: the printed pages, or the pages of the text. */
    private fun updateSeek() {
        if (seekTracking) return
        val t = pane
        if (t != null && !reading.pdfNumbers) {
            seek?.max = max(0, t.total - 1)
            seek?.progress = t.textPage - 1
        } else {
            seek?.max = max(0, count - 1)
            seek?.progress = if (t != null) t.page else first
        }
    }

    private fun updateLabels() {
        if (count == 0) return
        updateSeek()
        val t = pane
        hintLabel?.visibility = if (t != null) View.VISIBLE else View.GONE
        numberBox?.contentDescription = getString(if (t != null) R.string.switch_numbers else R.string.go_to_page)
        if (t != null) {
            if (t.shown) textLabels(t)
            return
        }
        val pages = if (last > first) getString(R.string.pages_of, first + 1, last + 1, count) else getString(R.string.page_of, first + 1, count)
        val pct = getString(R.string.percent, ((last + 1) * 100f / count).roundToInt())
        showNumber(pages)
        pctLabel?.text = pct
        subView?.text = "$pages  ·  $pct"
    }

    /** The page number in the bottom card, set a little smaller where a long one wouldn't fit whole. */
    private fun showNumber(words: String) {
        val v = pageLabel ?: return
        val box = numberBox ?: return
        val room = ((box.parent as? View)?.width ?: 0) - box.paddingStart - box.paddingEnd + dp(10)
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        if (room > dp(60)) {
            // letters don't shrink quite evenly, so measure again at each size
            var size = 15f
            while (size > 11f && v.paint.measureText(words) > room - dp(4)) {
                size -= 0.25f
                v.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            }
        }
        v.text = words
    }

    override fun onMenuTap() {
        setMenu(!menuShown)
    }

    override fun onPageLabelTap() {
        goToDialog()
    }

    // =====================================================================
    // Text view: the PDF as flowing text
    // =====================================================================

    private var safe = IntArray(4)

    /** Page or Text was chosen in Aa. */
    private fun chooseText(on: Boolean) {
        val d = doc ?: return
        if (on == (pane != null)) return
        if (!on) { closeText(); return }
        d.submit {
            val n = d.pageCount
            val words = (0..7).map { it * (n - 1) / 7 }.distinct().any { d.hasText(it) } || d.hasText(first)
            runOnUiThread {
                if (isDestroyed || pane != null) return@runOnUiThread
                if (!words) {
                    // a scan: there are no words to lay out, so it stays as it is
                    rebuildPanelKeepingScroll()
                    notice(getString(R.string.no_pdf_text_title), getString(R.string.no_pdf_text_body), ok = false)
                    return@runOnUiThread
                }
                reading.pdfText = true
                // back to the same words when the reader hasn't left their page since
                val same = book.textPage in first..last && book.place >= 0
                if (same) showText(book.textPage, book.place) else showText(reader.focusPage().coerceIn(first, last), 0)
                rebuildPanelKeepingScroll()
            }
        }
    }

    /** Lay the text over the pages, at character [ch] of [page]. */
    private fun showText(page: Int, ch: Int) {
        val d = doc ?: return
        clearPick()
        if (search.active) search.close()
        dropReturnPill()
        val t = PdfTextPane(this, d, book, this)
        t.lean = saver.on
        configureText(t.view)
        t.view.setSafeInsets(safe[0], safe[1], safe[2], safe[3])
        t.view.menuOpen = menuShown
        t.setNotes(notes)
        // the pages keep their size behind the text, ready to come back
        root.addView(t.view, root.indexOfChild(reader) + 1, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        reader.visibility = View.INVISIBLE
        reader.trim()
        pane = t
        textFrom = page to ch
        t.open(page.coerceIn(0, d.pageCount - 1), ch)
        placeMarks(d)
        updateLabels()
        updateBookmarkButton()
    }

    /** Back to the printed pages, at the words being read (or at [page]). */
    private fun closeText(page: Int = -1) {
        val t = pane ?: return
        savePosition()
        clearPick()
        if (search.active) search.close()
        reading.pdfText = false
        val at = if (t.shown) t.page else book.page
        val ch = if (t.shown) t.ch else 0
        pane = null
        root.removeView(t.view)
        t.release()
        reader.visibility = View.VISIBLE
        if (page >= 0) reader.goTo(page) else goToWords(at, ch)
        updateLabels()
        updateBookmarkButton()
        rebuildPanelKeepingScroll()
    }

    /** Page view: go to [page] with character [ch] of it in view. */
    private fun goToWords(page: Int, ch: Int) {
        reader.goTo(page)
        val d = doc ?: return
        if (ch <= 0) return
        d.submit {
            val y = d.selectRange(page, ch, ch + 1)?.rects?.getOrNull(1) ?: return@submit
            runOnUiThread { if (!isDestroyed && pane == null) reader.goTo(page, y) }
        }
    }

    /** Go to character [ch] (-1: the start) of [page], in whichever view is open. */
    private fun goToPlace(page: Int, ch: Int = -1) {
        val t = pane
        if (t != null) t.goTo(page, max(0, ch)) else goToWords(page, ch)
    }

    private fun configureText(v: EpubView) = v.cfg.apply {
        zoom = reading.epubZoom
        font = if (reading.epubFont == 2) 2 else 1
        spacing = reading.epubSpacing
        margins = reading.epubMargins
        scroll = reading.textScroll
        pagesSetting = reading.textPages
        rtl = book.rtl
        turnStyle = saver.turn(reading.turnStyle)
        paper = look.paper
        ink = look.ink
        dark = look.dark
        link = if (look.dark) 0xFF9DB4A0.toInt() else 0xFF5E7462.toInt()
        grayscale = reading.grayscale
        texture = reading.texture
        marks = Notes.COLORS
    }

    /** A reading setting changed: lay the text out again around the same words. */
    private fun restyleText() {
        val v = pane?.view ?: return
        configureText(v)
        v.relayout()
    }

    private val restyleSoon = Runnable { restyleText() }

    /** The number in use in full, and the same place in the other numbering. */
    private fun textLabels(t: PdfTextPane) {
        val total = t.total
        val a = t.textPage.coerceAtMost(total)
        val b = (a + t.view.columns - 1).coerceAtMost(total)
        val p = t.firstPage + 1
        val q = t.lastPage + 1
        val byPdf = reading.pdfNumbers
        val lead = when {
            byPdf && q > p -> getString(R.string.pdf_pages_of, p, q, count)
            byPdf -> getString(R.string.pdf_page_of, p, count)
            !t.exact && b > a -> getString(R.string.text_pages_about, a, b, total)
            !t.exact -> getString(R.string.text_page_about, a, total)
            b > a -> getString(R.string.text_pages_of, a, b, total)
            else -> getString(R.string.text_page_of, a, total)
        }
        val hint = when {
            byPdf -> if (t.exact) getString(R.string.text_page_n, a) else getString(R.string.text_page_near, a)
            q > p -> getString(R.string.pdf_pages_n, p, q)
            else -> getString(R.string.pdf_page_n, p)
        }
        val pct = getString(R.string.percent, (b * 100f / total).roundToInt().coerceIn(0, 100))
        if (!seekTracking) showNumber(lead)
        hintLabel?.text = hint
        pctLabel?.text = pct
        subView?.text = "$lead  ·  $pct"
        t.view.footer = EpubView.Footer(lead, hint, LineIcon.Kind.TURN_PAGE)
    }

    /** The other numbering leads from now on, in this book. */
    private fun switchNumbers() {
        reading.pdfNumbers = !reading.pdfNumbers
        updateLabels()
    }

    override fun onTextMoved(moved: Boolean) {
        updateLabels()
        if (!moved) return
        updateBookmarkButton()
        savePosition()
    }

    override fun onTextFooter(icon: Boolean) {
        if (icon) goToDialog() else switchNumbers()
    }

    override fun onTextFailed() {
        closeText()
        notice(getString(R.string.no_pdf_text_title), null, ok = false)
    }

    /** Where the text was opened, until it has said itself what is on screen. */
    private var textFrom = 0 to 0
    private var textGone = false
    private var textGoneAt = 0L
    private var inFront = false

    /**
     * Android took away what draws the text, most often to free memory while another app is in
     * front: lay it out anew at the same words. If that happens again at once, go back to the pages.
     */
    override fun onTextGone() {
        val t = pane
        if (isDestroyed || t == null) return
        if (!inFront) { textGone = true; return }
        val now = SystemClock.elapsedRealtime()
        if (textGoneAt > 0 && now - textGoneAt < 20_000) {
            textGoneAt = 0L
            closeText()
            notice(getString(R.string.text_stopped), getString(R.string.text_stopped_body), ok = false)
            return
        }
        textGoneAt = now
        val (at, ch) = if (t.shown) t.page to t.ch else textFrom
        clearPick()
        pane = null
        root.removeView(t.view)
        t.release()
        showText(at, ch)
    }

    override fun onTextPick(text: String?, anchor: RectF?) {
        hideMarkCard()
        val v = pane?.view
        if (text == null || anchor == null || v == null) return
        pickedWords = text
        showMarkCard(anchor, null) { pick ->
            when {
                pick == PICK_COPY -> { v.clearPick(); copy(text) }
                pick == PICK_TRANSLATE -> { v.clearPick(); translate(text) }
                pick == PICK_ASK -> { v.clearPick(); askAi(text) }
                pick == PICK_MORE -> { v.clearPick(); picked.more(text) }
                pick >= 0 -> v.pickSource { parts -> v.clearPick(); saveTextHighlight(parts, pick) }
            }
        }
    }

    override fun onTextMark(id: String, anchor: RectF) {
        notes.highlights.find { it.id == id }?.let { highlightCard(it, anchor) }
    }

    /**
     * Save words picked in the text in [color]: [parts] are the page, first and last character of
     * them on each page they touch. They get the same boxes as words picked on the page itself.
     */
    private fun saveTextHighlight(parts: List<IntArray>, color: Int) {
        val d = doc ?: return
        val old = notes.highlights.toList()
        val app = applicationContext
        // saved also when the book is closed right after: the words are read from the PDF first
        d.keep {
            val id = Notes.newId()
            val gone = HashSet<Highlight>()
            val made = parts.mapNotNull { (page, from, to) ->
                val over = old.filter { it.page == page && it.overlaps(from, to - 1) }
                val a = minOf(from, over.minOfOrNull { minOf(it.start, it.stop) } ?: from)
                val b = maxOf(to, over.maxOfOrNull { maxOf(it.start, it.stop) } ?: to)
                val sel = d.selectRange(page, a, b) ?: return@mapNotNull null
                gone += over
                Highlight(id, page, color, sel.text, sel.rects, System.currentTimeMillis(), a, b)
            }
            runOnUiThread {
                if (isDestroyed) {
                    if (made.isEmpty()) return@runOnUiThread
                    val kept = Notes.load(app, book.id)
                    val ids = gone.mapTo(HashSet()) { it.id }
                    kept.highlights.removeAll { h -> h.id in ids && gone.any { it.id == h.id && it.page == h.page } }
                    kept.highlights += made
                    Notes.save(app, book.id, kept)
                    return@runOnUiThread
                }
                if (made.isEmpty()) { onNoText(); return@runOnUiThread }
                notes.highlights.removeAll(gone)
                notes.highlights += made
                notesChanged()
            }
        }
    }

    /** A picture's enlarge button: the picture alone on a dark screen, drawn sharp enough to look closely. */
    override fun onTextPicture(page: Int, box: FloatArray) {
        val d = doc ?: return
        val v = PictureViewer(this, getString(R.string.see_page, page + 1)) { seePage(page) }
        viewer = v
        v.show()
        d.submit {
            val scale = min(8f, 2200f / max(box[2] - box[0], box[3] - box[1]))
            val bmp = d.renderPart(page, box, scale) ?: return@submit
            runOnUiThread { if (!isDestroyed && viewer === v) v.setPicture(bmp) }
        }
    }

    override fun onTextNotes(notes: List<Pair<String, String>>) {
        noteCard?.dismiss()
        val d = CalmDialog(this, c, sheet = true)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        notes.forEachIndexed { i, (sign, words) ->
            val title = if (sign.isEmpty()) getString(R.string.footnote) else getString(R.string.footnote_n, sign)
            list.addView(sectionLabel(c, title), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = if (i > 0) dp(22) else 0 })
            list.addView(calmText(words, 16.5f, c.text).apply {
                setLineSpacing(0f, 1.3f)
                setPaddingRelative(0, dp(10), 0, 0)
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                // web addresses open in the browser; the words can be picked
                autoLinkMask = Linkify.WEB_URLS or Linkify.EMAIL_ADDRESSES
                setLinkTextColor(c.accent)
                text = words
                setTextIsSelectable(true)
                movementMethod = LinkMovementMethod.getInstance()
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val most = root.height / 2
        d.add(object : ScrollView(this) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(most, View.MeasureSpec.AT_MOST))
        }.apply { addView(list) }, 0)
        noteCard = d.show()
    }

    /** The printed page a picture is on, with a button back to the text for a while. */
    private fun seePage(page: Int) {
        val t = pane ?: return
        val from = t.page to t.ch
        closeText(page)
        val pill = primaryButton(c, getString(R.string.back_where_i_was), LineIcon.Kind.BACK) {
            dropReturnPill()
            reading.pdfText = true
            showText(from.first, from.second)
            rebuildPanel()
        }.apply { soften(c, 8f) }
        root.addView(pill, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = insetB + dp(48)
        })
        returnPill = pill
        pill.postDelayed({ if (returnPill === pill) dropReturnPill() }, 15000)
    }

    private fun dropReturnPill() {
        returnPill?.let { root.removeView(it) }
        returnPill = null
    }

    // =====================================================================
    // Chrome: floating top card, bottom card and the "Aa" sheet
    // =====================================================================

    private fun buildChrome() {
        val inPanel = panel?.focusedPlace() ?: -1
        topBar?.let { root.removeView(it) }
        bottomBar?.let { root.removeView(it) }
        panel?.let { root.removeView(it) }

        // ---- top card: back, title + progress, Aa ----
        // on a narrow screen (a foldable's cover screen) the title gets its own line under the buttons
        val card = TopCard(this, dp(CHROME_WIDTH)).apply {
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPaddingRelative(dp(8), dp(8), dp(8), dp(8))
            swallowTaps()
        }
        val buttons = card.row
        buttons.addView(circleButton(c, LineIcon.Kind.BACK, raised = false) { finish() }.apply {
            background = null
            contentDescription = getString(R.string.back_to_library)
        })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(6), 0, dp(10), 0) }
        titleView = calmText(book.title, 16f, c.text, CalmType.semibold).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        subView = calmText("", 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0); maxLines = 1 }
        col.addView(titleView)
        col.addView(subView)
        card.addTitle(col)
        buttons.addView(circleButton(c, LineIcon.Kind.SEARCH, raised = false) { if (doc != null) search.open() }.apply {
            searchButton = this
            background = null
            contentDescription = getString(R.string.search_in_book)
        })
        val bm = circleButton(c, LineIcon.Kind.BOOKMARK, raised = false) { toggleBookmark() }.apply { background = null }
        buttons.addView(bm)
        bookmarkButton = bm
        buttons.addView(circleButton(c, LineIcon.Kind.LIST, raised = false) { showNotes() }.apply {
            background = null
            contentDescription = getString(R.string.notes_title)
        })
        buttons.addView(View(this), LinearLayout.LayoutParams(dp(4), 1))
        buttons.addView(circleButton(c, null, "Aa", raised = false) { setPanel(!panelShown) }.apply {
            aaButton = this
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            contentDescription = getString(R.string.reading_settings)
        })
        root.addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        topBar = card

        // ---- bottom card: page, percent, go to page, slider ----
        val bottom = CappedCard(this, dp(CHROME_WIDTH)).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPaddingRelative(dp(20), dp(12), dp(12), dp(10))
            swallowTaps()
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // the page label is a button too: one tap opens the page selector, and in Text view it
        // switches between the pages of the text and those of the PDF
        pageLabel = calmText("", 15f, c.text, CalmType.medium).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        hintLabel = calmText("", 12.5f, c.text2).apply { maxLines = 1; setPaddingRelative(0, dp(2), 0, 0); visibility = View.GONE }
        val numbers = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPaddingRelative(dp(10), dp(5), dp(14), dp(5))
            pressable(c, dpf(20f))
            setOnClickListener { if (pane != null) switchNumbers() else goToDialog() }
            contentDescription = getString(R.string.go_to_page)
            // as wide as their words, which change: left to itself this box would keep the first width
            addView(pageLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(hintLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        numberBox = numbers
        pctLabel = calmText("", 13.5f, c.text2, CalmType.medium).apply { setPaddingRelative(dp(10), 0, dp(10), 0) }
        val labelBox = FrameLayout(this)
        labelBox.addOnLayoutChangeListener { v, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) v.post { pageLabel?.let { showNumber(it.text.toString()) } } }
        labelBox.addView(numbers, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = -dp(10) })
        row.addView(labelBox, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(pctLabel)
        row.addView(circleButton(c, LineIcon.Kind.TURN_PAGE, sizeDp = 48, raised = false) { goToDialog() }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            contentDescription = getString(R.string.go_to_page)
        })
        bottom.addView(row)
        val sb = SeekBar(this).apply {
            calm(c)
            contentDescription = getString(R.string.go_to_page)
            layoutDirection = if (book.rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPaddingRelative(dp(10), dp(12), dp(14), dp(8))
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                root.removeCallbacks(seekSoon)
                if (!seekTracking) root.postDelayed(seekSoon, 350)
                val t = pane
                showNumber(when {
                    t == null -> getString(R.string.page_of, progress + 1, book.pageCount)
                    reading.pdfNumbers -> getString(R.string.pdf_page_of, progress + 1, book.pageCount)
                    else -> getString(if (t.exact) R.string.text_page_of else R.string.text_page_about, progress + 1, t.total)
                })
                if (t != null) hintLabel?.text =
                    if (reading.pdfNumbers) getString(R.string.text_page_near, t.textPageNear(progress)) else getString(R.string.pdf_page_near, t.pdfPageNear(progress + 1) + 1)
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

        // ---- the "Aa" sheet ----
        val sheet = CappedScrollView(this, 0.74f, dp(620)).apply {
            onSwipeDown = { closeSheetBySwipe() }
            isVerticalScrollBarEnabled = false
            swallowTaps()
            visibility = View.GONE
            val r = dpf(30f)
            background = GradientDrawable().apply {
                setColor(c.card)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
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
        updateBookmarkButton()
        placeChrome()
        hideMarkCard()
        if (::reader.isInitialized) reader.clearSelection(notify = false)
        pane?.view?.clearPick(notify = false)
        // keep the current visibility after a rebuild (e.g. switching to Night)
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

    /** Float the cards clear of the status bar, navigation bar and camera cut-out. */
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

    private fun applyAll() {
        look = Themes.look(reading)
        reader.setLook(look, reading.grayscale, reading.texture)
        reader.turnStyle = saver.turn(reading.turnStyle)
        reader.setScrollMode(settings.scrollFor(book))
        reader.setPagesSetting(settings.pagesFor(book))
        reader.setBookOptions(book.rtl, book.coverAlone)
        applyKeepScreen()
        applyWindowColors()
    }

    private fun applyLook() {
        look = Themes.look(reading)
        reader.setLook(look, reading.grayscale, reading.texture)
        applyWindowColors()
        restyleText()
        if (look.dark != c.dark) {
            // the chrome follows the page: dark cards for Night, ivory otherwise
            c = CalmColors(look.dark)
            val y = panel?.scrollY ?: 0
            buildChrome()
            panel?.post { panel?.scrollTo(0, y) }
        } else {
            val y = panel?.scrollY ?: 0
            rebuildPanel()
            panel?.post { panel?.scrollTo(0, y) }
        }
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
        reader.menuOpen = show
        pane?.view?.let { it.menuOpen = show; if (show) it.clearPick() }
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

    // =====================================================================
    // Search
    // =====================================================================

    /** Looks through the PDF page by page on the render thread, a little at a time so pages still draw. */
    private val finder = object : BookSearch.Engine {
        override fun start(key: String, typed: String, job: BookSearch.Run) {
            val d = doc
            if (d == null) { job.finish(); return }
            val n = d.pageCount
            var anyText = false
            var total = 0
            lateinit var chunk: (Int) -> Unit
            chunk = { from ->
                d.submit {
                    val out = ArrayList<Hit>()
                    val t0 = SystemClock.uptimeMillis()
                    var p = from
                    while (p < n && !job.cancelled && total < BookSearch.MAX && SystemClock.uptimeMillis() - t0 < 60) {
                        val hits = d.find(p, key, typed, BookSearch.MAX - total)
                        if (hits != null) {
                            anyText = true
                            out += hits
                            total += hits.size
                        }
                        p++
                    }
                    if (!job.cancelled) {
                        job.add(out, p, n)
                        if (p < n && total < BookSearch.MAX) whileSeen.run { chunk(p) } else job.finish(noText = !anyText)
                    }
                }
            }
            chunk(0)
        }

        override fun place(h: Hit): String = getString(if (pane != null) R.string.pdf_page_n else R.string.page_n, h.at + 1)

        override fun show(h: Hit, all: List<Hit>, key: String) {
            if (menuShown) setMenu(false)
            clearPick()
            pane?.let { it.showFind(h, key); return }
            val boxes = HashMap<Int, ArrayList<FloatArray>>()
            for (x in all) {
                val r = x.rects
                if (r != null && r.isNotEmpty()) boxes.getOrPut(x.at) { ArrayList() }.add(r)
            }
            val cur = h.rects?.takeIf { it.size >= 4 }
            reader.setFound(boxes, h.at, cur)
            reader.goTo(h.at, cur?.get(1) ?: 0f)
        }

        override fun unmark() {
            reader.setFound(emptyMap(), -1, null)
            pane?.view?.clearFind()
        }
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
            v.alpha = 1f
            v.translationY = 0f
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

    /**
     * The page selector: a small card at the top of the screen with a number box (the current page already picked, so
     * typing replaces it), First page / Last page, and Go. Opened by the page-turning button in
     * the bottom card or by the small page number at the bottom while reading. In Text view it
     * takes a page of the text or one of the PDF, and says which page of the other that is.
     */
    private fun goToDialog() {
        if (doc == null || book.pageCount <= 0 || !::reader.isInitialized) return
        val t = pane
        if (t != null && !t.shown) return
        var byPdf = t == null || reading.pdfNumbers
        fun total() = if (byPdf) book.pageCount else t!!.total
        fun current() = if (t == null) min(max(first, 0), book.pageCount - 1) + 1 else if (byPdf) t.page + 1 else t.textPage
        // pinned to the top: the number pad opens at the bottom and must never cover it
        val dlg = CalmDialog(this, c, top = true)
        val errColor = if (c.dark) 0xFFD99A80.toInt() else 0xFFA2583F.toInt()

        // header: badge, "Go to page" + range, close
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(iconBadge(c, LineIcon.Kind.TURN_PAGE, 44), LinearLayout.LayoutParams(dp(44), dp(44)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(14), 0, dp(8), 0) }
        col.addView(calmText(getString(R.string.go_to_page), 19f, c.text, CalmType.semibold).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        val range = calmText("", 13f, c.text2).apply { setPaddingRelative(0, dp(2), 0, 0) }
        col.addView(range)
        head.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(FrameLayout(this).apply {
            addView(icon(LineIcon.Kind.CLOSE, c.text2, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            pressable(c, dpf(24f))
            contentDescription = getString(R.string.cancel)
            setOnClickListener { dlg.dismiss() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        dlg.add(head, 0)

        // the number box: "42 | of 318"
        val fieldBg = if (c.dark) c.bg else 0xFFFFFFFF.toInt()
        val field = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(76)
            background = roundRect(fieldBg, dpf(22f), c.accent, dp(2))
            setPaddingRelative(dp(16), 0, dp(16), 0)
        }
        val edit = android.widget.EditText(this).apply {
            background = null
            textSize = 36f
            typeface = CalmType.semibold
            setTextColor(c.text)
            setHintTextColor(c.text3)
            isSingleLine = true
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            textDirection = View.TEXT_DIRECTION_LTR
            highlightColor = Themes.withAlpha(c.accent, 70)
            minEms = 2
            setPadding(dp(4), dp(8), dp(4), dp(8))
            setSelectAllOnFocus(true)
            contentDescription = getString(R.string.page_number)
        }
        field.addView(edit, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val of = calmText("", 17f, c.text2, CalmType.medium).apply { setPaddingRelative(dp(6), dp(6), 0, 0) }
        field.addView(of)
        lateinit var fill: () -> Unit
        if (t != null) dlg.add(Segmented(this, c, listOf(null to getString(R.string.tab_text_page), null to getString(R.string.tab_pdf_page)), if (byPdf) 1 else 0) {
            byPdf = it == 1
            fill()
        }, 16)
        dlg.add(field, if (t != null) 12 else 16)
        // what is wrong with the number, or (Text view) the same place in the other numbering
        val err = calmText("", 13f, errColor).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        dlg.add(err, 8)

        val jump = { page: Int ->
            val p = page.coerceIn(0, max(0, total() - 1))
            when {
                t == null -> reader.goTo(p)
                byPdf -> t.goTo(p)
                else -> t.goToTextPage(p + 1)
            }
            dlg.dismiss()
        }

        // First page / Last page
        fun chip(label: String, kind: LineIcon.Kind, iconFirst: Boolean, onClick: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundRect(android.graphics.Color.TRANSPARENT, dpf(100f), c.outline, dp(1))
            minimumHeight = dp(48)
            setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
            val ic = icon(kind, c.text, 16)
            val tx = calmText(label, 14f, c.text, CalmType.medium).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            val icLp = LinearLayout.LayoutParams(dp(16), dp(16))
            if (iconFirst) { addView(ic, icLp.apply { marginEnd = dp(8) }); addView(tx) } else { addView(tx); addView(ic, icLp.apply { marginStart = dp(8) }) }
            pressable(c, dpf(100f))
            setOnClickListener { onClick() }
        }
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chips.addView(chip(getString(R.string.first_page), LineIcon.Kind.FIRST, true) { jump(0) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        chips.addView(chip(getString(R.string.last_page), LineIcon.Kind.LAST, false) { jump(total() - 1) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        dlg.add(chips, 12)

        // Go
        fun typed(): Int? = edit.text.toString().trim().toIntOrNull()
        val goBtn = primaryButton(c, getString(R.string.go)) { typed()?.takeIf { it in 1..total() }?.let { jump(it - 1) } }
        dlg.add(goBtn, 14)

        fun refresh() {
            val s = edit.text.toString().trim()
            val n = typed()
            val bad = s.isNotEmpty() && (n == null || n !in 1..total())
            err.visibility = if (bad || t != null) View.VISIBLE else View.GONE
            err.setTextColor(if (bad) errColor else c.text2)
            err.text = when {
                bad -> getString(R.string.page_out_of_range, total())
                t == null || n == null -> ""
                byPdf -> getString(R.string.text_page_near, t.textPageNear(n - 1))
                else -> getString(R.string.pdf_page_near, t.pdfPageNear(n) + 1)
            }
            field.background = roundRect(fieldBg, dpf(22f), if (bad) errColor else c.accent, dp(2))
            val ok = n != null && n in 1..total()
            goBtn.isEnabled = ok
            goBtn.alpha = if (ok) 1f else 0.45f
        }
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(s: Editable?) { refresh() }
        })
        edit.onAction(EditorInfo.IME_ACTION_GO) { typed()?.takeIf { it in 1..total() }?.let { jump(it - 1) } }
        fill = {
            val n = total()
            range.text = getString(R.string.pages_range, 1, n)
            of.text = getString(R.string.of_pages, n)
            edit.filters = arrayOf(InputFilter.LengthFilter(n.toString().length + 1))
            edit.hint = current().toString()
            edit.setText(current().toString())
            edit.selectAll()
            refresh()
        }
        fill()

        dlg.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.show()
        edit.requestFocus()
        edit.selectAll()
    }

    // =====================================================================
    // Bookmarks
    // =====================================================================

    /** The ribbon in the top card: filled when a page on screen is bookmarked. */
    private fun updateBookmarkButton() {
        val b = bookmarkButton ?: return
        if (!::notes.isInitialized) return
        val on = count > 0 && marked().isNotEmpty()
        (b.getChildAt(0) as? android.widget.ImageView)?.setImageDrawable(LineIcon(if (on) LineIcon.Kind.BOOKMARK_ON else LineIcon.Kind.BOOKMARK, if (on) c.accent else c.text))
        b.contentDescription = getString(if (on) R.string.remove_bookmark else R.string.bookmark_page)
    }

    /** The bookmarks on screen: on these pages, or in Text view on these words. */
    private fun marked() = pane?.bookmarksHere() ?: notes.bookmarkedIn(first, last)

    /** Bookmark the page being read (the words, in Text view), or remove the bookmark(s) on screen. */
    private fun toggleBookmark() {
        if (doc == null || count == 0) return
        val here = marked()
        val t = pane
        if (here.isNotEmpty()) {
            notes.bookmarks.removeAll(here.toSet())
            notice(getString(R.string.bookmark_removed))
        } else if (t != null) {
            t.newBookmark { b ->
                notes.bookmarks += b
                notice(getString(R.string.bookmarked), if (b.text.isEmpty()) getString(R.string.pdf_page_n, b.page + 1) else getString(R.string.quote, b.text))
                notesChanged()
            }
            return
        } else {
            val page = reader.focusPage().coerceIn(first, last)
            notes.bookmarks += Bookmark(page, System.currentTimeMillis())
            notice(getString(R.string.bookmarked), getString(R.string.page_n, page + 1))
        }
        notesChanged()
    }

    private fun notesChanged() {
        if (!Notes.save(this, book.id, notes)) notice(getString(R.string.notes_not_saved), getString(R.string.notes_not_saved_body), ok = false)
        reader.setNotes(notes.highlights, notes.bookmarks.map { it.page })
        pane?.setNotes(notes)
        updateBookmarkButton()
    }

    // =====================================================================
    // Highlights: picking text, the colour card
    // =====================================================================

    override fun onSelection(sel: TextSel?, anchor: RectF?) {
        if (sel == null || anchor == null) { hideMarkCard(); return }
        pickedWords = sel.text
        showMarkCard(anchor, null) { color ->
            when {
                color == PICK_COPY -> { copy(sel.text); reader.clearSelection() }
                color == PICK_TRANSLATE -> { reader.clearSelection(); translate(sel.text) }
                color == PICK_ASK -> { reader.clearSelection(); askAi(sel.text) }
                color == PICK_MORE -> { reader.clearSelection(); picked.more(sel.text) }
                color >= 0 -> saveHighlight(sel, color)
            }
        }
    }

    override fun onHighlightTap(h: Highlight, anchor: RectF) = highlightCard(h, anchor)

    /** All the words of highlight [h], which may go on over the next page. */
    private fun wordsOf(h: Highlight) = notes.highlights.filter { it.id == h.id }.sortedBy { it.page }.joinToString("\n") { it.text }

    private fun highlightCard(h: Highlight, anchor: RectF) {
        val text = wordsOf(h)
        pickedWords = text
        showMarkCard(anchor, h) { color ->
            when {
                color == PICK_COPY -> copy(text)
                color == PICK_TRANSLATE -> translate(text)
                color == PICK_ASK -> askAi(text)
                color == PICK_MORE -> picked.more(text)
                color == PICK_REMOVE -> {
                    notes.highlights.removeAll { it.id == h.id }
                    notesChanged()
                    notice(getString(R.string.highlight_removed))
                }
                else -> { notes.highlights.forEach { if (it.id == h.id) it.color = color }; notesChanged() }
            }
            reader.clearSelection()
        }
    }

    override fun onNoText() {
        notice(getString(R.string.no_text_title), getString(R.string.no_text_body), ok = false)
    }

    /** Save picked text in [color]; highlights it overlaps on that page are merged into it. */
    private fun saveHighlight(sel: TextSel, color: Int) {
        reader.clearSelection()
        val d = doc ?: return
        val here = notes.highlights.filter { it.page == sel.page }
        // kept at once, so it is there also when the book is closed right after; which characters
        // it is on, and the ones it runs into, take a moment to find
        val first = Highlight(Notes.newId(), sel.page, color, sel.text, sel.rects, System.currentTimeMillis())
        notes.highlights += first
        notesChanged()
        d.submit {
            val at = d.locate(sel.page, sel.text, sel.rects) ?: return@submit
            here.forEach { placeMark(d, it) }
            var gone = here.filter { it.overlaps(at.first, at.last) }
            var a = at.first
            var b = at.last + 1
            var text = sel.text
            var rects = sel.rects
            if (gone.isNotEmpty()) {
                val from = minOf(a, gone.minOf { it.start })
                val to = maxOf(b, gone.maxOf { it.stop })
                val all = d.selectRange(sel.page, from, to)
                if (all != null) { a = from; b = to; text = all.text; rects = all.rects } else gone = emptyList()
            }
            runOnUiThread {
                // recoloured or taken off meanwhile: then that stands
                val now = notes.highlights.indexOfFirst { it === first }
                if (isDestroyed || now < 0) return@runOnUiThread
                notes.highlights[now] = Highlight(first.id, sel.page, first.color, text, rects, first.createdAt, a, b)
                notes.highlights.removeAll(gone.toSet())
                notesChanged()
            }
        }
    }

    /** Render thread. Finds which characters of its page [h] is on, for one saved without them; true when that changed. */
    private fun placeMark(d: PdfDoc, h: Highlight): Boolean {
        if (h.start >= 0 && h.stop >= 0) return false
        val at = d.locate(h.page, h.text, h.rects) ?: return false
        h.start = at.first
        h.stop = at.last + 1
        return true
    }

    /** Highlights made on the printed pages before 1.9.0 don't know their characters, which the Text view needs. */
    private fun placeMarks(d: PdfDoc) {
        val old = notes.highlights.filter { it.start < 0 || it.stop < 0 }.sortedBy { it.page }
        if (old.isEmpty()) return
        d.submit {
            if (old.count { placeMark(d, it) } > 0) runOnUiThread { if (!isDestroyed) notesChanged() }
        }
    }

    /** Copy / Translate / Ask for picked text and highlights (shared with the EPUB reader). */
    private val picked by lazy { PickedText(this, c, settings, book) { notice(it) } }
    private fun copy(text: String) = picked.copy(text)
    private fun translate(text: String) = picked.translate(text)
    private fun askAi(text: String) = picked.askAi(text)

    /**
     * Small floating card next to the picked text: four highlighter colours, Copy, Translate, Ask
     * (the AI app chosen in Settings), More (the phone's other actions for selected text), and for a saved highlight also Remove. [onPick] gets the colour index or one of the PICK_ codes.
     */
    private fun showMarkCard(anchor: RectF, existing: Highlight?, onPick: (Int) -> Unit) {
        val words = pickedWords
        hideMarkCard()
        pickedWords = words
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 24f)
            soften(c, 8f)
            setPaddingRelative(dp(8), dp(4), dp(8), dp(4))
            swallowTaps()
        }
        // one line, or on a narrow screen (a foldable's cover screen) the colours over the actions
        val slot = dp(48)
        val slots = Notes.COLORS.size + 4 + (if (existing != null) 1 else 0)
        val room = root.width - insetL - insetR - dp(16) - dp(16) - dp(9)
        val oneLine = room <= 0 || room >= slots * slot
        fun line() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }.also { card.addView(it) }
        val colours = line()
        val actions = if (oneLine) colours else line()
        Notes.COLORS.forEachIndexed { i, col ->
            val chosen = existing?.color == i
            val dot = FrameLayout(this).apply {
                val swatch = View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(col)
                        if (chosen) setStroke(dp(2), c.text) else setStroke(dp(1), c.line)
                    }
                }
                addView(swatch, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
                pressable(c, dpf(24f))
                contentDescription = getString(Notes.COLOR_NAMES[i])
                setOnClickListener { hideMarkCard(); onPick(i) }
            }
            colours.addView(dot, LinearLayout.LayoutParams(slot, slot))
        }
        if (oneLine) colours.addView(View(this).apply { setBackgroundColor(c.line) }, LinearLayout.LayoutParams(dp(1), dp(24)).apply {
            marginStart = dp(4); marginEnd = dp(4)
        })
        fun action(kind: LineIcon.Kind, pick: Int, label: String) {
            val b = circleButton(c, kind, raised = false) { hideMarkCard(); onPick(pick) }.apply {
                background = null
                contentDescription = label
                tooltipText = label
            }
            actions.addView(b, LinearLayout.LayoutParams(slot, slot))
        }
        fun action(kind: LineIcon.Kind, pick: Int, label: Int) = action(kind, pick, getString(label))
        fun askAction(app: AiApp) = action(LineIcon.Kind.SPARKLE, PICK_ASK, getString(R.string.ask_ai, app.label))
        action(LineIcon.Kind.COPY, PICK_COPY, R.string.copy)
        action(LineIcon.Kind.TRANSLATE, PICK_TRANSLATE, R.string.translate)
        askAction(AiApp.of(settings.aiApp))
        action(LineIcon.Kind.MORE, PICK_MORE, R.string.pick_more)
        if (existing != null) action(LineIcon.Kind.TRASH, PICK_REMOVE, R.string.remove_highlight)
        // above the text, or below when there is no room (always fully on screen)
        PickedText.place(root, card, anchor, insetL, insetT, insetR, insetB)
        markCard = card
    }

    private fun hideMarkCard() {
        pickedWords = null
        val card = markCard ?: return
        markCard = null
        PickedText.remove(root, card)
    }

    // =====================================================================
    // Bookmarks and highlights list
    // =====================================================================

    private fun showNotes() {
        if (doc == null) return
        val dlg = CalmDialog(this, c, sheet = true).label(getString(R.string.notes_title))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = CappedScrollView(this, 0.58f, 0).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        var tab = if (notes.bookmarks.isEmpty() && notes.highlights.isNotEmpty()) 1 else 0
        lateinit var tabs: Segmented
        fun tabLabels() = listOf(
            null to getString(R.string.tab_bookmarks_n, notes.bookmarks.size),
            null to getString(R.string.tab_highlights_n, notes.highlights.distinctBy { it.id }.size),
        )
        lateinit var fill: () -> Unit
        val go = { page: Int, ch: Int -> dlg.dismiss(); setMenu(false); goToPlace(page, ch) }
        val t = pane
        // where a mark is; in Text view in both numberings
        fun whereIs(page: Int) = if (t == null) getString(R.string.page_n, page + 1)
        else getString(R.string.pdf_page_n, page + 1) + "  ·  " + getString(R.string.text_page_near, t.textPageNear(page))
        fill = {
            list.removeAllViews()
            if (tab == 0) {
                val items = notes.sortedBookmarks()
                if (items.isEmpty()) list.addView(emptyNote(getString(R.string.no_bookmarks), getString(R.string.no_bookmarks_body)))
                for (b in items) list.addView(noteRow(
                    lead = iconBadge(c, LineIcon.Kind.BOOKMARK, 40),
                    title = if (b.text.isEmpty()) getString(R.string.page_n, b.page + 1) else getString(R.string.quote, b.text),
                    sub = (if (t != null || b.text.isNotEmpty()) whereIs(b.page) + "  ·  " else "") +
                        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(b.createdAt)),
                    current = b in marked(),
                    onOpen = { go(b.page, b.ch) },
                    onRemove = { notes.bookmarks.remove(b); notesChanged(); refreshTabs(tabs, tabLabels(), tab); fill() },
                ))
            } else {
                val items = notes.sortedHighlights().distinctBy { it.id }
                if (items.isEmpty()) list.addView(emptyNote(getString(R.string.no_highlights), getString(R.string.no_highlights_body)))
                for (h in items) list.addView(noteRow(
                    lead = View(this).apply { background = roundRect(Notes.COLORS[h.color.coerceIn(0, Notes.COLORS.size - 1)], dpf(3f)) },
                    title = getString(R.string.quote, wordsOf(h)),
                    sub = whereIs(h.page),
                    current = false,
                    quote = true,
                    onOpen = { go(h.page, min(h.start, h.stop)) },
                    onRemove = { notes.highlights.removeAll { it.id == h.id }; notesChanged(); refreshTabs(tabs, tabLabels(), tab); fill() },
                ))
            }
            scroll.scrollTo(0, 0)
        }
        tabs = Segmented(this, c, tabLabels(), tab) { tab = it; fill() }
        dlg.add(tabs, 0)
        dlg.add(scroll, 14)
        fill()
        dlg.show()
    }

    private fun refreshTabs(tabs: Segmented, labels: List<Pair<LineIcon.Kind?, String>>, selected: Int) {
        labels.forEachIndexed { i, l -> tabs.setLabel(i, l.second) }
        tabs.select(selected)
    }

    private fun emptyNote(title: String, body: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPaddingRelative(dp(12), dp(28), dp(12), dp(28))
        addView(calmText(title, 15.5f, c.text, CalmType.medium).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(calmText(body, 13.5f, c.text2).apply { gravity = Gravity.CENTER_HORIZONTAL; setPaddingRelative(0, dp(6), 0, 0) })
    }

    private fun noteRow(
        lead: View, title: String, sub: String, current: Boolean, quote: Boolean = false,
        onOpen: () -> Unit, onRemove: () -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(8), dp(10), dp(2), dp(10))
            if (current) background = roundRect(c.mist, dpf(14f))
            pressable(c, dpf(14f))
            setOnClickListener { onOpen() }
        }
        if (quote) row.addView(lead, LinearLayout.LayoutParams(dp(4), MATCH_PARENT).apply { marginEnd = dp(6) })
        else row.addView(lead, LinearLayout.LayoutParams(dp(40), dp(40)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(12), 0, dp(8), 0) }
        col.addView(calmText(title, if (quote) 14.5f else 15.5f, if (current) c.accent else c.text, if (quote) CalmType.regular else CalmType.medium).apply {
            maxLines = if (quote) 4 else 1; ellipsize = TextUtils.TruncateAt.END
        })
        col.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(4), 0, 0) })
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(circleButton(c, LineIcon.Kind.TRASH, raised = false) { onRemove() }.apply {
            background = null
            (getChildAt(0) as? android.widget.ImageView)?.setImageDrawable(LineIcon(LineIcon.Kind.TRASH, c.text2))
            contentDescription = getString(R.string.remove)
        })
        return row
    }

    // =====================================================================
    // "Aa" sheet contents
    // =====================================================================

    private fun rebuildPanel() {
        val col = panelBody ?: return
        val at = col.focusedPlace()
        fillPanel(col)
        col.focusPlace(at)
    }

    private fun fillPanel(col: LinearLayout) {
        col.removeAllViews()

        col.addView(View(this).apply { background = roundRect(c.line, dpf(2f)) }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6)
        })

        // 01. Page colour
        section(col, getString(R.string.s_page_colour))
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var selectedSwatch: View? = null
        for (p in Themes.presets) swatches.addView(swatch(p).also { if (p.id == reading.theme) selectedSwatch = it })
        val swatchScroll = HorizontalScrollView(this).apply {
            isFocusable = false // the colours in it are the stops
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(swatches)
        }
        col.addView(swatchScroll)
        swatchRow = swatchScroll
        chosenSwatch = selectedSwatch
        scrollToChosenSwatch()
        val custom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (reading.theme == "custom") View.VISIBLE else View.GONE
        }
        custom.addView(slider(getString(R.string.warmth), 100, reading.warmth) { reading.warmth = it; paperChanged() })
        custom.addView(slider(getString(R.string.dim), 40, reading.dim) { reading.dim = it; paperChanged() })
        col.addView(custom)
        customBox = custom

        // 02. Layout: the printed pages, one under the other, or their words laid out again for the
        // screen. Kept for this book (the default lives in Settings).
        section(col, getString(R.string.s_layout))
        val asText = pane != null
        col.addView(Segmented(this, c, listOf(
            LineIcon.Kind.BOOK to getString(R.string.layout_pages),
            LineIcon.Kind.SCROLL to getString(R.string.layout_continuous),
            LineIcon.Kind.TEXT to getString(R.string.view_text),
        ), if (asText) 2 else if (settings.scrollFor(book)) 1 else 0) { chooseLayout(it) })

        if (asText) textPanel(col) else pagePanel(col)
    }

    private fun chooseLayout(i: Int) {
        if (i == 2) {
            if (doc == null) rebuildPanelKeepingScroll() else chooseText(true)
            return
        }
        if (settings.scrollFor(book) != (i == 1) || book.scrollOverride == null) {
            settings.pin(book, scroll = i == 1)
            Library.save(this, book)
            reader.setScrollMode(i == 1)
        }
        if (pane != null) chooseText(false) else rebuildPanelKeepingScroll()
    }

    /** The Custom paper follows its sliders; the text is laid out again once they pause. */
    private fun paperChanged() {
        look = Themes.look(reading)
        reader.setLook(look, reading.grayscale, reading.texture)
        applyWindowColors()
        root.removeCallbacks(restyleSoon)
        if (pane != null) root.postDelayed(restyleSoon, 120)
    }

    /** What Aa offers in Text view: pages as for the printed ones, and the text controls of an EPUB. */
    private fun textPanel(col: LinearLayout) {
        // 03. Pages side by side, or no pages at all
        section(col, getString(R.string.s_side_by_side))
        val turn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (reading.textScroll) View.GONE else View.VISIBLE
        }
        col.addView(Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two), null to getString(R.string.scroll)), if (reading.textScroll) 3 else reading.textPages.coerceIn(0, 2)) {
            reading.textScroll = it == 3
            if (it < 3) reading.textPages = it
            restyleText()
            turn.visibility = if (it == 3) View.GONE else View.VISIBLE
        })
        col.addView(note(getString(R.string.text_pages_note)))

        // 04. Page turn
        col.addView(turn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        section(turn, getString(R.string.s_page_turn))
        turn.addView(turnChoice())
        turn.addView(turnNote())

        // 05. Text
        section(col, getString(R.string.t_s_text))
        textControls(col, c, reading, publisherFont = false) { restyleText() }

        section(col, getString(R.string.e_s_this_book))
        val group = toggleGroup(col)
        rtlToggle(group)
        passwordToggle(group)

        section(col, getString(R.string.e_s_display))
        displayToggles(col, getString(R.string.eink_sub_epub))
    }

    /** Curl, slide or none (0 = Curl (style 2), 1 = Slide (1), 2 = None (0)). */
    private fun turnChoice() = Segmented(this, c, listOf(null to getString(R.string.curl), null to getString(R.string.slide), null to getString(R.string.none)), (2 - reading.turnStyle).coerceIn(0, 2)) {
        reading.turnStyle = 2 - it
        applyTurn()
    }

    private fun applyTurn() {
        val style = saver.turn(reading.turnStyle)
        reader.turnStyle = style
        pane?.view?.cfg?.turnStyle = style
        showTurnNote()
    }

    /** Under the page turn: why pages slide although Curl is chosen. */
    private var turnNote: View? = null
    /** How Curl works, which means nothing while pages slide. Only under the page turn of Page view. */
    private var curlNote: View? = null

    private fun turnNote() = note(getString(R.string.save_battery_turn)).also { turnNote = it; showTurnNote() }

    private fun showTurnNote() {
        val slides = saver.turn(reading.turnStyle) != reading.turnStyle
        turnNote?.visibility = if (slides) View.VISIBLE else View.GONE
        curlNote?.visibility = if (slides) View.GONE else View.VISIBLE
    }

    /** Battery Saver went on or off, or "Save battery" did. */
    private fun onSaver() {
        applyTurn()
        applyKeepScreen()
        pane?.lean = saver.on
        root.post { if (!isDestroyed) rebuildPanelKeepingScroll() }
    }

    private fun pagePanel(col: LinearLayout) {
        // Pages side by side and the page turn only mean something in Book pages, so they are hidden in continuous scroll.
        val sideBySide = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (settings.scrollFor(book)) View.GONE else View.VISIBLE
        }

        // 03. Pages side by side
        col.addView(sideBySide, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        section(sideBySide, getString(R.string.s_side_by_side))
        sideBySide.addView(Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two), null to getString(R.string.folio_mode)), settings.pagesFor(book).coerceIn(0, 3)) {
            settings.pin(book, pages = it)
            Library.save(this, book)
            reader.setPagesSetting(it)
        })
        sideBySide.addView(note(getString(R.string.side_by_side_note)))

        // 04. Page turn
        // Pages don't turn in continuous scroll, so this hides with the side-by-side choices.
        section(sideBySide, getString(R.string.s_page_turn))
        sideBySide.addView(turnChoice())
        sideBySide.addView(turnNote())
        sideBySide.addView(note(getString(R.string.curl_note)).also { curlNote = it; showTurnNote() })

        // 05. This book
        section(col, getString(R.string.s_this_book))
        col.addView(calmText(getString(R.string.white_margins), 14.5f, c.text, CalmType.medium).apply { setPaddingRelative(dp(4), 0, 0, dp(10)) })
        col.addView(Segmented(this, c, listOf(null to getString(R.string.keep), null to getString(R.string.trim), null to getString(R.string.tight)), book.trimLevel.coerceIn(0, 2)) { level ->
            book.trimLevel = level
            Library.save(this, book)
            val d = doc
            if (level > 0 && (book.crop?.size != 8 || book.cropLevel != level) && d != null) computeCrop(d)
            else reader.setCrop(cropFor(book))
        })
        col.addView(note(getString(R.string.margins_note)))
        val group = toggleGroup(col)
        group.layoutParams = (group.layoutParams as LinearLayout.LayoutParams).apply { topMargin = dp(16) }
        toggleRow(group, getString(R.string.cover_alone), null, book.coverAlone) { v ->
            book.coverAlone = v
            Library.save(this, book)
            reader.setBookOptions(book.rtl, book.coverAlone)
        }
        rtlToggle(group)
        passwordToggle(group)

        // 06. Display
        section(col, getString(R.string.s_display))
        displayToggles(col, getString(R.string.eink_sub_pdf))
    }

    private fun rtlToggle(group: LinearLayout) {
        toggleRow(group, getString(R.string.rtl_pages), getString(R.string.rtl_pages_sub), book.rtl) { v ->
            book.rtl = v
            book.rtlChecked = true
            Library.save(this, book)
            reader.setBookOptions(book.rtl, book.coverAlone)
            pane?.reload()
            seek?.layoutDirection = if (v) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
    }

    private fun passwordToggle(group: LinearLayout) {
        if (!book.encrypted) return
        var remember: CalmToggle? = null
        remember = toggleRow(group, getString(R.string.remember_this_pw), getString(R.string.remember_this_pw_sub), Secrets.has(this, book.id)) { v ->
            if (!v) { Secrets.forget(this, book.id); return@toggleRow }
            val pw = Session.passwords[book.id]
            if (pw == null || !Secrets.put(this, book.id, pw)) {
                // the phone's secure storage said no: say so, and put the switch back
                remember?.checked = false
                notice(getString(R.string.pw_save_failed), getString(R.string.pw_save_failed_body), ok = false)
            }
        }
    }

    private fun displayToggles(col: LinearLayout, einkSub: String) {
        val g2 = toggleGroup(col)
        toggleRow(g2, getString(R.string.eink), einkSub, reading.grayscale) { reading.grayscale = it; reader.setLook(look, it, reading.texture); restyleText() }
        toggleRow(g2, getString(R.string.texture), null, reading.texture) { reading.texture = it; reader.setLook(look, reading.grayscale, it); restyleText() }
        toggleRow(g2, getString(R.string.volume_keys), null, settings.volumeKeys) { settings.volumeKeys = it }
        toggleRow(g2, getString(R.string.keep_screen_on), getString(R.string.keep_screen_on_sub, saver.awakeMinutes), settings.keepScreenOn) { settings.keepScreenOn = it; applyKeepScreen() }
        toggleRow(g2, getString(R.string.save_battery), getString(R.string.save_battery_sub, KEEP_AWAKE_MINUTES_SAVING), settings.saveBattery) { settings.saveBattery = it; saver.look() }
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
        col.addView(sectionLabel(c, title), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = dp(24); bottomMargin = dp(14)
        })
    }

    private fun note(text: String): View = calmText(text, 13f, c.text2).apply { setPaddingRelative(dp(4), dp(10), dp(4), 0) }

    private fun swatch(p: Preset): View {
        val custom = p.id == "custom"
        val paper = if (custom) Themes.customPaper(reading.warmth, reading.dim) else p.paper
        val sel = reading.theme == p.id
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(6), dp(4), dp(6), dp(7))
            pressable(c, dpf(16f))
            setOnClickListener {
                reading.theme = p.id
                applyLook()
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
        box.addView(calmText("#%06X".format(paper and 0xFFFFFF), 10.5f, c.text3).apply { setPaddingRelative(0, dp(3), 0, 0) })
        return box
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
            override fun onStopTrackingTouch(s: SeekBar) { rebuildPanelKeepingScroll() }
        })
        row.addView(sb, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(valueText, LinearLayout.LayoutParams(dp(34), WRAP_CONTENT))
        return row
    }

    private fun rebuildPanelKeepingScroll() {
        val y = panel?.scrollY ?: 0
        rebuildPanel()
        panel?.post { panel?.scrollTo(0, y) }
    }

    /** A soft card holding toggle rows, like the kit's "toggles & checkboxes" card. */
    private fun toggleGroup(col: LinearLayout): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(c.bg, dpf(20f), c.line, dp(1))
            setPaddingRelative(dp(4), dp(4), dp(4), dp(4))
        }
        col.addView(g, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return g
    }

    private fun toggleRow(group: LinearLayout, label: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit): CalmToggle {
        if (group.childCount > 0) {
            group.addView(View(this).apply { setBackgroundColor(c.line) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { marginStart = dp(12); marginEnd = dp(8) })
        }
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
        return toggle
    }
}
