package com.folio.reader

import android.graphics.Color

/** A reading surface: paper is what white turns into, ink is what black turns into. */
class Look(val paper: Int, val ink: Int, val dark: Boolean)

class Preset(val id: String, val labelRes: Int, val paper: Int, val ink: Int, val dark: Boolean = false)

object Themes {
    val presets = listOf(
        Preset("white", R.string.pc_white, 0xFFFFFFFF.toInt(), 0xFF000000.toInt()),
        Preset("paper", R.string.pc_ivory, 0xFFF4EFE8.toInt(), 0xFF1E2420.toInt()),
        Preset("kindle", R.string.pc_kindle, 0xFFEDEBE5.toInt(), 0xFF151515.toInt()),
        Preset("mist", R.string.pc_mist, 0xFFD9E1D9.toInt(), 0xFF1E2A22.toInt()),
        Preset("illume", R.string.pc_illume, 0xFFF4E8D0.toInt(), 0xFF2B241B.toInt()),
        Preset("sand", R.string.pc_sand, 0xFFC9BDAF.toInt(), 0xFF231D17.toInt()),
        Preset("sepia", R.string.pc_sepia, 0xFFFBF0D9.toInt(), 0xFF5B4630.toInt()),
        Preset("night", R.string.pc_night, 0xFF161917.toInt(), 0xFFD2D6CF.toInt(), dark = true),
        Preset("custom", R.string.pc_custom, 0, 0),
    )

    /** warmth 0..100 (white -> warm front-light), dim 0..40 (% darker). */
    fun customPaper(warmth: Int, dim: Int): Int {
        val t = warmth.coerceIn(0, 100) / 100f
        val warm = 0xFFF2DDB4.toInt()
        val k = 1f - dim.coerceIn(0, 40) / 100f
        fun ch(a: Int, b: Int) = ((a + (b - a) * t) * k).toInt().coerceIn(0, 255)
        return Color.rgb(
            ch(255, Color.red(warm)),
            ch(255, Color.green(warm)),
            ch(255, Color.blue(warm)),
        )
    }

    fun look(theme: String, warmth: Int, dim: Int): Look {
        val p = presets.firstOrNull { it.id == theme } ?: presets[1]
        return if (p.id == "custom") Look(customPaper(warmth, dim), 0xFF1E1A15.toInt(), false)
        else Look(p.paper, p.ink, p.dark)
    }

    /** The page as one book shows it (its own colour, or the default). */
    fun look(s: BookSettings): Look = look(s.theme, s.warmth, s.dim)

    fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}
