package com.folio.reader

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Search inside the open book: a panel that comes down from the top with the search field and the
 * list of places found, and, once one is picked, a small bar at the bottom of the page to step
 * through them.
 *
 * The reader screens supply the [Engine] (how to look through a PDF or an EPUB, and how to show a
 * place on the page); this class keeps the words, the results and the bar.
 */
class BookSearch(private val act: Activity, private var c: CalmColors, private val root: FrameLayout, private val engine: Engine) {

    interface Engine {
        /** Look for [key] (folded with [Find]; [typed] is as typed) through the whole book, reporting to [run]. */
        fun start(key: String, typed: String, run: Run)
        /** Heading of a result: "Page 12", or the chapter's name. */
        fun place(h: Hit): String
        /** Go to [h] and mark it on the page, with the other places found. */
        fun show(h: Hit, all: List<Hit>, key: String)
        /** Take the marks off the pages. */
        fun unmark()
    }

    /**
     * One pass through the book. The engine reports from any thread; reports from a pass that
     * has been replaced (new words) or stopped are ignored. [cancelled]: stop looking.
     */
    inner class Run internal constructor(val key: String) {
        @Volatile var cancelled = false
            internal set

        /** More places found; [done] of [total] pages or chapters have been looked through. */
        fun add(found: List<Hit>, done: Int, total: Int) = post { onFound(found, done, total) }

        /** Finished. [noText]: the book has no text at all (scanned pages). */
        fun finish(noText: Boolean = false) = post { onFinished(noText) }

        private fun post(r: () -> Unit) = main.post { if (run === this && !cancelled) r() }
    }

    companion object {
        /** Results are shown up to this many. */
        const val MAX = 500
        private const val TYPING_PAUSE_MS = 450L
    }

    private val main = Handler(Looper.getMainLooper())
    private var run: Run? = null
    private var typed = ""
    private var key = ""
    private val hits = ArrayList<Hit>()
    private var running = false
    private var noText = false
    private var doneFrac = 0f
    /** The result being looked at (marked on the page, shown in the bar), or -1. */
    private var current = -1

    private var sheet: Dialog? = null
    private var status: TextView? = null
    private var list: LinearLayout? = null
    private var scroll: ResultsScroll? = null
    private var bar: LinearLayout? = null
    private var barCount: TextView? = null
    private var barLift = 0
    private var barHidden = false
    private var insetL = 0
    private var insetR = 0
    private var insetB = 0

    /** The bar is up (a place found is being looked at). */
    val active: Boolean get() = bar != null

    // =====================================================================
    // The sheet
    // =====================================================================

