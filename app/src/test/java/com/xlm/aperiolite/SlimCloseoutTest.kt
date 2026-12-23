package com.xlm.aperiolite

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.JustUsedTools
import com.xlm.aperiolite.core.SessionScope
import com.xlm.aperiolite.core.TurnMaterialStore
import com.xlm.aperiolite.tools.FreshAttachmentHolder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 瘦身收口六隐患回归锁（2026-12-23 本地攒批）：
 * 静默吞加日志、单例防串话、裸线程收敛、WebView
 * 统一构造、权限盘点、打包清本机文件（脚本另验）。
 */
class SlimCloseoutTest {

    @Before fun setUp() {
        AppLog.clear()
        SessionScope.resetForTest()
        TurnMaterialStore.clear()
        JustUsedTools.clear()
    }

    @After fun tearDown() {
        AppLog.clear()
        SessionScope.resetForTest()
        TurnMaterialStore.clear()
        JustUsedTools.clear()
    }

    @Test fun swallowedLogsOnceAndThrottlesRepeats() {
        val e = IllegalStateException("boom")
        AppLog.swallowed("测试", e, now = 1_000L)
        AppLog.swallowed("测试", e, now = 2_000L)
        AppLog.swallowed("测试", e, now = 3_000L)
        // 60 秒内同类只记一条
        assertEquals(1, AppLog.snapshot().size)
        assertTrue(AppLog.snapshot()[0].contains("忽略异常"))
        // 过了节流窗再记，并带上被节流的次数
        AppLog.swallowed("测试", e, now = 61_001L)
        assertEquals(2, AppLog.snapshot().size)
        assertTrue(AppLog.snapshot()[1].contains("节流 2 次"))
        // 不同异常不互相节流
        AppLog.swallowed("测试",
            IllegalArgumentException("other"), now = 61_002L)
        assertEquals(3, AppLog.snapshot().size)
    }

    @Test fun sessionBindFirstNoClearSwitchClears() {
        TurnMaterialStore.recordAttachedFile(
            "/storage/a.txt", now = 1_000L)
        // 首次 bind 不清场（本会话刚登记的素材不能丢）
        assertFalse(SessionScope.bind("chat-1"))
        assertEquals("/storage/a.txt",
            TurnMaterialStore.snapshot(now = 2_000L)
                .attachedFilePath)
        // 同标识重复 bind 无副作用
        assertFalse(SessionScope.bind("chat-1"))
        // 空标识不误清
        assertFalse(SessionScope.bind("  "))
        assertEquals("/storage/a.txt",
            TurnMaterialStore.snapshot(now = 2_000L)
                .attachedFilePath)
        // 真切换清场：上一对话素材不串到下一对话
        JustUsedTools.rememberSuccess(listOf("web_search"))
        assertTrue(SessionScope.bind("chat-2"))
        assertNull(TurnMaterialStore.snapshot(now = 2_000L)
            .attachedFilePath)
        assertTrue(JustUsedTools.keepNames().isEmpty())
        assertEquals(1L, SessionScope.generation())
    }

    @Test fun turnMaterialLastExpires() {
        TurnMaterialStore.recordOutput(
            "已保存到 /storage/emulated/0/Pictures/a.jpg",
            now = 10_000L)
        assertEquals("/storage/emulated/0/Pictures/a.jpg",
            TurnMaterialStore.snapshot(now = 11_000L)
                .lastImagePath)
        // 超过 last 新鲜期不再当「上一份」自动补
        assertNull(TurnMaterialStore.snapshot(
            now = 10_000L + TurnMaterialStore.LAST_FRESH_MS + 1)
            .lastImagePath)
        // 时钟回拨不让素材变新鲜
        assertNull(TurnMaterialStore.snapshot(now = 5_000L)
            .lastImagePath)
    }

    @Test fun justUsedPersistedRoundTripAndGuards() {
        SessionScope.bind("chat-1")
        val raw = JustUsedTools.encode(
            "chat-1", 100_000L, setOf("web_search", "read_file"))
        assertEquals(setOf("web_search", "read_file"),
            JustUsedTools.decodeFresh(raw, now = 101_000L))
        // 归属对不上（别的对话存的）不恢复
        val other = JustUsedTools.encode(
            "chat-9", 100_000L, setOf("web_search"))
        assertTrue(JustUsedTools.decodeFresh(other,
            now = 101_000L).isEmpty())
        // 过期不恢复
        assertTrue(JustUsedTools.decodeFresh(raw,
            now = 100_000L + JustUsedTools.PERSIST_FRESH_MS + 1)
            .isEmpty())
        // 坏数据不恢复、不抛
        assertTrue(JustUsedTools.decodeFresh("garbage",
            now = 101_000L).isEmpty())
        assertTrue(JustUsedTools.decodeFresh(null,
            now = 101_000L).isEmpty())
    }

    @Test fun freshAttachmentClockRollbackNotFresh() {
        val h = FreshAttachmentHolder("兜底")
        h.set("content://x", "x.jpg", now = 10_000L)
        assertTrue(h.hasFresh(now = 11_000L))
        assertFalse(h.hasFresh(now = 5_000L))
        assertNull(h.consume(now = 5_000L))
    }

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    @Test fun noBareThreadOrWebViewOutsideAllowlist() {
        // 裸线程只许出现在 AppExecutors 工厂与待并入的
        // MainActivity（并行拆文件批在改，见收口清单）；
        // WebView 构造只许 SafeWebView 与 MainActivity。
        val bareThread = Regex(
            "(?<![\\w.])Thread\\s*(\\{|\\()")
        val offenders = mutableListOf<String>()
        mainSrc().walkTopDown()
            .filter { it.extension == "kt" }
            .forEach { f ->
                if (f.name in setOf("AppExecutors.kt",
                        "MainActivity.kt")) return@forEach
                val text = f.readText()
                if (bareThread.containsMatchIn(text))
                    offenders += f.name + ":bareThread"
                if ("WebView(" in text &&
                    f.name != "SafeWebView.kt")
                    offenders += f.name + ":webView"
                if (Regex("catch\\s*\\(\\s*_\\s*:\\s*" +
                        "(Exception|Throwable)\\s*\\)\\s*\\{\\s*\\}")
                        .containsMatchIn(text))
                    offenders += f.name + ":emptyCatch"
            }
        assertTrue("裸线程/WebView/空catch 残留: $offenders",
            offenders.isEmpty())
    }

    @Test fun manifestPermissionAudit() {
        val m = File(mainSrc(), "AndroidManifest.xml").readText()
        // 真遗留已删：requestDismissKeyguard 不需要它
        assertFalse("DISABLE_KEYGUARD" in m)
        // 系统强制类不许误删（代码里搜不到名字也要留）
        for (perm in listOf(
            "ACCESS_NETWORK_STATE",
            "CHANGE_WIFI_MULTICAST_STATE",
            "FOREGROUND_SERVICE_MICROPHONE",
            "FOREGROUND_SERVICE_DATA_SYNC",
            "ACCESS_NOTIFICATION_POLICY",
            "PACKAGE_USAGE_STATS",
            "moe.shizuku.manager.permission.API_V23")) {
            assertTrue("清单漏声明 $perm", perm in m)
        }
        val count = Regex("uses-permission").findAll(m).count()
        assertEquals(32, count)
    }
}
