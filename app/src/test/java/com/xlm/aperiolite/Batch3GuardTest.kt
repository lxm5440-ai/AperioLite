package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgIssue
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.NodeClientAdmission
import com.xlm.aperiolite.tools.ModelCallParse
import com.xlm.aperiolite.tools.ReadAloudTtsGate
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 修复批3回归锁（本地攒批，未构建未升版）：
 * ①四组广播接收器（Tools Alarm/ReminderBoot、Workflow
 * 两个、Ap1Extra Proactive）ServiceGuard 兜底 + launch
 * 被拒记日志放行；②WorkflowReceiver 先 goAsync 再后台
 * 验令牌；③readAloudTts 串行闸；④Tools/Freefall 双读
 * 硬断言改局部变量；⑤NodeServer 并发计数与加入同锁；
 * ⑥BrowserAutomation/WorkspaceFiles/CheckpointJournal
 * 不再直写兜底，原子失败保留旧文件。
 */
class Batch3GuardTest {

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    private fun src(rel: String): String =
        File(mainSrc(), "java/com/xlm/aperiolite/$rel").readText()

    @Test fun receiversGuardedAndLaunchFailureLogged() {
        // 提醒广播已从 Tools.kt 拆到 ReminderTools.kt（同包）
        val tools = src("tools/ReminderTools.kt")
        assertTrue(tools.contains(
            "ServiceGuard.guardUnit(\"AlarmReceiver\")"))
        assertTrue(tools.contains(
            "ServiceGuard.guardUnit(\"ReminderBootReceiver\")"))
        assertTrue(tools.contains("开机恢复未执行：后台队列满被拒绝"))

        val workflow = src("tools/WorkflowTools.kt")
        assertTrue(workflow.contains(
            "ServiceGuard.guardUnit(\"WorkflowReceiver\")"))
        assertTrue(workflow.contains(
            "ServiceGuard.guardUnit(\"WorkflowBootReceiver\")"))
        assertTrue(workflow.contains("定时触发未执行：后台队列满被拒绝"))
        assertTrue(workflow.contains(
            "开机恢复排期未执行：后台队列满被拒绝"))

        val ap1 = src("tools/Ap1ExtraTools.kt")
        assertTrue(ap1.contains(
            "ServiceGuard.guardUnit(\"ProactiveReceiver\")"))
        assertTrue(ap1.contains("主动消息未执行：后台队列满被拒绝"))

        // launch 返回值都被接住检查，不再 fire-and-forget 丢结果
        for (text in listOf(tools, workflow, ap1))
            assertTrue(text.contains("val launched = AppExecutors.launch"))
    }

    @Test fun workflowReceiverGoAsyncBeforeTokenLoad() {
        val workflow = src("tools/WorkflowTools.kt")
        val receiver = workflow.substringAfter("class WorkflowReceiver")
            .substringBefore("class WorkflowBootReceiver")
        val goAsyncAt = receiver.indexOf("goAsync()")
        val launchAt = receiver.indexOf("AppExecutors.launch")
        val loadAt = receiver.indexOf("token != WorkflowPlanStore.load")
        assertTrue("goAsync 必须在验令牌读盘之前",
            goAsyncAt >= 0 && loadAt > goAsyncAt)
        assertTrue("验令牌读盘必须在后台 launch 里",
            launchAt >= 0 && loadAt > launchAt)
    }

