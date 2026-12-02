package com.folio.reader

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

class ReaderActivity : Activity(), ReaderView.Listener {

    companion object {
        const val EXTRA_ID = "book_id"
        private val NO_TRIM = floatArrayOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f)
    }

    private lateinit var settings: Settings
    private lateinit var book: Book
    private lateinit var look: Look
    private lateinit var c: CalmColors

    private lateinit var root: FrameLayout
    private lateinit var reader: ReaderView
    private var topBar: LinearLayout? = null
    private var bottomBar: LinearLayout? = null
    private var panel: CappedScrollView? = null
    private var panelBody: LinearLayout? = null
    private var titleView: TextView? = null
    private var subView: TextView? = null
    private var pageLabel: TextView? = null
    private var pctLabel: TextView? = null
    private var seek: SeekBar? = null
    private var customBox: LinearLayout? = null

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
        val id = intent.getStringExtra(EXTRA_ID)
        book = id?.let { Library.get(this, it) } ?: run { finish(); return }
        look = Themes.look(settings)
        c = CalmColors(look.dark)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)

        root = FrameLayout(this)
        reader = ReaderView(this).also { it.listener = this }
        root.addView(reader, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val cut = insets.getInsets(WindowInsets.Type.displayCutout())
            insetL = bars.left; insetT = bars.top; insetR = bars.right; insetB = bars.bottom
            placeChrome()
            reader.setSafeInsets(cut.left, cut.top, cut.right, cut.bottom)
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
    }

    override fun onPause() {
        super.onPause()
        savePosition()
    }

    override fun onDestroy() {
        super.onDestroy()
        pwDialog?.dismiss()
        if (::reader.isInitialized) reader.release()
        doc?.close()
        doc = null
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
                KeyEvent.KEYCODE_VOLUME_DOWN -> if (settings.volumeKeys) { reader.next(); return true }
                KeyEvent.KEYCODE_VOLUME_UP -> if (settings.volumeKeys) { reader.prev(); return true }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_SPACE -> { reader.next(); return true }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP -> { reader.prev(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (book.rtl) reader.prev() else reader.next(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (book.rtl) reader.next() else reader.prev(); return true }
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
    // Opening (with password)
    // =====================================================================

    private fun open(pw: String?, remember: Boolean, fromSaved: Boolean) {
        reader.message = getString(R.string.opening)
        PdfDoc.open(Library.file(this, book.id), pw) { res ->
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
        Library.save(this, book)
        seek?.max = max(0, d.pageCount - 1)
        reader.setDocument(d, cropFor(book), book.page, book.pageOffset)
        if (book.trim && (book.crop?.size != 8 || book.cropLevel != book.trimLevel)) computeCrop(d)
        makeThumb(d)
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
        pill.edit.typeface = CalmType.regular
        pill.edit.imeOptions = EditorInfo.IME_ACTION_DONE

        val check = CalmCheck(this, c).apply { checked = true }
        val rememberRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(check)
            addView(calmText(getString(R.string.remember_pw), 15f, c.text).apply { setPaddingRelative(dp(12), 0, 0, 0) })
            setOnClickListener { check.checked = !check.checked }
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
        pill.edit.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { submit(); true } else false
        }
        dlg.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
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
        val (p, f) = reader.position()
        book.page = p
        book.pageOffset = f
        book.endPage = reader.lastVisiblePage()
        book.lastOpenedAt = System.currentTimeMillis()
        Library.save(this, book)
    }

    private fun notice(title: String, message: String? = null, ok: Boolean = true) {
        Notice.show(root, c, title, message, ok, top = true, offsetPx = insetT + if (menuShown) dp(76) else 0)
    }

    // =====================================================================
    // ReaderView.Listener
    // =====================================================================

    override fun onPageChanged(first: Int, last: Int, count: Int) {
        this.first = first; this.last = last; this.count = count
        updateLabels()
        if (!seekTracking) {
            seek?.max = max(0, count - 1)
            seek?.progress = first
        }
        savePosition()
    }

    private fun updateLabels() {
        if (count == 0) return
        val pages = if (last > first) getString(R.string.pages_of, first + 1, last + 1, count) else getString(R.string.page_of, first + 1, count)
        val pct = getString(R.string.percent, ((last + 1) * 100f / count).roundToInt())
        pageLabel?.text = pages
        pctLabel?.text = pct
        subView?.text = "$pages  ·  $pct"
    }

    override fun onMenuTap() {
        setMenu(!menuShown)
    }

    // =====================================================================
    // Chrome: floating top card, bottom card and the "Aa" sheet
    // =====================================================================

    private fun buildChrome() {
        topBar?.let { root.removeView(it) }
        bottomBar?.let { root.removeView(it) }
        panel?.let { root.removeView(it) }

        // ---- top card: back, title + progress, Aa ----
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPaddingRelative(dp(8), dp(8), dp(8), dp(8))
            isClickable = true
        }
        top.addView(circleButton(c, LineIcon.Kind.BACK, raised = false) { finish() }.apply {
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
        top.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(circleButton(c, null, "Aa", raised = false) { setPanel(!panelShown) }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            contentDescription = getString(R.string.reading_settings)
        })
        root.addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        topBar = top

        // ---- bottom card: page, percent, go to page, slider ----
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 26f)
            soften(c, 6f)
            setPaddingRelative(dp(20), dp(12), dp(12), dp(10))
            isClickable = true
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        pageLabel = calmText("", 15f, c.text, CalmType.medium)
        pctLabel = calmText("", 13.5f, c.text2, CalmType.medium).apply { setPaddingRelative(dp(10), 0, dp(10), 0) }
        row.addView(pageLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(pctLabel)
        row.addView(circleButton(c, LineIcon.Kind.PAGE, sizeDp = 48, raised = false) { goToDialog() }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            contentDescription = getString(R.string.go_to_page)
        })
        bottom.addView(row)
        val sb = SeekBar(this).apply {
            calm(c)
            layoutDirection = if (book.rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            max = max(0, count - 1)
            progress = first
            setPaddingRelative(dp(10), dp(12), dp(14), dp(8))
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) pageLabel?.text = getString(R.string.page_of, progress + 1, book.pageCount)
            }
            override fun onStartTrackingTouch(s: SeekBar) { seekTracking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                seekTracking = false
                reader.goTo(s.progress)
            }
        })
        bottom.addView(sb, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        bottomBar = bottom
        seek = sb

        // ---- the "Aa" sheet ----
        val sheet = CappedScrollView(this, 0.74f, dp(620)).apply {
            onSwipeDown = { closeSheetBySwipe() }
            isVerticalScrollBarEnabled = false
            isClickable = true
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
        placeChrome()
        // keep the current visibility after a rebuild (e.g. switching to Night)
        top.visibility = if (menuShown) View.VISIBLE else View.GONE
        bottom.visibility = if (menuShown && !panelShown) View.VISIBLE else View.GONE
        sheet.visibility = if (panelShown) View.VISIBLE else View.GONE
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
    }

    private fun applyAll() {
        look = Themes.look(settings)
        reader.setLook(look, settings.grayscale, settings.texture)
        reader.turnStyle = settings.turnStyle
        reader.setScrollMode(settings.scrollMode)
        reader.setPagesSetting(settings.pages)
        reader.setBookOptions(book.rtl, book.coverAlone)
        applyKeepScreen()
        applyWindowColors()
    }

    private fun applyLook() {
        look = Themes.look(settings)
        reader.setLook(look, settings.grayscale, settings.texture)
        applyWindowColors()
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
        reader.menuOpen = show
        if (!show && panelShown) setPanel(false)
        topBar?.let { fade(it, show, animate, fromTop = true) }
        bottomBar?.let { fade(it, show && !panelShown, animate, fromTop = false) }
        if (show) window.insetsController?.show(WindowInsets.Type.systemBars()) else hideSystemBars()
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

    private fun goToDialog() {
        val pill = InputPill(this, c, LineIcon.Kind.PAGE, getString(R.string.page_number), null)
        pill.edit.inputType = InputType.TYPE_CLASS_NUMBER
        pill.edit.imeOptions = EditorInfo.IME_ACTION_GO
        val dlg = CalmDialog(this, c).badge(LineIcon.Kind.PAGE).title(getString(R.string.go_to_page)).message(getString(R.string.pages_range, 1, book.pageCount))
        dlg.add(pill, 20)
        val go = {
            pill.edit.text.toString().toIntOrNull()?.let { reader.goTo((it - 1).coerceIn(0, max(0, book.pageCount - 1))) }
            dlg.dismiss()
        }
        dlg.actions(getString(R.string.cancel), primary = getString(R.string.go), autoDismiss = false) { go() }
        pill.edit.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_GO) { go(); true } else false }
        dlg.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.show()
        pill.edit.requestFocus()
    }

    // =====================================================================
    // "Aa" sheet contents
    // =====================================================================

    private fun rebuildPanel() {
        val col = panelBody ?: return
        col.removeAllViews()

        col.addView(View(this).apply { background = roundRect(c.line, dpf(2f)) }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6)
        })

        // 01. Page colour
        section(col, getString(R.string.s_page_colour))
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var selectedSwatch: View? = null
        for (p in Themes.presets) swatches.addView(swatch(p).also { if (p.id == settings.theme) selectedSwatch = it })
        val swatchScroll = HorizontalScrollView(this).apply {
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
            visibility = if (settings.theme == "custom") View.VISIBLE else View.GONE
        }
        custom.addView(slider(getString(R.string.warmth), 100, settings.warmth) { settings.warmth = it; reader.setLook(Themes.look(settings), settings.grayscale, settings.texture); look = Themes.look(settings); applyWindowColors() })
        custom.addView(slider(getString(R.string.dim), 40, settings.dim) { settings.dim = it; reader.setLook(Themes.look(settings), settings.grayscale, settings.texture); look = Themes.look(settings); applyWindowColors() })
        col.addView(custom)
        customBox = custom

        // 02. Layout
        section(col, getString(R.string.s_layout))
        col.addView(Segmented(this, c, listOf(LineIcon.Kind.BOOK to getString(R.string.book_pages), LineIcon.Kind.SCROLL to getString(R.string.continuous_scroll)), if (settings.scrollMode) 1 else 0) {
            settings.scrollMode = it == 1
            reader.setScrollMode(it == 1)
        })

        // 03. Pages side by side
        section(col, getString(R.string.s_side_by_side))
        col.addView(Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two), null to getString(R.string.folio_mode)), settings.pages.coerceIn(0, 3)) {
            settings.pages = it
            reader.setPagesSetting(it)
        })
        col.addView(note(getString(R.string.side_by_side_note)))

        // 04. Page turn  (index 0 = Curl (style 2), 1 = Slide (1), 2 = None (0))
        section(col, getString(R.string.s_page_turn))
        col.addView(Segmented(this, c, listOf(null to getString(R.string.curl), null to getString(R.string.slide), null to getString(R.string.none)), (2 - settings.turnStyle).coerceIn(0, 2)) {
            settings.turnStyle = 2 - it
            reader.turnStyle = 2 - it
        })
        col.addView(note(getString(R.string.curl_note)))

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
        toggleRow(group, getString(R.string.rtl_pages), getString(R.string.rtl_pages_sub), book.rtl) { v ->
            book.rtl = v
            Library.save(this, book)
            reader.setBookOptions(book.rtl, book.coverAlone)
            seek?.layoutDirection = if (v) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        if (book.encrypted) {
            toggleRow(group, getString(R.string.remember_this_pw), getString(R.string.remember_this_pw_sub), Secrets.has(this, book.id)) { v ->
                if (v) Session.passwords[book.id]?.let { Secrets.put(this, book.id, it) } else Secrets.forget(this, book.id)
            }
        }

        // 06. Display
        section(col, getString(R.string.s_display))
        val g2 = toggleGroup(col)
        toggleRow(g2, getString(R.string.eink), getString(R.string.eink_sub_pdf), settings.grayscale) { settings.grayscale = it; reader.setLook(look, it, settings.texture) }
        toggleRow(g2, getString(R.string.texture), null, settings.texture) { settings.texture = it; reader.setLook(look, settings.grayscale, it) }
        toggleRow(g2, getString(R.string.volume_keys), null, settings.volumeKeys) { settings.volumeKeys = it }
        toggleRow(g2, getString(R.string.keep_screen_on), null, settings.keepScreenOn) { settings.keepScreenOn = it; applyKeepScreen() }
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
        val paper = if (custom) Themes.customPaper(settings.warmth, settings.dim) else p.paper
        val sel = settings.theme == p.id
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(4), dp(2), dp(4), dp(2))
            pressable(c, dpf(16f))
            setOnClickListener {
                settings.theme = p.id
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
        box.addView(circle, LinearLayout.LayoutParams(dp(52), dp(52)).apply { setMargins(dp(4), dp(4), dp(4), dp(8)) })
        box.addView(calmText(getString(p.labelRes), 13f, if (sel) c.text else c.text2, if (sel) CalmType.semibold else CalmType.regular))
        box.addView(calmText("#%06X".format(paper and 0xFFFFFF), 10.5f, c.text3).apply { setPaddingRelative(0, dp(3), 0, 0) })
        return box
    }

    private fun slider(label: String, maxValue: Int, value: Int, onChange: (Int) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, dp(12), 0, 0)
        }
        row.addView(calmText(label, 14.5f, c.text, CalmType.medium), LinearLayout.LayoutParams(dp(72), WRAP_CONTENT))
        val valueText = calmText(getString(R.string.number, value), 13f, c.text2, CalmType.medium)
        val sb = SeekBar(this).apply { calm(c); max = maxValue; progress = value }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                valueText.text = getString(R.string.number, p)
                if (fromUser) onChange(p)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) { rebuildPanelKeepingScroll() }
        })
        row.addView(sb, LinearLayout.LayoutParams(0, dp(40), 1f))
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
            setPaddingRelative(dp(16), dp(4), dp(12), dp(4))
        }
        col.addView(g, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return g
    }

    private fun toggleRow(group: LinearLayout, label: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit) {
        if (group.childCount > 0) {
            group.addView(View(this).apply { setBackgroundColor(c.line) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
        }
        val toggle = CalmToggle(this, c).apply { setInitial(value); this.onChange = onChange }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, dp(13), 0, dp(13))
            setOnClickListener { toggle.performClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(calmText(label, 15.5f, c.text))
        if (sub != null) texts.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(toggle)
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}