    fun open() {
        sheet?.dismiss()
        val d = Dialog(act)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val pill = InputPill(act, c, LineIcon.Kind.SEARCH, act.getString(R.string.search_hint), LineIcon.Kind.CLOSE) {}
        pill.onEscape = { d.dismiss(); true }
        val edit = pill.edit
        edit.imeOptions = EditorInfo.IME_ACTION_SEARCH
        edit.setText(typed)
        edit.setSelection(edit.text.length)
        // the clear button empties the field and the results, and brings the keyboard back
        (pill.getChildAt(pill.childCount - 1) as? View)?.apply {
            contentDescription = act.getString(R.string.clear_search)
            setOnClickListener {
                edit.setText("")
                edit.requestFocus()
                act.getSystemService(InputMethodManager::class.java)?.showSoftInput(edit, 0)
            }
        }
        val st = act.calmText("", 13f, c.text2).apply { setPaddingRelative(act.dp(6), 0, act.dp(6), 0) }
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val sc = ResultsScroll(act).apply { isVerticalScrollBarEnabled = false; addView(col) }

        // The search comes down from the top of the screen, so the keyboard never covers the field;
        // the list of results takes the room left between the field and the keyboard.
        val r = act.dpf(28f)
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(c.card)
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
            }
            soften(c, 10f)
            swallowTaps() // a tap on the card itself doesn't close it
            setPaddingRelative(act.dp(16), act.dp(12), act.dp(16), act.dp(16))
        }
        card.addView(pill, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        card.addView(st, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = act.dp(12) })
        card.addView(sc, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = act.dp(6) })
        val width = MaxWidthFrame(act, act.dp(640))
        width.addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val screen = FrameLayout(act).apply {
            // a tap below the card (on the dimmed page) puts the search away
            setOnClickListener { d.dismiss() }
            isFocusable = false // Esc does the same
        }
        screen.addView(width, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        screen.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            card.setPaddingRelative(act.dp(16), bars.top + act.dp(12), act.dp(16), act.dp(16))
            (width.layoutParams as FrameLayout.LayoutParams).apply { leftMargin = bars.left; rightMargin = bars.right }
            sc.fitBetween(v.height.takeIf { it > 0 } ?: act.resources.displayMetrics.heightPixels, bars.top, maxOf(ime.bottom, bars.bottom))
            width.requestLayout()
            insets
        }
        d.setContentView(screen, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // the whole screen, so that Android reports the keyboard's full height to it
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setGravity(Gravity.TOP)
            setDimAmount(0.32f)
            setDecorFitsSystemWindows(false)
            attributes = attributes.apply { fitInsetsTypes = 0; fitInsetsSides = 0 }
            isNavigationBarContrastEnforced = false
            // dark status bar icons on a light card
            insetsController?.setSystemBarsAppearance(
                if (c.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
            )
            // A fresh search opens with the keyboard; coming back to results, it stays down.
            // ("resize" only makes Android report the keyboard's height; nothing is squeezed.)
            @Suppress("DEPRECATION")
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    if (hits.isEmpty() && !running) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                    else WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            )
        }
        // the next place found, straight from the list
        d.setOnKeyListener { _, code, e ->
            if (code != KeyEvent.KEYCODE_F3 || hits.isEmpty()) return@setOnKeyListener false
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) { d.dismiss(); step(if (e.isShiftPressed) -1 else 1) }
            true
        }
        sheet = d; status = st; list = col; scroll = sc

        val pause = Runnable { search(edit.text.toString()) }
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                main.removeCallbacks(pause)
                val t = s?.toString() ?: ""
                if (Find.key(t).isEmpty()) search(t)
                // look as you type once there are two letters; Search on the keyboard looks for one
                else if (Find.key(t).length >= 2) main.postDelayed(pause, TYPING_PAUSE_MS)
            }
        })
        edit.onAction(EditorInfo.IME_ACTION_SEARCH) {
            main.removeCallbacks(pause)
            search(edit.text.toString(), force = true)
            act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(edit.windowToken, 0)
        }
        d.setOnDismissListener {
            main.removeCallbacks(pause)
            if (sheet === d) { sheet = null; status = null; list = null; scroll = null }
        }
        fillList()
        updateStatus()
        d.show()
        // slide down from the top
        card.translationY = -act.dpf(40f)
        card.alpha = 0f
        card.animate().translationY(0f).alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
        if (hits.isEmpty() && !running) edit.requestFocus()
        if (current >= 0) sc.post { list?.getChildAt(current)?.let { sc.scrollTo(0, (it.top - act.dp(80)).coerceAtLeast(0)) } }
    }

    private fun search(text: String, force: Boolean = false) {
        val k = Find.key(text)
        if (!force && k == key && text.trim() == typed.trim()) return
        if (force && k == key && k.isNotEmpty() && (running || hits.isNotEmpty())) return
        run?.cancelled = true
        run = null
        typed = text
        key = k
        hits.clear()
        noText = false
        doneFrac = 0f
        closeBar()
        if (k.isEmpty()) {
            running = false
            fillList(); updateStatus()
            return
        }
        running = true
        fillList(); updateStatus()
        val r = Run(k)
        run = r
        engine.start(k, text.trim(), r)
    }

    private fun onFound(found: List<Hit>, done: Int, total: Int) {
        doneFrac = if (total > 0) done / total.toFloat() else 1f
        val room = MAX - hits.size
        val add = if (found.size > room) found.subList(0, room.coerceAtLeast(0)) else found
        val start = hits.size
        hits += add
        list?.let { col -> for (i in start until hits.size) col.addView(row(i)) }
        if (hits.size >= MAX) {
            run?.cancelled = true
            onFinished(false)
            return
        }
        updateStatus()
        updateBar()
    }

    private fun onFinished(noText: Boolean) {
        running = false
        this.noText = noText
        doneFrac = 1f
        updateStatus()
        updateBar()
    }

    private fun updateStatus() {
        val st = status ?: return
        val n = hits.size
        val found = act.resources.getQuantityString(R.plurals.n_results, n, n)
        st.text = when {
            key.isEmpty() -> act.getString(R.string.search_tip)
            running -> act.getString(R.string.searching_pct, (doneFrac * 100).roundToInt()) + if (n > 0) "  ·  $found" else ""
            noText -> act.getString(R.string.search_no_text)
            n == 0 -> act.getString(R.string.search_nothing)
            n >= MAX -> act.getString(R.string.search_first_n, MAX)
            else -> found
        }
    }

    private fun fillList() {
        val col = list ?: return
        col.removeAllViews()
        for (i in hits.indices) col.addView(row(i))
    }

    private fun row(i: Int): View {
        val h = hits[i]
        val here = i == current
        return LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(act.dp(12), act.dp(11), act.dp(12), act.dp(11))
            if (here) background = roundRect(c.mist, act.dpf(14f))
            pressable(c, act.dpf(14f))
            setOnClickListener { pick(i) }
            addView(act.calmText(engine.place(h), 12.5f, if (here) c.accent else c.text2, CalmType.medium).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            })
            addView(act.calmText(passage(h), 14.5f, c.text).apply {
                maxLines = 3; ellipsize = TextUtils.TruncateAt.END
                setPaddingRelative(0, act.dp(4), 0, 0)
            })
        }
    }

    /** The passage with the words found in bold, on the same amber as the marks on the page. */
    private fun passage(h: Hit): CharSequence {
        val sb = SpannableStringBuilder(h.before)
        val a = sb.length
        sb.append(h.match)
        sb.setSpan(StyleSpan(Typeface.BOLD), a, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(BackgroundColorSpan(Themes.withAlpha(FOUND_COLOR, if (c.dark) 110 else 120)), a, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append(h.after)
        return sb
    }

    private fun pick(i: Int) {
        sheet?.currentFocus?.let { act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        sheet?.dismiss()
        go(i)
    }

    private fun go(i: Int) {
        if (i !in hits.indices) return
        current = i
        engine.show(hits[i], hits, key)
        showBar()
    }

    // =====================================================================
    // The bar: "words" · 3 of 12  ^ v  x
    // =====================================================================

    private fun showBar(animate: Boolean = true) {
        if (bar == null) {
            val b = CappedCard(act, act.dp(CHROME_WIDTH)).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = act.cardBackground(c, 26f)
                soften(c, 6f)
                setPaddingRelative(act.dp(6), act.dp(6), act.dp(6), act.dp(6))
                swallowTaps()
            }
            b.addView(act.circleButton(c, LineIcon.Kind.CLOSE, raised = false) { close() }.apply {
                background = null
                contentDescription = act.getString(R.string.close_search)
            })
            val col = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = act.dp(48)
                setPaddingRelative(act.dp(8), act.dp(4), act.dp(8), act.dp(4))
                pressable(c, act.dpf(14f))
                setOnClickListener { open() }
                contentDescription = act.getString(R.string.search_results)
            }
            col.addView(act.calmText(act.getString(R.string.quote, typed.trim()), 15f, c.text, CalmType.medium).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            })
            val count = act.calmText("", 12.5f, c.text2).apply { setPaddingRelative(0, act.dp(3), 0, 0); maxLines = 1 }
            col.addView(count)
            barCount = count
            b.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            b.addView(act.circleButton(c, LineIcon.Kind.UP, raised = false) { step(-1) }.apply {
                background = null
                contentDescription = act.getString(R.string.search_prev)
            })
            b.addView(act.circleButton(c, LineIcon.Kind.DOWN, raised = false) { step(1) }.apply {
                background = null
                contentDescription = act.getString(R.string.search_next)
            })
            root.addView(b, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            bar = b
            placeBar()
            if (animate && !barHidden) {
                b.alpha = 0f
                b.translationY = act.dpf(16f) - barLift
                b.animate().alpha(1f).translationY(-barLift.toFloat()).setDuration(170).start()
            }
        }
        updateBar()
    }

    private fun updateBar() {
        val count = barCount ?: return
        if (current < 0) return
        count.text = act.getString(if (running) R.string.search_n_of_more else R.string.search_n_of, current + 1, hits.size)
    }

    /** F3: the next place found (1) or the one before (-1), or the search itself when nothing has been looked for. */
    fun next(d: Int) {
        if (hits.isEmpty()) open() else step(d)
    }

    private fun step(d: Int) {
        if (hits.isEmpty()) return
        var i = current + d
        // go round from the last to the first once everything has been found, and back
        if (i >= hits.size) i = if (running) hits.size - 1 else 0
        if (i < 0) i = if (running) 0 else hits.size - 1
        if (i != current) go(i)
    }

    /** Close the bar and take the marks off the page. The words and results stay for next time. */
    fun close() {
        closeBar()
    }

    private fun closeBar() {
        val b = bar ?: return
        bar = null
        barCount = null
        current = -1
        engine.unmark()
        b.animate().cancel()
        b.animate().alpha(0f).setDuration(140).withEndAction { root.removeView(b) }.start()
    }

    /** Keep the bar clear of the system bars and the camera cut-out. */
    fun place(l: Int, r: Int, b: Int) {
        insetL = l; insetR = r; insetB = b
        placeBar()
    }

    /** The reader's menu opened or closed: [liftPx] above its bottom card, or [hidden] behind a sheet. */
    fun setChrome(liftPx: Int, hidden: Boolean) {
        barLift = liftPx
        barHidden = hidden
        val b = bar ?: return
        b.animate().cancel()
        b.animate().translationY(-liftPx.toFloat()).alpha(if (hidden) 0f else 1f).setDuration(170).start()
        b.isEnabled = !hidden
        b.visibility = View.VISIBLE
        if (hidden) b.postDelayed({ if (barHidden && bar === b) b.visibility = View.INVISIBLE }, 180)
    }

    private fun placeBar() {
        val b = bar ?: return
        val lp = b.layoutParams as FrameLayout.LayoutParams
        lp.setMargins(insetL + act.dp(12), 0, insetR + act.dp(12), insetB + act.dp(12))
        b.layoutParams = lp
        b.translationY = -barLift.toFloat()
        b.alpha = if (barHidden) 0f else 1f
        b.visibility = if (barHidden) View.INVISIBLE else View.VISIBLE
    }

    /** The colours changed (Night, say): rebuild the bar in the new ones. */
    fun restyle(colors: CalmColors) {
        c = colors
        val b = bar ?: return
        b.animate().cancel()
        root.removeView(b)
        bar = null
        barCount = null
        showBar(animate = false)
    }

    /** The reader is closing: stop looking. */
    fun release() {
        run?.cancelled = true
        run = null
        sheet?.dismiss()
        main.removeCallbacksAndMessages(null)
    }

    /**
     * The results list: as tall as the room left between the search field and the keyboard (or
     * the bottom of the screen without one).
     */
    private class ResultsScroll(context: Activity) : ScrollView(context) {
        // until the keyboard's height is known, leave room for one
        private var cap = (context.resources.displayMetrics.heightPixels * 0.3f).roundToInt()

        /** [h]: the screen's height; [top]: the status bar; [bottom]: the keyboard, or the navigation bar. */
        fun fitBetween(h: Int, top: Int, bottom: Int) {
            // above the list: the card's top padding, the field and the status line, about 110dp
            val room = h - top - bottom - context.dp(110) - context.dp(16 + 12)
            val newCap = room.coerceAtLeast(context.dp(96))
            if (newCap != cap) { cap = newCap; requestLayout() }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        }
    }
}

/** Amber, for places found by search (on the page and in the results). */
const val FOUND_COLOR = 0xFFFFB000.toInt()
