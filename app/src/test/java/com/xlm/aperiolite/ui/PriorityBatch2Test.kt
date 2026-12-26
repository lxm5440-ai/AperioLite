package com.xlm.aperiolite.ui

import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityBatch2Test {

    private fun sampleProfile(
        id: String,
        name: String,
        baseUrl: String = "https://api.openai.com/v1",
        model: String = "gpt-4o-mini",
        testState: String = "",
        caps: ModelCapabilities = ModelCapabilities()
    ) = ModelProfile(
        id = id,
        name = name,
        baseUrl = baseUrl,
        model = model,
        voiceModel = "",
        thinking = "off",
        testState = testState,
        caps = caps
    )

    @Test
    fun modelSwitcherFiltersByNameModelAndProvider() {
        val profiles = listOf(
            sampleProfile("1", "DeepSeek 主力", "https://api.deepseek.com/v1", "deepseek-chat", "ok"),
            sampleProfile("2", "Claude 编码", "https://api.anthropic.com", "claude-3-7-sonnet", "fail"),
            sampleProfile("3", "", "", "", "")
        )

        assertEquals(3, ModelSwitcherLogic.filterProfiles(profiles, "").size)
        assertEquals(listOf("1"), ModelSwitcherLogic.filterProfiles(profiles, "deepseek").map { it.id })
        assertEquals(listOf("2"), ModelSwitcherLogic.filterProfiles(profiles, "sonnet").map { it.id })
        assertEquals("已连通", ModelSwitcherLogic.connectionStatusLabel(profiles[0]))
        assertEquals("连接异常", ModelSwitcherLogic.connectionStatusLabel(profiles[1]))
        assertEquals("未配置", ModelSwitcherLogic.connectionStatusLabel(profiles[2]))
    }

    @Test
    fun modelSwitcherCapabilityTagsOnlyIncludeVerifiedYes() {
        val caps = ModelCapabilities(
            chat = ModelCapabilities.YES,
            tools = ModelCapabilities.YES,
            vision = ModelCapabilities.PARTIAL,
            thinking = ModelCapabilities.YES,
            stream = ModelCapabilities.UNKNOWN,
            imageGen = ModelCapabilities.NO
        )
        assertEquals(listOf("工具", "思考"), ModelSwitcherLogic.capabilityTags(caps))
    }

    @Test
    fun webTaskCardLogicDetectsUrlAndTakeoverStates() {
        assertTrue(WebTaskCardLogic.isWebTaskMessage("已打开通用浏览器", "browser_open https://example.com"))
        assertFalse(WebTaskCardLogic.isWebTaskMessage("今天天气不错", "chat"))
        assertEquals(
            "https://github.com/lxm5440-ai/AperioLite",
            WebTaskCardLogic.extractWebTaskUrl("正在查看 https://github.com/lxm5440-ai/AperioLite 页面", "")
        )
        assertEquals("接管网页", WebTaskCardLogic.takeoverButtonLabel(manualTakeover = false))
        assertEquals("交回 AP", WebTaskCardLogic.takeoverButtonLabel(manualTakeover = true))
        assertTrue(WebTaskCardLogic.statusText(manualTakeover = true, cancelled = false).contains("接管"))
        assertTrue(WebTaskCardLogic.statusText(manualTakeover = true, cancelled = true).contains("取消"))
    }
}
