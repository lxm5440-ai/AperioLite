package com.xlm.aperiolite

import com.xlm.aperiolite.ui.MuseShellLogic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Muse 页只剩外壳判定：标题+输入框在、消息区空白也要自愈。 */
class MuseShellLogicTest {

    @Test fun blankAndShellOnlyCountAsBroken() {
        // 整页空白
        assertTrue(MuseShellLogic.shellOnly(0))
        // 2026-12-17 真机截图：正文只剩「Muse / 继续补充 AP」
        assertTrue(MuseShellLogic.shellOnly(12))
        assertTrue(MuseShellLogic.shellOnly(
            MuseShellLogic.SHELL_MAX_TEXT))
    }

    @Test fun realConversationIsHealthy() {
        assertFalse(MuseShellLogic.shellOnly(
            MuseShellLogic.SHELL_MAX_TEXT + 1))
        // 一问一答的短对话正文也远超阈值，不误重载
        assertFalse(MuseShellLogic.shellOnly(300))
        // 探测失败（-1）不算外壳，不乱重载
        assertFalse(MuseShellLogic.shellOnly(-1))
    }
}
