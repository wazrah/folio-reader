package com.folio.reader

import android.graphics.Color

/** A reading surface: paper is what white turns into, ink is what black turns into. */
class Look(val paper: Int, val ink: Int, val dark: Boolean)

class Preset(val id: String, val label: String, val paper: Int, val ink: Int, val dark: Boolean = false)

object Themes {
    val presets = listOf(
        Preset("white", "White", 0xFFFFFFFF.toInt(), 0xFF000000.toInt()),
        Preset("paper", "Ivory", 0xFFF4EFE8.toInt(), 0xFF1E2420.toInt()),
        Preset("kindle", "Kindle", 0xFFEDEBE5.toInt(), 0xFF151515.toInt()),
        Preset("mist", "Mist", 0xFFD9E1D9.toInt(), 0xFF1E2A22.toInt()),
        Preset("illume", "Illume", 0xFFF4E8D0.toInt(), 0xFF2B241B.toInt()),
        Preset("sand", "Sand", 0xFFC9BDAF.toInt(), 0xFF231D17.toInt()),
        Preset("sepia", "Sepia", 0xFFFBF0D9.toInt(), 0xFF5B4630.toInt()),
        Preset("night", "Night", 0xFF161917.toInt(), 0xFFD2D6CF.toInt(), dark = true),
        Preset("custom", "Custom", 0, 0),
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

    fun look(s: Settings): Look {
        val p = presets.firstOrNull { it.id == s.theme } ?: presets[1]
        return if (p.id == "custom") Look(customPaper(s.warmth, s.dim), 0xFF1E1A15.toInt(), false)
        else Look(p.paper, p.ink, p.dark)
    }

    fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}
