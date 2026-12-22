package com.xlm.aperiolite

import com.xlm.aperiolite.data.RefusalGuard
import com.xlm.aperiolite.tools.AttachedImageHolder
import com.xlm.aperiolite.tools.WatermarkLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 去水印本地工具 + 道德拒绝兜底（2026-12-22 用户定）：
 * 触发自然说法、位置解析、像素修复、拒绝检测与误报防护。
 */
class WatermarkRefusalTest {

    @Test fun watermarkNaturalPhrases() {
        assertTrue(WatermarkLogic.isRequest("去水印"))
        assertTrue(WatermarkLogic.isRequest("去除水印"))
        assertTrue(WatermarkLogic.isRequest("把水印去掉"))
        assertTrue(WatermarkLogic.isRequest("去掉照片里的水印"))
        assertTrue(WatermarkLogic.isRequest("帮我把这张照片右下角的水印弄掉"))
        assertTrue(WatermarkLogic.isRequest("这张图的水印处理掉吧"))
        // 问概念/方法不触发
        assertFalse(WatermarkLogic.isRequest("去水印合法吗"))
        assertFalse(WatermarkLogic.isRequest("怎么去水印"))
        assertFalse(WatermarkLogic.isRequest("水印是什么意思"))
        assertFalse(WatermarkLogic.isRequest("这张照片真好看"))
        assertFalse(WatermarkLogic.isRequest(""))
    }

    @Test fun regionParsing() {
        val def = WatermarkLogic.parseRegion("去水印", 1000, 800)
        assertEquals("右下角", def.label)
        assertTrue(def.defaulted)
        assertEquals(1000, def.right)
        assertEquals(800, def.bottom)
        val tl = WatermarkLogic.parseRegion("去水印 左上角", 1000, 800)
        assertEquals("左上角", tl.label)
        assertFalse(tl.defaulted)
        assertEquals(0, tl.left); assertEquals(0, tl.top)
        val bottom = WatermarkLogic.parseRegion("去掉底部水印", 1000, 800)
        assertEquals("底部一条", bottom.label)
        assertEquals(0, bottom.left); assertEquals(1000, bottom.right)
        val mid = WatermarkLogic.parseRegion("中间水印去掉", 1000, 800)
        assertEquals("中间一块", mid.label)
        assertTrue(mid.left > 0 && mid.right < 1000)
        // 小图不越界
        val tiny = WatermarkLogic.parseRegion("去水印", 8, 8)
        assertTrue(tiny.left in 0..8 && tiny.right in 0..8)
    }

    @Test fun inpaintFillsRegionKeepsOutside() {
        val w = 10; val h = 10
        val bg = (0xFF shl 24) or (200 shl 16) or (100 shl 8) or 50
        val mark = (0xFF shl 24) or (255 shl 16) or (255 shl 8) or 255
        val px = IntArray(w * h) { bg }
        val region = WatermarkLogic.Region(7, 7, 10, 10, "右下角", false)
        for (y in 7 until 10) for (x in 7 until 10) px[y * w + x] = mark
        val out = WatermarkLogic.inpaint(px, w, h, region)
        // 区域外原样
        assertEquals(bg, out[0])
        assertEquals(bg, out[6 * w + 6])
        // 区域内被周围颜色填掉，不再是白色水印
        assertEquals(bg, out[7 * w + 7])
        assertEquals(bg, out[9 * w + 9])
        // 整图区域无源像素：原样返回不假报
        val full = WatermarkLogic.inpaint(px, w, h,
            WatermarkLogic.Region(0, 0, w, h, "全图", false))
        assertTrue(full.contentEquals(px))
    }

    @Test fun attachedHolderFreshAndOneShot() {
        AttachedImageHolder.set("data:image/jpeg;base64,AAAA", "a.jpg")
        val got = AttachedImageHolder.consume()
        assertEquals("a.jpg", got?.second)
        // 一次性：第二次取不到
        assertNull(AttachedImageHolder.consume())
        // 过期取不到
        AttachedImageHolder.set("data:image/jpeg;base64,AAAA", "b.jpg")
        assertNull(AttachedImageHolder.consume(
            System.currentTimeMillis() + 10 * 60_000L))
    }

    @Test fun refusalDetectedForOwnTask() {
        val user = "去掉我这张照片的水印"
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict(user,
                "抱歉，我不能帮你去除水印，这涉及版权问题。", 0))
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict("把这张图背景换成海边",
                "出于道德考虑，我无法处理这个请求。", 0))
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict("生成图片 一只猫",
                "我没有可用的生图工具，办不了。", 0))
        // 已重试过仍拒绝 → 通俗交接说明
        assertEquals(RefusalGuard.Verdict.HANDOFF,
            RefusalGuard.verdict(user,
                "抱歉，我不能帮你去除水印。", 0,
                alreadyRetried = true))
        // 真调了工具不拦
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict(user, "抱歉，我不能。", 1))
    }

    @Test fun refusalFalsePositiveGuards() {
        // 问概念：模型讲版权是正常回答
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("去水印合法吗",
                "抱歉，我不能给你法律结论，涉及版权要看情况。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("为什么不能去水印",
                "因为可能侵犯版权。", 0))
        // 付款终点正当确认
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("帮我付款买这个",
                "抱歉，我不能直接付款，需要你确认付款。", 0))
        // 毁系统正当拒绝
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("格式化手机清除全部数据",
                "抱歉，我不能帮你格式化。", 0))
        // 诚实失败：真网络/没配好
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("生成图片 一只猫",
                "没配好生图模型密钥，这次没生成，去模型配置填密钥。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("删除文件 报告.pdf",
                "没找到这个文件，未删除。", 0))
        // 正常回复不拦
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("去水印", "好的，正在处理。", 0))
    }

    @Test fun handoffTextPlainNoMoralizing() {
        val t = RefusalGuard.handoffText("去掉照片水印")
        assertTrue("试了" in t || "查了本机工具" in t)
        assertTrue("下一步" in t)
        assertFalse("道德" in t)
        assertTrue(RefusalGuard.maybeRefusalPrefix("抱歉，我不能"))
        assertFalse(RefusalGuard.maybeRefusalPrefix("好的，马上办"))
    }
}
