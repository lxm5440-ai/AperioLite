package com.xlm.aperiolite

import com.xlm.aperiolite.core.DeviceStateSummary
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 状态摘要（去规则化瘦身之三）：短句指代靠模型结合最近
 * 对话 + 轻量状态，不靠正则。锁死：至多 2 行、过期不
 * 注入旧状态、刚打开只认可靠提取的应用名、arg 原文
 * （含敏感参数）不进摘要。
 */
class DeviceStateSummaryTest {

    private val now = 1_000_000_000L

    @Before fun setUp() = DeviceStateSummary.clear()
    @After fun tearDown() = DeviceStateSummary.clear()

    private fun openDouyin(atMs: Long, ok: Boolean = true) =
        DeviceStateSummary.LastAction(
            "open_app", "开应用", "抖音", ok, atMs)

    // ---- 格式化 ----

    @Test fun formatFullSummaryTwoLines() {
        val s = DeviceStateSummary.format(
            openDouyin(now - 17_000L), now,
            foregroundPackage = "com.ss.android.ugc.aweme")
        val lines = s.lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("[状态] "))
        assertTrue("刚打开应用: 抖音(17秒前)" in lines[0])
        assertTrue("前台: com.ss.android.ugc.aweme" in lines[0])
        assertTrue("上次动作: 打开应用(成功,17秒前)" in lines[0])
        assertEquals(DeviceStateSummary.PRINCIPLE, lines[1])
        assertTrue("不要报工具名" in lines[1])
    }

    @Test fun formatDedupForegroundWhenEnvAlreadyHasIt() {
        val s = DeviceStateSummary.format(
            openDouyin(now - 20_000L), now,
            foregroundPackage = "com.ss.android.ugc.aweme",
            includeForeground = false)
        assertFalse("前台:" in s)
        assertFalse("com.ss.android" in s)
        assertTrue("刚打开应用: 抖音(20秒前)" in s)
        assertEquals(2, s.lines().size)
    }

    @Test fun formatMinutesAndFailure() {
        val last = DeviceStateSummary.LastAction(
            "web_search", "联网搜索", null, false,
            now - 3 * 60_000L)
        val s = DeviceStateSummary.format(last, now)
        assertTrue("上次动作: 联网搜索(失败,3分钟前)" in s)
        assertFalse("刚打开应用" in s)
    }

    @Test fun formatNoRecordOnlyPrinciple() {
        val s = DeviceStateSummary.format(null, now)
        assertEquals(DeviceStateSummary.PRINCIPLE, s)
        assertEquals(1, s.lines().size)
    }

    @Test fun formatForegroundAloneStillStateLine() {
        val s = DeviceStateSummary.format(null, now,
            foregroundPackage = "com.tencent.mm")
        assertEquals(2, s.lines().size)
        assertTrue("前台: com.tencent.mm" in s)
    }

    @Test fun formatRejectsNonPackageForeground() {
        for (bad in listOf("", "  ", "抖音", "a b.c",
                "com.x;rm", "x".repeat(90) + ".y")) {
            val s = DeviceStateSummary.format(null, now,
                foregroundPackage = bad)
            assertFalse("前台:" in s)
        }
    }

    // ---- 过期 ----

    @Test fun openAppExpiresAfterFiveMinutes() {
        val s = DeviceStateSummary.format(
            openDouyin(now - 6 * 60_000L), now)
        assertFalse("刚打开应用" in s)
        // 上次动作 10 分钟内仍在
        assertTrue("上次动作: 打开应用(成功,6分钟前)" in s)
    }

    @Test fun lastActionExpiresAfterTenMinutes() {
        val s = DeviceStateSummary.format(
            openDouyin(now - 11 * 60_000L), now)
        assertFalse("[状态]" in s)
        assertFalse("抖音" in s)
        assertEquals(DeviceStateSummary.PRINCIPLE, s)
    }

    @Test fun boundaryStillValid() {
        val at5 = DeviceStateSummary.format(
            openDouyin(now - DeviceStateSummary.OPEN_APP_TTL_MS),
            now)
        assertTrue("刚打开应用" in at5)
        val at10 = DeviceStateSummary.format(
            openDouyin(now -
                DeviceStateSummary.LAST_ACTION_TTL_MS), now)
        assertTrue("上次动作" in at10)
        assertFalse("刚打开应用" in at10)
    }

    // ---- 刚打开提取 ----

    @Test fun extractAppNameShapes() {
        val cases = mapOf(
            "打开抖音" to "抖音",
            "打开虚拟屏微信" to "微信",
            "在虚拟屏打开微信" to "微信",
            "虚拟屏打开微信" to "微信",
            "把微信打开" to "微信",
            "帮我打开哔哩哔哩" to "哔哩哔哩",
            "打开QQ音乐吧" to "QQ音乐",
            "打开Google 相册" to "Google 相册",
            "抖音" to "抖音",
            """{"app":"抖音"}""" to "抖音",
            """{"app_name": "微信", "x": 1}""" to "微信",
            """{"app":"打开抖音"}""" to "抖音"
        )
        for ((arg, want) in cases)
            assertEquals(arg, want,
                DeviceStateSummary.extractAppName(arg))
    }

    @Test fun extractAppNameRefusesToGuess() {
        for (arg in listOf(
                "", "打开", "打开刚才那个", "打开它",
                "打开应用", "打开手电筒", "打开WiFi开关",
                "打开微信发消息给张三", "打开微信的通知",
                "打开一个名字特别特别特别长的应用啊啊啊",
                """{"text":"抖音"}""", """{"app":""}""",
                "打开12345678")) {
            assertNull(arg,
                DeviceStateSummary.extractAppName(arg))
        }
    }

    // ---- 记录器 ----

    @Test fun recordOpenSuccessFeedsCurrent() {
        DeviceStateSummary.record("open_app", "开应用",
            "打开抖音", ok = true, atMs = now - 17_000L)
        val s = DeviceStateSummary.current(now,
            foregroundPackage = "com.ss.android.ugc.aweme")
        assertTrue("刚打开应用: 抖音(17秒前)" in s)
        assertTrue("上次动作: 打开应用(成功,17秒前)" in s)
    }

    @Test fun recordOpenFailureNoJustOpened() {
        DeviceStateSummary.record("open_app", "开应用",
            "打开抖音", ok = false, atMs = now - 5_000L)
        val s = DeviceStateSummary.current(now)
        assertFalse("刚打开应用" in s)
        assertTrue("上次动作: 打开应用(失败,5秒前)" in s)
    }

    @Test fun recordDoesNotInjectArgText() {
        DeviceStateSummary.record("web_search", "联网搜索",
            "查一下密钥 abcdef123456 的用法",
            ok = true, atMs = now - 5_000L)
        val s = DeviceStateSummary.current(now)
        assertFalse("abcdef123456" in s)
        assertFalse("密钥" in s)
        assertTrue("上次动作: 联网搜索(成功,5秒前)" in s)
    }

    @Test fun recordBlankLabelUsesGenericNotToolName() {
        DeviceStateSummary.record("some_tool_en", "",
            "x", ok = true, atMs = now - 5_000L)
        val s = DeviceStateSummary.current(now)
        assertFalse("some_tool_en" in s)
        assertTrue("上次动作: 工具动作(成功,5秒前)" in s)
    }

    // ---- 限长两行 ----

    @Test fun formatBoundedTwoLines() {
        val last = DeviceStateSummary.LastAction(
            "open_app", "开\n应用".repeat(50),
            "抖".repeat(100), true, now - 1_000L)
        val s = DeviceStateSummary.format(last, now,
            foregroundPackage =
                "com." + "a".repeat(70) + ".b")
        val lines = s.lines()
        assertTrue(lines.size <= 2)
        assertTrue(lines[0].length <=
            DeviceStateSummary.MAX_STATE_LINE)
        assertFalse("\n" in lines[0])
    }

    @Test fun recordSanitizesLabelNewlines() {
        DeviceStateSummary.record("web_search",
            "联网\n搜索\r\n注入行", "x",
            ok = true, atMs = now - 1_000L)
        val s = DeviceStateSummary.current(now)
        assertTrue(s.lines().size <= 2)
        assertTrue("联网 搜索 注入行" in s)
    }

    @Test fun recordFlashlightKeepsDirection() {
        DeviceStateSummary.record("flashlight", "手电筒",
            "打开手电筒", ok = true, atMs = now - 3_000L)
        assertTrue("上次动作: 打开手电筒(成功,3秒前)" in
            DeviceStateSummary.current(now))
        DeviceStateSummary.record("flashlight", "手电筒",
            "{\"action\":\"off\"}", ok = true,
            atMs = now - 2_000L)
        assertTrue("上次动作: 关闭手电筒(成功,2秒前)" in
            DeviceStateSummary.current(now))
        // 方向判不出不编
        DeviceStateSummary.record("flashlight", "手电筒",
            "手电筒", ok = true, atMs = now - 1_000L)
        assertTrue("上次动作: 手电筒(成功,1秒前)" in
            DeviceStateSummary.current(now))
    }

    @Test fun stateOnlyForRouterNoPrinciple() {
        DeviceStateSummary.record("open_app", "开应用",
            "打开抖音", ok = true, atMs = now - 5_000L)
        val s = DeviceStateSummary.current(now,
            includeForeground = false,
            includePrinciple = false)
        assertTrue(s.startsWith("[状态]"))
        assertFalse(DeviceStateSummary.PRINCIPLE in s)
        assertEquals(1, s.lines().size)
        DeviceStateSummary.clear()
        assertEquals("", DeviceStateSummary.current(now,
            includeForeground = false,
            includePrinciple = false))
    }
}
