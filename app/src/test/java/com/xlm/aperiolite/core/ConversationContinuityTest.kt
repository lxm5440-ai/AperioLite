package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.Msg
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationContinuityTest {
    @Test
    fun detectsEllipticalFollowUpsWithoutMatchingCompleteCommands() {
        assertTrue(ConversationContinuity.isShortFollowUp("继续"))
        assertTrue(ConversationContinuity.isShortFollowUp("第二个也处理"))
        assertTrue(ConversationContinuity.isShortFollowUp("还是不行"))
        assertTrue(ConversationContinuity.isShortFollowUp("按刚才的方式"))
        assertFalse(ConversationContinuity.isShortFollowUp("打开微信"))
        assertFalse(ConversationContinuity.isShortFollowUp("帮我写一封邮件"))
        assertFalse(ConversationContinuity.isShortFollowUp("我也想打开设置"))
    }

    @Test
    fun buildsHintFromLatestCompleteTaskAndItsProgress() {
        val history = listOf(
            Msg("user", "帮我修复 AP 主聊天键盘问题"),
            Msg("assistant", "已检查 Manifest，adjustResize 已配置；还需补焦点恢复。"),
            Msg("user", "继续"),
            Msg("assistant", "正在处理焦点恢复。"),
            Msg("user", "再优化")
        )
        val hint = ConversationContinuity.buildHint(history)
        assertTrue(hint.contains("帮我修复 AP 主聊天键盘问题"))
        assertTrue(hint.contains("正在处理焦点恢复"))
        assertTrue(hint.contains("本轮原话：再优化"))
    }

    @Test
    fun aNewCompleteTaskReplacesThePreviousTaskAnchor() {
        val history = listOf(
            Msg("user", "帮我修复 AP 主聊天键盘问题"),
            Msg("assistant", "键盘焦点已检查。"),
            Msg("user", "现在帮我整理项目发布说明"),
            Msg("assistant", "发布说明已列出。"),
            Msg("user", "继续")
        )
        val hint = ConversationContinuity.buildHint(history)
        assertTrue(hint.contains("现在帮我整理项目发布说明"))
        assertFalse(hint.contains("帮我修复 AP 主聊天键盘问题"))
    }

    @Test
    fun staleTaskIsNotAttachedToANewShortMessage() {
        // 使用正的毫秒时间戳；避免模拟时间早于 Unix epoch，导致旧消息 at 为负数而被视为无时间记录。
        val now = 10_000_000_000L
        val history = listOf(
            Msg("user", "整理项目发布说明", at = now - 3 * 60 * 60 * 1000L),
            Msg("assistant", "已完成第一版。", at = now - 3 * 60 * 60 * 1000L),
            Msg("user", "继续", at = now)
        )
        assertEquals("", ConversationContinuity.buildHint(history))
    }
}
