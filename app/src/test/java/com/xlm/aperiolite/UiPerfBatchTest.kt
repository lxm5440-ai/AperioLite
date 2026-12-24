package com.xlm.aperiolite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 界面流畅批回归锁（2026-12-24 本地攒批，未构建）：
 * 高刷请求、交付包非调试、语音胶囊无无限动画、
 * 工作区/收藏懒列表。真机帧率靠装机验，这里只锁
 * 改动不被后续批次悄悄改回去。
 */
class UiPerfBatchTest {

    private fun root(): File = listOf(
        File("."), File("app"))
        .firstOrNull { File(it, "src/main").isDirectory }
        ?: error("module root not found")

    private fun read(rel: String): String =
        File(root(), rel).readText()

    @Test fun highRefreshRequestedOnMainWindow() {
        val main = read(
            "src/main/java/com/xlm/aperiolite/ui/MainActivity.kt")
        assertTrue(main.contains("DisplayRefresh.applyTo(this)"))
        val refresh = read(
            "src/main/java/com/xlm/aperiolite/ui/DisplayRefresh.kt")
        assertTrue(refresh.contains("preferredDisplayModeId"))
    }

    @Test fun deliveredDebugBuildIsNotDebuggable() {
        val gradle = read("build.gradle.kts")
        assertTrue(gradle.contains("isDebuggable=false"))
    }

    @Test fun noInfiniteAnimationInMainUi() {
        val main = read(
            "src/main/java/com/xlm/aperiolite/ui/MainActivity.kt")
        assertFalse(main.contains("rememberInfiniteTransition"))
    }

    @Test fun workZoneAndFavoritesAreLazy() {
        val main = read(
            "src/main/java/com/xlm/aperiolite/ui/MainActivity.kt")
        assertFalse(main.contains("openPage.context.forEach"))
        assertFalse(main.contains("favorites.asReversed().forEach"))
    }
}
