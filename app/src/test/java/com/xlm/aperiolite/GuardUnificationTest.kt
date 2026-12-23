package com.xlm.aperiolite

import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.tools.ToolPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则守卫统一回归：概念疑问基础词表收 DirectRouter 一处，
 * 各工具特有词走 extraWords；疑问或否定粗筛与原
 * PcControlTools 私有版逐词等价（含「别担心」也拦的粗口径，
 * 不借统一放宽/收紧）。模型为主不变：守卫只拦直达误触发。
 */
class GuardUnificationTest {

    @Test fun conceptQuestionBaseWords() {
        for (q in listOf("微信怎么打开", "为什么打不开",
                "如何填入口腔登记", "能不能打开微信",
                "可不可以关机", "这是什么", "教程在哪",
                "两者区别", "什么原理"))
            assertTrue(q, DirectRouter.isConceptQuestion(q))
        for (q in listOf("打开微信", "删除文件", "生成一张猫图"))
            assertFalse(q, DirectRouter.isConceptQuestion(q))
    }

    @Test fun conceptQuestionExtraWordsOnly() {
        // 工作流特有词：为何/会不会只在传 extraWords 时拦
        assertFalse(DirectRouter.isConceptQuestion("会不会下雨"))
        assertTrue(DirectRouter.isConceptQuestion(
            "会不会下雨", listOf("为何", "会不会")))
        // 去水印特有词：合法/违法
        assertFalse(DirectRouter.isConceptQuestion("去水印合法"))
        assertTrue(DirectRouter.isConceptQuestion(
            "去水印合法", listOf("什么意思", "合法", "违法")))
    }

    @Test fun questionOrNegationMatchesOldPcGuard() {
        // 原 PcControl 私有清单：概念词+不要/别/不用/无需
        for (q in listOf("电脑怎么关机", "不要关电脑",
                "别关电脑", "不用关了", "无需重启",
                "电脑在线吗", "是不是关机了"))
            assertTrue(q, DirectRouter.isQuestionOrNegation(q))
        // 粗口径保留：「别」子串命中即拦，与 isNegated 的
        // 例外词摘除不同，不借统一改判
        assertTrue(DirectRouter.isQuestionOrNegation("别担心电脑"))
        assertFalse(DirectRouter.isNegated("别担心电脑"))
        for (q in listOf("电脑关机", "打开电脑微信"))
            assertFalse(q, DirectRouter.isQuestionOrNegation(q))
    }

    @Test fun pipelineRealCountExcludesNotes() {
        val results = listOf(
            Triple("甲", true, "好"),
            Triple("乙", false, "坏"),
            Triple("", false, "说明行"))
        assertEquals(2, ToolPipeline.realCount(results))
        assertEquals(0, ToolPipeline.realCount(emptyList()))
    }
}
