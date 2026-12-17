package com.xlm.aperiolite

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
    }
}
