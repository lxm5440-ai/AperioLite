package com.xlm.aperiolite

import com.xlm.aperiolite.ui.WakeAckLogic
import com.xlm.aperiolite.ui.WakeAnswerLogic
import com.xlm.aperiolite.ui.WakeFollowUpLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 唤醒窗连续对话：答完自动接着听，结束词/静默停。 */
class WakeFollowUpTest {

    @Test fun stopWordsEndContinuous() {
        assertTrue(WakeFollowUpLogic.isStopWord("没事了"))
        assertTrue(WakeFollowUpLogic.isStopWord("没事了。"))
        assertTrue(WakeFollowUpLogic.isStopWord("不用了"))
        assertTrue(WakeFollowUpLogic.isStopWord("算了"))
        assertTrue(WakeFollowUpLogic.isStopWord("结束吧"))
        assertTrue(WakeFollowUpLogic.isStopWord("先这样"))
    }

    @Test fun normalCommandsDoNotEnd() {
        // 正常指令/追问不许被当结束词吞掉
        assertFalse(WakeFollowUpLogic.isStopWord("现在几点"))
        assertFalse(WakeFollowUpLogic.isStopWord("没事的话帮我打开微信"))
        assertFalse(WakeFollowUpLogic.isStopWord("算了还是打开微信吧"))
        assertFalse(WakeFollowUpLogic.isStopWord("停止播放音乐"))
        assertFalse(WakeFollowUpLogic.isStopWord(""))
    }

    @Test fun silentRoundsBounded() {
        // 静默续听有上限，不无限占麦克风；续听间隔别太久
        assertEquals(2, WakeFollowUpLogic.SILENT_ROUNDS)
        assertTrue(WakeFollowUpLogic.RESTART_DELAY_MS in 100L..500L)
        // 用户定死：回复结束5秒没下一条自动结束会话
        assertEquals(5_000L,
            WakeFollowUpLogic.FOLLOW_UP_SILENCE_MS)
    }

    @Test fun voiceQuestionGetsVoiceAnswer() {
        // 语音问的自动播报关也读；打字问的只认开关
        assertTrue(WakeAnswerLogic.shouldSpeak(true, false))
        assertTrue(WakeAnswerLogic.shouldSpeak(false, true))
        assertFalse(WakeAnswerLogic.shouldSpeak(false, false))
    }

    @Test fun speechTextStripsLabels() {
        // 直达标注/生成标记不念出来，时间正文原样念
        assertEquals("2026年12月17日 星期四 20:01",
            WakeAnswerLogic.speechText(
                "【直达执行·时间日期】2026年12月17日 星期四 20:01"))
        assertEquals("画好了",
            WakeAnswerLogic.speechText("画好了\n[生成图片：content://x]"))
    }

    @Test fun wakeAckOnlyWhenNoCommand() {
        // 只喊词先答「在的」；带指令直接办事不插话；关了不答
        assertTrue(WakeAckLogic.shouldAck(
            hasCommand = false, enabled = true))
        assertFalse(WakeAckLogic.shouldAck(
            hasCommand = true, enabled = true))
        assertFalse(WakeAckLogic.shouldAck(
            hasCommand = false, enabled = false))
    }

    @Test fun wakeAckPhrasesRotate() {
        assertEquals("在的", WakeAckLogic.phrase(0))
        assertTrue(WakeAckLogic.phrase(1).isNotBlank())
        assertTrue(WakeAckLogic.phrase(1) != WakeAckLogic.phrase(0))
        // 轮换一圈回到第一句，负数不越界
        assertEquals(WakeAckLogic.phrase(0), WakeAckLogic.phrase(4))
        assertTrue(WakeAckLogic.phrase(-1).isNotBlank())
        // 应答等待有上限，不无限堵着不听指令
        assertTrue(WakeAckLogic.MAX_WAIT_MS in 1000L..5000L)
    }
}
