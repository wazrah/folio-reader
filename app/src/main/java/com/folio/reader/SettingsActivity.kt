package com.folio.reader

import android.app.Activity
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.LocaleList
import android.text.TextUtils
import android.util.SparseArray
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale

/**
 * The interface languages Folio is translated into, as language tags with each one's own name.
 * Adding one: a res/values-<tag>/strings.xml, a row here and its name in strings.xml. The list Android
 * shows in the phone's per-app language settings is generated from the res/values-* folders.
 */
private val APP_LANGUAGES = listOf(
    "en" to R.string.lang_en,
    "ar" to R.string.lang_ar,
    "es" to R.string.lang_es,
    "fr" to R.string.lang_fr,
)

/** App settings: colours (light / dark / system), language, the Ask AI app, quick preview, reading defaults (page colour, layout, page turn, display, EPUB text), saved passwords, about. */
class SettingsActivity : Activity() {

    private lateinit var c: CalmColors
    private lateinit var settings: Settings
    private lateinit var root: FrameLayout
    private lateinit var scroll: RoomyScrollView
    private lateinit var columns: SectionColumns
    /** The section being built. */
    private lateinit var content: LinearLayout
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
        build()
        window.insetsController?.setSystemBarsAppearance(if (night) 0 else mask, mask)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) { if (event.repeatCount == 0) finish(); return true }
        return super.onKeyDown(keyCode, event)
    }

    private fun block() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun build() {
        // built again after a choice: stay at the same place, with the focus on the same row
        val place = if (::root.isInitialized) root.focusedPlace() else -1
        val scrolled = if (::scroll.isInitialized) SparseArray<android.os.Parcelable>().also { scroll.saveHierarchyState(it) } else null
        root = FrameLayout(this).apply { setBackgroundColor(c.bg) }
        scroll = RoomyScrollView(this).apply { id = R.id.settings_scroll; isVerticalScrollBarEnabled = false; clipToPadding = false }
        // on a very wide screen the page stays in the middle, and doesn't run from edge to edge
        val page = CappedCard(this, dp(1200)).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(page, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // header: back button, then the big light title like the library
        page.addView(circleButton(c, LineIcon.Kind.BACK) { finish() }.apply {
            contentDescription = getString(R.string.back_to_library)
        })
        page.addView(calmText(getString(R.string.settings), 38f, c.text, CalmType.light).apply {
            setPaddingRelative(0, dp(18), 0, 0)
        })
        columns = SectionColumns(this)
        page.addView(columns, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 01. Appearance
        section(getString(R.string.s_appearance))
        content.addView(Segmented(
            this, c,
            listOf(
                LineIcon.Kind.SUN to getString(R.string.theme_light),
                LineIcon.Kind.MOON to getString(R.string.theme_dark),
                LineIcon.Kind.PHONE to getString(R.string.theme_system),
            ),
            settings.appTheme.coerceIn(0, 2),
        ) { setAppTheme(it) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(note(getString(R.string.appearance_note)))

        // 02. Language
        section(getString(R.string.s_language))
        // Empty = follow the phone (the default). Each language shows its own name, with the name in
        // the current interface language underneath, as Android's own language pickers do.
        val lm = getSystemService(LocaleManager::class.java)
        val current = lm?.applicationLocales?.takeIf { !it.isEmpty }?.get(0)?.language
        val ui = resources.configuration.locales[0]
        val card = card()
        val phone = lm?.systemLocales?.takeIf { !it.isEmpty }?.get(0)
        val systemSub = getString(R.string.lang_system_sub) + (phone?.let { "  ·  " + it.getDisplayLanguage(it).replaceFirstChar { ch -> ch.titlecase(it) } } ?: "")
        langRow(card, getString(R.string.lang_system), systemSub, current == null) { setLanguage(null) }
        for ((tag, own) in APP_LANGUAGES) {
            val local = Locale.forLanguageTag(tag).getDisplayLanguage(ui).replaceFirstChar { it.titlecase(ui) }
            langRow(card, getString(own), local.takeIf { it != getString(own) }, current == tag) { setLanguage(tag) }
        }

        // 03. Ask AI: which app the highlight card's Ask button opens
        section(getString(R.string.s_ai))
        val ai = card()
        for (app in AiApp.entries) {
            val sub = if (app.installed(this)) null else getString(R.string.ai_not_installed)
            langRow(ai, app.label, sub, settings.aiApp == app.ordinal) {
                settings.aiApp = app.ordinal
                build()
            }
        }
        content.addView(note(getString(R.string.ai_note)))

        // 04. Opening files: the quick preview for "Open with"
        section(getString(R.string.s_opening))
        val opening = card()
        toggleRow(opening, getString(R.string.quick_preview), getString(R.string.quick_preview_sub), settings.quickPreview) { settings.quickPreview = it }
        content.addView(note(getString(R.string.opening_note)))

        // 05. Reading defaults: every book follows these until something is changed in Aa while
        // reading it; that change stays with that book only.
        section(getString(R.string.s_reading_layout))
        columns.second = content // the longest one
        subhead(getString(R.string.def_page_colour), first = true)
        val paper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(paper, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        buildPaper(paper)

        subhead(getString(R.string.layout_pdf))
        // Pages side by side (Auto / 1 / 2 / Folio) only apply to book pages, so they hide in scroll mode.
        val pdfPages = Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two), null to getString(R.string.folio_mode)), settings.pages.coerceIn(0, 3)) {
            settings.pages = it
        }.apply { visibility = if (settings.scrollMode) View.GONE else View.VISIBLE }
        content.addView(Segmented(this, c, listOf(LineIcon.Kind.BOOK to getString(R.string.book_pages), LineIcon.Kind.SCROLL to getString(R.string.continuous_scroll)), if (settings.scrollMode) 1 else 0) {
            settings.scrollMode = it == 1
            pdfPages.visibility = if (it == 1) View.GONE else View.VISIBLE
            showTurn()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(pdfPages, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        subhead(getString(R.string.layout_epub))
        val epubPages = Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two)), settings.epubPages.coerceIn(0, 2)) {
            settings.epubPages = it
        }.apply { visibility = if (settings.epubScroll) View.GONE else View.VISIBLE }
        content.addView(Segmented(this, c, listOf(LineIcon.Kind.BOOK to getString(R.string.pages), LineIcon.Kind.SCROLL to getString(R.string.scroll)), if (settings.epubScroll) 1 else 0) {
            settings.epubScroll = it == 1
            epubPages.visibility = if (it == 1) View.GONE else View.VISIBLE
            showTurn()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(epubPages, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })

        // index 0 = Curl (style 2), 1 = Slide (1), 2 = None (0), as in the reader.
        // Pages don't turn in continuous scroll: hidden when both PDF and EPUB default to scrolling.
        turnHead = subhead(getString(R.string.def_page_turn))
        turnChoice = Segmented(this, c, listOf(null to getString(R.string.curl), null to getString(R.string.slide), null to getString(R.string.none)), (2 - settings.turnStyle).coerceIn(0, 2)) {
            settings.turnStyle = 2 - it
        }
        content.addView(turnChoice, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        showTurn()

        subhead(getString(R.string.def_display))
        val display = card()
        toggleRow(display, getString(R.string.eink), null, settings.grayscale) { settings.grayscale = it }
        toggleRow(display, getString(R.string.texture), null, settings.texture) { settings.texture = it }

        subhead(getString(R.string.def_epub_text))
        content.addView(sizeStepper(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(Segmented(this, c, listOf(null to getString(R.string.publisher_font), null to getString(R.string.serif), null to getString(R.string.sans)), settings.epubFont.coerceIn(0, 2)) {
            settings.epubFont = it
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        content.addView(Segmented(this, c, listOf(null to getString(R.string.sp_tight), null to getString(R.string.sp_normal), null to getString(R.string.sp_loose)), settings.epubSpacing.coerceIn(0, 2)) {
            settings.epubSpacing = it
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        content.addView(Segmented(this, c, listOf(null to getString(R.string.m_narrow), null to getString(R.string.m_normal), null to getString(R.string.m_wide)), settings.epubMargins.coerceIn(0, 2)) {
            settings.epubMargins = it
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })

        content.addView(note(getString(R.string.layout_default_note)))
        val own = Library.all(this).filter { it.ownSettings }
        if (own.isNotEmpty()) {
            val g = card()
            (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(16)
            actionRow(
                g, LineIcon.Kind.BOOK, getString(R.string.layout_reset_all),
                resources.getQuantityString(R.plurals.layout_own_count, own.size, own.size),
                enabled = true,
            ) { pickBooksToReset(own) }
        }

        // 06. Privacy
        section(getString(R.string.s_privacy))
        val saved = Library.all(this).count { Secrets.has(this, it.id) }
        val privacy = card()
        actionRow(
            privacy, LineIcon.Kind.KEY, getString(R.string.forget_all_pw),
            if (saved > 0) resources.getQuantityString(R.plurals.saved_count, saved, saved) else getString(R.string.none_saved),
            enabled = saved > 0,
        ) { confirmForgetAll() }

        // 07. About
        section(getString(R.string.s_about))
        val about = card()
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }
        about.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(12), dp(14), dp(12), dp(14))
            addView(iconBadge(c, LineIcon.Kind.BOOK, 44), LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPaddingRelative(dp(16), 0, 0, 0)
                addView(calmText(getString(R.string.app_name), 16f, c.text, CalmType.semibold))
                addView(calmText(getString(R.string.version, version), 13f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })
        actionRow(about, LineIcon.Kind.GLOBE, getString(R.string.powered_by), null, enabled = true) { openLink("https://dqtech.online") }
        actionRow(about, LineIcon.Kind.PERSON, getString(R.string.x_account), getString(R.string.x_name), enabled = true) { openLink("https://x.com/wazrah") }
        // the policy is published in English and in Arabic
        val policy = if (resources.configuration.locales[0].language == "ar") "https://dqtech.online/privacy" else "https://dqtech.online/en/privacy"
        actionRow(about, LineIcon.Kind.LOCK, getString(R.string.privacy_policy), null, enabled = true) { openLink(policy) }
        content.addView(note(getString(R.string.about_body)))

        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            page.setPadding(b.left + dp(20), b.top + dp(16), b.right + dp(20), b.bottom + dp(40))
            bottomInset = b.bottom
            scroll.above = b.top + dp(8)
            scroll.below = b.bottom + dp(12)
            insets
        }
        scrolled?.let { scroll.restoreHierarchyState(it) }
        root.focusPlace(place)
    }

    // =====================================================================
    // Actions
    // =====================================================================

    /** 0 light, 1 dark, 2 system. Android remembers it for the app and redraws every screen. */
    private fun setAppTheme(which: Int) {
        if (settings.appTheme == which) return
        settings.appTheme = which
        val mode = when (which) {
            0 -> UiModeManager.MODE_NIGHT_NO
            1 -> UiModeManager.MODE_NIGHT_YES
            else -> UiModeManager.MODE_NIGHT_AUTO
        }
        getSystemService(UiModeManager::class.java)?.setApplicationNightMode(mode)
    }

    /**
     * null = follow the phone. Android keeps the choice and recreates the screens in the new language;
     * it is the same setting as Settings > Apps > Folio > Language on the phone.
     */
    private fun setLanguage(tag: String?) {
        val lm = getSystemService(LocaleManager::class.java) ?: return
        lm.applicationLocales = if (tag == null) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
    }

    /** The books that keep settings of their own: put one back on the defaults, or all of them. */
    private fun pickBooksToReset(books: List<Book>) {
        val d = CalmDialog(this, c, sheet = true)
            .title(getString(R.string.layout_reset_all))
            .message(getString(R.string.own_pick_body))
        // the list scrolls when there are many books, as the EPUB contents do
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (b in books) {
            langRow(list, b.title, b.author, selected = false) {
                d.dismiss()
                val fresh = Library.get(this, b.id) ?: return@langRow
                fresh.useDefaults()
                Library.save(this, fresh)
                build()
                root.post { Notice.show(root, c, getString(R.string.own_reset_one, b.title), null, offsetPx = bottomInset) }
            }
        }
        d.add(CappedScrollView(this, 0.5f, 0).apply { isVerticalScrollBarEnabled = false; addView(list) }, 8)
        if (books.size > 1) d.row(LineIcon.Kind.CHECK_CIRCLE, getString(R.string.own_reset_every), resources.getQuantityString(R.plurals.layout_own_count, books.size, books.size)) { confirmResetLayouts(books) }
        d.show()
    }

    /** Every book that keeps settings of its own goes back to following the defaults. */
    private fun confirmResetLayouts(books: List<Book>) {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.BOOK)
            .title(getString(R.string.layout_reset_title))
            .message(getString(R.string.layout_reset_body))
            .actions(getString(R.string.cancel), primary = getString(R.string.layout_reset), primaryIcon = null) {
                for (b in books) {
                    // read again: the stored copy is the one to change
                    val fresh = Library.get(this, b.id) ?: continue
                    fresh.useDefaults()
                    Library.save(this, fresh)
                }
                build()
                root.post { Notice.show(root, c, getString(R.string.layouts_reset), null, offsetPx = bottomInset) }
            }
            .show()
    }

    /** Hands a web address to the phone's browser, or to the app that opens it; Folio itself has no internet access. */
    private fun openLink(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: ActivityNotFoundException) {}
    }

    private fun confirmForgetAll() {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.KEY)
            .title(getString(R.string.forget_all_title))
            .message(getString(R.string.forget_all_body))
            .actions(getString(R.string.cancel), primary = getString(R.string.forget), primaryIcon = null) {
                for (b in Library.all(this)) Secrets.forget(this, b.id)
                Session.passwords.clear()
                // rebuild so the row shows "No passwords saved", then confirm
                build()
                root.post { Notice.show(root, c, getString(R.string.passwords_forgotten), null, offsetPx = bottomInset) }
            }
            .show()
    }

    // =====================================================================
    // Building blocks
    // =====================================================================

    private fun section(title: String) {
        content = block()
        columns.addView(content)
        content.addView(sectionLabel(c, title), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = dp(30); bottomMargin = dp(14)
        })
    }

    private fun subhead(text: String, first: Boolean = false): View {
        val v = calmText(text, 13.5f, c.text, CalmType.medium).apply { setPaddingRelative(dp(4), 0, 0, 0) }
        content.addView(v, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(if (first) 0 else 22); bottomMargin = dp(10) })
        return v
    }

    private var turnHead: View? = null
    private var turnChoice: View? = null

    /** The default page turn shows unless every default layout is continuous scroll. */
    private fun showTurn() {
        val v = if (settings.scrollMode && settings.epubScroll) View.GONE else View.VISIBLE
        turnHead?.visibility = v
        turnChoice?.visibility = v
    }

    /** The default page colour: the swatches, and Warmth and Dim under them for Custom. */
    private fun buildPaper(box: LinearLayout) {
        val place = box.focusedPlace()
        fillPaper(box)
        box.focusPlace(place)
    }

    private fun fillPaper(box: LinearLayout) {
        box.removeAllViews()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var chosen: View? = null
        for (p in Themes.presets) {
            val sel = settings.theme == p.id
            val colour = if (p.id == "custom") Themes.customPaper(settings.warmth, settings.dim) else p.paper
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPaddingRelative(dp(6), dp(4), dp(6), dp(7))
                pressable(c, dpf(16f))
                setOnClickListener {
                    if (settings.theme == p.id) return@setOnClickListener
                    val x = (box.getChildAt(0) as? HorizontalScrollView)?.scrollX ?: 0
                    settings.theme = p.id
                    buildPaper(box)
                    (box.getChildAt(0) as? HorizontalScrollView)?.let { sv -> sv.post { sv.scrollTo(x, 0) } }
                }
            }
            item.addView(FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colour)
                    setStroke(if (sel) dp(3) else dp(1), if (sel) c.accent else c.line)
                }
                if (sel) addView(icon(LineIcon.Kind.CHECK, if (p.dark) 0xFFD2D6CF.toInt() else c.accent, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { setMargins(dp(4), dp(2), dp(4), dp(6)) })
            item.addView(calmText(getString(p.labelRes), 12.5f, if (sel) c.text else c.text2, if (sel) CalmType.semibold else CalmType.regular))
            row.addView(item)
            if (sel) chosen = item
        }
        val sv = HorizontalScrollView(this).apply { isFocusable = false; isHorizontalScrollBarEnabled = false; clipToPadding = false; addView(row) }
        box.addView(sv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        chosen?.let { ch -> sv.post { if (sv.scrollX == 0) sv.scrollTo((ch.left - dp(24)).coerceAtLeast(0), 0) } }
        if (settings.theme == "custom") {
            box.addView(slider(getString(R.string.warmth), 100, settings.warmth, { settings.warmth = it }) { buildPaper(box) })
            box.addView(slider(getString(R.string.dim), 40, settings.dim, { settings.dim = it }) { buildPaper(box) })
        }
    }

    private fun slider(label: String, maxValue: Int, value: Int, onChange: (Int) -> Unit, onDone: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(4), dp(6), 0, 0)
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
            override fun onStopTrackingTouch(s: SeekBar) { onDone() }
        })
        row.addView(sb, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(valueText, LinearLayout.LayoutParams(dp(34), WRAP_CONTENT))
        return row
    }

    /** The default EPUB text size: smaller A, the size, bigger A (the same steps as in the reader). */
    private fun sizeStepper(): View {
        val zooms = EpubReaderActivity.ZOOMS
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBackground(c, 22f)
            soften(c, 2f)
            setPaddingRelative(dp(6), dp(6), dp(6), dp(6))
        }
        val value = calmText(getString(R.string.percent, settings.epubZoom), 15f, c.text, CalmType.medium).apply { gravity = Gravity.CENTER }
        fun change(d: Int) {
            val i = zooms.indexOfFirst { it >= settings.epubZoom }.let { if (it < 0) zooms.size - 1 else it }
            val n = zooms[(i + d).coerceIn(0, zooms.size - 1)]
            if (n == settings.epubZoom) return
            settings.epubZoom = n
            value.text = getString(R.string.percent, n)
        }
        row.addView(circleButton(c, null, "A", raised = false) { change(-1) }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            (getChildAt(0) as? TextView)?.textSize = 13f
            contentDescription = getString(R.string.smaller_text)
        })
        row.addView(value, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(circleButton(c, null, "A", raised = false) { change(1) }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
            (getChildAt(0) as? TextView)?.textSize = 21f
            contentDescription = getString(R.string.bigger_text)
        })
        return row
    }

    private fun note(text: String): View = calmText(text, 13f, c.text2).apply { setPaddingRelative(dp(4), dp(10), dp(4), 0) }

    private fun card(): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 22f)
            soften(c, 2f)
            setPaddingRelative(dp(4), dp(4), dp(4), dp(4))
        }
        content.addView(g, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return g
    }

    private fun divider(group: LinearLayout) {
        if (group.childCount > 0) group.addView(View(this).apply { setBackgroundColor(c.line) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { marginStart = dp(12); marginEnd = dp(12) })
    }

    private fun langRow(group: LinearLayout, label: String, sub: String?, selected: Boolean, onClick: () -> Unit) {
        divider(group)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
            pressable(c, dpf(18f))
            setOnClickListener { if (!selected) onClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(calmText(label, 16f, c.text, if (selected) CalmType.semibold else CalmType.regular))
        if (sub != null) texts.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (selected) {
            row.addView(FrameLayout(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(c.accent) }
                addView(icon(LineIcon.Kind.CHECK, c.onAccent, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(28), dp(28)))
        }
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun toggleRow(group: LinearLayout, label: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit) {
        divider(group)
        val toggle = CalmToggle(this, c).apply { setInitial(value); this.onChange = onChange }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPaddingRelative(dp(12), dp(12), dp(8), dp(12))
            switchRow(c, toggle, dpf(18f), android.widget.Switch::class.java, { toggle.checked }) { toggle.performClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(0, 0, dp(12), 0) }
        texts.addView(calmText(label, 16f, c.text))
        if (sub != null) texts.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(toggle)
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun actionRow(group: LinearLayout, kind: LineIcon.Kind, label: String, sub: String?, enabled: Boolean, onClick: () -> Unit) {
        divider(group)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(12), dp(14), dp(12), dp(14))
            alpha = if (enabled) 1f else 0.55f
            if (enabled) { pressable(c, dpf(18f)); setOnClickListener { onClick() } }
        }
        row.addView(iconBadge(c, kind, 44), LinearLayout.LayoutParams(dp(44), dp(44)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(16), 0, dp(8), 0) }
        texts.addView(calmText(label, 16f, c.text, CalmType.medium).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        if (sub != null) texts.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (enabled) row.addView(icon(LineIcon.Kind.ARROW_RIGHT, c.text2, 20))
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}
