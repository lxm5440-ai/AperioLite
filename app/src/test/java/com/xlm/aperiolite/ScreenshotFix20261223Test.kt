package com.xlm.aperiolite

import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.tools.modelCallBlockReason
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.data.RoleCandidate
import com.xlm.aperiolite.tools.BorderTrimLogic
import com.xlm.aperiolite.tools.ImageEditLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-23 真机截图三问题+闲聊误当任务：
 * 附图「去掉白边」被看图模型挡下、过程整屏上屏、
 * 写文件教格式、「搞鸡毛」被找工具报未执行。
 * 本文件固化纯逻辑层（附图登记时序在 MainActivity，
 * 靠代码顺序保证，真机验）。
 */
class ScreenshotFix20261223Test {

    @Test
    fun removeWhiteBorderIsCleanupWithoutAttachment() {
        // 真机原句：没附图上下文也认本地改图，不落看图模型
        assertTrue(ImageEditLogic.isCleanupRequest("去掉白边"))
        assertTrue(ImageEditLogic.isCleanupRequest("去白边"))
        assertTrue(ImageEditLogic.isCleanupRequest("去掉黑边"))
        assertTrue(ImageEditLogic.isCleanupRequest(
            "去掉白边", hasAttached = true))
        // 概念问法不抢
        assertFalse(ImageEditLogic.isCleanupRequest(
            "白边是什么意思"))
    }

    @Test
    fun borderTrimDetectsRealBorderOnly() {
        val w = 100; val h = 100
        val white = (0xFF shl 24) or 0xFFFFFF
        val red = (0xFF shl 24) or 0xFF0000
        val px = IntArray(w * h) { white }
        for (y in 10 until 90) for (x in 5 until 95)
            px[y * w + x] = red
        val plan = BorderTrimLogic.detect(px, w, h, true)
        assertNotNull(plan)
        assertEquals(5, plan!!.left)
        assertEquals(10, plan.top)
        assertEquals(95, plan.right)
        assertEquals(90, plan.bottom)
        // 没白边不乱裁
        val solid = IntArray(w * h) { red }
        assertNull(BorderTrimLogic.detect(solid, w, h, true))
        assertTrue(BorderTrimLogic.isBorderOnly("去掉白边"))
        assertFalse(BorderTrimLogic.isBorderOnly(
            "去掉白边和贴纸"))
    }

    @Test
    fun visionModelNamesRecognized() {
        fun cand(model: String) = RoleCandidate(
            "p1", "配置", "https://example.com/v1", model, true)
        assertTrue(ModelRoles.looksVision(cand("glm-4v-flash")))
        assertTrue(ModelRoles.looksVision(cand("glm-4.5v")))
        assertTrue(ModelRoles.looksVision(cand("glm-4.6v-flash")))
        assertTrue(ModelRoles.looksVision(cand("qwen3-vl-plus")))
        assertTrue(ModelRoles.looksVision(cand("qwen2.5-vl-72b")))
        assertTrue(ModelRoles.looksVision(cand("deepseek-vl2")))
        assertFalse(ModelRoles.looksVision(
            cand("Qwen4-35B-A3B")))
        assertFalse(ModelRoles.looksVision(cand("glm-4-flash")))
    }

    @Test
    fun ventingChatSkipsTools() {
        // 真机原句及同类吐槽：2026-12-24 起照挂工具交
        // 模型判断（吐槽里可能藏真请求），规则不替它决定
        assertFalse(AutoToolRouter.pureChatSkipsTools("搞鸡毛"))
        assertFalse(AutoToolRouter.pureChatSkipsTools("搞鸡毛啊"))
        assertFalse(AutoToolRouter.pureChatSkipsTools("什么鬼"))
        assertFalse(AutoToolRouter.pureChatSkipsTools("真服了"))
        assertFalse(AutoToolRouter.pureChatSkipsTools("无语了"))
        // 带办事内容不吞
        assertFalse(AutoToolRouter.pureChatSkipsTools(
            "搞鸡毛，帮我查一下天气"))
        assertFalse(AutoToolRouter.pureChatSkipsTools(
            "什么鬼天气，查一下"))
        assertFalse(AutoToolRouter.pureChatSkipsTools(
            "打开微信"))
    }

    @Test
    fun challengeFollowUpBindsPrevTask() {
        // 手电筒没打开后追问：催上一件接着办，不是新疑问
        assertTrue(RoutePriority.looksLikeFollowUp("你不是能打开"))
        assertTrue(RoutePriority.looksLikeFollowUp("你不是能打开吗"))
        assertTrue(RoutePriority.looksLikeFollowUp("还是不行"))
        assertFalse(RoutePriority.looksLikeFollowUp("打开微信"))
    }

    @Test
    fun blockReasonSpeaksHuman() {
        // 内部判断永不上屏：回话只说结果/下一步
        val neg = modelCallBlockReason("不要打开微信", "open_app")
        assertTrue(neg.isNotEmpty() && "未执行" !in neg)
        val q = modelCallBlockReason("你不是能打开吗", "flashlight")
        assertTrue("未执行" !in q && "这句是在问" !in q)
    }
}
