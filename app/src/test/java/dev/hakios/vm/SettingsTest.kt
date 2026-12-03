package dev.hakios.vm

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import dev.hakios.vm.ui.AppSettings
import dev.hakios.vm.ui.ScaleMode
import dev.hakios.vm.vnc.VncView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * 设置的独立页面。
 *
 * 1.2.11 起设置从 AlertDialog 改成 [SettingsActivity]：弹窗内容一多，
 * 系统会把高度压住，底部滑条点不到（用户报的「设置显示不全」）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsTest {

    private lateinit var main: MainActivity
    private lateinit var controller: ActivityController<MainActivity>

    @Before
    fun setUp() {
        VmState.reset()
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        main = controller.get()
    }

    private fun prefs() = main.getSharedPreferences(AppSettings.PREFS, Context.MODE_PRIVATE)

    private fun openPage(): SettingsActivity {
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        // 让 ScrollView 里的控件真正布局一次，否则 SeekBar/Spinner 的初始值不刷新
        val root = a.window!!.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        ShadowLooper.idleMainLooper()
        return a
    }

    private fun <T : View> finds(root: View, type: Class<T>): List<T> {
        val out = mutableListOf<T>()
        fun walk(v: View) {
            if (type.isInstance(v)) out += type.cast(v)!!
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    @Test
    fun `启动页显示原生分辨率 设置入口就位`() {
        val display = main.findViewById<TextView>(R.id.v_display)
        assertEquals("1125 × 2436 · 原生", display.text.toString())
        val btn = main.findViewById<TextView>(R.id.btn_tune)
        assertEquals("设置", btn.text.toString())
    }

    @Test
    fun `两个入口都打开独立的设置页`() {
        main.findViewById<View>(R.id.btn_tune).performClick()
        assertEquals(
            SettingsActivity::class.java.name,
            shadowOf(main).nextStartedActivity.component?.className,
        )
        main.findViewById<View>(R.id.c_settings).performClick()
        assertEquals(
            SettingsActivity::class.java.name,
            shadowOf(main).nextStartedActivity.component?.className,
        )
    }

    @Test
    fun `适配方式与画布立即写盘`() {
        val a = openPage()
        val root = a.window!!.decorView

        val radios = finds(root, RadioButton::class.java)
        assertTrue("设置页应该有适配方式单选项，实际 $radios", radios.size >= 3)
        radios.first { it.text.toString() == "完整显示" }.performClick()
        assertEquals("fit", prefs().getString(AppSettings.KEY_SCALE_MODE, null))

        val spinner = finds(root, Spinner::class.java).single()
        val index = AppSettings.CANVAS_PRESETS.indexOfFirst { it.second == (1080 to 2400) }
        assertTrue("档位表里应该有 1080x2400", index > 0)
        spinner.setSelection(index)
        assertEquals("1080x2400", prefs().getString(AppSettings.KEY_CANVAS, null))
    }

    @Test
    fun `缩放滑条写的是百分比`() {
        val a = openPage()
        val bars = finds(a.window!!.decorView, SeekBar::class.java)
        assertTrue("设置页要有缩放/偏移/内存/核数滑条", bars.size >= 5)
        bars[0].progress = 150          // 50 起点 → 200%
        assertEquals(200, prefs().getInt(AppSettings.KEY_SCALE_PERCENT, 0))
    }

    @Test
    fun `开关立即写盘 主界面回读生效`() {
        val a = openPage()
        val switches = finds(a.window!!.decorView, Switch::class.java)
        val multi = switches.first { it.text.toString().contains("多点触控") }
        multi.isChecked = false
        assertFalse(prefs().getBoolean(AppSettings.KEY_MULTI_TOUCH, true))

        // 主界面不重建，返回时必须自己回读，否则「改了没反应」
        prefs().edit().putString(AppSettings.KEY_SCALE_MODE, "fit").apply()
        controller.pause().resume()
        assertEquals(ScaleMode.FIT, main.findViewById<VncView>(R.id.vnc).scaleMode)
    }

    @Test
    fun `恢复默认会清掉全部设置项`() {
        prefs().edit()
            .putString(AppSettings.KEY_SCALE_MODE, "fill")
            .putString(AppSettings.KEY_CANVAS, "1080x1920")
            .putInt(AppSettings.KEY_SCALE_PERCENT, 180)
            .putBoolean(AppSettings.KEY_MULTI_TOUCH, false)
            .apply()

        AppSettings.reset(main)

        assertEquals(ScaleMode.SMART, AppSettings.scaleMode(main))
        assertEquals(100, AppSettings.geometry(main).scalePercent)
        assertFalse(AppSettings.geometry(main).hasCanvas)
        assertTrue(AppSettings.multiTouch(main))
    }
}
