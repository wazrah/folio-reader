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
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * What both readers (PDF and EPUB) do with picked text: copy it, show it in Google Translate's
 * popup, or ask the AI app chosen in Settings about it. [notice] shows a short message.
 */
class PickedText(
    private val activity: Activity,
    private val c: CalmColors,
    private val settings: Settings,
    private val book: Book,
    private val notice: (String) -> Unit,
) {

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

    /** Puts [text] on the clipboard. Android shows its own "copied" preview at the bottom. */
    fun copy(text: String) {
        if (text.isBlank()) return
        val cm = activity.getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText(book.title, text))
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
        val author = book.author?.trim().orEmpty()
        val source = if (author.isEmpty()) book.title else activity.getString(R.string.ai_book_by, book.title, author)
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
