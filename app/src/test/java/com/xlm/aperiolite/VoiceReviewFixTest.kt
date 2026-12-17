package com.xlm.aperiolite

import android.speech.SpeechRecognizer
import com.xlm.aperiolite.voice.SentenceChunker
import com.xlm.aperiolite.voice.VoiceInput
import com.xlm.aperiolite.voice.VoiceLogThrottle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音模块审查修复的纯逻辑单测：按句切分、引擎失败记账判定
 * （认实例自己的引擎包名，不认全局最近引擎）、失败日志节流。
 * 线程安全与 Handler 摘除靠代码结构保证，不在此伪造 Android 环境。
 */
class VoiceReviewFixTest {

    // ---- SentenceChunker：feed 锁内切句的纯逻辑 ----

    @Test fun drainSplitsOnSentencePunctuation() {
        val (out, rest) = SentenceChunker.drain(
            "第一句。第二句！还没说完", 160)
        assertEquals(listOf("第一句。", "第二句！"), out)
        assertEquals("还没说完", rest)
    }

    @Test fun drainKeepsPartialSentenceAsRest() {
        val (out, rest) = SentenceChunker.drain("只有半句", 160)
        assertEquals(emptyList<String>(), out)
        assertEquals("只有半句", rest)
        // 下个片段补上句号后整句切出，不丢字不串句
        val (out2, rest2) = SentenceChunker.drain(rest + "说完了。", 160)
        assertEquals(listOf("只有半句说完了。"), out2)
        assertEquals("", rest2)
    }

    @Test fun drainCutsLongUnpunctuatedAtComma() {
        val long = "甲".repeat(60) + "，" + "乙".repeat(120)
        val (out, rest) = SentenceChunker.drain(long, 160)
        assertEquals(1, out.size)
        assertTrue(out[0].endsWith("，"))
        assertEquals("乙".repeat(120), rest)
    }

    @Test fun drainHardCutsWhenNoSoftBreak() {
        val long = "甲".repeat(200)
        val (out, rest) = SentenceChunker.drain(long, 160)
        assertEquals(1, out.size)
        assertEquals(160, out[0].length)
        assertEquals(40, rest.length)
    }

    // ---- 引擎记账：认实例自己的 recognizerEngine ----

    @Test fun noteFailureOnlyForOnlineErrorOnConcreteEngine() {
        val net = SpeechRecognizer.ERROR_NETWORK
        assertTrue(VoiceInput.shouldNoteFailure(
            net, "com.google.android.googlequicksearchbox"))
        assertTrue(VoiceInput.shouldNoteFailure(
            SpeechRecognizer.ERROR_SERVER, "com.iflytek.speechcloud"))
        // 语言不支持也记账：这家排最后，下一轮换支持中文的
        assertTrue(VoiceInput.shouldNoteFailure(
            12, "com.samsung.android.bixby.agent"))
        assertTrue(VoiceInput.shouldNoteFailure(
            13, "com.google.android.googlequicksearchbox"))
        // 系统默认/未知引擎不记：记了也换不了家
        assertFalse(VoiceInput.shouldNoteFailure(
            net, VoiceInput.DEFAULT_ENGINE))
        assertFalse(VoiceInput.shouldNoteFailure(net, null))
        assertFalse(VoiceInput.shouldNoteFailure(net, ""))
        // 没听清不是引擎的锅
        assertFalse(VoiceInput.shouldNoteFailure(
            SpeechRecognizer.ERROR_NO_MATCH,
            "com.google.android.googlequicksearchbox"))
    }

    @Test fun successClearsOnlyOwnEngineFailure() {
        val google = "com.google.android.googlequicksearchbox"
        val iflytek = "com.iflytek.speechcloud"
        assertTrue(VoiceInput.shouldClearFailure(google, google))
        // 别家成功不许替记账的那家销账（全局最近引擎的旧毛病）
        assertFalse(VoiceInput.shouldClearFailure(google, iflytek))
        assertFalse(VoiceInput.shouldClearFailure(
            google, VoiceInput.DEFAULT_ENGINE))
        assertFalse(VoiceInput.shouldClearFailure(google, null))
        assertFalse(VoiceInput.shouldClearFailure(null, google))
    }

    // ---- 失败日志节流：同事件+码+引擎 1 分钟一条 ----

    @Test fun logThrottleLimitsSameKeyOnly() {
        val throttle = VoiceLogThrottle(intervalMs = 60_000L)
        val key = "asr_failure|2|com.google.x"
        assertTrue(throttle.shouldLog(key, 1_000L))
        assertFalse(throttle.shouldLog(key, 2_000L))
        assertFalse(throttle.shouldLog(key, 60_999L))
        // 不同引擎/错误码互不影响
        assertTrue(throttle.shouldLog(
            "asr_failure|2|com.iflytek.y", 2_000L))
        assertTrue(throttle.shouldLog(
            "asr_failure|7|com.google.x", 2_000L))
        // 间隔过了恢复记录
        assertTrue(throttle.shouldLog(key, 61_000L))
    }
}
