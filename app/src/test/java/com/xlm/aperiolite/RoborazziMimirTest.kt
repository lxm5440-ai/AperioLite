package com.xlm.aperiolite

import com.xlm.aperiolite.core.ExperienceMemoryLogic
import com.xlm.aperiolite.core.TaskLearning
import com.xlm.aperiolite.data.ZeroActionGuard
import com.xlm.aperiolite.ui.PanelVoicePreviewLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Roborazzi/Mimir 批纯逻辑：经验记忆 v2、零动作拦截、语音预览。 */
class RoborazziMimirTest {

    @Test
    fun experienceDomainAndApp() {
        assertEquals("com.tencent.mm",
            ExperienceMemoryLogic.appOf("发微信给妈妈"))
        assertEquals("消息",
            ExperienceMemoryLogic.domainOf("send_message", "发微信给妈妈",
                "com.tencent.mm"))
        assertEquals("文件",
            ExperienceMemoryLogic.domainOf("delete_files", "删除下载目录apk"))
        assertEquals("其他",
            ExperienceMemoryLogic.domainOf("unknown_tool", "随便聊聊"))
        assertTrue(ExperienceMemoryLogic.verifiedSuccess(true, "已删除 2 个，已回读核对"))
        assertFalse(ExperienceMemoryLogic.verifiedSuccess(true, "未核实：可能已删除"))
        assertFalse(ExperienceMemoryLogic.verifiedSuccess(false, "已删除"))
    }

    @Test
    fun experienceInjectMisuseDisableAndRecover() {
        TaskLearning.restore(emptyList())
        TaskLearning.record("send_message", "发微信给妈妈", true,
            "已发送，已回读核对")
        val hint = TaskLearning.hintFor("发微信给爸爸", forModel = true)
        assertTrue(hint.contains("微信·消息"))
        assertTrue(hint.contains("不能关支付确认"))
        TaskLearning.record("send_message", "发微信给爸爸", false, "失败：没找到联系人")
        TaskLearning.record("send_message", "发微信给爸爸", false, "失败：没找到联系人")
        assertTrue(TaskLearning.snapshot().any { !it.enabled && it.misuseCount >= 2 })
        assertEquals("", TaskLearning.hintFor("发微信给妈妈", forModel = true)
            .takeIf { it.contains("已验证") }.orEmpty())
        TaskLearning.record("send_message", "发微信给妈妈", true,
            "已发送成功")
        assertTrue(TaskLearning.snapshot().all { it.enabled })
        assertTrue(TaskLearning.statsText().contains("微信·消息"))
    }

    @Test
    fun zeroActionGuardVerdicts() {
        assertEquals(ZeroActionGuard.Verdict.REJECT_RETRY,
            ZeroActionGuard.verdict("删除下载目录全部apk", "好的", 0))
        assertEquals(ZeroActionGuard.Verdict.HANDOFF,
            ZeroActionGuard.verdict("删除下载目录全部apk", "好的", 0,
                alreadyRetried = true))
        assertEquals(ZeroActionGuard.Verdict.HANDOFF,
            ZeroActionGuard.verdict("打开微信", "已打开微信", 0,
                withTools = false))
        assertEquals(ZeroActionGuard.Verdict.ALLOW,
            ZeroActionGuard.verdict("删除哪个文件？", "请问删哪一个？", 0))
        assertEquals(ZeroActionGuard.Verdict.ALLOW,
            ZeroActionGuard.verdict("删除文件是什么意思", "意思是把文件移除", 0))
        assertEquals(ZeroActionGuard.Verdict.ALLOW,
            ZeroActionGuard.verdict("删除文件", "已删除 2 个", 1))
        assertEquals(ZeroActionGuard.Verdict.ALLOW,
            ZeroActionGuard.verdict("删除文件", "已删除 2 个", 0,
                summaryMode = true))
        assertEquals(ZeroActionGuard.Verdict.ALLOW,
            ZeroActionGuard.verdict("讲个笑话", "好的", 0))
        assertTrue(ZeroActionGuard.handoffText(true, true)
            .contains("已让模型重试一次"))
    }

    @Test
    fun panelVoicePreviewLogic() {
        assertEquals(PanelVoicePreviewLogic.Action.EDIT,
            PanelVoicePreviewLogic.onFinal("打开微信"))
        assertEquals(PanelVoicePreviewLogic.Action.KEEP_PREVIEW,
            PanelVoicePreviewLogic.onFinal(""))
        assertEquals("旧预览",
            PanelVoicePreviewLogic.onRespeakResult("", "旧预览"))
        assertEquals("新一句",
            PanelVoicePreviewLogic.onRespeakResult("新一句", "旧预览"))
        assertEquals("改后",
            PanelVoicePreviewLogic.sendText("改后", "原句"))
        assertTrue(PanelVoicePreviewLogic.isHoldRespeak(300))
        assertFalse(PanelVoicePreviewLogic.isHoldRespeak(299))
    }
}
