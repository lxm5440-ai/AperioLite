package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgKind
import com.xlm.aperiolite.core.ArgNormalize
import com.xlm.aperiolite.core.ArgSpec
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.TaskFlow
import com.xlm.aperiolite.core.ToolProgress
import com.xlm.aperiolite.core.ToolRunState
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolArgs
import com.xlm.aperiolite.tools.ToolCallRequest
import com.xlm.aperiolite.tools.ToolErrorCode
import com.xlm.aperiolite.tools.ToolOutcome
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.parseModelCall
import com.xlm.aperiolite.tools.safe
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 技术点 3（强类型工具协议）+ 4（协程 StateFlow
 * 取消级联）回归：参数类型化安全落地、结果四态、
 * 停止状态流与 Job 级联取消。旧文本路行为不变
 * 由既有工具测试覆盖，这里只锁新协议本身。
 */
class TypedProtocolFlowTest {

    private class FakeTool(
        override val nameEn: String = "fake_tool",
        override val paramsSchema: String = "{}",
        private val result: ToolResult = ToolResult(true, "办好了")
    ) : Tool {
        override val name: String = "假工具"
        override val description: String = "说明"
        override val risk: Risk = Risk.SAFE
        override fun match(text: String): Boolean = true
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            result
    }

    // ---- 强类型参数 ----

    @Test fun typedArgsGettersAreTypeSafe() {
        val args = ToolArgs.fromJSONObject(JSONObject(
            """{"text":"你好","hour":7,"ratio":1.5,""" +
                """"on":true,"count":"42","flag":"开",""" +
                """"tags":["a","b"],"nested":{"x":1},""" +
                """"nothing":null}"""))
        assertEquals("你好", args.text("text"))
        assertEquals(7, args.int("hour"))
        assertEquals(7L, args.long("hour"))
        assertEquals(1.5, args.double("ratio")!!, 0.0)
        assertEquals(true, args.bool("on"))
        assertEquals(42, args.int("count"))
        assertEquals(true, args.bool("flag"))
        assertEquals(listOf("a", "b"), args.textList("tags"))
        assertEquals(1, args.obj("nested")!!.int("x"))
        // 类型不对/缺失/空值一律 null，不抛不硬转
        assertNull(args.int("text"))
        assertNull(args.text("nested"))
        assertNull(args.text("missing"))
        assertFalse(args.has("nothing"))
        assertFalse(args.has("missing"))
        assertTrue(args.has("text"))
        // 枚举只认圈内，圈外 null 不换默认值
        assertEquals("down",
            ToolArgs.of("d" to "DOWN")
                .enumValue("d", listOf("down", "up")))
        assertNull(ToolArgs.of("d" to "斜着")
            .enumValue("d", listOf("down", "up")))
    }

    @Test fun typedArgsRoundTripAndNoValueLeak() {
        val args = ToolArgs.of(
            "path" to "/storage/secret-name.jpg",
            "n" to 3, "ok" to false,
            "list" to listOf(1, "二"))
        val back = ToolArgs.fromJSONObject(args.toJSONObject())
        assertEquals(args, back)
        // toString 只报字段名，值不进日志
        assertFalse(args.toString().contains("secret-name"))
        assertTrue(args.toString().contains("path"))
        val call = ToolCallRequest("fake_tool", args, "原文")
        assertFalse(call.toString().contains("secret-name"))
        assertFalse(call.toString().contains("原文"))
    }

    @Test fun typedArgsDeepNestingBounded() {
        var json = JSONObject().put("leaf", 1)
        repeat(30) { json = JSONObject().put("a", json) }
        // 超深不爆栈，降为截断标记
        val args = ToolArgs.fromJSONObject(json)
        var cur: ToolArgs? = args
        var depth = 0
        while (cur?.obj("a") != null) {
            cur = cur.obj("a"); depth++
        }
        assertTrue(depth in 1..17)
    }

