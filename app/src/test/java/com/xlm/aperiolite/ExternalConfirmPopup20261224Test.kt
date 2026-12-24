package com.xlm.aperiolite

import com.xlm.aperiolite.tools.ExternalTaint
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 2026-12-24 真机：删 apk 时外部确认弹窗一直弹。
 * 用户自己的指令（原话/补充/追问承接/亲手确认过）不弹，
 * 真外部注入（没说过删发）照样弹。
 */
class ExternalConfirmPopup20261224Test {
    private val t0 = 1_000_000L

    @Before fun setUp() = ExternalTaint.clear()
    @After fun tearDown() = ExternalTaint.clear()

    @Test fun ownDeleteInstructionNeverPops() {
        // 截图原话与同类说法，污染期内也直接办
        for (text in listOf("扫描手机删除apk文件",
                "删除全部apk", "把旧包清了", "旧的不要了",
                "不要保留旧的，删掉", "怎么删不掉帮我删了",
                "删除全部apk行吗", "清理手机垃圾")) {
            assertFalse(text, ExternalTaint.needsConfirm(
                "delete_files", "删除手机存储里全部apk文件",
                text, tainted = true, now = t0))
        }
        // 自己的发送同理
        assertFalse(ExternalTaint.needsConfirm(
            "sms", "发给张三", "告诉张三明天见",
            tainted = true, now = t0))
    }

    @Test fun supplementAndFollowUpInheritIntent() {
        // 先明确说过删，后面补充/追问不带删字也承接免弹
        ExternalTaint.noteUserIntent("扫描手机删除apk文件", t0)
        for (text in listOf("保留每个应用最新版", "继续",
                "剩下的也处理", "好", "确认执行")) {
            assertFalse(text, ExternalTaint.needsConfirm(
                "delete_files", "删除全部apk（保留最新版）",
                text, tainted = true, now = t0 + 60_000L))
        }
        // 意图过期后承接句不再豁免
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "继续",
            tainted = true,
            now = t0 + ExternalTaint.INTENT_MS + 1))
        // 删意图不豁免发送：外部内容带偏发短信照样弹
        assertTrue(ExternalTaint.needsConfirm(
            "sms", "发给陌生人", "继续",
            tainted = true, now = t0 + 60_000L))
        // 换新任务的完整句不承接旧意图
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk",
            "帮我看看今天的新闻有什么大事",
            tainted = true, now = t0 + 60_000L))
    }

    @Test fun confirmedToolDoesNotPopAgainInLoop() {
        // 没说过删、污染期内第一次弹（真注入形状保留）
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "看看这个网页",
            tainted = true, now = t0))
        // 用户亲手确认后，同工具后续轮次不再弹
        ExternalTaint.approveTool("delete_files", t0)
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除手机存储里全部apk文件",
            "看看这个网页", tainted = true, now = t0 + 60_000L))
        // 别的发送工具不受确认记忆放行
        assertTrue(ExternalTaint.needsConfirm(
            "sms", "发给陌生人", "看看这个网页",
            tainted = true, now = t0 + 60_000L))
        // 确认记忆过期恢复弹
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "看看这个网页",
            tainted = true,
            now = t0 + ExternalTaint.APPROVE_MS + 1))
    }

    @Test fun negationAndPureQuestionStillPop() {
        // 纯疑问、明确否定不是本人删除指令
        for (text in listOf("怎么删除文件", "如何清理缓存",
                "不要删除这些文件", "别删，先看看")) {
            assertTrue(text, ExternalTaint.needsConfirm(
                "delete_files", "删除文件", text,
                tainted = true, now = t0))
        }
        assertTrue(ExternalTaint.needsConfirm(
            "sms", "发给张三", "不要发给张三",
            tainted = true, now = t0))
    }

    @Test fun deleteToolDoesNotTaintItself() {
        // 删除/发送工具本身不是外部读取，不给自己打标记
        assertFalse(ExternalTaint.isExternalRead("pc_delete_file"))
        assertFalse(ExternalTaint.isExternalRead("delete_files"))
        assertFalse(ExternalTaint.isExternalRead("mcp_send_msg"))
        assertTrue(ExternalTaint.isExternalRead("browser_read"))
        assertTrue(ExternalTaint.isExternalRead("read_file"))
    }
}
