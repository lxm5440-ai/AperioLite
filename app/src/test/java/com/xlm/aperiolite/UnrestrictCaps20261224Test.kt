package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ApCommand
import com.xlm.aperiolite.core.ApCommandLogic
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.PcProtocol
import com.xlm.aperiolite.tools.BrowserStepsTool
import com.xlm.aperiolite.tools.VideoStudioLogic
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * 2026-12-24 上限残留批回归锁（本地攒批，未构建未真机验）：
 * 浏览器多步/电脑 batch/直控指令/视频段数的旧 8 顶全部
 * 放宽为极高防失控顶（500/200/200/100），正常长任务不拦；
 * 超顶整批未执行明说，不偷偷只跑前半截。重新生成路接
 * agent loop（onOutcome 回模型），isQuestionForm 死守卫
 * 连同调用点删除（疑问交模型，只留三例外）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnrestrictCaps20261224Test {

    private val ctx: Context
        get() = RuntimeEnvironment.getApplication()

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    private fun src(rel: String): String =
        File(mainSrc(), "java/com/xlm/aperiolite/$rel").readText()

    @Test fun capsAreAntiRunawayOnly() {
        assertEquals(500, BrowserAutomation.MAX_STEPS)
        assertEquals(200, PcProtocol.BATCH_MAX)
        assertEquals(200, ApCommandLogic.MAX_COMMANDS)
        assertEquals(100, VideoStudioLogic.MAX_SEGMENTS)
        // 工具描述不许再写旧 8 顶误导模型自我设限
        val desc = BrowserStepsTool().description
        assertTrue(desc.contains("500"))
        assertFalse(desc.contains("最多 8"))
        assertTrue(PcProtocol.TEXT_SHAPES["batch"]!!
            .contains("200"))
        assertFalse(PcProtocol.TEXT_SHAPES["batch"]!!
            .contains("最多8"))
    }

    @Test fun browserStepsOverCapRejectedWhole() {
        val steps = JSONArray()
        repeat(BrowserAutomation.MAX_STEPS + 1) {
            steps.put(JSONObject().put("action", "read"))
        }
        val out = BrowserAutomation.executeSteps(ctx, steps)
        assertFalse(out.ok)
        assertTrue(out.text.contains("防失控顶"))
        assertTrue(out.text.contains("整批未执行"))
        // 空清单仍明说，不假成功
        assertFalse(BrowserAutomation.executeSteps(
            ctx, JSONArray()).ok)
    }

    @Test fun apCommandNineAndTwoHundredOk() {
        fun task(n: Int): JSONObject {
            val arr = JSONArray()
            repeat(n) {
                arr.put(JSONObject().put("tool", "datetime")
                    .put("args", JSONObject()))
            }
            return JSONObject()
                .put("id", "cmd-cap").put("type", ApCommand.TYPE)
                .put("v", 1).put("status", ApCommand.STATUS_PENDING)
                .put("at", 1_800_000_000_000L)
                .put("commands", arr)
        }
        // 旧顶 8 之上照常认（9 件、200 件）
        assertEquals("", ApCommandLogic.invalidReason(task(9)))
        assertEquals("", ApCommandLogic.invalidReason(task(200)))
        assertEquals(200, ApCommandLogic.commands(task(200)).size)
        // 超防失控顶整条未执行明说
        val over = ApCommandLogic.invalidReason(task(201))
        assertTrue(over.contains("防失控顶"))
        assertTrue(over.contains("未执行"))
    }

    @Test fun regenLoopWiredAndDeadGuardGone() {
        val regen = src("ui/AppDialogsPart2.kt")
        // 重新生成：队列结果经 onOutcome 回模型继续，
        // 不是汇总直接终局；终局仍追加变体
        assertTrue(regen.contains("onOutcome = { outcome ->"))
        assertTrue(regen.contains("planToolLoopNext("))
        // 重新生成经统一的 regenLoopReturn 路由：支持纯聊天模型
        // 自动选工具模型，也保留聊天模型原生工具调用路径。
        assertTrue(regen.contains("regenLoopReturn = {"))
        assertTrue(regen.contains("regenLoopReturn(plan.summary"))
        assertTrue(regen.contains("else regenChat(extraHint"))
        assertTrue(regen.contains("withVariantAppended"))
        // 死守卫函数与调用点全删（注释提及不算调用）
        val router = src("core/DirectRouter.kt")
        assertFalse(router.contains("fun isQuestionForm"))
        for (rel in listOf("tools/Tools.kt",
                "tools/BrowserAutomationTools.kt",
                "tools/PluginFileIo.kt",
                "tools/ImageEditTools.kt",
                "tools/VideoWatermarkTools.kt",
                "tools/ImageEditLama.kt",
                "tools/CodePreviewTools.kt",
                "tools/BuiltinPluginMatch.kt",
                "tools/AppLaunchTools.kt")) {
            assertFalse(rel, src(rel).contains("isQuestionForm("))
        }
        assertFalse(src("tools/BuiltinPluginMatch.kt")
            .contains("QUESTION_BLOCKED_TOOLS"))
    }
}
