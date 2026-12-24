package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.formatToolQueueResults
import com.xlm.aperiolite.tools.isPureReadTool
import com.xlm.aperiolite.tools.toolExecutionLock
import com.xlm.aperiolite.tools.toolExecutionReadLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 性能并发批（第3批）回归锁（本地攒批，未构建未升版）：
 * ①非强一致 commit 改 apply、关键强一致保留；
 * ②工具读写锁纯只读判定与读读并发、全只读队列持读锁；
 * ③compactResultForModel 6000 头尾截断真接线到喂模型汇总；
 * ④Compose 列表 contentType/remember take/chunked 不回退。
 */
class PerfBatch3Test {

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    private fun src(rel: String): String =
        File(mainSrc(), "java/com/xlm/aperiolite/$rel").readText()

    private class FakeTool(
        override val nameEn: String,
        override val risk: Risk = Risk.SAFE
    ) : Tool {
        override val name = nameEn
        override val description = ""
        override val paramsSchema = "{}"
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String) =
            ToolResult(true, "ok")
    }

    @Test fun pureReadClassificationDoubleGuard() {
        // 纯只读：SAFE 且名字无写动作、不改真数据
        assertTrue(isPureReadTool(FakeTool("battery_info")))
        assertTrue(isPureReadTool(FakeTool("web_search")))
        // 写动作名/改真数据/导航/危险一律不算纯只读
        assertFalse(isPureReadTool(FakeTool("write_file")))
        assertFalse(isPureReadTool(FakeTool("delete_files")))
        assertFalse(isPureReadTool(FakeTool("open_app")))
        assertFalse(isPureReadTool(FakeTool("terminal")))
        assertFalse(isPureReadTool(
            FakeTool("battery_info", Risk.CONFIRM)))
        assertFalse(isPureReadTool(
            FakeTool("script_run", Risk.SAFE)))
    }

    @Test fun readLockConcurrentWriteExcluded() {
        // 持读锁时另一线程读锁立刻拿到（读读并发，
        // 只读不排在只读后面），写锁拿不到（写独占）
        assertTrue(toolExecutionReadLock.tryLock(
            1, TimeUnit.SECONDS))
        try {
            var readOk = false
            var writeOk = true
            val t = Thread {
                readOk = toolExecutionReadLock.tryLock(
                    1, TimeUnit.SECONDS)
                if (readOk) toolExecutionReadLock.unlock()
                writeOk = toolExecutionLock.tryLock(
                    100, TimeUnit.MILLISECONDS)
                if (writeOk) toolExecutionLock.unlock()
            }
            t.start(); t.join(5000)
            assertTrue("读读应并发", readOk)
            assertFalse("写应被读锁挡住", writeOk)
        } finally {
            toolExecutionReadLock.unlock()
        }
        // 全只读队列持读锁、付款确认件不进读锁队列
        val queue = src("tools/ToolQueue.kt")
        assertTrue(queue.contains("toolExecutionReadLock"))
        assertTrue(queue.contains(
            "!paymentConfirmNeeded(it.tool, it.arg)"))
        assertTrue(queue.contains("queueLock.tryLock"))
        assertTrue(queue.contains("queueLock.unlock()"))
    }

    @Test fun modelSummaryCompactedHeadTail6000() {
        // 喂模型预算放宽到 24000：20000 字结果整段给模型，
        // 不再 6000 砍中间；给用户看保留 8000 只截头
        val long = "开头结论" + "x".repeat(20000) + "结尾说明"
        val model = formatToolQueueResults(
            listOf(Triple("查文件", true, long)),
            forModel = true)
        assertTrue(model.length in 20000..24000)
        assertFalse("中间省略" in model)
        assertTrue(model.startsWith("开头结论"))
        assertTrue(model.endsWith("结尾说明"))
        val screen = formatToolQueueResults(
            listOf(Triple("查文件", true, long)))
        assertTrue(screen.length in 6001..8100)
        assertFalse("中间省略" in screen)
    }

    @Test fun nonCriticalCommitBecameApplyCriticalKept() {
        val store = src("data/Store.kt")
        // 模型角色绑定（设置映射）两处改 apply+回读
        assertFalse(store.contains(
            "ModelRoles.encode(next)).commit()"))
        assertFalse(store.contains(
            "bindings.filterValues { it != id }))\n" +
                "                .commit()"))
        // 关键强一致保留 commit：密钥迁移/对话索引日志/
        // 记忆库/恢复整包
        assertTrue(store.contains(
            "putString(\"key_enc\", enc).remove(\"key\").commit()"))
        assertTrue(store.contains(
            "\"chat_index_journal\", journal).commit()"))
        assertTrue(store.contains(
            "putString(\"memories\", a.toString()).commit()"))
        // 自动记忆关是隐私开关，保留 commit 防丢了擅自重开
        assertTrue(store.contains(
            "putBoolean(\"auto_memory\", v).commit()"))
        // 媒体待办（防重复扣费）保留 commit
        assertTrue(src("core/MediaGen.kt")
            .contains(".commit()"))
        // 静音清标记改 apply（主线程不卡），写标记仍 commit
        val earcon = src("voice/WakeEarconMute.kt")
        assertEquals(1, earcon.split(".commit()").size - 1)
        assertTrue(earcon.contains(
            "remove(\"volume_before\").apply()"))
    }

    @Test fun composeListPerfNotRegressed() {
        val main = src("ui/MainActivity.kt")
        assertTrue(main.contains("contentType = { _, _ -> \"peer_msg\" }"))
        assertTrue(main.contains("workPages.chunked(columns)"))
        val sidebar = src("ui/SidebarContent.kt")
        // chunked/take 进 remember，不在 LazyColumn 内容里现算
        assertTrue(sidebar.contains(
            "val shortcutRows = remember(shortcuts)"))
        assertFalse(sidebar.contains(
            "itemsIndexed(shortcuts.chunked(4)"))
        assertTrue(sidebar.contains(
            "contentType = { _, _ -> \"shortcut_row\" }"))
        assertTrue(sidebar.contains("workPages.take(8)"))
        val dialogs = src("ui/AppDialogs.kt")
        assertTrue(dialogs.contains(
            "val shownFavorites = remember(favorites)"))
        assertFalse(dialogs.contains(
            "itemsIndexed(favorites.asReversed()"))
        assertTrue(dialogs.contains(
            "contentType = { _, _ -> \"favorite\" }"))
        assertTrue(dialogs.contains("val presetRows = remember"))
        val settings = src("ui/SettingsContent.kt")
        assertTrue(settings.contains("val shownModels = remember("))
        assertTrue(settings.contains("val shownMemories = remember("))
        assertTrue(settings.contains(
            "val shownQualifiers = remember("))
        assertTrue(settings.contains("val shownEntries = remember("))
        // 所有 Lazy 列表项都有 contentType（逐项计数对账）
        for (text in listOf(main, sidebar, dialogs)) {
            val items = Regex(
                """(?m)^\s*(items|itemsIndexed|item)\("""
            ).findAll(text).count()
            val typed = text.split("contentType").size - 1
            assertTrue(
                "Lazy 项 $items 应都有 contentType（现 $typed）",
                typed >= items)
        }
    }
}
