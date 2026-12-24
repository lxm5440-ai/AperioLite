package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.data.ContextBudget
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.historyForModel
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.toolsJson
import com.xlm.aperiolite.ui.CircleTranslateCache
import com.xlm.aperiolite.ui.InPlaceTranslateLogic
import com.xlm.aperiolite.core.StreamFlushPolicy
import com.xlm.aperiolite.ui.WakeAckLogic
import com.xlm.aperiolite.ui.WakeFollowUpLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
* 「顺」优化子批回归：首字前组装、纯聊天不带工具、流式
* 节流、唤醒衔接固定等待、圈选缓存命中。只断言可数指标
* （条目数/字符数/上屏次数/固定等待上限），不编毫秒实测。
*/
class SmoothBatchTest {

// ---------- 历史组装 ----------

@Test fun historyWindowPreambleAndMergeUnchanged() {
val msgs = mutableListOf<Msg>()
msgs += Msg("system",
ContextBudget.PREAMBLE_PREFIX + "核心")
// 5000 条旧历史：窗口只取最近 400 条有效消息
for (i in 0 until 5000) {
msgs += Msg(if (i % 2 == 0) "user" else "assistant",
"第" + i + "条")
}
msgs += Msg("user", "最新问题")
val out = historyForModel(msgs, maxMsgs = 400,
maxChars = 120_000)
assertEquals("user", out.first().role)
assertTrue(out.first().text
.startsWith(ContextBudget.PREAMBLE_PREFIX))
assertEquals("最新问题", out.last().text)
// 前导 + 至多 400 条（同角色合并后只会更少）
assertTrue(out.size <= 401)
assertTrue(out.none { it.text == "第0条"})
}

@Test fun historyCharBudgetAndLeadingAssistant() {
val msgs = listOf(
Msg("assistant", "旧回复"),
Msg("user", "问".repeat(100)),
Msg("assistant", "答".repeat(100)),
Msg("user", "新问"))
val out = historyForModel(msgs, maxMsgs = 400,
maxChars = 120)
// 预算只装得下尾部，开头不留孤助手回复
assertEquals("user", out.first().role)
assertEquals("新问", out.last().text)
assertTrue(out.sumOf { it.text.length} <= 120)
}

@Test fun sanitizeNormalReplyUnchangedFakeStillCaught() {
val normal = "今天聊聊做饭：先把米淘好，水没过米一指节，" +
"大火烧开转小火焖十分钟，关火再等五分钟就好。"
assertEquals(normal,
FakeToolCallGuard.sanitizeAssistantHistory(normal))
// 仿冒标注（含拆字变体）照认，正常提及不误认
assertTrue(FakeToolCallGuard
.hasDirectLabel("\u3010直达执行·删除文件\u3011已删除"))
assertTrue(FakeToolCallGuard
.hasDirectLabel("\u3010直 达 执 行 · 删除\u3011"))
assertTrue(FakeToolCallGuard
.hasDirectLabel("直达执行失败：没删掉"))
assertFalse(FakeToolCallGuard
.hasDirectLabel("直达执行是系统在工具真跑完后加的标注"))
assertFalse(FakeToolCallGuard
.hasDirectLabel("直接执行这个命令就行"))
// 假完成/假清单照拦
assertTrue(FakeToolCallGuard
.containsCompletionClaim("已删除 12 个文件", "删除文件"))
assertFalse(FakeToolCallGuard
.containsCompletionClaim("删除文件前先备份", "怎么删"))
assertTrue(FakeToolCallGuard.sanitizeAssistantHistory(
"工具·网页搜索\n工具·打开应用")
.contains("没有真正调用"))
}

// ---------- 纯聊天不带工具 ----------

private class FakeTool(override val nameEn: String): Tool {
override val name: String = nameEn
override val description: String = "工具说明".repeat(20)
override val paramsSchema: String =
"{\"type\":\"object\",\"properties\":{" +
"\"text\":{\"type\":\"string\",\"description\":\"" +
"参数说明".repeat(20) + "\"}}}"
override val risk: Risk = Risk.SAFE
override fun match(text: String): Boolean = false
override fun describe(text: String): String = nameEn
override fun run(ctx: Context, text: String): ToolResult =
ToolResult(true, "ok")
}

@Test fun pureChatSkipsToolsTaskDoesNot() {
// 2026-12-24 模型为主：纯闲聊也挂工具，模型自己决定
assertFalse(AutoToolRouter.pureChatSkipsTools("你好"))
assertFalse(AutoToolRouter.pureChatSkipsTools("谢谢"))
assertFalse(AutoToolRouter.pureChatSkipsTools("在吗"))
assertFalse(AutoToolRouter
.pureChatSkipsTools("帮我打开微信"))
assertFalse(AutoToolRouter
.pureChatSkipsTools("今天天气怎么样"))
assertFalse(AutoToolRouter
.pureChatSkipsTools("查一下附近酒店"))
assertFalse(AutoToolRouter
.pureChatSkipsTools("好的"))
// 可数样本：173 个工具的清单字符数（说明/参数按
// 常见量级构造），纯聊天时这整块不进请求体
val tools = (0 until 173).map { FakeTool("tool_" + it)}
val chars = toolsJson(tools).toString().length
assertEquals(173, toolsJson(tools).length())
assertTrue("toolsJson chars=" + chars, chars > 20_000)
}

// ---------- 流式节流 ----------

@Test fun streamFlushFirstImmediateLongReplyBatched() {
// 首批立刻出，首字不延迟
assertTrue(StreamFlushPolicy
.shouldFlush(10, 10, 0L, 0L))
// 短回复跟手：66ms 到就刷
assertTrue(StreamFlushPolicy
.shouldFlush(500, 3, 66L, 1000L))
// 长回复慢滴字：120ms 只攒 3 字不刷整段重排
assertFalse(StreamFlushPolicy
.shouldFlush(9000, 3, 200L, 1000L))
// 攒够字数刷；等太久兜底刷，不冻住
assertTrue(StreamFlushPolicy
.shouldFlush(9000, 48, 200L, 1000L))
assertTrue(StreamFlushPolicy
.shouldFlush(9000, 3, 500L, 1000L))
assertFalse(StreamFlushPolicy
.shouldFlush(9000, 0, 9999L, 1000L))
}

@Test fun streamFlushDripCountCut() {
// 样本：每 30ms 来 3 字，攒到 9000 字。
// 旧策略只看时间（66/120/200/320ms），新策略双门槛，
// 数上屏次数对比（可数，不编帧率）。
fun simulate(newPolicy: Boolean): Int {
var total = 0; var pending = 0
var lastFlush = 0L; var now = 0L; var flushes = 0
while (total < 9000) {
now += 30; total += 3; pending += 3
val flush = if (newPolicy)
StreamFlushPolicy.shouldFlush(
total, pending, now - lastFlush, lastFlush)
else {
val interval = when {
total < 1500 -> 66L
total < 6000 -> 120L
total < 15000 -> 200L
else -> 320L
}
lastFlush == 0L || now - lastFlush >= interval
}
if (flush) {
flushes++; pending = 0; lastFlush = now
}
}
return flushes
}
val oldCount = simulate(false)
val newCount = simulate(true)
assertTrue("old=" + oldCount + " new=" + newCount,
newCount < oldCount)
}

// ---------- 唤醒衔接固定等待 ----------

@Test fun wakeHandoffFixedWaitsBounded() {
// 应答念完到开麦：轮询一截（开麦不再另等麦）
assertTrue(WakeAckLogic.POLL_MS in 20L..60L)
// 续听轮询一截
assertTrue(WakeFollowUpLogic.RESTART_DELAY_MS in 80L..160L)
}

// ---------- 圈选缓存 ----------

@Test fun circleCacheNormalizedHitAndCapacity() {
val cache = CircleTranslateCache()
cache["Open Settings\nnow"] = "打开设置"
// OCR 空格/换行差异归一后命中
assertEquals("打开设置", cache["Open Settings now"])
assertEquals("Open Settings now",
InPlaceTranslateLogic.cacheKey(" Open\n Settings now "))
// 整页 40 段翻完再圈：40 条全留得住（旧版 24 条挤掉）
val page = CircleTranslateCache()
for (i in 0 until 40) page["block " + i] = "译文" + i
assertEquals(40, page.size)
for (i in 0 until 40)
assertEquals("译文" + i, page["block " + i])
// 条数封顶：放 200 条只留最近 160 条
val capped = CircleTranslateCache()
for (i in 0 until 200) capped["k" + i] = "v" + i
assertEquals(160, capped.size)
assertNull(capped["k0"])
assertEquals("v199", capped["k199"])
// 总字数封顶：长文不无限涨
val chars = CircleTranslateCache(
maxEntries = 160, maxChars = 1000)
for (i in 0 until 10)
chars["long" + i] = "译".repeat(300)
assertTrue(chars.size <= 4)
}
}