    @Test fun allToolsNormalizeParameterKeyVariants() {
        val specs = listOf(
            ArgSpec("filePath", required = true),
            ArgSpec("count", kind = ArgKind.INTEGER))
        val normalized = ArgNormalize.normalize(
            JSONObject().put("FILE-PATH", "/tmp/a.txt")
                .put("COUNT", "3"),
            specs)
        assertTrue(normalized.issues.isEmpty())
        assertEquals("/tmp/a.txt",
            normalized.args.optString("filePath"))
        assertEquals(3, normalized.args.optInt("count"))
        assertFalse(normalized.args.has("FILE-PATH"))
        assertFalse(normalized.args.has("COUNT"))
        assertEquals(2, normalized.coercedNotes.size)

        // 规范字段优先，别名不覆盖；冲突别名不猜、不丢。
        val canonicalWins = ArgNormalize.normalize(
            JSONObject().put("filePath", "/safe/a")
                .put("FILE_PATH", "/other/b"),
            specs)
        assertEquals("/safe/a",
            canonicalWins.args.optString("filePath"))
        val conflict = ArgNormalize.normalize(
            JSONObject().put("FILE_PATH", "/a")
                .put("file-path", "/b"),
            specs)
        assertTrue(conflict.issues.any {
            it.field == "filePath" && it.code == "missing" })
        assertTrue(conflict.args.has("FILE_PATH"))
        assertTrue(conflict.args.has("file-path"))
    }

    @Test fun typedArgsValidateUsesToolSpecs() {
        val tool = FakeTool("browser_scroll",
            """{"type":"object","properties":{"direction":""" +
                """{"type":"string","enum":["down","up"]},""" +
                """"amount":{"type":"integer","minimum":1,""" +
                """"maximum":1000}},"required":["direction"]}""")
        val specs = tool.safe().typedArgSpecs()
        assertEquals(2, specs.size)
        assertTrue(ToolArgs.of("direction" to "down")
            .validate(specs).isEmpty())
        val bad = ToolArgs.of(
            "direction" to "斜着", "amount" to 99999)
            .validate(specs)
        // 超范围夹边界不再报 out_of_range，只剩枚举问题
        assertEquals(setOf("invalid_enum"),
            bad.map { it.code }.toSet())
        assertTrue(ToolArgs.EMPTY.validate(specs)
            .any { it.code == "missing" })
    }

    // ---- 强类型结果 ----

    @Test fun outcomeFromLegacyClassifies() {
        val ok = ToolOutcome.fromLegacy(
            ToolResult(true, "已保存"), "假工具")
        assertTrue(ok is ToolOutcome.Success)
        assertEquals(ToolResult(true, "已保存"), ok.toLegacy())

        val stopped = ToolOutcome.fromLegacy(
            ToolResult(false, "已停止，「假工具」未执行"), "假工具")
        assertTrue(stopped is ToolOutcome.Cancelled)
        assertFalse(stopped.ok)

        val timeout = ToolOutcome.fromLegacy(
            ToolResult(false, "请求超时 timeout"), "假工具",
            changesData = true)
        assertTrue(timeout is ToolOutcome.Failure)
        timeout as ToolOutcome.Failure
        assertEquals(ToolErrorCode.TIMEOUT, timeout.code)
        assertTrue(timeout.verifyBeforeRetry)
        assertTrue(timeout.retryable)
    }

