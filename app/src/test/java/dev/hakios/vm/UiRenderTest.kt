package dev.hakios.vm

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * 用 Robolectric 的 native graphics 真渲染一遍界面，导出 PNG 自查。
 *
 * 这不是单元测试，是「没有真机时唯一能看到自己写的 UI 长什么样」的手段；
 * 值在于布局 inflate、自定义字体、drawable、圆角裁剪都会真跑一遍。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class UiRenderTest {

    private val w = 1080
    private val h = 2340

    @Before
    fun reset() {
        VmState.reset()
    }

    private fun shoot(activity: MainActivity, name: String) {
        ShadowLooper.idleMainLooper()
        val root = activity.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("/workspace/android-hakios-vm/build/$name.png").outputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun stage() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shoot(a, "ui-1-stage")
    }

    @Test
    fun preparing() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        VmState.beginPreparing("正在准备…")
        VmState.setProgress(0.42f, "展开系统镜像")
        shoot(a, "ui-2-preparing")
    }

    @Test
    fun booting() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        VmState.booting("内核已接管，等待画面…")
        ShadowLooper.idleMainLooper()
        Thread.sleep(600)          // 让淡入动画走完
        shoot(a, "ui-3-booting")
    }

    /** 悬浮球展开态：球 + 竖排七个键，看一眼有没有压到画面中间。 */
    @Test
    fun `悬浮球展开`() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        VmState.booting("悬浮球")
        ShadowLooper.idleMainLooper()
        a.findViewById<dev.hakios.vm.ui.FloatingPad>(R.id.pad).expand(animate = false)
        shoot(a, "ui-4-pad")
    }

    /** 设置页：检查分组、下拉框和开关在真实主题下是否都看得清。 */
    @Test
    fun `设置页`() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        a.findViewById<View>(R.id.btn_tune).performClick()
        ShadowLooper.idleMainLooper()
        val d = ShadowDialog.getLatestDialog()
        org.junit.Assert.assertNotNull(d)
        val root = d.window!!.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.AT_MOST),
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        ShadowLooper.idleMainLooper()
        val bmp = Bitmap.createBitmap(
            root.measuredWidth.coerceAtLeast(1),
            root.measuredHeight.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        root.draw(Canvas(bmp))
        File("/workspace/android-hakios-vm/build/ui-5-settings.png").outputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    /**
     * 控制条上必须有「按键」入口。
     *
     * 侧键映射是隐形的：用户按了没反应，唯一的自救路径就是点这个键看映射表，
     * 所以它不能被布局优化掉，也不能点开是空的。
     */
    @Test
    fun `悬浮球里有按键入口`() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val keys = a.findViewById<android.widget.TextView>(R.id.c_keys)
        org.junit.Assert.assertNotNull(keys)
        org.junit.Assert.assertEquals("按键", keys.text.toString())
    }

    /**
     * 360 dp 的窄屏展开七个键也不能出界。
     *
     * 悬浮球是靠边停的，窄屏上按钮比球宽得多，最容易在左边缘被裁掉半截。
     */
    @Test
    @Config(qualifiers = "w360dp-h780dp-xxhdpi")
    fun `窄屏展开不溢出`() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        VmState.booting("窄屏")
        ShadowLooper.idleMainLooper()

        val root = a.window.decorView
        val density = a.resources.displayMetrics.density
        val w = (360 * density).toInt()
        val h = (780 * density).toInt()
        val pad = a.findViewById<dev.hakios.vm.ui.FloatingPad>(R.id.pad)
        pad.expand(animate = false)

        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)

        for (i in 1 until pad.childCount) {
            val k = pad.getChildAt(i)
            org.junit.Assert.assertTrue(
                "窄屏上按钮越界：left=${k.left} top=${k.top} right=${k.right} bottom=${k.bottom}",
                k.left >= 0 && k.top >= 0 && k.right <= w && k.bottom <= h,
            )
        }
    }

    /**
     * 启动页不能抢音量键 —— 只有进了 guest 画面才接管。
     * 这里断言「不拦截」，返回 false 表示事件继续交给系统调音量。
     */
    @Test
    fun `启动页不拦截音量键`() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val ev = android.view.KeyEvent(
            android.view.KeyEvent.ACTION_DOWN,
            android.view.KeyEvent.KEYCODE_VOLUME_UP,
        )
        org.junit.Assert.assertFalse(a.dispatchKeyEvent(ev))
    }
}
