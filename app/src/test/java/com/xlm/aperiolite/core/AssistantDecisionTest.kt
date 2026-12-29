package com.xlm.aperiolite.core

import org.junit.Assert.*
import org.junit.Test

class AssistantDecisionTest {
    @Test fun parsesTwoToFourChoicesAndKeepsSurroundingText() {
        val raw = """先检查到两个可行方案。
            [[AP_DECISION]]{"title":"怎么处理","context":"已确认文件存在。","options":[{"label":"保留","effect":"保留现有文件，不覆盖。","choice":"保留原文件"},{"label":"替换","effect":"用新文件覆盖现有文件。","choice":"备份后替换"}]}[[/AP_DECISION]]"""
        val parsed = AssistantDecision.parse(raw)!!
        assertEquals("怎么处理", parsed.card.title)
        assertEquals(2, parsed.card.options.size)
        assertTrue(parsed.body.contains("两个可行方案"))
        assertEquals("我选择「替换」。请直接按此选择继续执行：备份后替换。不要重复确认；完成后汇报结果。",
            AssistantDecision.continuation(parsed.card.options[1]))
    }

    @Test fun rejectsInvalidChoiceCountOrIncompleteOption() {
        val one = """[[AP_DECISION]]{"options":[{"label":"A","effect":"x","choice":"x"}]}[[/AP_DECISION]]"""
        val missing = """[[AP_DECISION]]{"options":[{"label":"A","effect":"x","choice":"x"},{"label":"B","effect":"","choice":"y"}]}[[/AP_DECISION]]"""
        assertNull(AssistantDecision.parse(one))
        assertNull(AssistantDecision.parse(missing))
    }

    @Test fun screenSanitizationPreservesStructuredDecisionEnvelope() {
        val raw = """先查清现有状态。
            [[AP_DECISION]]{"title":"选择处理方式","options":[{"label":"保留","effect":"不覆盖现有内容。","choice":"保留原内容"},{"label":"替换","effect":"备份后写入新内容。","choice":"先备份再替换"}]}[[/AP_DECISION]]"""
        val shown = ResultAudience.forScreen(raw)
        val parsed = AssistantDecision.parse(shown)
        assertNotNull("上屏清理不得剥掉决策协议标记", parsed)
        assertEquals(2, parsed!!.card.options.size)
        assertTrue(parsed.body.contains("先查清现有状态"))
    }

    @Test fun speechFilterSuppressesDecisionJsonAcrossChunkBoundaries() {
        val filter = AssistantDecision.SpeechFilter()
        assertEquals("正文先读。", filter.feed("正文先读。[[AP_DEC"))
        assertEquals("", filter.feed("ISION]]{\"title\":\"选项\"}[[/AP_DECISION]]"))
        filter.finish()
        assertEquals("下一轮正常朗读。", filter.feed("下一轮正常朗读。"))
        filter.finish()
    }

    @Test fun incompleteStreamingMarkerDoesNotConsumeText() {
        assertNull(AssistantDecision.parse("正文 [[AP_DECISION]]{"))
    }

    @Test fun sharedPromptRequiresResearchBeforeTwoToFourExecutableChoices() {
        val rule = AssistantDecision.PROMPT_RULE
        assertTrue(rule.contains("先查清再行动"))
        assertTrue(rule.contains("options 必须为 2 至 4 项"))
        assertTrue(rule.contains("\"choice\""))
        assertTrue(rule.contains("不得重复确认"))
        assertTrue(rule.contains("不要为了展示卡片而制造选择题"))
    }
    @Test fun streamingBubbleHidesCompleteAndPartialDecisionMarkers() {
        assertEquals("正文", AssistantDecision.visibleStreamingBody(
            """正文[[AP_DECISION]]{"title":"选择"}"""
        ))
        assertEquals("正文", AssistantDecision.visibleStreamingBody(
            "正文[[AP_DEC"
        ))
        assertEquals("正文仍可见", AssistantDecision.visibleStreamingBody(
            "正文仍可见"
        ))
    }

}
