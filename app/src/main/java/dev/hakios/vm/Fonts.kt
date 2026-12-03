package dev.hakios.vm

import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** System sans keeps complete Chinese glyph coverage and follows the ROM's font
 * preference. No subset regeneration is required for new labels. */
object Fonts {
    fun regular(context: android.content.Context): Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    fun bold(context: android.content.Context): Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

/** Preserve XML weight and monospace terminal styling instead of flattening all
 * text to a single regular bundled face. */
fun applyFonts(root: View, context: android.content.Context) {
    if (root is TextView && root.typeface == null) root.typeface = Fonts.regular(context)
    if (root is ViewGroup) for (i in 0 until root.childCount) applyFonts(root.getChildAt(i), context)
}
