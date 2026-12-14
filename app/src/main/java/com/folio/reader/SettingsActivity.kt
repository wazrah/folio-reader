package com.folio.reader

import android.app.Activity
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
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

/** App settings: colours (light / dark / system), language, the Ask AI app, quick preview, default reading layout, saved passwords, about. */
class SettingsActivity : Activity() {

    private lateinit var c: CalmColors
    private lateinit var settings: Settings
    private lateinit var root: FrameLayout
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

    private fun build() {
        root = FrameLayout(this).apply { setBackgroundColor(c.bg) }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; clipToPadding = false }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // header: back button, then the big light title like the library
        content.addView(circleButton(c, LineIcon.Kind.BACK) { finish() }.apply {
            contentDescription = getString(R.string.back_to_library)
        })
        content.addView(calmText(getString(R.string.settings), 38f, c.text, CalmType.light).apply {
            setPaddingRelative(0, dp(18), 0, 0)
        })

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

        // 05. Reading layout: the default for books that don't keep their own
        section(getString(R.string.s_reading_layout))
        subhead(getString(R.string.layout_pdf))
        // Pages side by side (Auto / 1 / 2 / Folio) only apply to book pages, so they hide in scroll mode.
        val pdfPages = Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two), null to getString(R.string.folio_mode)), settings.pages.coerceIn(0, 3)) {
            settings.pages = it
        }.apply { visibility = if (settings.scrollMode) View.GONE else View.VISIBLE }
        content.addView(Segmented(this, c, listOf(LineIcon.Kind.BOOK to getString(R.string.book_pages), LineIcon.Kind.SCROLL to getString(R.string.continuous_scroll)), if (settings.scrollMode) 1 else 0) {
            settings.scrollMode = it == 1
            pdfPages.visibility = if (it == 1) View.GONE else View.VISIBLE
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(pdfPages, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        subhead(getString(R.string.layout_epub))
        val epubPages = Segmented(this, c, listOf(null to getString(R.string.auto), null to getString(R.string.one), null to getString(R.string.two)), settings.epubPages.coerceIn(0, 2)) {
            settings.epubPages = it
        }.apply { visibility = if (settings.epubScroll) View.GONE else View.VISIBLE }
        content.addView(Segmented(this, c, listOf(LineIcon.Kind.BOOK to getString(R.string.pages), LineIcon.Kind.SCROLL to getString(R.string.scroll)), if (settings.epubScroll) 1 else 0) {
            settings.epubScroll = it == 1
            epubPages.visibility = if (it == 1) View.GONE else View.VISIBLE
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(epubPages, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        content.addView(note(getString(R.string.layout_default_note)))
        val own = Library.all(this).filter { it.ownLayout }
        if (own.isNotEmpty()) {
            val g = card()
            (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(16)
            actionRow(
                g, LineIcon.Kind.BOOK, getString(R.string.layout_reset_all),
                resources.getQuantityString(R.plurals.layout_own_count, own.size, own.size),
                enabled = true,
            ) { confirmResetLayouts(own) }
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
            setPaddingRelative(0, dp(14), 0, dp(14))
            addView(iconBadge(c, LineIcon.Kind.BOOK, 44), LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPaddingRelative(dp(16), 0, 0, 0)
                addView(calmText(getString(R.string.app_name), 16f, c.text, CalmType.semibold))
                addView(calmText(getString(R.string.version, version), 13f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })
        content.addView(note(getString(R.string.about_body)))

        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            content.setPadding(b.left + dp(20), b.top + dp(16), b.right + dp(20), b.bottom + dp(40))
            bottomInset = b.bottom
            insets
        }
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

    /** Every book that keeps its own layout goes back to following the default. */
    private fun confirmResetLayouts(books: List<Book>) {
        CalmDialog(this, c)
            .badge(LineIcon.Kind.BOOK)
            .title(getString(R.string.layout_reset_title))
            .message(getString(R.string.layout_reset_body))
            .actions(getString(R.string.cancel), primary = getString(R.string.layout_reset), primaryIcon = null) {
                for (b in books) {
                    // read again: the stored copy is the one to change
                    val fresh = Library.get(this, b.id) ?: continue
                    fresh.scrollOverride = null
                    fresh.pagesOverride = null
                    Library.save(this, fresh)
                }
                build()
                root.post { Notice.show(root, c, getString(R.string.layouts_reset), null, offsetPx = bottomInset) }
            }
            .show()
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
        content.addView(sectionLabel(c, title), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = dp(30); bottomMargin = dp(14)
        })
    }

    private fun subhead(text: String) {
        content.addView(calmText(text, 13.5f, c.text, CalmType.medium).apply { setPaddingRelative(dp(4), 0, 0, 0) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(if (content.getChildAt(content.childCount - 1) is Segmented) 20 else 0); bottomMargin = dp(10) })
    }

    private fun note(text: String): View = calmText(text, 13f, c.text2).apply { setPaddingRelative(dp(4), dp(10), dp(4), 0) }

    private fun card(): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(c, 22f)
            soften(c, 2f)
            setPaddingRelative(dp(16), dp(2), dp(16), dp(2))
        }
        content.addView(g, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return g
    }

    private fun divider(group: LinearLayout) {
        if (group.childCount > 0) group.addView(View(this).apply { setBackgroundColor(c.line) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
    }

    private fun langRow(group: LinearLayout, label: String, sub: String?, selected: Boolean, onClick: () -> Unit) {
        divider(group)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPaddingRelative(0, dp(10), 0, dp(10))
            pressable(c, dpf(14f))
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
            setPaddingRelative(0, dp(12), 0, dp(12))
            setOnClickListener { toggle.performClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(0, 0, dp(12), 0) }
        texts.addView(calmText(label, 16f, c.text))
        if (sub != null) texts.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(toggle)
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun actionRow(group: LinearLayout, kind: LineIcon.Kind, label: String, sub: String, enabled: Boolean, onClick: () -> Unit) {
        divider(group)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, dp(14), 0, dp(14))
            alpha = if (enabled) 1f else 0.55f
            if (enabled) { pressable(c, dpf(14f)); setOnClickListener { onClick() } }
        }
        row.addView(iconBadge(c, kind, 44), LinearLayout.LayoutParams(dp(44), dp(44)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(16), 0, dp(8), 0) }
        texts.addView(calmText(label, 16f, c.text, CalmType.medium).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        texts.addView(calmText(sub, 12.5f, c.text2).apply { setPaddingRelative(0, dp(3), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (enabled) row.addView(icon(LineIcon.Kind.ARROW_RIGHT, c.text2, 20))
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}
