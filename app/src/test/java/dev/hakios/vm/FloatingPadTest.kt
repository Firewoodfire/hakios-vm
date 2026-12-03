package dev.hakios.vm

import android.view.MotionEvent
import android.view.View
import dev.hakios.vm.ui.FloatingPad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 悬浮球的布局与触摸行为。
 *
 * 两件事必须钉死：
 *  1. 展开后每个按钮都完整落在屏幕里（球被拖到角落时最容易漏出去）；
 *  2. 球以外的区域**不能**吃掉触摸 —— 一旦吃掉，整个 iOS 画面就点不动了，
 *     而症状看起来像「触控又坏了」，很难联想到是这层容器。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class FloatingPadTest {

    private lateinit var activity: MainActivity
    private lateinit var pad: FloatingPad
    private val w = 1080
    private val h = 2340

    @Before
    fun setUp() {
        VmState.reset()
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.screen).visibility = View.VISIBLE
        pad = activity.findViewById(R.id.pad)
    }

    private fun layout() {
        val root = activity.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
    }

    private fun keys() = (1 until pad.childCount).map { pad.getChildAt(it) }

    @Test
    fun `默认收起，只看得见球`() {
        layout()
        keys().forEach { assertEquals(View.INVISIBLE, it.visibility) }
        assertEquals(View.VISIBLE, pad.getChildAt(0).visibility)
    }

    @Test
    fun `展开后七个键都在屏幕内`() {
        layout()
        pad.expand(animate = false)
        layout()

        assertEquals(7, keys().size)
        keys().forEach { k ->
            assertEquals(View.VISIBLE, k.visibility)
            assertTrue("${k.id} 左边越界：${k.left}", k.left >= 0)
            assertTrue("${k.id} 上方越界：${k.top}", k.top >= 0)
            assertTrue("${k.id} 右边越界：${k.right} > $w", k.right <= w)
            assertTrue("${k.id} 下方越界：${k.bottom} > $h", k.bottom <= h)
        }
    }

    @Test
    fun `七个键竖着排成一列`() {
        layout()
        pad.expand(animate = false)
        layout()

        val lefts = keys().map { it.left }.distinct()
        assertEquals("按钮左边界应当一致：$lefts", 1, lefts.size)

        // 列表第一个离球最近，后面的依次往上排；相邻不能重叠
        keys().zipWithNext().forEach { (lower, upper) ->
            assertTrue("按钮重叠：${lower.top} vs ${upper.bottom}", upper.bottom <= lower.top)
        }
    }

    @Test
    fun `球在顶部附近时改成向下展开`() {
        pad.anchorX = 0f
        pad.anchorY = 0f
        layout()
        pad.expand(animate = false)
        layout()

        val ball = pad.getChildAt(0)
        val first = keys().first()
        assertTrue("球在顶部时按钮应该长在下面：ball=${ball.bottom} key=${first.top}", first.top >= ball.bottom)
        keys().forEach { assertTrue(it.bottom <= h) }
    }

    @Test
    fun `球在底部时向上展开`() {
        pad.anchorX = 1f
        pad.anchorY = 1f
        layout()
        pad.expand(animate = false)
        layout()

        val ball = pad.getChildAt(0)
        val first = keys().first()
        assertTrue("球在底部时按钮应该长在上面：ball=${ball.top} key=${first.bottom}", first.bottom <= ball.top)
        keys().forEach { assertTrue(it.top >= 0) }
    }

    @Test
    fun `再点一次收起`() {
        layout()
        pad.expand(animate = false)
        layout()
        pad.collapse(animate = false)
        layout()

        keys().forEach { assertEquals(View.INVISIBLE, it.visibility) }
        assertFalse(pad.isExpanded)
    }

    @Test
    fun `球以外的空白不吃触摸`() {
        layout()
        // 屏幕正中央，离默认位置（右下角）很远
        val ev = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, w / 2f, h / 3f, 0)
        try {
            assertFalse("空白区域被悬浮球容器吃掉了，画面会点不动", pad.dispatchTouchEvent(ev))
        } finally {
            ev.recycle()
        }
    }

    @Test
    fun `球默认停在右半边`() {
        layout()
        val ball = pad.getChildAt(0)
        assertTrue("球应该默认靠右：left=${ball.left}", ball.left > w / 2)
        assertTrue("球应该默认靠下：top=${ball.top}", ball.top > h / 3)
    }
}
