package com.folio.reader

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout

/**
 * Under the layout choices in a reader's "Aa" sheet: says whether this book keeps its own layout
 * or follows the default from Settings. A book with its own layout gets two small buttons:
 * "Use default" (forget this book's layout) and "Make default" (this layout for every book).
 */
fun Context.layoutStatus(c: CalmColors, own: Boolean, onUseDefault: () -> Unit, onMakeDefault: () -> Unit): View {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(dp(4), dp(12), dp(4), 0)
    }
    if (!own) {
        box.addView(calmText(getString(R.string.layout_follows_default), 13f, c.text2))
        return box
    }
    box.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(icon(LineIcon.Kind.BOOKMARK_ON, c.accent, 16), LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
        addView(calmText(getString(R.string.layout_own), 13.5f, c.text, CalmType.medium), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    })
    box.addView(calmText(getString(R.string.layout_own_sub), 13f, c.text2).apply { setPaddingRelative(0, dp(4), 0, 0) })
    val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    buttons.addView(smallPill(c, getString(R.string.layout_use_default), onUseDefault))
    buttons.addView(smallPill(c, getString(R.string.layout_make_default), onMakeDefault), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
    box.addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10) })
    return box
}

private fun Context.smallPill(c: CalmColors, label: String, onClick: () -> Unit): View =
    calmText(label, 13.5f, c.text, CalmType.medium).apply {
        background = roundRect(Color.TRANSPARENT, dpf(100f), c.outline, dp(1))
        setPadding(dp(14), dp(9), dp(14), dp(9))
        pressable(c, dpf(100f))
        setOnClickListener { onClick() }
    }
