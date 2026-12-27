package com.xlm.aperiolite

import com.xlm.aperiolite.tools.WebRetrieval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebRetrievalTest {
    @Test fun longTextWithLoginWordIsNotRestricted() {
        val text = "登录入口说明。" + "正文内容。".repeat(200)
        assertFalse(WebRetrieval.looksRestricted(text))
    }
    @Test fun captchaWallIsRestricted() {
        assertTrue(WebRetrieval.looksRestricted("请完成验证 人机验证"))
    }
    @Test fun explicitLocationWinsOverSavedDefault() {
        assertEquals("贵阳", WebRetrieval.resolveLocation("贵阳", "罗甸", "罗甸"))
        assertEquals("罗甸", WebRetrieval.resolveLocation(null, null, "罗甸"))
    }
    @Test fun cacheKeyIncludesParams() {
        val a = WebRetrieval.cacheKey("web", "新闻", mapOf("deep" to "2"))
        val b = WebRetrieval.cacheKey("web", "新闻", mapOf("deep" to "0"))
        assertFalse(a == b)
    }
    @Test fun continuationIsBoundedAndReadable() {
        val id = WebRetrieval.storeContinuation("字".repeat(70_000))
        val out = WebRetrieval.continueFrom(id + "#0", 100)
        assertTrue(out.ok)
        assertTrue(out.text.contains("/60000"))
    }
    @Test fun expiredCursorReportsCode() {
        val out = WebRetrieval.continueFrom("nope#0")
        assertFalse(out.ok)
        assertEquals(WebRetrieval.Code.CURSOR_EXPIRED, out.code)
    }
    @Test fun domainAndCorroboration() {
        assertEquals("example.com", WebRetrieval.domainOf("https://www.example.com/a"))
        assertTrue(WebRetrieval.corroborationNote(listOf(
            "https://a.com/1", "https://a.com/2")).contains("只有 1 个来源"))
        assertTrue(WebRetrieval.corroborationNote(listOf(
            "https://a.com/1", "https://b.com/2", "https://c.com/3"))
            .contains("3 个不同来源"))
        assertTrue(WebRetrieval.ANSWER_GUIDE.contains("[1]"))
    }
}
