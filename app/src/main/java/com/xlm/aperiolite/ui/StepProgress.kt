package com.xlm.aperiolite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexStepProgress1 by lazy { Regex("^（\\d+/\\d+）") }
private val cachedRegexStepProgress2 by lazy { Regex("(?:准备调用|决定调用|选中) (\\d+) 个工具") }
private val cachedRegexStepProgress3 by lazy { Regex("[（(](\\d+)/(\\d+)[）)]") }
private val cachedRegexStepProgress4 by lazy { Regex("工具跑完：成功 (\\d+) 件，失败 (\\d+) 件") }
private val cachedRegexStepProgress5 by lazy { Regex("失败\\s*(\\d+)\\s*件") }
private val cachedRegexStepProgress6 by lazy {
    Regex("[（(][A-Za-z][A-Za-z0-9_]*[）)]") }

/**
 * 详细步骤进度推导（纯逻辑，无 Android 依赖，可单测）。
 *
 * 背景：过程记录以前只报「过程 N 步 · 用时 X」，默认收起，
 * 用户不知道现在进行到哪一步、这步等了多久、下一步干什么。
 * 这里从已记录的步骤文字推导：当前阶段、当前步、工具进度
 * （第几个/共几个）、每步耗时、下一步提示。
 *
 * 诚实边界：模型生成总步数事先不知道，不编百分比；
 * 只有工具队列这种总数已知时才报 i/n 和进度条。
 * 下一步提示只写流水线确定会走的方向，带条件措辞，
 * 不假装已经决定。
 */
object StepProgress {

    /** 一步的阶段名：给摘要和当前步卡片用。 */
    fun stageOf(what: String): String = when {
        // 收尾先判：完成/失败/停止字样出现在最后一步
        listOf("生成完成", "执行完成", "执行失败", "已停止",
            "你点了停止", "你说了停止",
            "没返回内容", "未正常回答", "调用失败", "已拒绝",
            "未执行", "你取消了", "自动取消", "已丢弃")
            .any { it in what } -> "收尾"
        // 选工具要在生成回复前判：选工具模型也带「模型」二字
        listOf("选工具", "自动工具路由", "判断要不要调用工具",
            "直达命中", "跳过选工具", "决定调用")
            .any { it in what } -> "判断怎么做"
        listOf("等你确认", "确认超时").any { it in what } -> "等你确认"
        listOf("汇总", "生成回复", "开始返回", "看图回复",
            "调用模型", "调用聊天模型", "正在想", "分析第",
            "分析文件", "收到文件")
            .any { it in what } -> "生成回复"
        listOf("工具", "直达调用", "调用「", "执行")
            .any { it in what } ||
            // 队列里每个工具开始步：（i/n）动作（英文名），参数：…
            cachedRegexStepProgress1.containsMatchIn(what) ->
            "执行工具"
        listOf("收到你的话", "重试上一条", "收到补充",
            "你确认了").any { it in what } -> "收到任务"
        else -> "处理中"
    }

    /**
     * 下一步提示：只说流水线接下来确定/大概率的方向。
     * toolDone/toolTotal 已知时报还剩几个工具。
     */
    fun nextHint(what: String, toolDone: Int, toolTotal: Int): String =
        when (stageOf(what)) {
            "收到任务" -> "下一步：判断直接办还是先选工具"
            "判断怎么做" -> "下一步：执行选中的工具，或直接生成回复"
            "等你确认" -> "下一步：你确认后继续执行，取消就不办"
            "执行工具" -> when {
                toolTotal > 1 && toolDone < toolTotal ->
                    "下一步：继续第 " + (toolDone + 1) + "/" +
                        toolTotal + " 个工具，全部跑完再汇总"
                toolTotal > 1 ->
                    "下一步：工具跑完，汇总结果生成回复"
                else -> "下一步：这个工具跑完就出结果"
            }
            "生成回复" -> "下一步：生成完显示完整回复"
            "收尾" -> "已结束"
            else -> "下一步：继续处理，完成后出结果"
        }

