package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.tools.AttachedVideoHolder
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.VideoWatermarkLogic
import com.xlm.aperiolite.tools.WatermarkLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地视频去水印纯逻辑（2026-12-22 方案批）：触发自然说法、
 * 疑问/否定不误触发、与图片去水印不互抢、位置/旋转映射、
 * 快速填充、限幅边界、附视频暂存。真机管线靠装上验。
 */
class VideoWatermarkTest {

    @Test fun videoNaturalPhrases() {
        assertTrue(VideoWatermarkLogic.isRequest("视频去水印"))
        assertTrue(VideoWatermarkLogic.isRequest("去掉视频水印"))
        assertTrue(VideoWatermarkLogic.isRequest("把视频里的水印去掉"))
        assertTrue(VideoWatermarkLogic.isRequest("去掉视频右下角的水印"))
        assertTrue(VideoWatermarkLogic.isRequest("帮我把这个视频的水印弄掉"))
        assertTrue(VideoWatermarkLogic.isRequest("这条视频去水印 左上角"))
        assertTrue(VideoWatermarkLogic.isRequest("视频里的水印处理掉吧"))
        assertTrue(VideoWatermarkLogic.isRequest(
            "去掉海边.mp4右下角的水印"))
        // 请求式疑问是下令不是提问
        assertTrue(VideoWatermarkLogic.isRequest(
            "能不能帮我把视频水印去掉"))
        assertTrue(VideoWatermarkLogic.isRequest(
            "可以把视频右下角的水印去掉吗"))
        // 附视频语境：光说去水印也认
        assertTrue(VideoWatermarkLogic.isRequest("去水印", true))
        assertTrue(VideoWatermarkLogic.isRequest(
            "去掉右下角的水印", true))
    }

    @Test fun videoQuestionNegationNoTrigger() {
        assertFalse(VideoWatermarkLogic.isRequest("视频去水印合法吗"))
        assertFalse(VideoWatermarkLogic.isRequest("怎么去视频水印"))
        assertFalse(VideoWatermarkLogic.isRequest("如何去掉视频水印"))
        assertFalse(VideoWatermarkLogic.isRequest("视频水印是什么意思"))
        assertFalse(VideoWatermarkLogic.isRequest("视频去水印可以吗"))
        assertFalse(VideoWatermarkLogic.isRequest(
            "帮我看看视频去水印合法吗"))
        assertFalse(VideoWatermarkLogic.isRequest(
            "帮我查一下怎么去掉视频水印"))
        assertFalse(VideoWatermarkLogic.isRequest("不要去掉视频水印"))
        assertFalse(VideoWatermarkLogic.isRequest("别去视频水印"))
        assertFalse(VideoWatermarkLogic.isRequest("不用视频去水印了"))
        // 例外词不算否定
        assertTrue(VideoWatermarkLogic.isRequest(
            "不要紧，把视频水印去掉"))
        assertFalse(VideoWatermarkLogic.isRequest("这个视频真好看"))
        assertFalse(VideoWatermarkLogic.isRequest(""))
    }

    @Test fun imageAndVideoDoNotStealEachOther() {
        // 明说视频：视频工具认，图片工具不抢
        for (s in listOf("视频去水印", "去掉视频右下角的水印",
                "把视频里的水印去掉")) {
            assertTrue(s, VideoWatermarkLogic.isRequest(s))
            assertFalse(s, WatermarkLogic.isImageRequest(s))
        }
        // 无「视频」附图语境：图片工具认，视频工具不抢
        for (s in listOf("去水印", "去掉照片里的水印",
                "把这张图右下角的水印去掉")) {
            assertTrue(s, WatermarkLogic.isImageRequest(s))
            assertFalse(s, VideoWatermarkLogic.isRequest(s))
        }
        // 只附了视频光说去水印：归视频，图片不抢
        assertTrue(VideoWatermarkLogic.isRequest("去水印", true))
        assertFalse(WatermarkLogic.isImageRequest("去水印", true))
        // 明说照片且附了视频：仍归图片
        assertFalse(VideoWatermarkLogic.isRequest(
            "去掉照片里的水印", true))
        assertTrue(WatermarkLogic.isImageRequest(
            "去掉照片里的水印", true))
    }

