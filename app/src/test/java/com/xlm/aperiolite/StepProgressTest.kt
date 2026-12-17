package com.xlm.aperiolite

import com.xlm.aperiolite.ui.StepProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 详细步骤进度：阶段/下一步/工具计数/每步耗时都从真记录推导。 */
class StepProgressTest {

    private fun steps(vararg whats: String): List<Pair<Long, String>> =
        whats.mapIndexed { i, w -> (1000L + i * 1000L) to w }

    @Test
    fun stageClassification() {
        assertEquals("收到任务",
            StepProgress.stageOf("收到你的话（打字）：删掉那个文件"))
        assertEquals("判断怎么做",
            StepProgress.stageOf("自动工具路由：先让选工具模型判断"))
        assertEquals("判断怎么做",
            StepProgress.stageOf("模型决定调用 2 个工具：文件管理、搜索"))
        assertEquals("执行工具",
            StepProgress.stageOf("直达调用工具「文件管理」（file_ops）"))
        assertEquals("执行工具",
            StepProgress.stageOf("准备调用 3 个工具：甲、乙、丙"))
        assertEquals("等你确认",
            StepProgress.stageOf("调用「生成图片」可能扣费，等你确认"))
        assertEquals("生成回复",
            StepProgress.stageOf("调用模型（glm）生成回复"))
        assertEquals("生成回复",
            StepProgress.stageOf("模型开始返回，正在生成回复…"))
        assertEquals("生成回复",
            StepProgress.stageOf("工具跑完：成功 2 件，失败 0 件，汇总结果交给下一步"))
        assertEquals("收尾", StepProgress.stageOf("回复生成完成"))
        assertEquals("收尾", StepProgress.stageOf("你点了停止"))
    }

    @Test
    fun toolProgressCountsRealSteps() {
        val s = steps(
            "收到你的话（打字）：办三件事",
            "准备调用 3 个工具：甲、乙、丙",
            "工具「甲」（a）完成",
            "工具「乙」（b）失败：没权限")
        assertEquals(2 to 3, StepProgress.toolProgress(s))
        // 没记过工具总数就不编进度
        assertEquals(0 to 0, StepProgress.toolProgress(
            steps("收到你的话（打字）：你好", "调用模型（glm）生成回复")))
        // 跑完计数与逐个完成不重复算
        val done = s + (9000L to "工具「丙」（c）完成") +
            (10000L to "工具跑完：成功 2 件，失败 1 件，汇总结果交给下一步")
        assertEquals(3 to 3, StepProgress.toolProgress(done))
    }

    @Test
    fun nextHintFollowsPipeline() {
        assertTrue(StepProgress.nextHint("准备调用 3 个工具：甲、乙、丙", 1, 3)
            .contains("第 2/3 个工具"))
        assertTrue(StepProgress.nextHint("工具「丙」（c）完成", 3, 3)
            .contains("汇总"))
        assertTrue(StepProgress.nextHint("调用模型（glm）生成回复", 0, 0)
            .contains("完整回复"))
        assertEquals("已结束", StepProgress.nextHint("回复生成完成", 0, 0))
    }

    @Test
    fun stepDurationsAndSummary() {
        val s = steps("收到你的话（打字）：你好", "调用模型（glm）生成回复")
        assertEquals(1000L, StepProgress.stepDurationMs(s, 0, 5000L, true))
        // 当前步 live 算到现在，完成的最后一步不虚增
        assertEquals(3000L, StepProgress.stepDurationMs(s, 1, 5000L, true))
        assertEquals(0L, StepProgress.stepDurationMs(s, 1, 5000L, false))
        assertTrue(StepProgress.summary(s, true, "4.0秒")
            .startsWith("● 第 2 步 · 生成回复"))
        assertTrue(StepProgress.summary(s, false, "1.0秒")
            .startsWith("过程共 2 步"))
    }
}
