package com.xlm.aperiolite

import com.xlm.aperiolite.core.TaskRecord
import com.xlm.aperiolite.data.ChatPage
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.capJsonStrings
import com.xlm.aperiolite.data.chatPageToJson
import com.xlm.aperiolite.data.inferProfileName
import com.xlm.aperiolite.data.parseChatPageObj
import com.xlm.aperiolite.data.parseHistory
import com.xlm.aperiolite.data.parseWorkPages
import com.xlm.aperiolite.data.taskLogLines
import com.xlm.aperiolite.ui.FloatingTaskNotification
import com.xlm.aperiolite.ui.ReplyChunkCache
import com.xlm.aperiolite.ui.httpErrorText
import com.xlm.aperiolite.ui.learningJson
import com.xlm.aperiolite.ui.parseLearning
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 技术点1-2 本地攒批回归锁（2026-12-23，未构建）：
 * 1) 静默 catch 清理——真静默（空 catch/丢弃 runCatching/
 *    只跳出无留痕）清零，只剩日志层自身与崩溃路径两处
 *    有意保留；有回退值的 catch (_: 设棘轮上限防新增。
 * 2) 巨型文件安全拆分——纯逻辑外抽后行为不变；三巨型
 *    文件行数设上限防再膨胀（只许变短，改哪块拆哪块）。
 */
class TechPoint12Test {

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    @Test fun noSilentCatchOutsideIntentional() {
        val emptyCatch = Regex(
            "catch\\s*\\(\\s*_\\s*:\\s*(Exception|Throwable)" +
                "\\s*\\)\\s*\\{\\s*\\}")
        var underscoreCatch = 0
        val offenders = mutableListOf<String>()
        mainSrc().walkTopDown()
            .filter { it.extension == "kt" }
            .forEach { f ->
                val text = f.readText()
                underscoreCatch += Regex("catch\\s*\\(\\s*_:")
                    .findAll(text).count()
                // AppLog 自身失败无处可记，是唯一允许的空 catch
                if (f.name != "AppLog.kt" &&
                    emptyCatch.containsMatchIn(text))
                    offenders += f.name + ":emptyCatch"
            }
        assertTrue("空 catch 残留: $offenders", offenders.isEmpty())
        // 剩余 catch (_: 都是有回退值的刻意降级（解析默认/
        // 探测失败回 false 等），2026-12-23 实测 260 处；
        // 2026-12-24 修复批4：Backup.kt 9 处改走
        // AppLog.swallowed 留痕（回退值不变），棘轮降到 251。
        // 棘轮只许降不许升，新增静默吞先过 AppLog.swallowed。
        assertTrue("catch (_: 增至 $underscoreCatch，超过棘轮 251",
            underscoreCatch <= 251)
    }

    @Test fun giantFilesDoNotGrowBack() {
        fun lines(rel: String) =
            File(mainSrc(), rel).readLines().size
        // 拆分后实测（2026-12-24）：MainActivity 12424 /
        // FloatingDot 3699 / Store 3697，上限不抬。
        // 留少量余量给正常小改，大块新增请先拆。
        assertTrue(lines("java/com/xlm/aperiolite/ui/" +
            "MainActivity.kt") <= 19700)
        assertTrue(lines("java/com/xlm/aperiolite/ui/" +
            "FloatingDot.kt") <= 3850)
        assertTrue(lines("java/com/xlm/aperiolite/data/" +
            "Store.kt") <= 3760)
        // 外抽文件真在，不是空架子
        for (rel in listOf(
            "java/com/xlm/aperiolite/ui/MainPureHelpers.kt",
            "java/com/xlm/aperiolite/ui/FloatingTaskNotification.kt",
            "java/com/xlm/aperiolite/data/StoreCodecs.kt")) {
            assertTrue(rel, File(mainSrc(), rel).length() > 1000)
        }
    }