    /**
     * 工具进度（已完成数, 总数）；总数未知返回 0 to 0。
     * 来源都是过程里真记过的数字：准备调用 N 个、
     * 决定调用 N 个、（i/n）进度、工具跑完成功+失败计数。
     * 已完成数按「工具「x」完成/失败」步数数，不猜。
     */
    fun toolProgress(steps: List<Pair<Long, String>>): Pair<Int, Int> {
        var total = 0
        var done = 0
        val totalRe = cachedRegexStepProgress2
        val fracRe = cachedRegexStepProgress3
        val finishRe = cachedRegexStepProgress4
        for ((_, what) in steps) {
            totalRe.find(what)?.let {
                total = maxOf(total, it.groupValues[1].toInt())
            }
            fracRe.find(what)?.let {
                total = maxOf(total, it.groupValues[2].toInt())
            }
            finishRe.find(what)?.let {
                val n = it.groupValues[1].toInt() +
                    it.groupValues[2].toInt()
                total = maxOf(total, n); done = maxOf(done, n)
            }
            if (what.startsWith("工具「") &&
                ("完成" in what || "失败" in what)) done++
        }
        if (total <= 0) return 0 to 0
        return done.coerceAtMost(total) to total
    }

    /**
     * 步骤图标：当前 ●，成功/正常 ✓，失败 ✕，未执行/已停止 ■。
     * 以前失败步也打 ✓，看着像办成了——失败原因在文字里，
     * 图标先分清。汇总步「失败 0 件」不算失败，「失败 N 件」
     * （N>0）打 ✕；准备调用清单里括号标注的（未执行）是
     * 预告不算这一步没执行，不打 ■。
     */
    fun iconOf(what: String, isCurrent: Boolean): String {
        if (isCurrent) return "●"
        val failCount = cachedRegexStepProgress5
            .find(what)?.groupValues?.get(1)?.toIntOrNull()
        if (failCount != null)
            return if (failCount > 0) "✕" else "✓"
        if (listOf("已停止", "点了停止", "说了停止", "你取消了",
                "自动取消", "已丢弃", "剩余工具未执行",
                "未执行：", "未执行，", "拒绝执行", "没执行")
                .any { it in what } ||
            what.trimEnd().endsWith("未执行")) return "■"
        if (listOf("失败", "没连上", "连不上", "没返回内容",
                "未正常回答", "已拒绝", "报错", "调用失败")
                .any { it in what }) return "✕"
        return "✓"
    }

    /** 第 i 步耗时：到下一步为止；最后一步 live 时算到现在。 */
    fun stepDurationMs(steps: List<Pair<Long, String>>, i: Int,
        nowMs: Long, live: Boolean): Long {
        if (i !in steps.indices) return 0L
        val end = when {
            i + 1 < steps.size -> steps[i + 1].first
            live -> nowMs
            else -> steps[i].first
        }
        return (end - steps[i].first).coerceAtLeast(0L)
    }

    /**
     * 当前步一行版（2026-12-23 体验攒批）：运行时只报
     * 「（i/n）动作」或阶段动作，不带英文名/参数全文——
     * 那些在展开的全过程里。封顶 48 字，单行不刷屏。
     */
    fun conciseCurrent(what: String): String {
        var t = what.substringBefore("，参数：")
            .substringBefore("，参数:")
        // 去掉动作后的（english_name）标注，中文动作够了
        t = t.replace(cachedRegexStepProgress6, "")
        t = t.trim().trimEnd('…', '。', '，')
        return if (t.length <= 48) t else t.take(47) + "…"
    }

    /**
     * 计时刷新间隔（纯逻辑可单测）：显示口径不变
     * （formatTraceDuration 仍是 60 秒内一位小数、60 秒后
     * 整秒），但刷新降频并对齐显示边界——以前固定 200ms
     * 一 tick，整秒显示阶段五分之四的刷新文字根本没变，
     * 白重组整块。现 60 秒内对齐到下一个 500ms 边界
     * （小数位按 .0/.5 步进，仍看得出在走），60 秒后对齐
     * 到下一个整秒边界，显示永不滞后超过一个步进；
     * 卡住提示（25 秒门限）最多晚 500ms 出现。
     */
    fun tickDelayMs(elapsedMs: Long): Long {
        val period = if (elapsedMs < 60_000L) 500L else 1_000L
        if (elapsedMs <= 0L) return period
        return period - (elapsedMs % period)
    }

    /**
     * 卡住提示：同一步等太久才出现，只给一个关键选择
     * （继续等 / 点停止换办法），不连环问、不编进度。
     * 没到门限返回空，界面不显示。
     */
    fun stuckHint(stepElapsedMs: Long): String =
        if (stepElapsedMs >= 25_000L)
            "这步有点久：继续等，或点停止换个办法"
        else ""

    /**
     * 摘要行：只报阶段+用时，不报步数。步数是内部
     * trace 条数（每轮模型/工具记好几条），显示「第
     * 60 步」只会吓人且与真办了几件事无关；全过程
     * 点开仍可看。
     */
    fun summary(steps: List<Pair<Long, String>>, live: Boolean,
        elapsedText: String): String {
        if (steps.isEmpty()) return ""
        val stage = stageOf(steps.last().second)
        return if (live)
            "● " + stage + " · 已用时 " + elapsedText
        else
            "过程" +
                if (elapsedText.isNotEmpty() && elapsedText != "0秒")
                    " · 用时 " + elapsedText else ""
    }
}