    @Test fun regionAndRotationMapping() {
        // 没说位置默认右下角并标记 defaulted
        val def = WatermarkLogic.parseRegion("视频去水印", 1080, 1920)
        assertEquals("右下角", def.label)
        assertTrue(def.defaulted)
        assertEquals(1080, def.right)
        assertEquals(1920, def.bottom)
        val tl = WatermarkLogic.parseRegion(
            "视频去水印 左上角", 1920, 1080)
        assertEquals("左上角", tl.label)
        assertFalse(tl.defaulted)
        // 竖屏：编码 1920x1080 + 旋转90 = 显示 1080x1920
        assertEquals(1080 to 1920,
            VideoWatermarkLogic.displaySize(1920, 1080, 90))
        assertEquals(1920 to 1080,
            VideoWatermarkLogic.displaySize(1920, 1080, 0))
        // 显示右下角映射回编码坐标是右上区域
        val coded = VideoWatermarkLogic.mapRegionToCoded(
            def, 1920, 1080, 90)
        assertEquals(def.top, coded.left)
        assertEquals(0, coded.top)
        assertEquals(1920, coded.right)
        assertEquals(1080 - def.left, coded.bottom)
        // 180 度：显示左上角 -> 编码右下角
        val r180 = VideoWatermarkLogic.mapRegionToCoded(
            WatermarkLogic.Region(0, 0, 100, 50, "左上角", false),
            1000, 800, 180)
        assertEquals(900, r180.left); assertEquals(750, r180.top)
        assertEquals(1000, r180.right); assertEquals(800, r180.bottom)
        // 270 度：显示右下角 -> 编码左下区域
        // （编码 1000x800，显示 800x1000）
        val r270 = VideoWatermarkLogic.mapRegionToCoded(
            WatermarkLogic.Region(600, 800, 800, 1000,
                "右下角", false), 1000, 800, 270)
        assertEquals(0, r270.left); assertEquals(600, r270.top)
        assertEquals(200, r270.right); assertEquals(800, r270.bottom)
        // 0 度原样；负旋转归一
        val same = VideoWatermarkLogic.mapRegionToCoded(
            def, 1080, 1920, 0)
        assertEquals(def.left, same.left)
        assertEquals(270, VideoWatermarkLogic.normalizeRotation(-90))
    }

    @Test fun fastFillPlaneRegionAndOutside() {
        val w = 10; val h = 10
        val bg = 80.toByte(); val mark = 255.toByte()
        val plane = ByteArray(w * h) { bg }
        val region = WatermarkLogic.Region(7, 7, 10, 10,
            "右下角", false)
        for (y in 7 until 10) for (x in 7 until 10)
            plane[y * w + x] = mark
        assertTrue(VideoWatermarkLogic.fastFillPlane(
            plane, w, h, w, region))
        // 区域外原样，区域内被周围颜色填掉
        assertEquals(bg, plane[0])
        assertEquals(bg, plane[6 * w + 6])
        assertEquals(bg, plane[7 * w + 7])
        assertEquals(bg, plane[9 * w + 9])
        // 横向渐变插值：左 0 右 100，中间约 50
        val line = byteArrayOf(0, 9, 9, 9, 100)
        assertTrue(VideoWatermarkLogic.fastFillPlane(line, 5, 1, 5,
            WatermarkLogic.Region(1, 0, 4, 1, "中间", false)))
        assertEquals(25, line[1].toInt() and 0xFF)
        assertEquals(50, line[2].toInt() and 0xFF)
        assertEquals(75, line[3].toInt() and 0xFF)
        assertEquals(0, line[0].toInt() and 0xFF)
        assertEquals(100, line[4].toInt() and 0xFF)
        // 带 stride（行宽大于画面宽）不写到行尾填充区
        val stride = 12
        val padded = ByteArray(stride * 4) { 60 }
        for (y in 2 until 4) for (x in 6 until 10)
            padded[y * stride + x] = mark
        assertTrue(VideoWatermarkLogic.fastFillPlane(
            padded, 10, 4, stride,
            WatermarkLogic.Region(6, 2, 10, 4, "右下角", false)))
        assertEquals(60.toByte(), padded[3 * stride + 9])
        assertEquals(60.toByte(), padded[3 * stride + 10])
        assertEquals(60.toByte(), padded[3 * stride + 11])
        // 区域盖满整平面无源像素：返回 false 不假报
        val full = ByteArray(9) { mark }
        assertFalse(VideoWatermarkLogic.fastFillPlane(full, 3, 3, 3,
            WatermarkLogic.Region(0, 0, 3, 3, "全图", false)))
        assertTrue(full.all { it == mark })
    }