    @Test fun httpErrorTextKeepsMeaningAndRedacts() {
        assertTrue(httpErrorText(401).contains("密钥不对"))
        assertTrue(httpErrorText(429).contains("额度"))
        assertTrue(httpErrorText(503).contains("服务暂时"))
        val withDetail = httpErrorText(400,
            """{"error":{"message":"bad model sk-1234567890abcdef"}}""")
        assertTrue(withDetail.contains("bad model"))
        assertTrue("密钥形状不许原样上屏",
            "sk-1234567890abcdef" !in withDetail)
        // 非 JSON detail 走脱敏兜底，不崩
        assertTrue(httpErrorText(400, "plain failure")
            .contains("plain failure"))
    }

    @Test fun learningJsonRoundTripAndBadInput() {
        val rec = TaskRecord("web_search", "查天气", true,
            "ok", 123L, appPackage = "com.x", domain = "info",
            verified = true, confidence = 3, misuseCount = 1,
            enabled = false, lastVerifiedAt = 456L)
        assertEquals(listOf(rec), parseLearning(learningJson(listOf(rec))))
        assertTrue(parseLearning("not json").isEmpty())
        assertTrue(parseLearning("[]").isEmpty())
    }

    @Test fun replyChunkCacheReusesDoneChunks() {
        val cache = ReplyChunkCache()
        val head = "段".repeat(800) + "\n"
        val first = cache.chunksFor(head + "尾巴一")
        assertTrue(first.size >= 2)
        assertEquals(head + "尾巴一", first.joinToString(""))
        val second = cache.chunksFor(head + "尾巴一二三")
        // 已完成段落同一实例复用，Compose 跳过重排
        assertSame(first[0], second[0])
        assertEquals(head + "尾巴一二三", second.joinToString(""))
        // 短文本单段、原文不变
        assertEquals(listOf("短"), ReplyChunkCache().chunksFor("短"))
    }

    @Test fun storeCodecsPureLogic() {
        assertEquals("智谱",
            inferProfileName("https://open.bigmodel.cn/api"))
        assertEquals("我的模型",
            inferProfileName("https://example.com/v1"))
        // 对话页往返
        val page = ChatPage(7L, "标题", 99L,
            listOf(Msg("user", "你好"), Msg("assistant", "在")),
            renamed = true)
        val back = parseChatPageObj(chatPageToJson(page))
        assertEquals(7L, back?.id)
        assertEquals("标题", back?.title)
        assertEquals(listOf("你好", "在"), back?.msgs?.map { it.text })
        assertEquals(true, back?.renamed)
        // 坏数据：回空 + onBadRaw 留底回调真被调
        val bad = mutableListOf<Pair<String, String>>()
        assertTrue(parseWorkPages("{bad") { k, v -> bad += k to v }
            .isEmpty())
        assertTrue(parseHistory("{bad") { k, v -> bad += k to v }
            .isEmpty())
        assertEquals(listOf("work_pages", "history"), bad.map { it.first })
        // 工作页正常解析
        val wp = parseWorkPages(
            """[{"id":3,"title":"活","created":"1月1日 10:00",""" +
                """"createdMs":1000,"context":[]}]""") { _, _ -> }
        assertEquals(listOf(3L), wp.map { it.id })
        // 任务日志行：每行一个 JSON、换行结尾
        val lines = taskLogLines(listOf("一", "二"))
        assertEquals(2, lines.count { it == '\n' })
        assertEquals("一", JSONObject(lines.lineSequence().first())
            .getString("t"))
        // 备份字符串封顶+脱敏
        val capped = capJsonStrings(JSONObject()
            .put("k", "x".repeat(600))
            .put("n", 5), 500)
        assertEquals(500, capped.getString("k").length)
        assertEquals(5, capped.getInt("n"))
    }

    @Test fun taskNotificationLabelLogic() {
        assertEquals("", FloatingTaskNotification
            .labelFor(false, "", false))
        assertEquals("悬浮窗任务运行中…", FloatingTaskNotification
            .labelFor(false, "", true))
        assertEquals("任务运行中…", FloatingTaskNotification
            .labelFor(true, "  ", true))
        assertEquals("查天气", FloatingTaskNotification
            .labelFor(true, "查天气", true))
    }
}
