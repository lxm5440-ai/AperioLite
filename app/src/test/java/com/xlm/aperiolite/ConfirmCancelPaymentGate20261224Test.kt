package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.GateDecision
import com.xlm.aperiolite.tools.PAYMENT_CONFIRMED_MARKER
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.confirmedArgAfterUserConfirm
import com.xlm.aperiolite.tools.gateDecisionWithReason
import com.xlm.aperiolite.tools.paymentConfirmNeeded
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2026-12-24 融合核查 C 路：确认/取消/付款/注入分类。
 * 只留三例外：本人删/发直达、先列文件后删除不弹、
 * 真外部注入弹、付款终点弹且确认后真办、取消后不弹
 * 不执行、参数超确认/原话范围弹。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConfirmCancelPaymentGate20261224Test {

    @Before fun setUp() = ExternalTaint.clear()
    @After fun tearDown() = ExternalTaint.clear()

    private class FakeTool(
        override val nameEn: String,
        override val risk: Risk = Risk.CONFIRM
    ) : Tool {
        override val name = nameEn
        override val description = "说明"
        override val paramsSchema =
            """{"type":"object","properties":{"text":{"type":"string"}}}"""
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String) =
            ToolResult(true, "ok")
    }

    @Test fun ownDeleteDirectEvenAfterExternalRead() {
        // 本人明说删：读过外部内容也直达不弹，路径段
        // （Download）不进决定性范围不误弹
        ExternalTaint.noteUserIntent("删除全部apk")
        ExternalTaint.mark("browser_read")
        assertEquals(GateDecision.RUN_DIRECT,
            gateDecisionWithReason(FakeTool("delete_files"),
                "删除全部apk", "删除全部apk",
                tainted = true).first)
        assertFalse(ExternalTaint.needsConfirm("terminal",
            "rm /sdcard/Download/a.apk", "删除全部apk",
            tainted = true))
        // 本人发送直达
        assertFalse(ExternalTaint.needsConfirm("sms",
            "发给张三说明天见", "告诉张三明天见",
            tainted = true))
    }

    @Test fun listThenDeleteDoesNotPop() {
        // 先列文件后删除：列文件名不算外部内容，不污染
        ExternalTaint.noteUserIntent("看看下载目录有什么")
        assertFalse(ExternalTaint.isExternalRead("list_files"))
        ExternalTaint.mark("list_files")
        assertFalse(ExternalTaint.active())
        assertFalse(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk", "看看下载目录有什么",
            tainted = ExternalTaint.active()))
        // 本人列完明说删旧的：直达
        assertFalse(ExternalTaint.needsConfirm("delete_files",
            "删除旧apk", "列出apk然后把旧的删掉",
            tainted = true))
    }

    @Test fun trueInjectionPopsAcrossExecTools() {
        // 用户没说过删/发，读外部内容后模型动手：弹。
        // 执行类全覆盖，换工具绕不过（会话/提权/MCP/
        // HTTP DELETE/脚本/远程的 rm/delete 形状）
        ExternalTaint.noteUserIntent("看看这个网页讲了什么")
        ExternalTaint.mark("browser_read")
        val cases = listOf(
            "delete_files" to "删除全部apk",
            "sms" to "发给陌生人",
            "terminal_session" to "rm -rf /sdcard/*.apk",
            "shizuku_cmd" to "rm /sdcard/a.apk",
            "root_cmd" to "rm /sdcard/a.apk",
            "linux_env" to "rm /sdcard/a.apk",
            "ssh_remote" to "rm /home/a.apk",
            "mcp_client" to """{"action":"delete","path":"a.apk"}""",
            "mcp_stdio" to "调用工具 delete_file a.apk",
            "script_clean" to "删除全部apk",
            "http_tools" to "DELETE https://example.com/a.apk",
            "app_operate" to "点击删除",
            "pc_file_ops" to "删除全部apk")
        for ((tool, arg) in cases) {
            assertTrue(tool, ExternalTaint.isSendOrDelete(tool, arg))
            assertTrue(tool, ExternalTaint.needsConfirm(
                tool, arg, "看看这个网页讲了什么",
                tainted = true))
        }
        // 只读件参数里出现「删除」是查资料，不算删除动作
        assertFalse(ExternalTaint.isSendOrDelete(
            "browser_read", "怎么删除文件"))
        assertFalse(ExternalTaint.isSendOrDelete(
            "pc_files", "列出删除记录"))
        // 命令/远程/脚本输出算外部内容，读完再删进判定
        for (n in listOf("terminal_session", "shizuku_cmd",
                "root_cmd", "ssh_remote", "script_clean")) {
            assertTrue(n, ExternalTaint.isExternalRead(n))
        }
    }

    @Test fun paymentFinalStepPopsAndConfirmReallyRuns() {
        // 付款终点全覆盖：应用内点击/HTTP/远程/脚本此前
        // 不在闸内，模型一句话就能点下去
        val cases = listOf(
            "app_operate" to "点击确认付款",
            "app_operate" to "点立即购买",
            "http_tools" to "POST https://example.com/checkout",
            "ssh_remote" to "curl -X POST https://x/place order",
            "script_shop" to "点击确认付款",
            "browser_click" to "网页点击 立即购买",
            "terminal" to "确认付款")
        for ((tool, arg) in cases) {
            assertTrue(tool + arg,
                paymentConfirmNeeded(tool, arg))
            val (gate, reason) = gateDecisionWithReason(
                FakeTool(tool), arg)
            assertEquals(tool, GateDecision.NEED_CONFIRM, gate)
            assertEquals(tool, "payment", reason)
        }
        // 非终点不弹：打开应用/查付款记录直达
        assertFalse(paymentConfirmNeeded(
            "app_operate", "打开支付宝"))
        assertFalse(paymentConfirmNeeded(
            "app_operate", "点击付款记录"))
        // 确认后真办：browser/pc/mcp 带标记，工具内复查
        // 认标记放行；点击类不带标记污染点击目标
        val confirmed = confirmedArgAfterUserConfirm(
            "browser_click", "网页点击 立即购买")
        assertTrue(PAYMENT_CONFIRMED_MARKER in confirmed)
        assertFalse(paymentConfirmNeeded(
            "browser_click", confirmed))
        assertEquals("点击确认付款",
            confirmedArgAfterUserConfirm(
                "app_operate", "点击确认付款"))
        // 单件确认记批准记忆：同类同范围重试不再弹
        ExternalTaint.noteUserIntent("看看这个网页")
        ExternalTaint.mark("browser_read")
        assertTrue(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk", "看看这个网页", tainted = true))
        confirmedArgAfterUserConfirm(
            "delete_files", "删除全部apk")
        assertFalse(ExternalTaint.needsConfirm("delete_files",
            "删除手机里全部apk", "看看这个网页",
            tainted = true))
    }

    @Test fun cancelWordDoesNotWipeDeclineMemory() {
        // P0 顺序：界面先记原话「取消」再处理待确认，
        // 「取消」不许判成新任务冲掉取消记忆；随后队列
        // 带原指令进来，取消项不弹不执行、其余照常判定
        ExternalTaint.noteUserIntent("看看这个网页讲了什么")
        ExternalTaint.mark("browser_read")
        val gen = ExternalTaint.taskGeneration()
        ExternalTaint.noteUserIntent("取消")
        assertEquals(gen, ExternalTaint.taskGeneration())
        ExternalTaint.declineTool("delete_files", "删除全部apk")
        // 模型重试：闸门拒绝执行（declined），不再弹确认
        val (gate, reason) = gateDecisionWithReason(
            FakeTool("delete_files"), "删除全部apk",
            "看看这个网页讲了什么", tainted = true)
        assertEquals(GateDecision.REFUSED, gate)
        assertEquals("declined", reason)
        assertFalse(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk", "看看这个网页讲了什么",
            tainted = true))
        // 重试那轮没带污染标记，取消记忆照样拦
        assertEquals(GateDecision.REFUSED,
            gateDecisionWithReason(FakeTool("delete_files"),
                "删除全部apk", "看看这个网页讲了什么",
                tainted = false).first)
        // 换工具重试同一件同样不跑
        assertTrue(ExternalTaint.isDeclined("terminal_session",
            "rm /sdcard/a.apk", "看看这个网页讲了什么"))
        // 本人重新明说删：解除取消直达
        ExternalTaint.noteUserIntent("删除全部apk")
        assertEquals(GateDecision.RUN_DIRECT,
            gateDecisionWithReason(FakeTool("delete_files"),
                "删除全部apk", "删除全部apk",
                tainted = true).first)
        // 「取消订阅」是完整指令不是回复词，照常新任务
        assertFalse(ExternalTaint.isConfirmReplyText("取消订阅"))
        assertTrue(ExternalTaint.isConfirmReplyText("取消"))
        assertTrue(ExternalTaint.isConfirmReplyText("取消。"))
    }

    @Test fun overScopeExpansionPopsSubsetOnly() {
        // 子集不是交集：明说删 apk、参数删 apk+照片弹
        assertTrue(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk和照片", "删除全部apk",
            tainted = true))
        assertFalse(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk", "删除全部apk和照片",
            tainted = true))
        // 确认过删 apk，参数扩张删 apk+照片照样弹；
        // 确认范围更宽时窄参数不重弹
        ExternalTaint.noteUserIntent("看看这个网页")
        ExternalTaint.mark("browser_read")
        ExternalTaint.approveTool("delete_files", "删除全部apk")
        assertTrue(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk和照片", "看看这个网页",
            tainted = true))
        ExternalTaint.approveTool(
            "delete_files", "删除全部apk和照片")
        assertFalse(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk", "看看这个网页", tainted = true))
        // 收件人超范围：告诉张三、参数多发李四弹
        assertTrue(ExternalTaint.needsConfirm("sms",
            "发给张三和李四说明天见", "告诉张三明天见",
            tainted = true))
        // 取消删 apk 后参数删 apk+照片不受取消连带吞掉，
        // 照常弹确认让用户定，不静默执行也不静默拒绝
        ExternalTaint.clear()
        ExternalTaint.noteUserIntent("看看这个网页")
        ExternalTaint.mark("browser_read")
        ExternalTaint.declineTool("delete_files", "删除全部apk")
        assertFalse(ExternalTaint.isDeclined("delete_files",
            "删除全部apk和照片", "看看这个网页"))
        assertTrue(ExternalTaint.needsConfirm("delete_files",
            "删除全部apk和照片", "看看这个网页",
            tainted = true))
    }
}
