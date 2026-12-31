package com.folio.reader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.RectF
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * What the readers (PDF and EPUB) and the quick preview do with picked text: copy it, show it in
 * Google Translate's popup, ask the AI app chosen in Settings about it, or hand it to anything
 * else the phone offers for selected text (More). [title] / [author] name the book for the
 * clipboard and the AI question. [notice] shows a short message.
 */
class PickedText(
    private val activity: Activity,
    private val c: CalmColors,
    private val settings: Settings,
    private val title: String,
    private val author: String?,
    private val notice: (String) -> Unit,
) {
    constructor(activity: Activity, c: CalmColors, settings: Settings, book: Book, notice: (String) -> Unit) :
        this(activity, c, settings, book.title, book.author, notice)

    companion object {
        private const val GOOGLE_TRANSLATE = "com.google.android.apps.translate"
        /** Up to this many words is "a word or phrase" (define it); more is a passage (explain it). */
        private const val PHRASE_WORDS = 6

        /**
         * PDFs often store Arabic as presentation forms and break words at line ends; undo both so
         * other apps see ordinary words.
         */
        fun clean(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .replace("\u00AD", "")
            .replace(Regex("(\\p{L})-[ \\t]*\\r?\\n\\s*(\\p{L})"), "$1$2")
            .replace(Regex("\\s+"), " ")
            .trim()

        /**
         * Puts a floating action [card] on [root] next to [anchor] (root coordinates): above the
         * text, or below it when there is no room, and always fully inside the safe area.
         */
        fun place(root: FrameLayout, card: View, anchor: RectF, insetL: Int, insetT: Int, insetR: Int, insetB: Int) {
            val ctx = root.context
            card.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val w = card.measuredWidth
            val h = card.measuredHeight
            val minX = insetL + ctx.dp(8)
            val maxX = root.width - insetR - ctx.dp(8) - w
            val x = (anchor.centerX() - w / 2f).roundToInt().coerceIn(minX, max(minX, maxX))
            var y = (anchor.top - h - ctx.dp(14)).roundToInt()
            if (y < insetT + ctx.dp(8)) y = (anchor.bottom + ctx.dp(26)).roundToInt()
            y = y.coerceIn(insetT + ctx.dp(8), max(insetT + ctx.dp(8), root.height - insetB - ctx.dp(8) - h))
            val lp = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.LEFT).apply { leftMargin = x; topMargin = y }
            root.addView(card, lp)
            card.alpha = 0f
            card.scaleX = 0.96f; card.scaleY = 0.96f
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140).start()
            // opened with the keyboard: it goes on inside the card
            if (!root.isInTouchMode) card.requestFocus()
        }

        /** Takes a floating card off [root], safely even while the window is being laid out. */
        fun remove(root: FrameLayout, card: View) {
            // removing a view while the window is being laid out (turning the screen) crashes the
            // parent's layout loop, so then the card only hides now and leaves once the pass is over
            if (root.isInLayout) {
                card.visibility = View.GONE
                root.post { root.removeView(card) }
            } else {
                root.removeView(card)
            }
        }
    }

    /**
     * The small floating card for picked [text] with Copy, Translate, Ask and More, placed next to
     * [anchor] on [root]. [done] runs first when an action is tapped (to put the picked words down).
     * Returns the card, for taking it off later with [remove].
     */
    fun showCard(root: FrameLayout, anchor: RectF, insetL: Int, insetT: Int, insetR: Int, insetB: Int, text: String, done: () -> Unit): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = activity.cardBackground(c, 24f)
            soften(c, 8f)
            setPaddingRelative(activity.dp(8), activity.dp(4), activity.dp(8), activity.dp(4))
            swallowTaps()
        }
        fun action(kind: LineIcon.Kind, label: String, run: (String) -> Unit) {
            val b = activity.circleButton(c, kind, raised = false) { done(); run(text) }.apply {
                background = null
                contentDescription = label
                tooltipText = label
            }
            card.addView(b, LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)))
        }
        action(LineIcon.Kind.COPY, activity.getString(R.string.copy)) { copy(it) }
        action(LineIcon.Kind.TRANSLATE, activity.getString(R.string.translate)) { translate(it) }
        action(LineIcon.Kind.SPARKLE, activity.getString(R.string.ask_ai, AiApp.of(settings.aiApp).label)) { askAi(it) }
        action(LineIcon.Kind.MORE, activity.getString(R.string.pick_more)) { more(it) }
        place(root, card, anchor, insetL, insetT, insetR, insetB)
        return card
    }

    /** Puts [text] on the clipboard. Android shows its own "copied" preview at the bottom. */
    fun copy(text: String) {
        if (text.isBlank()) return
        val cm = activity.getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText(title, text))
    }

    /**
     * Shows [text] in Google Translate's popup, which floats over the page; closing it brings the
     * reader back where it was. Google picks the languages (Arabic to English, anything else to
     * the phone's language) and works offline once its offline language pack is downloaded.
     * Folio itself sends nothing over the network.
     */
    fun translate(text: String) {
        val t = clean(text)
        if (t.isEmpty()) return
        val i = Intent(Intent.ACTION_PROCESS_TEXT)
            .setType("text/plain")
            .setPackage(GOOGLE_TRANSLATE)
            .putExtra(Intent.EXTRA_PROCESS_TEXT, t)
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        try {
            activity.startActivity(i)
        } catch (_: ActivityNotFoundException) {
            offerGoogleTranslate()
        } catch (_: SecurityException) {
            offerGoogleTranslate()
        }
    }

    private fun offerGoogleTranslate() = offerApp(
        GOOGLE_TRANSLATE, LineIcon.Kind.TRANSLATE,
        activity.getString(R.string.translate_missing_title), activity.getString(R.string.translate_missing_body),
    )

    /**
     * Hands [text] to the AI app chosen in Settings (Claude, ChatGPT or Gemini) with a ready
     * question: define a word or short phrase, or explain a longer passage, in the book's context.
     * Each tap opens a new chat there. The app answers on the reader's own account, so there is no
     * API key and no API cost, and Folio itself still never goes online. Back returns to the page.
     */
    fun askAi(text: String) {
        val t = clean(text)
        if (t.isEmpty()) return
        val by = author?.trim().orEmpty()
        val source = if (by.isEmpty()) title else activity.getString(R.string.ai_book_by, title, by)
        val words = t.split(' ').count { it.isNotEmpty() }
        val prompt = if (words <= PHRASE_WORDS) {
            activity.getString(R.string.ai_prompt_define, t, source)
        } else {
            activity.getString(R.string.ai_prompt_explain, source, t)
        }
        val app = AiApp.of(settings.aiApp)
        when (app.send(activity, prompt)) {
            AiApp.Sent.SHARED -> {}
            AiApp.Sent.COPIED -> notice(activity.getString(R.string.ai_copied, app.label))
            AiApp.Sent.MISSING -> offerApp(
                app.pkg, LineIcon.Kind.SPARKLE,
                activity.getString(R.string.ai_missing_title, app.label), activity.getString(R.string.ai_missing_body, app.label),
            )
        }
    }

    /**
     * Everything else Android offers for selected text, like its own selection menu: Share, Search
     * the web, and each app that adds an action for selected text (a dictionary, Google search,
     * a note app, and so on), with that app's icon and the name it gives the action.
     */
    fun more(text: String) {
        if (text.isBlank()) return
        val pm = activity.packageManager
        val d = CalmDialog(activity, c, sheet = true)
        val shown = clean(text)
        d.add(activity.calmText("\u201C" + (if (shown.length > 140) shown.take(140).trimEnd() + "\u2026" else shown) + "\u201D", 14f, c.text2).apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }, topMarginDp = 0)
        // a fixed height: a plain View left to choose takes the whole screen and pushes the rows off it
        d.body.addView(View(activity), LinearLayout.LayoutParams(1, activity.dp(4)))
        val first = d.body.childCount
        d.row(LineIcon.Kind.SHARE, activity.getString(R.string.pick_share)) { share(text) }
        d.row(LineIcon.Kind.GLOBE, activity.getString(R.string.pick_web)) { searchWeb(text) }
        val probe = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        val apps = try { pm.queryIntentActivities(probe, 0) } catch (_: Exception) { emptyList() }
        apps.filter { it.activityInfo.packageName != activity.packageName }
            .map { it to (it.loadLabel(pm)?.toString()?.trim().orEmpty()) }
            .filter { it.second.isNotEmpty() }
            .sortedBy { it.second.lowercase() }
            .forEach { (ri, label) ->
                val icon = try { ri.loadIcon(pm) } catch (_: Exception) { null }
                d.appRow(icon, label) {
                    val i = Intent(Intent.ACTION_PROCESS_TEXT)
                        .setType("text/plain")
                        .setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                        .putExtra(Intent.EXTRA_PROCESS_TEXT, clean(text))
                        .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                    try { activity.startActivity(i) } catch (_: Exception) {}
                }
            }
        // many apps, or a phone held sideways: the rows scroll
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        while (d.body.childCount > first) {
            val v = d.body.getChildAt(first)
            d.body.removeViewAt(first)
            rows.addView(v)
        }
        d.body.addView(android.widget.ScrollView(activity).apply { addView(rows) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        d.show()
    }

    /** The phone's share sheet, with the picked words as plain text. */
    fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text.trim())
        try { activity.startActivity(Intent.createChooser(send, null)) } catch (_: Exception) {}
    }

    /** A web search for the picked words, in whatever app the phone searches with. */
    fun searchWeb(text: String) {
        val q = clean(text)
        val i = Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, q)
        try {
            activity.startActivity(i)
        } catch (_: ActivityNotFoundException) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))))
            } catch (_: ActivityNotFoundException) {}
        }
    }

    /** "This app isn't installed" with a button to its Play Store page. */
    private fun offerApp(pkg: String, badge: LineIcon.Kind, title: String, body: String) {
        CalmDialog(activity, c)
            .badge(badge)
            .title(title)
            .message(body)
            .actions(activity.getString(R.string.cancel), primary = activity.getString(R.string.translate_get), primaryIcon = null) {
                val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))
                try {
                    activity.startActivity(market)
                } catch (_: ActivityNotFoundException) {
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
                    } catch (_: ActivityNotFoundException) {}
                }
            }
            .show()
    }
}
