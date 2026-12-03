package dev.hakios.vm.ui

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Spinner
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.hakios.vm.R

/** Shared, inexpensive View styling; no live blur or frame-by-frame sampling. */
object UiAppearance {
    fun color(context: Context, id: Int): Int = ContextCompat.getColor(context, id)
    fun systemBars(activity: Activity, darkCanvas: Boolean = false) {
        val light = !darkCanvas && activity.resources.getBoolean(R.bool.light_system_bars)
        WindowInsetsControllerCompat(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
    fun widgets(root: View, context: Context) {
        val touch = (48 * context.resources.displayMetrics.density).toInt()
        when (root) {
            is SeekBar -> {
                root.minimumHeight = touch
                root.progressDrawable = ContextCompat.getDrawable(context, R.drawable.progress_vm)
                root.thumb = ContextCompat.getDrawable(context, R.drawable.slider_thumb)
                root.thumbTintList = null
                root.progressTintList = null
            }
            is RadioButton -> {
                root.minimumHeight = touch
                root.textSize = 15f
            }
            is Button -> {
                root.minimumHeight = touch
                root.backgroundTintList = null
            }
            is Spinner -> {
                root.minimumHeight = touch
                root.background = ContextCompat.getDrawable(context, R.drawable.bg_inset)
                val p = (12 * context.resources.displayMetrics.density).toInt()
                root.setPadding(p, p / 2, p, p / 2)
            }
        }
        if (root is ViewGroup) for (i in 0 until root.childCount) widgets(root.getChildAt(i), context)
    }
}