/**
 * 步骤进度块（气泡底部）：运行时只留摘要+当前步一行，
 * 全过程默认收起、点摘要才展开（界面克制，不整屏过程）；
 * 工具队列带 i/n 进度条，这步等太久才给一个关键选择；
 * 展开列表每步带图标（当前●/成功✓/失败✕/未执行已停止■）
 * 和单步耗时。完成后默认收起，
 * 点摘要仍可展开看全过程。计时只在本块内重组，
 * 不拖着整条回复逐 tick 重排。
 */
@androidx.compose.runtime.Composable
internal fun StepProgressBlock(steps: List<Pair<Long, String>>,
    live: Boolean, clock: String) {
    if (steps.isEmpty()) {
        if (clock.isNotEmpty()) androidx.compose.material3.Text(
            "🕐 " + clock, color = SubInk, fontSize = 12.sp)
        return
    }
    val firstAt = steps.first().first
    // 过程明细始终默认收起；实时状态摘要仍可见，用户主动点开才看步骤。
    // 不因 live 状态变化而重置用户手动展开/收起的选择。
    var expanded by androidx.compose.runtime.remember(firstAt) {
        androidx.compose.runtime.mutableStateOf(false) }
    var now by androidx.compose.runtime.remember(firstAt) {
        androidx.compose.runtime.mutableStateOf(System.currentTimeMillis()) }
    if (live) androidx.compose.runtime.LaunchedEffect(firstAt) {
        while (true) {
            now = System.currentTimeMillis()
            // 降频对齐显示边界，见 StepProgress.tickDelayMs
            kotlinx.coroutines.delay(
                StepProgress.tickDelayMs(now - firstAt))
        }
    }
    val durMs = if (live) (now - firstAt).coerceAtLeast(0L)
        else if (steps.size >= 2)
            (steps.last().first - firstAt).coerceAtLeast(0L) else 0L
    val (toolDone, toolTotal) =
        androidx.compose.runtime.remember(steps) {
            StepProgress.toolProgress(steps) }
    val current = steps.last().second
    androidx.compose.foundation.layout.Column {
        androidx.compose.foundation.layout.Row(
            androidx.compose.ui.Modifier
                .clip(androidx.compose.foundation.shape
                    .RoundedCornerShape(999.dp))
                .background(AccentLight.copy(alpha = 0.30f))
                .clickable { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment =
                androidx.compose.ui.Alignment.CenterVertically
        ) {
            // 摘要占满剩余宽单行省略，展开固定不被挤竖排
            androidx.compose.material3.Text(
                (if (clock.isEmpty()) "" else "🕐 " + clock + " · ") +
                    StepProgress.summary(steps, live,
                        formatTraceDuration(durMs)),
                color = SubInk, fontSize = 12.sp,
                maxLines = 1, softWrap = false,
                overflow = androidx.compose.ui.text.style
                    .TextOverflow.Ellipsis,
                modifier = androidx.compose.ui.Modifier.weight(1f))
            androidx.compose.material3.Text(
                if (expanded) "收起 ⌄" else "展开 ›",
                color = Accent, fontSize = 12.sp,
                maxLines = 1, softWrap = false,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                modifier = androidx.compose.ui.Modifier
                    .padding(start = 8.dp))
        }
        if (live) {
            // 当前步卡片：收起列表时也在，一眼知道进行到哪
            androidx.compose.foundation.layout.Column(
                androidx.compose.ui.Modifier.padding(top = 7.dp)
                    .fillMaxWidth()
                    .clip(androidx.compose.foundation.shape
                        .RoundedCornerShape(12.dp))
                    .background(AccentLight.copy(alpha = 0.18f))
                    .border(1.dp, AccentLight.copy(alpha = 0.7f),
                        androidx.compose.foundation.shape
                            .RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement =
                    androidx.compose.foundation.layout.Arrangement
                        .spacedBy(4.dp)
            ) {
                // 简洁进展：一行动作 + 这步用时；卡太久才
                // 多一句关键选择，平时不报下一步套话
                val stepMs = StepProgress.stepDurationMs(
                    steps, steps.lastIndex, now, true)
                androidx.compose.material3.Text(
                    StepProgress.conciseCurrent(current) +
                        " · " + formatTraceDuration(stepMs),
                    color = Ink, fontSize = 13.sp,
                    lineHeight = 18.sp, maxLines = 1,
                    overflow = androidx.compose.ui.text.style
                        .TextOverflow.Ellipsis,
                    fontWeight =
                        androidx.compose.ui.text.font.FontWeight.Bold)
                val stuck = StepProgress.stuckHint(stepMs)
                if (stuck.isNotEmpty()) androidx.compose
                    .material3.Text(stuck,
                        color = SubInk, fontSize = 12.sp,
                        lineHeight = 16.sp)
                if (toolTotal > 1) {
                    androidx.compose.material3.Text(
                        "工具进度 " + toolDone + "/" + toolTotal,
                        color = Accent, fontSize = 12.sp,
                        fontWeight = androidx.compose.ui.text.font
                            .FontWeight.Bold)
                    androidx.compose.foundation.layout.Box(
                        androidx.compose.ui.Modifier.fillMaxWidth()
                            .height(6.dp)
                            .clip(androidx.compose.foundation.shape
                                .RoundedCornerShape(999.dp))
                            .background(
                                AccentLight.copy(alpha = 0.35f))) {
                        androidx.compose.foundation.layout.Box(
                            androidx.compose.ui.Modifier
                                .fillMaxWidth(
                                    toolDone.toFloat() / toolTotal)
                                .height(6.dp)
                                .clip(androidx.compose.foundation.shape
                                    .RoundedCornerShape(999.dp))
                                .background(Accent))
                    }
                }
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = expanded) {
            androidx.compose.foundation.layout.Column(
                androidx.compose.ui.Modifier.padding(top = 7.dp)
                    .clip(androidx.compose.foundation.shape
                        .RoundedCornerShape(12.dp))
                    .background(
                        androidx.compose.ui.graphics.Color.White
                            .copy(alpha = 0.65f))
                    .border(1.dp, AccentLight.copy(alpha = 0.6f),
                        androidx.compose.foundation.shape
                            .RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement =
                    androidx.compose.foundation.layout.Arrangement
                        .spacedBy(5.dp)
            ) {
                val fmt = java.text.SimpleDateFormat(
                    "HH:mm:ss", java.util.Locale.CHINA)
                steps.forEachIndexed { i, (stepAt, what) ->
                    val isCurrent = live && i == steps.lastIndex
                    val icon = StepProgress.iconOf(what, isCurrent)
                    androidx.compose.foundation.layout.Row {
                        androidx.compose.material3.Text(
                            icon + " " +
                                (i + 1).toString() + ". " +
                                fmt.format(java.util.Date(stepAt)),
                            color = when (icon) {
                                "✕" -> Coral
                                "■" -> SubInk
                                else -> Accent
                            }, fontSize = 11.sp,
                            fontWeight = androidx.compose.ui.text.font
                                .FontWeight.Bold)
                        androidx.compose.foundation.layout.Spacer(
                            androidx.compose.ui.Modifier.width(7.dp))
                        androidx.compose.foundation.layout.Column(
                            androidx.compose.ui.Modifier.weight(1f)) {
                            androidx.compose.material3.Text(what,
                                color = Ink, fontSize = 12.sp,
                                lineHeight = 16.sp,
                                fontWeight = if (isCurrent)
                                    androidx.compose.ui.text.font
                                        .FontWeight.Bold
                                else androidx.compose.ui.text.font
                                    .FontWeight.Normal)
                            androidx.compose.material3.Text(
                                if (isCurrent) "进行中 · 已 " +
                                    formatTraceDuration(
                                        StepProgress.stepDurationMs(
                                            steps, i, now, true))
                                else "耗时 " + formatTraceDuration(
                                    StepProgress.stepDurationMs(
                                        steps, i, now, live)),
                                color = SubInk, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

/** Chat message readability and retry-hint rules (pure, unit-testable). */
object ChatReadabilityLogic {
    const val LONG_MESSAGE_CHARS = 900

    fun isFailureStep(what: String): Boolean =
        listOf("执行失败", "调用失败", "未正常回答", "没返回内容", "超时", "网络异常")
            .any { it in what }

    fun shouldOfferRetry(steps: List<Pair<Long, String>>): Boolean =
        steps.any { isFailureStep(it.second) }

    fun isLongMessage(text: String): Boolean =
        text.trim().length > LONG_MESSAGE_CHARS

    fun collapsedPreview(text: String, maxChars: Int = 360): String {
        val clean = text.trim()
        if (clean.length <= maxChars) return clean
        return clean.take(maxChars).trimEnd() + "…"
    }
}