    @Test fun runTypedDefaultAndSafeWrapper() {
        // 默认 runTyped 吃旧文本、升四态，存量工具零改动
        val tool = FakeTool(result = ToolResult(true, "旧路结果"))
        // Context 在单测里是桩：假工具不碰它，绕过
        // 构造函数造一个空壳只为走通接口（真机路径
        // 由执行层传真 Context）
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null)
        val ctx = unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe,
                android.content.ContextWrapper::class.java)
            as Context
        val out = tool.safe().runTyped(ctx,
            ToolCallRequest("fake_tool", ToolArgs.EMPTY, "指令"))
        assertTrue(out is ToolOutcome.Success)
        assertEquals("旧路结果", out.text)

        val boom = object : Tool by FakeTool() {
            override fun runTyped(ctx: Context,
                                  call: ToolCallRequest):
                    ToolOutcome = throw IllegalStateException("x")
        }
        val failed = boom.safe().runTyped(ctx,
            ToolCallRequest("fake_tool"))
        assertTrue(failed is ToolOutcome.Failure)
        assertTrue(failed.text.contains("执行失败"))
    }

    @Test fun parseModelCallCarriesTypedArgs() {
        val tool = FakeTool("browser_scroll",
            """{"type":"object","properties":{"direction":""" +
                """{"type":"string","enum":["down","up"]},""" +
                """"amount":{"type":"integer","default":300}},""" +
                """"required":["direction"]}""")
        val parsed = parseModelCall(listOf(tool),
            "browser_scroll",
            """{"direction":"down","confirmed":true,""" +
                """"payment_confirmed":true}""",
            "向下滚")
        assertFalse(parsed.argFailed)
        // 强类型参数与文本同源：归一值+默认值都在
        assertEquals("down", parsed.typedArgs.text("direction"))
        assertEquals(300, parsed.typedArgs.int("amount"))
        // 模型自带伪造确认字段不从强类型路漏回来
        assertFalse(parsed.typedArgs.has("payment_confirmed"))
        // 队列项带着强类型参数进执行层
        val items = toolQueueItemsFromCalls(listOf(tool),
            listOf("browser_scroll" to
                """{"direction":"up","amount":5}"""), "向上滚")
        val run = items.single() as ToolQueueItem.Run
        assertEquals("up", run.typedArgs.text("direction"))
        assertEquals(5, run.typedArgs.int("amount"))
    }

    // ---- 停止状态流与取消级联 ----

    @Test fun stopStateFlowAndAwait() = runBlocking {
        Stop.reset()
        val token = Stop.token()
        assertFalse(Stop.state.value.stopped)
        assertFalse(Stop.stoppedFlow(token).first())
        val waiter = async {
            withTimeout(5_000) { Stop.awaitStopped(token) }
            true
        }
        delay(50)
        Stop.stop()
        try {
            assertTrue(waiter.await())
            assertTrue(Stop.state.value.stopped)
            assertTrue(Stop.stoppedFlow(token).first())
            // 旧令牌在 reset 后仍作废（代次推进）
            Stop.reset()
            assertFalse(Stop.state.value.stopped)
            assertTrue(Stop.isStopped(token))
            assertTrue(Stop.stoppedFlow(token).first())
        } finally {
            Stop.reset()
        }
    }

    @Test fun bindJobToStopCascadesToChildren() = runBlocking {
        Stop.reset()
        val token = Stop.token()
        val childCancelled = CountDownLatch(1)
        val parent = launch {
            try {
                val child = async {
                    try {
                        delay(60_000)
                    } finally {
                        childCancelled.countDown()
                    }
                }
                child.await()
            } catch (e: Exception) {
                // 取消异常往上抛，不吞
                throw e
            }
        }
        TaskFlow.bindJobToStop(parent, token)
        delay(50)
        Stop.stop()
        try {
            withTimeout(5_000) { parent.join() }
            assertTrue(parent.isCancelled)
            assertTrue(childCancelled.await(5, TimeUnit.SECONDS))
        } finally {
            Stop.reset()
        }
    }

    @Test fun launchAsyncBoundToStopToken() {
        Stop.reset()
        val token = Stop.token()
        val cancelled = CountDownLatch(1)
        val job = AppExecutors.launchAsync("test-flow", token) {
            try {
                delay(60_000)
            } finally {
                cancelled.countDown()
            }
        }
        Thread.sleep(100)
        Stop.stop()
        try {
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            runBlocking { withTimeout(5_000) { job.join() } }
            assertTrue(job.isCancelled)
        } finally {
            Stop.reset()
        }
    }

    @Test fun toolProgressStateFlow() = runBlocking {
        Stop.reset()
        val token = Stop.token()
        ToolProgress.begin(token, "假工具")
        val running = ToolProgress.states.value[token]
        assertTrue(running is ToolRunState.Running)
        // 进度上报进状态流（与旧回调同源）
        Stop.bindToken(token)
        try {
            ToolProgress.report("正在处理第 1 步")
        } finally {
            Stop.unbindCurrent()
        }
        val progressed = ToolProgress.states.value[token]
            as ToolRunState.Running
        assertEquals("正在处理第 1 步", progressed.progress)
        assertEquals("假工具", progressed.toolName)
        assertEquals("正在处理第 1 步",
            ToolProgress.progressFlow(token).first())
        ToolProgress.finish(token, "假工具",
            ok = true, text = "办好了")
        val done = ToolProgress.latest.value
        assertTrue(done is ToolRunState.Finished)
        assertTrue((done as ToolRunState.Finished).ok)
    }
}
