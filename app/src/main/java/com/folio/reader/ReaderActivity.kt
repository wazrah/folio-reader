package com.folio.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.FileOutputStream
import kotlin.math.max

class ReaderActivity : Activity(), ReaderView.Listener {

    companion object {
        const val EXTRA_ID = "book_id"
    }

    private lateinit var settings: Settings
    private lateinit var book: Book
    private lateinit var look: Look

    private lateinit var reader: ReaderView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var panel: CappedScrollView
    private lateinit var panelBody: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var pageLabel: TextView
    private lateinit var seek: SeekBar
    private lateinit var customBox: LinearLayout

    private var doc: PdfDoc? = null
    private var menuShown = false
    private var panelShown = false
    private var seekTracking = false
    private var pwDialog: AlertDialog? = null
    private var bottomInset = 0
    private val stylers = ArrayList<() -> Unit>()

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val id = intent.getStringExtra(EXTRA_ID)
        book = id?.let { Library.get(this, it) } ?: run { finish(); return }
        look = Themes.look(settings)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)

        buildUi()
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
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_SPACE -> { reader.next(); return true }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> { reader.prev(); return true }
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
        reader.message = "Opening…"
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
                        fromSaved -> "The saved password no longer works. Please enter it again."
                        e.wrong -> "Incorrect password. Try again."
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
                    reader.message = "Can't open this PDF"
                    AlertDialog.Builder(this)
                        .setTitle("Can't open this PDF")
                        .setMessage(e.message ?: e.toString())
                        .setPositiveButton("OK") { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                        .show()
                }
            }
        }
    }

    private fun onOpened(d: PdfDoc, pw: String?, remember: Boolean) {
        doc = d
        if (pw != null) {
            Session.passwords[book.id] = pw
            book.encrypted = true
            if (remember) Secrets.put(this, book.id, pw)
        }
        book.pageCount = d.pageCount
        book.lastOpenedAt = System.currentTimeMillis()
        Library.save(this, book)
        seek.max = max(0, d.pageCount - 1)
        reader.setDocument(d, cropFor(book), book.page, book.pageOffset)
        if (book.trim && book.crop?.size != 8) computeCrop(d)
        makeThumb(d)
        rebuildPanel()
    }

    private fun askPassword(message: String?) {
        val pad = dp(24)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        if (message != null) {
            box.addView(TextView(this).apply {
                text = message
                setTextColor(0xFFD84315.toInt())
                setPadding(0, 0, 0, dp(8))
            })
        }
        val hidden = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val visible = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val input = EditText(this).apply {
            inputType = hidden
            hint = "Password"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val show = CheckBox(this).apply {
            text = "Show password"
            setOnCheckedChangeListener { _, c ->
                input.inputType = if (c) visible else hidden
                input.setSelection(input.text.length)
            }
        }
        val remember = CheckBox(this).apply {
            text = "Remember password on this phone"
            isChecked = true
        }
        box.addView(input)
        box.addView(show)
        box.addView(remember)

        val dlg = AlertDialog.Builder(this)
            .setTitle("This PDF is password protected")
            .setMessage(book.title)
            .setView(box)
            .setPositiveButton("Open", null)
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create()
        dlg.setCanceledOnTouchOutside(false)
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pw = input.text.toString()
                if (pw.isEmpty()) return@setOnClickListener
                dlg.setOnCancelListener(null)
                dlg.dismiss()
                open(pw, remember.isChecked, fromSaved = false)
            }
            input.requestFocus()
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick(); true
            } else false
        }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.show()
        pwDialog = dlg
    }

    private fun cropFor(b: Book): FloatArray? {
        val c = b.crop ?: return null
        if (!b.trim || c.size != 8) return null
        val nothingToTrim = (0 until 8).all { c[it] == NO_TRIM[it] }
        return if (nothingToTrim) null else c
    }

    private val NO_TRIM = floatArrayOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f)

    private fun computeCrop(d: PdfDoc) {
        Toast.makeText(this, "Measuring margins…", Toast.LENGTH_SHORT).show()
        d.submit {
            val c = d.computeCrop()
            runOnUiThread {
                if (doc !== d || isDestroyed) return@runOnUiThread
                book.crop = c ?: NO_TRIM.copyOf()
                Library.save(this, book)
                if (c == null) Toast.makeText(this, "No white margins to trim in this PDF", Toast.LENGTH_SHORT).show()
                reader.setCrop(cropFor(book))
            }
        }
    }

    private fun makeThumb(d: PdfDoc) {
        val f = Library.thumb(this, book.id)
        if (f.exists() || d.pageCount == 0) return
        d.submit {
            val b = d.renderWhole(0, 360) ?: return@submit
            try {
                FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            } catch (_: Exception) {
            }
        }
    }

    private fun savePosition() {
        if (doc == null) return
        val (p, f) = reader.position()
        book.page = p
        book.pageOffset = f
        book.lastOpenedAt = System.currentTimeMillis()
        Library.save(this, book)
    }

    // =====================================================================
    // ReaderView.Listener
    // =====================================================================

    override fun onPageChanged(first: Int, last: Int, count: Int) {
        pageLabel.text = if (last > first) "Pages ${first + 1}–${last + 1} of $count" else "Page ${first + 1} of $count"
        if (!seekTracking) {
            seek.max = max(0, count - 1)
            seek.progress = first
        }
        savePosition()
    }

    override fun onMenuTap() {
        setMenu(!menuShown)
    }

    // =====================================================================
    // UI
    // =====================================================================

    private fun buildUi() {
        val root = FrameLayout(this)
        reader = ReaderView(this).also { it.listener = this }
        root.addView(reader, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // ---- top bar ----
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
        }
        val back = ImageButton(this).apply {
            setImageResource(R.drawable.ic_back)
            background = null
            contentDescription = "Back to library"
            setOnClickListener { finish() }
        }
        titleView = TextView(this).apply {
            text = book.title
            textSize = 17f
            typeface = Typeface.SERIF
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(8), 0)
        }
        val aa = TextView(this).apply {
            text = "Aa"
            textSize = 21f
            typeface = Typeface.SERIF
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            contentDescription = "Reading settings"
            setOnClickListener { setPanel(!panelShown) }
        }
        topBar.addView(back, LinearLayout.LayoutParams(dp(52), dp(52)))
        topBar.addView(titleView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        topBar.addView(aa, LinearLayout.LayoutParams(WRAP_CONTENT, dp(52)))
        root.addView(topBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        stylers += {
            back.imageTintList = ColorStateList.valueOf(look.ink)
            titleView.setTextColor(look.ink)
            aa.setTextColor(look.ink)
            topBar.background = bar(top = true)
        }

        // ---- bottom bar ----
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
        }
        pageLabel = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.SERIF
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(6))
            setOnClickListener { goToDialog() }
        }
        seek = SeekBar(this)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) pageLabel.text = "Page ${progress + 1} of ${book.pageCount}"
            }
            override fun onStartTrackingTouch(s: SeekBar) { seekTracking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                seekTracking = false
                reader.goTo(s.progress)
            }
        })
        bottomBar.addView(pageLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        bottomBar.addView(seek, LinearLayout.LayoutParams(MATCH_PARENT, dp(40)))
        root.addView(bottomBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        stylers += {
            pageLabel.setTextColor(look.ink)
            seek.progressTintList = ColorStateList.valueOf(look.ink)
            seek.thumbTintList = ColorStateList.valueOf(look.ink)
            seek.progressBackgroundTintList = ColorStateList.valueOf(Themes.withAlpha(look.ink, 70))
            bottomBar.background = bar(top = false)
        }

        // ---- settings panel ----
        panel = CappedScrollView(this, 0.72f, dp(600)).apply {
            isClickable = true
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
        }
        panelBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(panelBody, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        stylers += {
            panel.background = GradientDrawable().apply {
                val r = dpf(22f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(look.paper)
                setStroke(dp(1), Themes.withAlpha(look.ink, 40))
            }
        }
        rebuildPanel()

        setContentView(root)

        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val cut = insets.getInsets(WindowInsets.Type.displayCutout())
            topBar.setPadding(bars.left + dp(4), bars.top + dp(4), bars.right + dp(4), dp(4))
            bottomBar.setPadding(bars.left + dp(18), dp(8), bars.right + dp(18), bars.bottom + dp(10))
            bottomInset = bars.bottom
            panelBody.setPadding(dp(20), dp(10), dp(20), bottomInset + dp(20))
            reader.setSafeInsets(cut.left, cut.top, cut.right, cut.bottom)
            insets
        }
    }

    /** Solid bar in the paper colour with a hairline on the edge facing the page. */
    private fun bar(top: Boolean): android.graphics.drawable.Drawable {
        val line = GradientDrawable().apply { setColor(Themes.withAlpha(look.ink, 34)) }
        val fill = GradientDrawable().apply { setColor(look.paper) }
        return android.graphics.drawable.LayerDrawable(arrayOf(line, fill)).apply {
            val h = dp(1)
            if (top) setLayerInset(1, 0, 0, 0, h) else setLayerInset(1, 0, h, 0, 0)
        }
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
        stylers.forEach { it() }
    }

    private fun applyLook() {
        look = Themes.look(settings)
        reader.setLook(look, settings.grayscale, settings.texture)
        applyWindowColors()
        stylers.forEach { it() }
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
        fade(topBar, show, animate)
        fade(bottomBar, show && !panelShown, animate)
        if (show) window.insetsController?.show(WindowInsets.Type.systemBars()) else hideSystemBars()
    }

    private fun setPanel(show: Boolean) {
        panelShown = show
        if (show && !menuShown) setMenu(true)
        fade(panel, show, true)
        fade(bottomBar, !show && menuShown, true)
        if (show) panel.scrollTo(0, 0)
    }

    private fun fade(v: View, show: Boolean, animate: Boolean) {
        v.animate().cancel()
        if (!animate) {
            v.alpha = 1f
            v.visibility = if (show) View.VISIBLE else View.GONE
            return
        }
        if (show) {
            if (v.visibility != View.VISIBLE) { v.alpha = 0f; v.visibility = View.VISIBLE }
            v.animate().alpha(1f).setDuration(140).start()
        } else if (v.visibility == View.VISIBLE) {
            v.animate().alpha(0f).setDuration(120).withEndAction { v.visibility = View.GONE }.start()
        }
    }

    private fun goToDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 – ${book.pageCount}"
            isSingleLine = true
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Go to page")
            .setView(box)
            .setPositiveButton("Go") { _, _ ->
                input.text.toString().toIntOrNull()?.let { reader.goTo((it - 1).coerceIn(0, max(0, book.pageCount - 1))) }
            }
            .setNegativeButton("Cancel", null)
            .create()
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    // =====================================================================
    // Settings panel ("Aa")
    // =====================================================================

    private val panelStylers = ArrayList<() -> Unit>()

    private fun rebuildPanel() {
        stylers.removeAll(panelStylers.toSet())
        panelStylers.clear()
        panelBody.removeAllViews()
        val col = panelBody

        // grab handle
        val handle = View(this)
        col.addView(handle, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6)
        })
        style { handle.background = GradientDrawable().apply { cornerRadius = dpf(2f); setColor(Themes.withAlpha(look.ink, 60)) } }

        col.addView(header("Page colour"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (p in Themes.presets) row.addView(swatch(p))
        col.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        })
        customBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (settings.theme == "custom") View.VISIBLE else View.GONE
        }
        customBox.addView(slider("Warmth", 100, settings.warmth) { settings.warmth = it; applyLook() })
        customBox.addView(slider("Dim", 40, settings.dim) { settings.dim = it; applyLook() })
        col.addView(customBox)

        col.addView(header("Layout"))
        col.addView(segmented(listOf("Book pages", "Continuous scroll"), { if (settings.scrollMode) 1 else 0 }) {
            settings.scrollMode = it == 1
            reader.setScrollMode(it == 1)
        })
        col.addView(header("Pages side by side"))
        col.addView(segmented(listOf("Auto", "One", "Two", "Mix"), { settings.pages }) {
            settings.pages = it
            reader.setPagesSetting(it)
        })
        col.addView(note(
            "Auto: two pages when unfolded, one when folded.\n" +
                "Mix (unfolded): one big page with the facing page peeking in. Tap the side to slide " +
                "across to it; tap again to turn to the next pair."
        ))

        col.addView(header("Page turn"))
        // index 0 = Curl (style 2), 1 = Slide (style 1), 2 = None (style 0)
        col.addView(segmented(listOf("Curl", "Slide", "None"), { 2 - settings.turnStyle }) {
            settings.turnStyle = 2 - it
            reader.turnStyle = 2 - it
        })
        col.addView(note("Curl: drag from a corner to peel it, or from the middle of the edge to turn the page."))

        col.addView(header("This book"))
        col.addView(toggle("Trim white margins", { book.trim }) { v ->
            book.trim = v
            Library.save(this, book)
            val d = doc
            if (v && book.crop?.size != 8 && d != null) computeCrop(d) else reader.setCrop(cropFor(book))
        })
        col.addView(toggle("Cover page on its own", { book.coverAlone }) { v ->
            book.coverAlone = v
            Library.save(this, book)
            reader.setBookOptions(book.rtl, book.coverAlone)
        })
        col.addView(toggle("Right-to-left pages (Arabic books)", { book.rtl }) { v ->
            book.rtl = v
            Library.save(this, book)
            reader.setBookOptions(book.rtl, book.coverAlone)
        })
        if (book.encrypted) {
            col.addView(toggle("Remember this PDF's password", { Secrets.has(this, book.id) }) { v ->
                if (v) Session.passwords[book.id]?.let { Secrets.put(this, book.id, it) }
                else Secrets.forget(this, book.id)
            })
        }

        col.addView(header("Display"))
        col.addView(toggle("E-ink look (grayscale)", { settings.grayscale }) { settings.grayscale = it; applyLook() })
        col.addView(toggle("Paper texture", { settings.texture }) { settings.texture = it; applyLook() })
        col.addView(toggle("Volume keys turn pages", { settings.volumeKeys }) { settings.volumeKeys = it })
        col.addView(toggle("Keep screen on", { settings.keepScreenOn }) { settings.keepScreenOn = it; applyKeepScreen() })

        stylers.addAll(panelStylers)
        panelStylers.forEach { it() }
    }

    private fun style(f: () -> Unit) {
        panelStylers += f
    }

    private fun header(text: String): View {
        val tv = TextView(this).apply {
            this.text = text.uppercase()
            textSize = 11.5f
            letterSpacing = 0.08f
            setPadding(0, dp(16), 0, dp(8))
        }
        style { tv.setTextColor(Themes.withAlpha(look.ink, 150)) }
        return tv
    }

    private fun note(text: String): View {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 12.5f
            setPadding(0, dp(6), 0, 0)
        }
        style { tv.setTextColor(Themes.withAlpha(look.ink, 140)) }
        return tv
    }

    private fun swatch(p: Preset): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(5), 0, dp(5), 0)
        }
        val circle = TextView(this).apply {
            text = "Aa"
            gravity = Gravity.CENTER
            textSize = 15f
            typeface = Typeface.SERIF
        }
        val label = TextView(this).apply {
            text = p.label
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        }
        box.addView(circle, LinearLayout.LayoutParams(dp(50), dp(50)))
        box.addView(label, LinearLayout.LayoutParams(dp(58), WRAP_CONTENT))
        box.setOnClickListener {
            settings.theme = p.id
            customBox.visibility = if (p.id == "custom") View.VISIBLE else View.GONE
            applyLook()
        }
        style {
            val custom = p.id == "custom"
            val paper = if (custom) Themes.customPaper(settings.warmth, settings.dim) else p.paper
            val ink = if (custom) 0xFF1E1A15.toInt() else p.ink
            val sel = settings.theme == p.id
            circle.setTextColor(ink)
            circle.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paper)
                setStroke(if (sel) dp(3) else dp(1), if (sel) look.ink else Themes.withAlpha(look.ink, 70))
            }
            label.setTextColor(if (sel) look.ink else Themes.withAlpha(look.ink, 150))
            label.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        return box
    }

    private fun slider(label: String, maxValue: Int, value: Int, onChange: (Int) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val tv = TextView(this).apply { text = label; textSize = 14f }
        val sb = SeekBar(this).apply { max = maxValue; progress = value }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        row.addView(tv, LinearLayout.LayoutParams(dp(70), WRAP_CONTENT))
        row.addView(sb, LinearLayout.LayoutParams(0, dp(40), 1f))
        style {
            tv.setTextColor(look.ink)
            sb.progressTintList = ColorStateList.valueOf(look.ink)
            sb.thumbTintList = ColorStateList.valueOf(look.ink)
            sb.progressBackgroundTintList = ColorStateList.valueOf(Themes.withAlpha(look.ink, 70))
        }
        return row
    }

    private fun segmented(options: List<String>, selected: () -> Int, onSelect: (Int) -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val items = options.mapIndexed { i, s ->
            TextView(this).apply {
                text = s
                gravity = Gravity.CENTER
                textSize = 14f
                maxLines = 1
                setPadding(dp(6), dp(11), dp(6), dp(11))
                setOnClickListener {
                    onSelect(i)
                    stylers.forEach { it() }
                }
            }
        }
        items.forEachIndexed { i, tv ->
            row.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = dp(8)
            })
        }
        style {
            val sel = selected()
            items.forEachIndexed { i, tv ->
                val on = i == sel
                tv.setTextColor(if (on) look.paper else look.ink)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dpf(12f)
                    if (on) setColor(look.ink) else {
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(1), Themes.withAlpha(look.ink, 80))
                    }
                }
            }
        }
        return row
    }

    private fun toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit): View {
        val sw = Switch(this).apply {
            text = label
            textSize = 15f
            isChecked = get()
            setPadding(0, dp(9), 0, dp(9))
            setOnCheckedChangeListener { _, v -> set(v) }
        }
        style {
            sw.setTextColor(look.ink)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            sw.thumbTintList = ColorStateList(states, intArrayOf(look.ink, if (look.dark) 0xFF8A8680.toInt() else 0xFFFFFFFF.toInt()))
            sw.trackTintList = ColorStateList(states, intArrayOf(Themes.withAlpha(look.ink, 110), Themes.withAlpha(look.ink, 50)))
        }
        return sw
    }
}
