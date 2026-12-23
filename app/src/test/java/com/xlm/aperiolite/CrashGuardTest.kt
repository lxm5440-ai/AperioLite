package com.xlm.aperiolite

import com.xlm.aperiolite.core.ServiceGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * 崩溃类修复本地攒批回归锁（2026-12-23，未构建）：
 * v183 底部窗用两次后系统弹「Aperio 意外停止」清缓存。
 * 锁四件事：①每进程装 CrashLog（Application 注册）；
 * ②服务/悬浮窗/助手面板入口有兜底；③前台服务早退分支
 * 先进前台；④巨型文件行数上限不抬（FloatingDot 仍在
 * TechPoint12Test 的 3850 内，本批只加薄包装）。
 */
class CrashGuardTest {

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    private fun src(rel: String): String =
        File(mainSrc(), "java/com/xlm/aperiolite/$rel").readText()

    @Test fun guardReturnsFallbackOnException() {
        assertEquals(7, ServiceGuard.guard("t", 7) {
            throw IllegalStateException("boom")
        })
        assertEquals(3, ServiceGuard.guard("t", 7) { 3 })
    }

    @Test fun guardDoesNotSwallowError() {
        try {
            ServiceGuard.guard("t", 7) {
                throw OutOfMemoryError("oom")
            }
            fail("Error 不许被兜底吞掉")
        } catch (e: OutOfMemoryError) {
            // 预期：OOM 原样上抛
        }
    }

    @Test fun applicationInstallsCrashLogEveryProcess() {
        val manifest = File(mainSrc(),
            "AndroidManifest.xml").readText()
        assertTrue(manifest.contains(
            "android:name=\".core.ApApplication\""))
        val app = src("core/ApApplication.kt")
        assertTrue(app.contains("attachBaseContext"))
        assertTrue(app.contains("installCrashLog"))
        // 服务进程也装：无障碍/通知监听/助手会话入口
        assertTrue(src("tools/AccessServices.kt")
            .contains("installCrashLog"))
        assertTrue(src("ui/CircleTranslate.kt")
            .contains("installCrashLog"))
    }

    @Test fun serviceEntriesGuarded() {
        for (rel in listOf(
            "ui/FloatingDot.kt", "ui/VirtualScreen.kt",
            "ui/CircleTranslate.kt", "ui/AssistPanel.kt",
            "voice/WakeService.kt",
            "voice/CallKeepAliveService.kt",
            "core/NodeService.kt")) {
            val text = src(rel)
            assertTrue("$rel 入口缺 ServiceGuard 兜底",
                text.contains("ServiceGuard.guard"))
        }
    }

    @Test fun foregroundBeforeEarlyExit() {
        // 通话保活/节点：先进前台再走无通话/停止早退，
        // 不再裸 stopSelf 等系统到点崩进程
        for (rel in listOf("voice/CallKeepAliveService.kt",
            "core/NodeService.kt")) {
            val text = src(rel)
            val fg = text.indexOf("startForegroundGuarded")
            val stop = text.indexOf("stopSelf()")
            assertTrue("$rel 未先进前台", fg >= 0 && fg < stop)
        }
        // 底部窗进前台失败立刻停服，不挂着等崩
        assertTrue(src("ui/FloatingDot.kt").contains(
            "if (!wakeForeground) { stopSelf()"))
    }

    @Test fun windowOpsTolerantAndNoHalfState() {
        assertTrue(src("ui/VirtualScreen.kt")
            .contains("safeAddView"))
        assertTrue(src("ui/CircleTranslate.kt")
            .contains("safeAddView"))
        // 加窗失败清半截引用，第二次唤起不走假实例
        assertTrue(src("ui/FloatingDot.kt").contains(
            "root = null; orb = null; panel = null"))
    }

    @Test fun recognizerAndTtsCallbacksGuarded() {
        val voice = src("voice/Voice.kt")
        assertTrue(voice.contains("safePartial"))
        assertTrue(voice.contains("safeFinal"))
        // 识别器主线程约束：非主线程转投
        assertTrue(voice.contains("Looper.getMainLooper()"))
        assertTrue(src("voice/WakeService.kt")
            .contains("onResultsInner"))
    }

    @Test fun giantFileCapsNotRaised() {
        val tech = File(mainSrc().parentFile,
            "test/java/com/xlm/aperiolite/TechPoint12Test.kt")
            .readText()
        assertTrue(tech.contains("<= 3850"))
        assertTrue(tech.contains("<= 19700"))
        val dot = File(mainSrc(),
            "java/com/xlm/aperiolite/ui/FloatingDot.kt")
            .readLines().size
        assertTrue("FloatingDot $dot 行超上限", dot <= 3850)
    }
}