    @Test fun readAloudGateSerializesConcurrentStarts() {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val done = CountDownLatch(12)
        val pool = Executors.newFixedThreadPool(6)
        repeat(12) {
            pool.execute {
                ReadAloudTtsGate.serial {
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { maxOf(it, now) }
                    Thread.sleep(15)
                    active.decrementAndGet()
                }
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("串行闸内同时只能有一段", 1, maxActive.get())
        // 朗读启动段与念完/出错回调都过同一把闸
        val packs = src("tools/BuiltinPacksInfo.kt")
        assertTrue(packs.contains("ReadAloudTtsGate.serial {"))
        assertTrue(packs.split("ReadAloudTtsGate.serial").size >= 4)
    }

    @Test fun noDoubleReadHardAssertInToolsAndFreefall() {
        assertFalse("Tools.kt 不许再有双读硬断言",
            src("tools/Tools.kt").contains("!!"))
        // 从 Tools.kt 拆出的两份同样不许
        assertFalse("AppLaunchTools.kt 不许再有双读硬断言",
            src("tools/AppLaunchTools.kt").contains("!!"))
        assertFalse("ReminderTools.kt 不许再有双读硬断言",
            src("tools/ReminderTools.kt").contains("!!"))
        assertFalse("FreefallPackTools.kt 不许再有双读硬断言",
            src("tools/FreefallPackTools.kt").contains("!!"))
    }

    @Test fun modelCallParseHintsUseLocalTool() {
        val tool = object : Tool {
            override val name = "查天气工具"
            override val nameEn = "weather_tool"
            override val description = ""
            override val paramsSchema = "{}"
            override val risk = Risk.SAFE
            override fun match(text: String) = false
            override fun describe(text: String) = name
            override fun run(ctx: Context, text: String) =
                ToolResult(true, "")
        }
        val failed = ModelCallParse(tool, "", listOf(
            ArgIssue("city", "missing", "城市名")))
        assertTrue(failed.retryHint.contains("weather_tool"))
        assertTrue(failed.askText.isNotBlank())
        // 工具为空时两条提示都空，不硬断言崩
        val empty = ModelCallParse(null, "", listOf(
            ArgIssue("city", "missing", "城市名")))
        assertEquals("", empty.retryHint)
        assertEquals("", empty.askText)
    }

    @Test fun nodeAdmissionCountsAndClaimsUnderSameLock() {
        val admission = NodeClientAdmission<String>(6) {
            it.substringBefore('-')
        }
        val claimed = AtomicInteger(0)
        val done = CountDownLatch(60)
        val pool = Executors.newFixedThreadPool(12)
        repeat(60) { i ->
            pool.execute {
                if (admission.tryClaim("sameIp-$i"))
                    claimed.incrementAndGet()
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        // 并发抢同一来源：恰好上限 6 个放行，不多不少
        assertEquals(6, claimed.get())
        assertEquals(6, admission.activeCount())
        // 别的来源不受影响；释放后能再进
        assertTrue(admission.tryClaim("otherIp-1"))
        val drained = admission.drain()
        assertEquals(7, drained.size)
        assertEquals(0, admission.activeCount())
        assertTrue(admission.tryClaim("sameIp-new"))
        admission.release("sameIp-new")
        assertEquals(0, admission.activeCount())
    }

    @Test fun directWriteFallbackRemovedFromThreeSites() {
        for (rel in listOf(
            "core/BrowserAutomation.kt",
            "tools/WorkspaceFiles.kt",
            "tools/CheckpointJournal.kt")) {
            assertFalse("$rel 不许再退回直写截断旧文件",
                src(rel).contains("DIRECT_WRITE"))
        }
    }

    @Test fun atomicWriteFailurePreservesOldContent() {
        val dir = Files.createTempDirectory("ap2-batch3").toFile()
        val dest = File(dir, "data.json").apply {
            writeText("旧内容", Charsets.UTF_8)
        }
        // 原子移动正常顶替
        assertTrue(AtomicFileStore.writeText(dest, "新内容"))
        assertEquals("新内容", dest.readText(Charsets.UTF_8))
        // 目标是非空目录：原子写失败报 false，旧内容原样保留、
        // 不留临时残留（直写兜底会在这里截断/毁旧文件）
        val destDir = File(dir, "target").apply {
            mkdirs(); File(this, "keep.txt").writeText("保留")
        }
        assertFalse(AtomicFileStore.writeText(destDir, "x"))
        assertEquals("保留",
            File(destDir, "keep.txt").readText(Charsets.UTF_8))
        val residue = dir.listFiles()?.map { it.name }
            ?.filter { ".tmp" in it } ?: emptyList()
        assertTrue(residue.isEmpty())
        // WorkspaceFiles 同款选项（隐藏临时文件+抛回）失败也保旧
        assertFalse(runCatching {
            AtomicFileStore.writeText(destDir, "y",
                AtomicFileStore.Options(
                    hiddenTmp = true, rethrow = true))
        }.getOrDefault(false))
        assertEquals("保留",
            File(destDir, "keep.txt").readText(Charsets.UTF_8))
    }
}
