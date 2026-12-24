package com.xlm.aperiolite

import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.tools.toolLoopObservation
import com.xlm.aperiolite.tools.toolLoopSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只读查询成功收口（2026-12-24 真机 system_status 60 步）。 */
class ReadOnlyLoop20261224Test {

    @Test fun systemStatusSuccessRepeatIsNoProgress() {
        val sig = toolLoopSignature(listOf(
            "system_status" to "查看我的设备信息"))
        val sig2 = toolLoopSignature(listOf(
            "system_status" to "设备信息"))
        assertEquals(sig, sig2)
        val obs = toolLoopObservation(listOf(Triple(
            "系统状态", true,
            "电量 22%，可用存储约 178GB，可用内存约 4055MB，网络 WiFi")))
        val obs2 = toolLoopObservation(listOf(Triple(
            "系统状态", true,
            "电量 21%，可用存储约 178GB，可用内存约 3900MB，网络 WiFi")))
        assertTrue(isToolLoopNoProgress(sig, obs, sig2, obs2))
        assertTrue("不要重复调用同一只读" in obs)
    }

    @Test fun repeatableActionSuccessStillProgress() {
        val sig = toolLoopSignature(listOf(
            "media_next" to "下一首"))
        val obs = toolLoopObservation(listOf(Triple(
            "下一首", true, "已切歌")))
        assertFalse(isToolLoopNoProgress(sig, obs, sig, obs))
    }
}
