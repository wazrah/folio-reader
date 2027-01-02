package com.folio.reader

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/** One text size up (1) or down (-1), or back to the usual one (0); false when it stays as it is. */
fun BookSettings.stepTextSize(d: Int): Boolean {
    val zooms = EpubReaderActivity.ZOOMS
    val i = zooms.indexOfFirst { it >= epubZoom }.let { if (it < 0) zooms.size - 1 else it }
    val n = if (d == 0) 100 else zooms[(i + d).coerceIn(0, zooms.size - 1)]
    if (n == epubZoom) return false
    epubZoom = n
    return true
}

/**
 * The text part of the "Aa" sheet: size, font, line spacing and margins, for EPUBs and for a PDF
 * in Text view. [changed] runs after each change.
 */
fun Activity.textControls(col: LinearLayout, c: CalmColors, reading: BookSettings, publisherFont: Boolean = true, changed: () -> Unit) {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundRect(c.bg, dpf(20f), c.line, dp(1))
        setPaddingRelative(dp(8), dp(8), dp(8), dp(8))
    }
    val value = calmText(getString(R.string.percent, reading.epubZoom), 15f, c.text, CalmType.medium).apply { gravity = Gravity.CENTER }
    fun change(d: Int) {
        if (!reading.stepTextSize(d)) return
        value.text = getString(R.string.percent, reading.epubZoom)
        changed()
    }
    fun button(size: Float, label: Int, d: Int) = circleButton(c, null, "A", raised = false) { change(d) }.apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.mist) }
        (getChildAt(0) as? TextView)?.textSize = size
        contentDescription = getString(label)
    }
    row.addView(button(13f, R.string.smaller_text, -1))
    row.addView(value, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    row.addView(button(21f, R.string.bigger_text, 1))
    col.addView(row)

    fun choices(labels: List<Int>, selected: Int, top: Int, pick: (Int) -> Unit) = col.addView(
        Segmented(this, c, labels.map { null to getString(it) }, selected) { pick(it); changed() },
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) },
    )
    // a PDF's text comes without its fonts, so there is no publisher's font to keep
    if (publisherFont) choices(listOf(R.string.publisher_font, R.string.serif, R.string.sans), reading.epubFont, 14) { reading.epubFont = it }
    else choices(listOf(R.string.serif, R.string.sans), if (reading.epubFont == 2) 1 else 0, 14) { reading.epubFont = it + 1 }
    choices(listOf(R.string.sp_tight, R.string.sp_normal, R.string.sp_loose), reading.epubSpacing, 12) { reading.epubSpacing = it }
    choices(listOf(R.string.m_narrow, R.string.m_normal, R.string.m_wide), reading.epubMargins, 12) { reading.epubMargins = it }
    col.addView(calmText(getString(if (publisherFont) R.string.text_note else R.string.pdf_text_note), 13f, c.text2).apply { setPaddingRelative(dp(4), dp(10), dp(4), 0) })
}
