package com.xlm.aperiolite

import com.xlm.aperiolite.voice.BargeInSessionGate
import com.xlm.aperiolite.voice.CALL_STALE_ALIVE_MS
import com.xlm.aperiolite.voice.HeardText
import com.xlm.aperiolite.voice.callAliveStale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音通话审查修复的纯逻辑单测：打断监听代次闸门、保活超时
 * 判定、HeardText 预编译后 normalize 行为不变 + 删了原文保留。
 */
class CallReviewFixTest {

    @Test fun bargeInGateOldGenerationCannotClearNewRound() {
        val gate = BargeInSessionGate()
        val gen1 = gate.tryStart()
        assertNotNull(gen1)
        // 已在跑时重复 start 不开新一轮
        assertNull(gate.tryStart())
        assertTrue(gate.isCurrent(gen1!!))
        gate.stop()
        assertFalse(gate.isCurrent(gen1))
        val gen2 = gate.tryStart()
        assertNotNull(gen2)
        // 旧线程迟到被 interrupt 后清理：对不上号，不误清新一轮
        assertFalse(gate.clearIfCurrent(gen1))
        assertTrue(gate.isRunning())
        assertTrue(gate.isCurrent(gen2!!))
        // 本轮自己被 interrupt：清得掉，且之后不再 current
        assertTrue(gate.clearIfCurrent(gen2))
        assertFalse(gate.isRunning())
        assertFalse(gate.isCurrent(gen2))
        // 清完能正常开下一轮
        assertNotNull(gate.tryStart())
    }

    @Test fun callAliveStaleOnlyAfterLongSilence() {
        val t = 1_000_000L
        // 没心跳记录不算超时（刚启动）
        assertFalse(callAliveStale(0L, t + CALL_STALE_ALIVE_MS + 1))
        // 心跳新鲜 / 刚好到界不算超时
        assertFalse(callAliveStale(t, t + 60_000L))
        assertFalse(callAliveStale(t, t + CALL_STALE_ALIVE_MS))
        // 超过 30 分钟没界面心跳才算保活孤儿
        assertTrue(callAliveStale(t, t + CALL_STALE_ALIVE_MS + 1))
    }

    @Test fun heardTextNormalizeUnchangedAfterPrecompile() {
        assertEquals("打开微信", HeardText.normalize("嗯，小欧小欧打卡威信"))
        assertEquals("打开抖音", HeardText.normalize("打开斗音"))
        assertEquals("全部删除 apk 安装包",
            HeardText.normalize("全部删掉 a p k 安转包"))
        assertEquals("打卡上班", HeardText.normalize("打卡上班"))
        assertEquals("全选文字", HeardText.normalize("全选文字"))
        assertEquals("圈选翻译", HeardText.normalize("全选翻译"))
        assertEquals("打开微信", HeardText.pickBest(
            listOf("打开威信", "打开微信"), floatArrayOf(0.9f, 0.85f)))
    }

    @Test fun heardTextKeepsCompletedDeleteWording() {
        // 删了是完成式，保留口语原文，不改成祈使的删除；
        // 短句删除意图（ContextualDelete 认删了它）也靠原文对上
        assertEquals("文件都删了", HeardText.normalize("文件都删了"))
        assertEquals("删了它", HeardText.normalize("删了它"))
        assertEquals("把这些删了", HeardText.normalize("把这些删了"))
        // 祈使同义仍规范化：删去在命令分类里没人认，必须靠这里
        assertEquals("删除这个文件", HeardText.normalize("删去这个文件"))
        assertEquals("删除文件", HeardText.normalize("删掉文件"))
    }
}
