package com.folio.reader

import android.app.Activity
import android.graphics.Rect
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.View
import android.view.ViewGroup

/*
 * The keyboard. Tab and the arrows move between the buttons as in any app; while no button has the
 * focus the keys belong to the page, and these are what they do there.
 */

/**
 * What the keys do in the PDF and the EPUB reader. The reader's [root] holds the focus while the
 * page is being read, so that the first key after a touch already counts.
 */
class ReaderKeys(private val act: Activity, private val root: ViewGroup, private val host: Host) {

    interface Host {
        /** A book is open. */
        val keysReady: Boolean
        val keysRtl: Boolean
        val menuIsOpen: Boolean
        val panelIsOpen: Boolean
        /** Something with buttons floats over the page: the card of picked words, or the search bar. */
        val cardIsOpen: Boolean
        /** As Back: closes what is open, and the book when nothing is. */
        fun goBack()
        fun turn(d: Int)
        /** To the beginning, or the end. */
        fun toEdge(end: Boolean)
        fun openSearch()
        /** The next (1) or previous (-1) place search found. */
        fun nextFound(d: Int)
        fun openGoTo()
        fun toggleBookmark()
        /** Copies the picked words; false when there are none. */
        fun copyPicked(): Boolean
        fun pickAll()
        /** Larger (1), smaller (-1), or as it was (0): the page, or the text where that can change. */
        fun zoom(d: Int)
        /** Opens or closes the menu, with the focus in it when it opens. */
        fun menuByKey(open: Boolean)
        /** The next (1) or previous (-1) link or highlight on screen gets a ring; [none] runs when there is none further on. */
        fun nextMark(d: Int, none: () -> Unit)
        /** Opens the link or highlight with the ring; false when there is none. */
        fun openMark(): Boolean
    }

    init {
        root.holdFocus()
    }

    /** No button has the focus: the keys are the page's. */
    private val reading get() = act.currentFocus.let { it == null || it === root }

    /** [parts] are going away: the focus goes back to the page if one of them has it. */
    fun backToPage(vararg parts: View?) {
        if (parts.any { it?.hasFocus() == true }) root.holdFocus()
    }

    fun down(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_ESCAPE) {
            if (e.repeatCount == 0) host.goBack()
            return true
        }
        if (!host.keysReady || e.isAltPressed || e.isMetaPressed) return false
        if (e.isCtrlPressed) return withCtrl(code, e)
        when (code) {
            KeyEvent.KEYCODE_F3 -> { host.nextFound(if (e.isShiftPressed) -1 else 1); return true }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_F10 -> { if (e.repeatCount == 0) host.menuByKey(!host.menuIsOpen); return true }
        }
        if (host.panelIsOpen || !reading) return false
        val ahead = if (host.keysRtl) -1 else 1
        when (code) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_DOWN -> host.turn(1)
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP -> host.turn(-1)
            KeyEvent.KEYCODE_SPACE -> host.turn(if (e.isShiftPressed) -1 else 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> host.turn(ahead)
            KeyEvent.KEYCODE_DPAD_LEFT -> host.turn(-ahead)
            KeyEvent.KEYCODE_MOVE_HOME -> host.toEdge(false)
            KeyEvent.KEYCODE_MOVE_END -> host.toEdge(true)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER ->
                if (e.repeatCount == 0 && !host.openMark()) host.menuByKey(!host.menuIsOpen)
            KeyEvent.KEYCODE_TAB -> {
                // with buttons on screen Tab goes to them, as Android does it by itself
                if (host.menuIsOpen || host.cardIsOpen) return false
                host.nextMark(if (e.isShiftPressed) -1 else 1) { host.menuByKey(true) }
            }
            else -> return false
        }
        return true
    }

    private fun withCtrl(code: Int, e: KeyEvent): Boolean {
        when (code) {
            // these go on while the key is held
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> { host.zoom(1); return true }
            KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> { host.zoom(-1); return true }
        }
        val run: () -> Unit = when (code) {
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> ({ host.zoom(0) })
            KeyEvent.KEYCODE_F -> host::openSearch
            KeyEvent.KEYCODE_G -> host::openGoTo
            KeyEvent.KEYCODE_D -> host::toggleBookmark
            KeyEvent.KEYCODE_A -> host::pickAll
            KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_INSERT -> ({ host.copyPicked() })
            else -> return false
        }
        if (e.repeatCount == 0) run()
        return true
    }

    /** The keys, for the list Android shows with Meta and /. An EPUB has no page numbers to go to and no bookmarks. */
    fun list(textSize: Boolean, epub: Boolean): KeyboardShortcutGroup {
        val l = ArrayList<KeyboardShortcutInfo>()
        fun add(label: Int, key: Int, mod: Int = KeyEvent.META_CTRL_ON) { l += KeyboardShortcutInfo(act.getString(label), key, mod) }
        add(R.string.search_in_book, KeyEvent.KEYCODE_F)
        add(R.string.search_next, KeyEvent.KEYCODE_F3, 0)
        add(R.string.search_prev, KeyEvent.KEYCODE_F3, KeyEvent.META_SHIFT_ON)
        if (!epub) {
            add(R.string.go_to_page, KeyEvent.KEYCODE_G)
            add(R.string.bookmark_page, KeyEvent.KEYCODE_D)
        }
        add(R.string.key_select_all, KeyEvent.KEYCODE_A)
        add(R.string.copy, KeyEvent.KEYCODE_C)
        add(if (textSize) R.string.bigger_text else R.string.key_zoom_in, KeyEvent.KEYCODE_EQUALS)
        add(if (textSize) R.string.smaller_text else R.string.key_zoom_out, KeyEvent.KEYCODE_MINUS)
        add(R.string.key_menu, KeyEvent.KEYCODE_ENTER, 0)
        add(R.string.close, KeyEvent.KEYCODE_ESCAPE, 0)
        return KeyboardShortcutGroup(act.getString(R.string.app_name), l)
    }
}

/** Which of the buttons in here has the focus, counted in their order; -1 for none. */
fun ViewGroup.focusedPlace(): Int = findFocus()?.let { getFocusables(View.FOCUS_FORWARD).indexOf(it) } ?: -1

/** Gives the focus to button number [place]: after the buttons were made anew, to the one that had it. */
fun ViewGroup.focusPlace(place: Int) {
    if (place < 0) return
    val all = getFocusables(View.FOCUS_FORWARD)
    if (all.isNotEmpty()) all[place.coerceAtMost(all.size - 1)].requestFocus()
}

/**
 * This screen itself takes the focus while none of its buttons has it, so that the first key after a
 * touch already counts. Once a button gets it, the screen is no stop on the way round with Tab.
 */
fun ViewGroup.holdFocus() {
    isFocusableInTouchMode = true
    defaultFocusHighlightEnabled = false
    // it only holds the focus: a screen reader goes to what is in it
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    setOnFocusChangeListener { _, has -> if (!has) post { if (!isFocused) isFocusable = false } }
    requestFocus()
}

/** Gives the focus to the topmost button in sight; false when there is none. */
fun ViewGroup.focusFirst(): Boolean {
    val r = Rect()
    val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
    return getFocusables(View.FOCUS_FORWARD)
        .filter { it !== this && it.getGlobalVisibleRect(r) && r.height() * 2 >= it.height }
        .minWithOrNull(compareBy<View>({ it.getGlobalVisibleRect(r); r.top }, { if (rtl) -r.right else r.left }))
        ?.requestFocus() ?: false
}
