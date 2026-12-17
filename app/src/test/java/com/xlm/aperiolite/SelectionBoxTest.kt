package com.xlm.aperiolite

import com.xlm.aperiolite.ui.BoxF
import com.xlm.aperiolite.ui.SelectionBoxLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 圈选自动方框纯逻辑：吸附、拖角、移位、选择文本胶囊定位。 */
class SelectionBoxTest {

    @Test fun snapPadsBoundsAndClampsToScreen() {
        val box = SelectionBoxLogic.snap(
            BoxF(100f, 200f, 500f, 320f), pad = 8f,
            minW = 240f, minH = 96f, viewW = 1080f, viewH = 2400f)
        assertEquals(BoxF(92f, 192f, 508f, 328f), box)
        // 贴边圈选不溢出屏幕
        val edge = SelectionBoxLogic.snap(
            BoxF(0f, 0f, 300f, 200f), pad = 8f,
            minW = 240f, minH = 96f, viewW = 1080f, viewH = 2400f)
        assertEquals(0f, edge.left, 0.01f)
        assertEquals(0f, edge.top, 0.01f)
        assertTrue(edge.right <= 1080f && edge.bottom <= 2400f)
    }

    @Test fun tapExpandsToMinBoxAroundCenter() {
        val box = SelectionBoxLogic.snap(
            BoxF(540f, 1200f, 545f, 1205f), pad = 8f,
            minW = 240f, minH = 96f, viewW = 1080f, viewH = 2400f)
        assertEquals(240f, box.width, 0.01f)
        assertEquals(96f, box.height, 0.01f)
        assertEquals(542.5f, (box.left + box.right) / 2, 0.01f)
    }

    @Test fun cornerAtFindsNearestHandleOnly() {
        val box = BoxF(100f, 200f, 500f, 600f)
        assertEquals(0, SelectionBoxLogic.cornerAt(box, 110f, 190f, 36f))
        assertEquals(1, SelectionBoxLogic.cornerAt(box, 495f, 205f, 36f))
        assertEquals(2, SelectionBoxLogic.cornerAt(box, 95f, 610f, 36f))
        assertEquals(3, SelectionBoxLogic.cornerAt(box, 510f, 595f, 36f))
        // 框中间不是把手
        assertEquals(-1, SelectionBoxLogic.cornerAt(box, 300f, 400f, 36f))
    }

    @Test fun resizeDragsCornerAndKeepsMinSize() {
        val box = BoxF(100f, 200f, 500f, 600f)
        val bigger = SelectionBoxLogic.resize(
            box, corner = 3, x = 700f, y = 800f,
            minW = 72f, minH = 40f, viewW = 1080f, viewH = 2400f)
        assertEquals(BoxF(100f, 200f, 700f, 800f), bigger)
        // 拖过对边不翻转，最小尺寸守住
        val tiny = SelectionBoxLogic.resize(
            box, corner = 0, x = 900f, y = 900f,
            minW = 72f, minH = 40f, viewW = 1080f, viewH = 2400f)
        assertEquals(72f, tiny.width, 0.01f)
        assertEquals(40f, tiny.height, 0.01f)
        assertEquals(500f, tiny.right, 0.01f)
        assertEquals(600f, tiny.bottom, 0.01f)
    }

    @Test fun moveKeepsSizeAndClamps() {
        val box = BoxF(100f, 200f, 500f, 600f)
        val moved = SelectionBoxLogic.move(
            box, dx = -300f, dy = 5000f, viewW = 1080f, viewH = 2400f)
        assertEquals(400f, moved.width, 0.01f)
        assertEquals(400f, moved.height, 0.01f)
        assertEquals(0f, moved.left, 0.01f)
        assertEquals(2400f, moved.bottom, 0.01f)
    }

    @Test fun pillAboveBoxOrBelowWhenNearTop() {
        val box = BoxF(300f, 800f, 700f, 1000f)
        val pill = SelectionBoxLogic.pillRect(
            box, pillW = 180f, pillH = 36f, gap = 10f,
            viewW = 1080f, viewH = 2400f)
        assertEquals(754f, pill.top, 0.01f)
        assertEquals(500f, (pill.left + pill.right) / 2, 0.01f)
        val topBox = BoxF(300f, 20f, 700f, 220f)
        val below = SelectionBoxLogic.pillRect(
            topBox, pillW = 180f, pillH = 36f, gap = 10f,
            viewW = 1080f, viewH = 2400f)
        assertEquals(230f, below.top, 0.01f)
        // 框贴左边缘胶囊不溢出
        val leftBox = BoxF(0f, 800f, 200f, 1000f)
        val clamped = SelectionBoxLogic.pillRect(
            leftBox, pillW = 180f, pillH = 36f, gap = 10f,
            viewW = 1080f, viewH = 2400f)
        assertTrue(clamped.left >= 0f)
    }

    // ---- 按圈自适应：小圈小框、长条长条、尾巴不撑框 ----

    private fun adaptive(points: List<Pair<Float, Float>>) =
        SelectionBoxLogic.adaptive(points, pad = 6f, minW = 52f,
            minH = 40f, tapW = 180f, tapH = 72f,
            viewW = 1080f, viewH = 2400f)

    private fun loop(cx: Float, cy: Float, rx: Float, ry: Float,
                     n: Int = 80): List<Pair<Float, Float>> =
        (0 until n).map {
            val a = it * 2 * Math.PI / n
            (cx + rx * kotlin.math.cos(a)).toFloat() to
                (cy + ry * kotlin.math.sin(a)).toFloat()
        }

    @Test fun smallCircleStaysSmall() {
        // 圈一个词约 90×44 的圈：框跟着圈，不撑到旧版 240×96
        val box = adaptive(loop(540f, 1200f, 45f, 22f))
        assertTrue("宽=${box.width}", box.width in 80f..115f)
        assertTrue("高=${box.height}", box.height in 40f..65f)
    }

    @Test fun longThinAndTallNarrowKeepAspect() {
        val wide = adaptive(loop(540f, 1200f, 300f, 30f))
        assertTrue(wide.width > 560f && wide.height < 90f)
        val tall = adaptive(loop(540f, 1200f, 40f, 260f))
        assertTrue(tall.height > 480f && tall.width < 110f)
    }

    @Test fun entryTailDoesNotStretchBox() {
        // 起笔从远处拖进来一小截尾巴，框不被尾巴撑大
        val pts = listOf(60f to 1200f, 180f to 1200f) +
            loop(540f, 1200f, 120f, 50f)
        val box = adaptive(pts)
        assertTrue("左=${box.left}", box.left > 380f)
        assertTrue(box.width < 300f)
    }

    @Test fun underlineExpandsOnlyHeight() {
        // 下划线：宽照线长，高只扩到一行字
        val pts = (0..40).map { (200f + it * 12f) to 1200f }
        val box = adaptive(pts)
        assertTrue(box.width > 460f)
        assertEquals(40f, box.height, 0.01f)
    }

    @Test fun tapExpandsAroundPoint() {
        val box = adaptive(listOf(540f to 1200f, 543f to 1202f))
        assertEquals(180f, box.width, 0.01f)
        assertEquals(72f, box.height, 0.01f)
        assertEquals(541.5f, (box.left + box.right) / 2, 1f)
    }
}