    @Test fun limitBoundaries() {
        // 恰好 1080p / 恰好 3 分钟过；竖屏 1080x1920 过
        assertNull(VideoWatermarkLogic.limitReason(
            1920, 1080, 180_000))
        assertNull(VideoWatermarkLogic.limitReason(
            1080, 1920, 60_000))
        assertNull(VideoWatermarkLogic.limitReason(1280, 720, 0))
        // 超一点就明说超限+出路
        val long = VideoWatermarkLogic.limitReason(
            1920, 1080, 180_001)!!
        assertTrue("超过 3 分钟" in long)
        assertTrue("裁到 3 分钟内" in long)
        val big = VideoWatermarkLogic.limitReason(
            2560, 1440, 60_000)!!
        assertTrue("超过 1080p" in big)
        // 长边超（超宽屏）/短边超都算超
        assertTrue(VideoWatermarkLogic.limitReason(
            2560, 1080, 60_000) != null)
        assertTrue(VideoWatermarkLogic.limitReason(
            1920, 1200, 60_000) != null)
        // 尺寸读不到明说不硬跑
        assertTrue(VideoWatermarkLogic.limitReason(0, 0, 1000) != null)
    }

    @Test fun hdrDetection() {
        assertTrue(VideoWatermarkLogic.isHdr(6, -1, "video/hevc"))
        assertTrue(VideoWatermarkLogic.isHdr(7, -1, "video/hevc"))
        assertTrue(VideoWatermarkLogic.isHdr(-1, 2, "video/hevc"))
        assertTrue(VideoWatermarkLogic.isHdr(
            -1, -1, "video/dolby-vision"))
        assertFalse(VideoWatermarkLogic.isHdr(3, 8, "video/avc"))
        assertFalse(VideoWatermarkLogic.isHdr(-1, -1, "video/avc"))
        // 码率：源码率沿用封顶，没有按画面估
        assertEquals(5_000_000, VideoWatermarkLogic.bitrateFor(
            1920, 1080, 30, 5_000_000))
        assertTrue(VideoWatermarkLogic.bitrateFor(
            1920, 1080, 30, 0) in 1_000_000..12_000_000)
    }

    @Test fun attachedVideoHolderOneShotAndExpiry() {
        AttachedVideoHolder.set("content://media/video/1", "a.mp4")
        assertTrue(AttachedVideoHolder.hasFresh())
        val got = AttachedVideoHolder.consume()
        assertEquals("a.mp4", got?.second)
        assertNull(AttachedVideoHolder.consume())
        AttachedVideoHolder.set("content://media/video/2", "b.mp4")
        assertNull(AttachedVideoHolder.consume(
            System.currentTimeMillis() + 10 * 60_000L))
        AttachedVideoHolder.set("content://media/video/3", "c.mp4")
        AttachedVideoHolder.clear()
        assertFalse(AttachedVideoHolder.hasFresh())
        // 文件名/引号关键词
        assertEquals("海边.mp4",
            VideoWatermarkLogic.fileKeyword("去掉海边.mp4的水印"))
        assertEquals("海边.jpg",
            WatermarkLogic.fileKeyword("去掉海边.jpg的水印"))
        assertEquals("海边",
            VideoWatermarkLogic.quotedKeyword(
                "把「海边」那个视频水印去掉"))
    }

    /** 句首登记顺序：明说视频走视频工具，图片说法走图片工具，
     *  疑问/否定不直达（用与真工具同判定的替身验路由层）。 */
    @Test fun directRouterHeadOrder() {
        fun fake(nameEn: String, matchFn: (String) -> Boolean) =
            object : Tool {
                override val name = nameEn
                override val nameEn = nameEn
                override val description = nameEn
                override val paramsSchema = "{}"
                override val risk = Risk.CONFIRM
                override fun match(text: String) = matchFn(text) &&
                    !DirectRouter.isNegated(text) &&
                    !DirectRouter.isQuestionForm(text)
                override fun describe(text: String) = nameEn
                override fun run(ctx: Context, text: String) =
                    ToolResult(true, nameEn)
            }
        val tools = listOf(
            fake("remove_watermark") {
                WatermarkLogic.isImageRequest(it) },
            fake("remove_video_watermark") {
                VideoWatermarkLogic.isRequest(it) })
        assertEquals("remove_video_watermark",
            DirectRouter.route("视频去水印", tools)?.nameEn)
        assertEquals("remove_video_watermark",
            DirectRouter.route("去掉视频右下角的水印", tools)?.nameEn)
        assertEquals("remove_video_watermark",
            DirectRouter.route("把视频里的水印去掉", tools)?.nameEn)
        assertEquals("remove_watermark",
            DirectRouter.route("去水印", tools)?.nameEn)
        assertEquals("remove_watermark",
            DirectRouter.route("去掉照片里的水印", tools)?.nameEn)
        assertNull(DirectRouter.route("视频去水印合法吗", tools))
        assertNull(DirectRouter.route("怎么去视频水印", tools))
        assertNull(DirectRouter.route("不要去掉视频水印", tools))
    }
}
