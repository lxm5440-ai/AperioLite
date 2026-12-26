package com.xlm.aperiolite

import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.ToolFailureBreaker
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 2026-12-24 真机：删 apk 时外部确认弹窗一直弹。
 * 用户自己的指令（原话/补充/追问承接/亲手确认过）不弹，
 * 真外部注入（没说过删发）照样弹。
 * 融合重写攒批：确认绑任务+参数范围替代全局时间窗——
 * 同任务不因耗时过期，换新任务旧污染/确认不串扰，
 * 超出已确认/已授权范围的扩张照样弹。
 */
class ExternalConfirmPopup20261224Test {
    private val t0 = 1_000_000L

    @Before fun setUp() = ExternalTaint.clear()
    @After fun tearDown() = ExternalTaint.clear()

    @Test fun mailSendAlwaysRequiresItsOwnExplicitApproval() {
        val args = """{"to":"user@example.com","subject":"hello","body":"test"}"""
        // 即使用户原话明确说了发送，也先展示最终邮件内容并请求单独确认。
        assertTrue(ExternalTaint.needsConfirm(
            "gmail_send_message", args, "", tainted = true, now = t0))
        assertTrue(ExternalTaint.needsConfirm(
            "outlook_send_message", args, "", tainted = true, now = t0))
        ExternalTaint.approveTool("gmail_send_message", args, t0)
        assertFalse(ExternalTaint.needsConfirm(
            "gmail_send_message", args, "", tainted = true, now = t0 + 1000))
        // Gmail 的批准不能放行 Outlook。
        assertTrue(ExternalTaint.needsConfirm(
            "outlook_send_message", args, "", tainted = true, now = t0 + 1000))
        ExternalTaint.approveTool("outlook_send_message", args, t0 + 2000)
        assertFalse(ExternalTaint.needsConfirm(
            "outlook_send_message", args, "", tainted = true, now = t0 + 3000))
        assertFalse(ExternalTaint.needsConfirm(
            "gmail_send_message", args, "", tainted = true, now = t0 + 3000))
    }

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
        // 同任务不因耗时过期：隔多久承接句仍豁免（无时间窗）
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "继续",
            tainted = true, now = t0 + 86_400_000L))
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
        ExternalTaint.approveTool("delete_files",
            "删除全部apk", t0)
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除手机存储里全部apk文件",
            "看看这个网页", tainted = true, now = t0 + 60_000L))
        // 别的发送工具不受确认记忆放行
        assertTrue(ExternalTaint.needsConfirm(
            "sms", "发给陌生人", "看看这个网页",
            tainted = true, now = t0 + 60_000L))
        // 同任务确认记忆不因耗时过期
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "看看这个网页",
            tainted = true, now = t0 + 86_400_000L))
        // 超出已确认范围（确认删 apk、参数删照片）照样弹
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部照片", "看看这个网页",
            tainted = true, now = t0 + 60_000L))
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

    @Test fun cancelledConfirmDoesNotPopOrRunAgain() {
        // 真机循环：弹确认→用户取消→模型重试又弹。
        // 取消后同类不再弹、isDeclined真（队列拒绝执行）
        ExternalTaint.declineTool("delete_files",
            "删除全部apk", t0)
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除手机存储里全部apk",
            "看看这个网页", tainted = true, now = t0 + 1000))
        assertTrue(ExternalTaint.isDeclined(
            "delete_files", "删除全部apk",
            "看看这个网页", t0 + 1000))
        // 换工具办同一件删除同样不弹不跑
        assertTrue(ExternalTaint.isDeclined(
            "terminal", "rm -rf /sdcard/*.apk",
            "看看这个网页", t0 + 1000))
        // 取消删除不拦发送的确认判定
        assertFalse(ExternalTaint.isDeclined(
            "sms", "发给张三", "看看这个网页", t0 + 1000))
        // 用户重新明确说删：解除取消，直接办不弹
        ExternalTaint.noteUserIntent("删除全部apk", t0 + 2000)
        assertFalse(ExternalTaint.isDeclined(
            "delete_files", "删除全部apk",
            "删除全部apk", t0 + 2000))
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk",
            "删除全部apk", tainted = true, now = t0 + 2000))
    }

    @Test fun approvedKindCoversToolSwitchInLoop() {
        ExternalTaint.approveTool("delete_files",
            "删除全部apk", t0)
        // loop换终端rm办同一件删除不再弹
        assertFalse(ExternalTaint.needsConfirm(
            "terminal", "rm /sdcard/a.apk",
            "看看这个网页", tainted = true, now = t0 + 1000))
        // 确认删除不放行发送
        assertTrue(ExternalTaint.needsConfirm(
            "sms", "发给陌生人", "看看这个网页",
            tainted = true, now = t0 + 1000))
    }

    @Test fun longOwnInstructionAndSupplementShapes() {
        val long = "帮我看看手机里这段时间下载的各种安装包" +
            "还有以前留下的旧版本都占了多少地方，" +
            "然后把全部apk删除只留最新版"
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", long,
            tainted = true, now = t0))
        ExternalTaint.noteUserIntent("扫描手机删除apk文件", t0)
        for (text in listOf("保留最新版其余的都处理",
                "就这些apk", "按刚才说的办")) {
            assertFalse(text, ExternalTaint.needsConfirm(
                "delete_files", "删除全部apk", text,
                tainted = true, now = t0 + 1000))
        }
    }

    @Test fun listingFilesDoesNotTaint() {
        // 评审：列文件误标污染，列完再删弹确认
        for (n in listOf("list_files", "find_file",
                "workspace_files", "file_info",
                "pc_list_files")) {
            assertFalse(n, ExternalTaint.isExternalRead(n))
        }
        // 读内容/网页/屏幕仍是外部内容
        for (n in listOf("read_file", "web_search",
                "screen", "browser_read", "read_url")) {
            assertTrue(n, ExternalTaint.isExternalRead(n))
        }
    }

    @Test fun sameToolFailsTwiceBreaks() {
        // 评审：同工具失败2次熔断，第3次不再执行
        val arg = "batch:apk:all"
        assertFalse(ToolFailureBreaker.tripped(
            "delete_files", arg, t0))
        ToolFailureBreaker.record("delete_files", arg,
            false, t0)
        assertFalse(ToolFailureBreaker.tripped(
            "delete_files", arg, t0 + 1000))
        ToolFailureBreaker.record("delete_files", arg,
            false, t0 + 1000)
        assertTrue(ToolFailureBreaker.tripped(
            "delete_files", arg, t0 + 2000))
        // 不同参数办不同事不误拦
        assertFalse(ToolFailureBreaker.tripped(
            "delete_files", "删除报告.pdf", t0 + 2000))
        // 成功清账
        ToolFailureBreaker.record("delete_files", arg,
            true, t0 + 3000)
        assertFalse(ToolFailureBreaker.tripped(
            "delete_files", arg, t0 + 3000))
        // 失败2次后用户重新明确说删（新一轮）解除熔断
        ToolFailureBreaker.record("delete_files", arg,
            false, t0 + 4000)
        ToolFailureBreaker.record("delete_files", arg,
            false, t0 + 5000)
        assertTrue(ToolFailureBreaker.tripped(
            "delete_files", arg, t0 + 6000))
        ExternalTaint.noteUserIntent("删除全部apk",
            t0 + 120_000L)
        assertFalse(ToolFailureBreaker.tripped(
            "delete_files", arg, t0 + 120_000L))
    }

    @Test fun clauseNegationAndQuestionShapes() {
        for (text in listOf("不要删新的，旧的删掉",
                "别删最新版，其他删掉",
                "可以把旧的删掉吗", "只留最新版",
                "清一下安装包", "把旧包扔了")) {
            assertFalse(text, ExternalTaint.needsConfirm(
                "delete_files", "删除旧apk", text,
                tainted = true, now = t0))
        }
        // 纯疑问/全句否定仍弹
        for (text in listOf("怎么删除文件",
                "不要删除这些文件")) {
            assertTrue(text, ExternalTaint.needsConfirm(
                "delete_files", "删除文件", text,
                tainted = true, now = t0))
        }
    }

    @Test fun taintBoundToTaskNotClock() {
        // 任务A读了网页：本任务模型删东西弹，隔多久都弹
        ExternalTaint.noteUserIntent("看看这个网页讲了什么", t0)
        ExternalTaint.mark("browser_read", t0)
        assertTrue(ExternalTaint.active(t0 + 86_400_000L))
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "看看这个网页讲了什么",
            tainted = true, now = t0 + 86_400_000L))
        // 换新任务：旧污染作废，队列带进来的旧 tainted
        // 也不串扰（新任务没读外部内容不弹注入确认）
        ExternalTaint.noteUserIntent(
            "帮我订一张明天去上海的火车票", t0 + 1000)
        assertFalse(ExternalTaint.active(t0 + 1000))
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk",
            "帮我订一张明天去上海的火车票",
            tainted = true, now = t0 + 1000))
        // 新任务里真读了外部内容：污染重新绑本任务照样弹
        ExternalTaint.mark("browser_read", t0 + 2000)
        assertTrue(ExternalTaint.active(t0 + 2000))
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk",
            "帮我订一张明天去上海的火车票",
            tainted = true, now = t0 + 2000))
        // 本人明说删：直达不弹
        ExternalTaint.noteUserIntent("把照片都删掉", t0 + 3000)
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部照片", "把照片都删掉",
            tainted = true, now = t0 + 3000))
    }

    @Test fun confirmAndIntentClearedOnNewTask() {
        // 任务A确认过删 apk、说过删意图
        ExternalTaint.noteUserIntent("扫描手机删除apk文件", t0)
        ExternalTaint.approveTool("delete_files",
            "删除全部apk", t0)
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "继续",
            tainted = true, now = t0 + 1000))
        // 换新任务后确认/意图不带过去：承接句不再豁免
        ExternalTaint.noteUserIntent(
            "帮我看看今天的新闻有什么大事", t0 + 2000)
        ExternalTaint.mark("browser_read", t0 + 2000)
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "继续",
            tainted = true, now = t0 + 2000))
    }

    @Test fun outOfScopeExpansionStillPops() {
        // 本人明说删 apk，模型扩张删照片：弹
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部照片", "删除全部apk",
            tainted = true, now = t0))
        // 本人明说告诉张三，参数发给李四：弹；发给张三直达
        assertTrue(ExternalTaint.needsConfirm(
            "sms", "发给李四说明天见", "告诉张三明天见",
            tainted = true, now = t0))
        assertFalse(ExternalTaint.needsConfirm(
            "sms", "发给张三说明天见", "告诉张三明天见",
            tainted = true, now = t0))
        // 原话没给具体范围/参数没给具体范围：本人直达不卡
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部照片", "清理手机垃圾",
            tainted = true, now = t0))
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部", "删除全部apk",
            tainted = true, now = t0))
        // 类别与扩展名同义：清安装包=删 apk、删照片=删 jpg
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除旧apk", "清一下安装包",
            tainted = true, now = t0))
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部jpg", "删除全部照片",
            tainted = true, now = t0))
        // 承接句只承接意图范围：说过删 apk，继续时删照片弹
        ExternalTaint.noteUserIntent("扫描手机删除apk文件", t0)
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部照片", "继续",
            tainted = true, now = t0 + 1000))
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删除全部apk", "继续",
            tainted = true, now = t0 + 1000))
    }

    @Test fun declinedScopeDoesNotBlockOtherScope() {
        // 取消删 apk：同范围重试不弹不跑，删照片不受连带
        // （照常弹确认而不是被取消记忆吞掉）
        ExternalTaint.declineTool("delete_files",
            "删除全部apk", t0)
        assertTrue(ExternalTaint.isDeclined(
            "delete_files", "删除手机里全部apk",
            "看看这个网页", t0 + 1000))
        assertFalse(ExternalTaint.isDeclined(
            "delete_files", "删除全部照片",
            "看看这个网页", t0 + 1000))
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删除全部照片", "看看这个网页",
            tainted = true, now = t0 + 1000))
    }
}
