package com.xlm.aperiolite

import com.xlm.aperiolite.ui.boxBlurPixels
import com.xlm.aperiolite.ui.wallpaperBlurPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 性能攒批 B：壁纸预渲染模糊的纯逻辑。
 * 降采样计划只许更快不许算错尺寸；盒式模糊滑动窗口
 * 与笨办法逐像素求和对答案，边缘复制口径一致。
 */
class PerfBatchBTest {

    @Test
    fun blurPlanNullWhenNoBlurOrBadSize() {
        assertNull(wallpaperBlurPlan(832, 1600, 0f, 2.75f))
        assertNull(wallpaperBlurPlan(832, 1600, 0.1f, 2.75f))
        assertNull(wallpaperBlurPlan(0, 1600, 12f, 2.75f))
        assertNull(wallpaperBlurPlan(832, -1, 12f, 2.75f))
        assertNull(wallpaperBlurPlan(832, 1600, 12f, 0f))
    }

    @Test
    fun blurPlanDownsamplesMoreForStrongerBlur() {
        // 典型壁纸 832x1600、密度 2.75（S20 Ultra 一档）
        val weak = wallpaperBlurPlan(832, 1600, 1f, 2.75f)!!
        // 弱模糊也至少降采样 1.5 倍，免得全分辨率后台算几百毫秒
        assertEquals(555, weak.targetWidth)
        assertEquals(1067, weak.targetHeight)
        assertTrue(weak.radiusPx >= 1)
        val mid = wallpaperBlurPlan(832, 1600, 8f, 2.75f)!!
        assertTrue(mid.targetWidth in 200..260)
        assertTrue(mid.targetHeight in 400..480)
        val strong = wallpaperBlurPlan(832, 1600, 24f, 2.75f)!!
        assertTrue(strong.targetWidth in 60..90)
        assertTrue(strong.targetHeight in 120..170)
        // 越模糊目标越小、半径始终是小图上的个位数
        assertTrue(strong.targetWidth < mid.targetWidth)
        assertTrue(mid.targetWidth < weak.targetWidth)
        for (plan in listOf(weak, mid, strong))
            assertTrue(plan.radiusPx in 1..8)
        // 宽高比大致保持（取整误差内）
        val ratio = mid.targetWidth.toFloat() / mid.targetHeight
        assertTrue(kotlin.math.abs(ratio - 832f / 1600f) < 0.01f)
    }

    @Test
    fun blurPlanCapsPixelCountForHugeImage() {
        // 怪尺寸大图弱模糊也不能把后台算爆：总量封顶约 200 万
        val plan = wallpaperBlurPlan(6000, 6000, 1f, 2f)!!
        assertTrue(plan.targetWidth.toLong() *
            plan.targetHeight <= 2_100_000L)
        assertTrue(plan.targetWidth >= 1 && plan.targetHeight >= 1)
    }

    /** 笨办法参考：逐像素窗口求和的可分离盒式模糊，同口径。 */
    private fun naiveBoxBlur(pixels: IntArray, width: Int,
        height: Int, radius: Int, passes: Int): IntArray {
        var src = pixels.copyOf()
        val window = 2 * radius + 1
        val half = window / 2
        fun avg(values: List<Int>): Int =
            (values.sum() + half) / window
        repeat(passes) {
            val horiz = IntArray(src.size)
            for (y in 0 until height) for (x in 0 until width) {
                val idx = (-radius..radius).map {
                    y * width + (x + it).coerceIn(0, width - 1) }
                horiz[y * width + x] =
                    (avg(idx.map { src[it] ushr 24 }) shl 24) or
                    (avg(idx.map { (src[it] shr 16) and 0xFF }) shl 16) or
                    (avg(idx.map { (src[it] shr 8) and 0xFF }) shl 8) or
                    avg(idx.map { src[it] and 0xFF })
            }
            val vert = IntArray(src.size)
            for (y in 0 until height) for (x in 0 until width) {
                val idx = (-radius..radius).map {
                    (y + it).coerceIn(0, height - 1) * width + x }
                vert[y * width + x] =
                    (avg(idx.map { horiz[it] ushr 24 }) shl 24) or
                    (avg(idx.map { (horiz[it] shr 16) and 0xFF }) shl 16) or
                    (avg(idx.map { (horiz[it] shr 8) and 0xFF }) shl 8) or
                    avg(idx.map { horiz[it] and 0xFF })
            }
            src = vert
        }
        return src
    }

    @Test
    fun boxBlurMatchesNaiveAndKeepsInputUntouched() {
        // 确定性伪随机图，含透明度变化
        var seed = 20261224L
        fun next(): Int {
            seed = seed * 6364136223846793005L +
                1442695040888963407L
            return (seed ushr 33).toInt()
        }
        val width = 17; val height = 11
        val pixels = IntArray(width * height) { next() }
        val original = pixels.copyOf()
        for (radius in listOf(1, 2, 3, 5)) {
            val fast = boxBlurPixels(pixels, width, height, radius)
            val slow = naiveBoxBlur(pixels, width, height, radius, 3)
            assertTrue("radius=$radius",
                fast.contentEquals(slow))
        }
        assertTrue(pixels.contentEquals(original))
    }

    @Test
    fun boxBlurUniformAndDegenerateCases() {
        val uniform = IntArray(8 * 6) { 0xFF336699.toInt() }
        assertTrue(boxBlurPixels(uniform, 8, 6, 3)
            .all { it == 0xFF336699.toInt() })
        // 半径 0/坏尺寸：返回副本不崩、内容不变
        val copy = boxBlurPixels(uniform, 8, 6, 0)
        assertNotSame(uniform, copy)
        assertTrue(copy.contentEquals(uniform))
        assertTrue(boxBlurPixels(uniform, 0, 6, 3)
            .contentEquals(uniform))
        // 单像素图模糊后还是它自己（边缘复制）
        val one = intArrayOf(0xFF112233.toInt())
        assertEquals(one[0], boxBlurPixels(one, 1, 1, 4)[0])
    }

    @Test
    fun boxBlurSpreadsImpulseWithoutLosingEnergy() {
        val width = 15; val height = 15
        val pixels = IntArray(width * height) { 0xFF000000.toInt() }
        pixels[7 * width + 7] = 0xFFFFFFFF.toInt()
        val out = boxBlurPixels(pixels, width, height, 2)
        // 中心变暗、邻居变亮、远角仍黑（边缘不透光）
        val center = out[7 * width + 7] and 0xFF
        val neighbor = out[7 * width + 9] and 0xFF
        assertTrue(center in 1..254)
        assertTrue(neighbor > 0)
        assertEquals(0, out[0] and 0xFF)
        // 总亮度大致守恒（取整误差内）
        val sumIn = pixels.sumOf { it and 0xFF }
        val sumOut = out.sumOf { it and 0xFF }
        assertTrue(kotlin.math.abs(sumOut - sumIn) <= width * height / 4)
    }
}
