package com.xlm.aperiolite

import com.xlm.aperiolite.core.LanAuth
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.tools.CodePlugin
import com.xlm.aperiolite.tools.CodePluginStore
import com.xlm.aperiolite.tools.ExternalTaint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * 安全小批（2026-12-21 本地攒批，未构建未装机）纯逻辑单测：
 * 连接码加长/弱码判定、Stop 作用域、注入确认分类、
 * 插件 @permissions 声明提醒（只警告不拦保存）。
 * 明文兼容开关/PC 轮换是
 * 服务端与界面接线，真机/真电脑验收另算。
 */
class SecurityBatchTest {

    // ExternalTaint 是进程单例（意图/批准/污染标记）：
    // 每例前后清掉，不让别的测试的真实时间意图污染本类
    @Before fun clearTaintBefore() { ExternalTaint.clear() }
    @After fun clearTaintAfter() { ExternalTaint.clear() }

    @Test fun newPairCodeIs16UnambiguousChars() {
        repeat(50) {
            val code = LanAuth.newPairCode()
            assertEquals(16, code.length)
            assertTrue(code.all {
                it in "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" })
            assertFalse(LanAuth.isWeakPairCode(code))
        }
        assertTrue(LanAuth.isWeakPairCode("12345678"))
        assertTrue(LanAuth.isWeakPairCode("abc123"))
        assertTrue(LanAuth.isWeakPairCode(""))
        assertFalse(LanAuth.isWeakPairCode("ABCD2345EFGH6789"))
    }

    @Test fun stopScopeResetDoesNotKillOtherTasks() {
        // 先恢复干净状态（其它单测可能停过）
        Stop.stop(); Stop.reset()
        val chatToken = Stop.token()
        // 另一界面开新任务调 reset：没停过不动代次，聊天任务不被作废
        Stop.reset()
        assertFalse(Stop.isStopped(chatToken))
        assertEquals(chatToken, Stop.token())
        // 真停止：全局作废
        Stop.stop()
        assertTrue(Stop.isStopped(chatToken))
        // 停止后新任务 reset：旧令牌仍作废，新令牌可用
        Stop.reset()
        assertTrue(Stop.isStopped(chatToken))
        assertFalse(Stop.isStopped(Stop.token()))
    }

    @Test fun injectionConfirmClassification() {
        // 外部读取来源
        assertTrue(ExternalTaint.isExternalRead("browser_read"))
        assertTrue(ExternalTaint.isExternalRead("screen"))
        assertTrue(ExternalTaint.isExternalRead("read_file"))
        assertTrue(ExternalTaint.isExternalRead("mcp_call"))
        assertFalse(ExternalTaint.isExternalRead("delete_files"))
        // 发送/删除类
        assertTrue(ExternalTaint.isSendOrDelete("delete_files"))
        assertTrue(ExternalTaint.isSendOrDelete("pc_delete_file"))
        assertTrue(ExternalTaint.isSendOrDelete("sms"))
        assertFalse(ExternalTaint.isSendOrDelete("sms_compose"))
        assertTrue(ExternalTaint.isSendOrDelete(
            "chat_manage", "删除对话旧名"))
        assertFalse(ExternalTaint.isSendOrDelete(
            "chat_manage", "列出对话"))
        // 污染期内 + 非用户本人指令 = 要确认
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删下载目录", "看看这个网页", true))
        // 用户本人明确删/发 = 直接执行不确认
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删下载目录", "删除下载目录的apk", true))
        // 原话只授权删除下载目录中的 apk；参数扩大到整个目录，
        // 必须确认，不能把较窄授权解释成整目录删除。
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删下载目录", "把下载的apk删了", true))
        // 没污染不确认；疑问句不豁免
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "删下载目录", "看看这个网页", false))
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "删下载目录", "怎么删除文件", true))
    }

    @Test fun externalTaintBoundToTask() {
        // 污染绑任务不绑时钟：同任务隔多久都有效，
        // 换新任务旧污染作废不串扰
        ExternalTaint.clear()
        assertFalse(ExternalTaint.active(1_000L))
        ExternalTaint.mark("browser_read", 1_000L)
        assertTrue(ExternalTaint.active(1_000L + 86_400_000L))
        ExternalTaint.noteUserIntent("看看这个网页", 2_000L)
        assertTrue(ExternalTaint.active(2_000L))
        ExternalTaint.noteUserIntent(
            "帮我订一张明天去上海的火车票", 3_000L)
        assertFalse(ExternalTaint.active(3_000L))
        // 非外部读取不打标记
        ExternalTaint.clear()
        ExternalTaint.mark("delete_files", 1_000L)
        assertFalse(ExternalTaint.active(1_000L))
        ExternalTaint.clear()
    }

    @Test fun pluginPermissionsDeclarationMandatory() {
        val noDecl = CodePlugin(
            id = "sec1", name = "无声明脚本",
            code = "exports.run=function(p,host){" +
                "host.log('hi');return 'x'}")
        val check = CodePluginStore.selfCheck(noDecl)
        // 删限制：没声明 @permissions 只警告提醒补写、
        // 不拦保存（ok 只看 errors），提醒里带建议声明
        assertTrue(check.ok)
        assertFalse(check.errors.any { "@permissions" in it })
        assertTrue(check.warnings.any { "@permissions" in it })
        val declared = CodePlugin(
            id = "sec2", name = "有声明脚本",
            description = "测试",
            matchWords = listOf("有声明脚本"),
            code = "// @permissions log\n" +
                "exports.run=function(p,host){" +
                "host.log('hi');return 'x'}")
        assertTrue(CodePluginStore.selfCheck(declared).ok)
        val noneDeclared = CodePlugin(
            id = "sec3", name = "无能力脚本",
            description = "测试",
            matchWords = listOf("无能力脚本"),
            code = "// @permissions none\n" +
                "exports.run=function(p,host){return 'x'}")
        assertTrue(CodePluginStore.selfCheck(noneDeclared).ok)
    }
}
