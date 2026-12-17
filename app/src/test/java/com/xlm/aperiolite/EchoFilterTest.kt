package com.xlm.aperiolite

import com.xlm.aperiolite.voice.EchoFilter
import com.xlm.aperiolite.voice.SpokenTape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** voiceloop 式回声过滤：按新词判定，不按音量。 */
class EchoFilterTest {

    private val spoken = "现在是晚上八点零五分，手机电量还有百分之四十三。"

    @Test fun pureEchoDropped() {
        assertEquals(EchoFilter.Verdict.Echo,
            EchoFilter.classify("现在是晚上八点零五分", spoken))
        // 标点/空格不同照样认
        assertEquals(EchoFilter.Verdict.Echo,
            EchoFilter.classify("手机电量还有百分之四十三。", spoken))
    }

    @Test fun homophoneEchoDropped() {
        // 识别把 TTS 听成同音字：的->得、在->再
        assertEquals(EchoFilter.Verdict.Echo,
            EchoFilter.classify("现在再晚上八点零五分", spoken))
    }

    @Test fun novelTailKept() {
        // 回声尾巴 + 用户新话：只留新话
        val v = EchoFilter.classify(
            "手机电量还有百分之四十三打开微信", spoken)
        assertTrue(v is EchoFilter.Verdict.Novel)
        assertEquals("打开微信", (v as EchoFilter.Verdict.Novel).text)
    }

    @Test fun novelHeadKept() {
        val v = EchoFilter.classify(
            "帮我打开手电筒现在是晚上八点零五分", spoken)
        assertTrue(v is EchoFilter.Verdict.Novel)
        assertEquals("帮我打开手电筒",
            (v as EchoFilter.Verdict.Novel).text)
    }

    @Test fun cleanSpeechUntouched() {
        assertEquals(EchoFilter.Verdict.Clean,
            EchoFilter.classify("明天早上提醒我带伞", spoken))
        // 偶然重合的常用短语不许剥
        assertEquals(EchoFilter.Verdict.Clean,
            EchoFilter.classify("打开微信看看消息", "好的，打开微信了"))
    }

    @Test fun protectedShortAnswersNeverDropped() {
        // AI 刚说「确认请说确认执行」，用户回确认执行是真指令
        assertEquals(EchoFilter.Verdict.Clean,
            EchoFilter.classify("确认执行",
                "生成图片可能扣费，确认请说确认执行，取消请说取消"))
        assertEquals(EchoFilter.Verdict.Clean,
            EchoFilter.classify("取消", "确认请说确认执行，取消请说取消"))
        assertEquals(EchoFilter.Verdict.Clean,
            EchoFilter.classify("好的", "好的，我这就去办"))
    }

    @Test fun noReferencePasses() {
        assertEquals(EchoFilter.Verdict.Clean,
            EchoFilter.classify("现在是晚上八点零五分", ""))
    }

    @Test fun replayRequestDetected() {
        assertTrue(EchoFilter.isReplayRequest("再说一遍"))
        assertTrue(EchoFilter.isReplayRequest("小欧，再说一遍。"))
        assertTrue(!EchoFilter.isReplayRequest("再说一遍刚才的笑话"))
    }

    @Test fun tapeClampsToAudiblePrefix() {
        SpokenTape.clear()
        val t0 = 1_000_000L
        SpokenTape.noteStarted("第一句已经念完了。", t0)
        SpokenTape.noteEnded("第一句已经念完了。", t0 + 2000)
        SpokenTape.noteStarted(
            "第二句正在念，还没念到后面的内容呢", t0 + 2000)
        // 刚开始念第二句：参考里只有已念前缀，
        // 还没念到的后半句不许进参考误杀用户抢话
        val ref = SpokenTape.echoReference(t0 + 2100)
        assertTrue(ref.contains("第一句已经念完了"))
        assertTrue(!ref.contains("后面的内容"))
        // 念完超过窗口就不再算回声参考
        SpokenTape.noteEnded(
            "第二句正在念，还没念到后面的内容呢", t0 + 6000)
        assertEquals("", SpokenTape.echoReference(t0 + 60_000))
        SpokenTape.clear()
    }

    @Test fun tapeLastRoundForReplay() {
        SpokenTape.clear()
        val t0 = 2_000_000L
        SpokenTape.noteStarted("很久以前的一句。", t0)
        SpokenTape.noteEnded("很久以前的一句。", t0 + 1000)
        SpokenTape.noteStarted("最近一轮第一句。", t0 + 120_000)
        SpokenTape.noteEnded("最近一轮第一句。", t0 + 122_000)
        SpokenTape.noteStarted("最近一轮第二句。", t0 + 122_500)
        SpokenTape.noteEnded("最近一轮第二句。", t0 + 124_000)
        assertEquals(
            listOf("最近一轮第一句。", "最近一轮第二句。"),
            SpokenTape.lastRound(t0 + 125_000))
        // 太久没念过就不重念旧话
        assertEquals(emptyList<String>(),
            SpokenTape.lastRound(t0 + 900_000))
        SpokenTape.clear()
    }
}
