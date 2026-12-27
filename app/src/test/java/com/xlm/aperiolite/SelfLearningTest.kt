package com.xlm.aperiolite

import com.xlm.aperiolite.data.MemoryItem
import com.xlm.aperiolite.data.SelfLearning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfLearningTest {
    @Test fun correctionExtracted() {
        assertEquals("我住在罗甸县",
            SelfLearning.extractCorrection("不对，我住在罗甸县"))
        assertNull(SelfLearning.extractCorrection("今天天气怎么样"))
    }
    @Test fun outcomeLessonFormatted() {
        val ok = SelfLearning.lessonFromOutcome(
            "web_search", true, "天气走直连接口最准")
        assertTrue(ok!!.startsWith("【经验】web_search 成功路径"))
        val bad = SelfLearning.lessonFromOutcome(
            "read_url", false, "404不要原样重试")
        assertTrue(bad!!.contains("失败避坑"))
    }
    @Test fun recallPrefersLessons() {
        val mems = listOf(
            MemoryItem(1, "我喜欢喝茶", 100),
            MemoryItem(2, "【经验】查天气走直连接口", 200))
        val out = SelfLearning.recall("查天气", mems)
        assertTrue(out.isNotEmpty())
        assertTrue(SelfLearning.isLesson(out.first().text))
    }
}
