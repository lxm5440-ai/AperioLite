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
    fun iconClassification() {
        // 当前步永远 ●，哪怕文字里带失败字样（还在跑）
        assertEquals("●", StepProgress.iconOf(
            "（2/3）删除文件（delete_files），参数：a.apk", true))
        // 成功/正常 ✓
        assertEquals("✓", StepProgress.iconOf("工具「甲」（a）完成", false))
        assertEquals("✓", StepProgress.iconOf("回复生成完成（生成用了 2.0秒）", false))
        assertEquals("✓", StepProgress.iconOf(
            "工具跑完：成功 2 件，失败 0 件，汇总结果交给下一步", false))
        assertEquals("✓", StepProgress.iconOf(
            "准备调用 2 个工具：甲、乙（未执行）", false))
        // 失败 ✕，不再打 ✓ 冒充办成
        assertEquals("✕", StepProgress.iconOf(
            "工具「乙」（b）失败：没权限", false))
        assertEquals("✕", StepProgress.iconOf(
            "模型调用失败（等了 3.0秒没等到第一个字）：失败（429）：" +
                "额度用完或太频繁（已自动重试一次仍失败）", false))
        assertEquals("✕", StepProgress.iconOf(
            "选工具模型没连上：超时，降级直接聊天", false))
        assertEquals("✕", StepProgress.iconOf(
            "工具跑完：成功 1 件，失败 1 件，汇总结果交给下一步", false))
        assertEquals("✕", StepProgress.iconOf("模型没返回内容", false))
        // 未执行/已停止 ■
        assertEquals("■", StepProgress.iconOf("已停止，剩余工具未执行", false))
        assertEquals("■", StepProgress.iconOf("你点了停止", false))
        assertEquals("■", StepProgress.iconOf("短句删除未执行：没说清删哪条", false))
        assertEquals("■", StepProgress.iconOf("已拒绝，未执行", false))
        assertEquals("■", StepProgress.iconOf(
            "确认超时（120秒无人确认），自动取消「生成图片」", false))
    }

    @Test
    fun toolStartStepsCountAndDuration() {
        // 主聊天队列每个工具开始也记一步：i/n 给总数，
        // 开始→完成时间戳差就是这个工具耗时
        val s = listOf(
            1000L to "准备调用 2 个工具：甲、乙",
            2000L to "（1/2）办甲（a_tool），参数：x",
            4500L to "工具「甲」（a_tool）完成",
            4600L to "（2/2）办乙（b_tool），参数：y",
            5000L to "工具「乙」（b_tool）失败：没权限")
        assertEquals("执行工具", StepProgress.stageOf(s[1].second))
        assertEquals(2 to 2, StepProgress.toolProgress(s))
        assertEquals(2500L, StepProgress.stepDurationMs(s, 1, 9000L, false))
        assertEquals(400L, StepProgress.stepDurationMs(s, 3, 9000L, false))
        // 模型步：等待首字/生成时长文字分类不串
        assertEquals("生成回复", StepProgress.stageOf(
            "调用模型（glm）生成回复，等待模型第一个字…"))
        assertEquals("生成回复", StepProgress.stageOf(
            "模型第一个字到了（等了 1.2秒），正在生成回复…"))
        assertEquals("收尾", StepProgress.stageOf(
            "模型调用失败（等了 3.0秒没等到第一个字）：失败（500）"))
    }

    @Test
    fun tickDelayAlignsToDisplayBoundary() {
        // 60 秒内一位小数显示：对齐下一个 500ms 边界降频刷新
        assertEquals(500L, StepProgress.tickDelayMs(0L))
        assertEquals(500L, StepProgress.tickDelayMs(-100L))
        assertEquals(1L, StepProgress.tickDelayMs(499L))
        assertEquals(500L, StepProgress.tickDelayMs(500L))
        assertEquals(250L, StepProgress.tickDelayMs(3_250L))
        assertEquals(1L, StepProgress.tickDelayMs(59_999L))
        // 60 秒后整秒显示：对齐下一个整秒边界
        assertEquals(1_000L, StepProgress.tickDelayMs(60_000L))
        assertEquals(750L, StepProgress.tickDelayMs(61_250L))
        assertEquals(1L, StepProgress.tickDelayMs(119_999L))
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
