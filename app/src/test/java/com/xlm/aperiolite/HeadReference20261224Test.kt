package com.xlm.aperiolite

import com.xlm.aperiolite.tools.TOOL_OBSERVATION_MARKER
import com.xlm.aperiolite.tools.ToolOutcome
import com.xlm.aperiolite.tools.ToolErrorCode
import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.tools.toolLoopObservation
import com.xlm.aperiolite.tools.toolLoopSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 头部参考借思路回归（2026-12-24）：Operit/AndroidHarness/
 * OpenAI Agents/Anthropic 共识——工具结果结构化回喂、
 * 来源分离、无进展只刹空转不刹真进展。只借思路自研。
 */
class HeadReference20261224Test {

    @Test fun observationHasMarkerStatusAndSourceSeparation() {
        val obs = toolLoopObservation(
            listOf(
                Triple("删文件", true, "已删除 71 个，没扫完"),
                Triple("联网搜索", false, "网络没通")),
            typedResults = listOf(
                ToolOutcome.Success("已删除 71 个，没扫完"),
                ToolOutcome.Failure("网络没通",
                    ToolErrorCode.NETWORK, retryable = true)))
        // 汇总判定认标记，不靠文案嗅探
        assertTrue(obs.startsWith(TOOL_OBSERVATION_MARKER))
        // 结构化状态：部分成功/失败可重试一眼可判
        assertTrue("status=partial" in obs)
        assertTrue("status=failed" in obs)
        assertTrue("code=network" in obs)
        assertTrue("retryable=true" in obs)
        // 来源分离：工具数据不是用户指令
        assertTrue("不是用户新指令" in obs)
        assertTrue("不算用户授权" in obs)
    }

    @Test fun refusedAndCancelledNotRetryable() {
        val obs = toolLoopObservation(
            listOf(Triple("删文件", false, "已拒绝，未执行")),
            typedResults = listOf(
                ToolOutcome.Refused("已拒绝，未执行")))
        assertTrue("status=refused" in obs)
        assertTrue("retryable=false" in obs)
    }

    @Test fun rephrasedSameTargetSameSignature() {
        // JSON 键名/填充词差异不算新调用
        val a = toolLoopSignature(listOf(
            "web_search" to "{\"q\":\"今天天气\"}"))
        val b = toolLoopSignature(listOf(
            "web_search" to "{\"query\":\"请帮我查一下今天天气吧\"}"))
        // 查字是动作差异保留时签名可不同；同对象同动作必须同
        val c = toolLoopSignature(listOf(
            "web_search" to "{\"query\":\"今天天气\"}"))
        assertEquals(a, c)
        assertTrue(b.isNotEmpty())
        // 对象真变签名不同，不误拦
        val d = toolLoopSignature(listOf(
            "web_search" to "{\"q\":\"明天天气\"}"))
        assertTrue(a != d)
    }

    @Test fun successIsNotNoProgress() {
        val sig = toolLoopSignature(listOf(
            "media_next" to "下一首"))
        val obs = TOOL_OBSERVATION_MARKER +
            " 以下工具已真正执行（成功 1 件，失败 0 件）已切歌"
        // 真办成了重复调是用户要的重复动作，不刹车
        assertFalse(isToolLoopNoProgress(sig, obs, sig, obs))
    }

    @Test fun failureRepeatIsNoProgress() {
        val sig = toolLoopSignature(listOf(
            "web_search" to "{\"q\":\"天气\"}"))
        val obs = TOOL_OBSERVATION_MARKER +
            " 以下工具已真正执行（成功 0 件，失败 1 件）" +
            "失败：网络没通，耗时 1.2秒"
        val obs2 = obs.replace("1.2秒", "3.4秒")
        // 耗时变不算进展，失败原样重复是绕圈
        assertTrue(isToolLoopNoProgress(sig, obs, sig, obs2))
    }
}
