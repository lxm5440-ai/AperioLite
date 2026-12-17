package com.xlm.aperiolite

import com.xlm.aperiolite.tools.diffSummary
import com.xlm.aperiolite.tools.parseMcpResponse
import com.xlm.aperiolite.tools.parseSkillMarkdown
import com.xlm.aperiolite.tools.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Ap1PackTest {

    @Test
    fun skillFrontmatterParsed() {
        val draft = parseSkillMarkdown(
            "---\nname: 写周报\ndescription: 周报模板\n---\n" +
                "# 写周报\n先列完成，再列计划")
        assertEquals("写周报", draft.name)
        assertEquals("周报模板", draft.desc)
        assertTrue(draft.body.contains("先列完成"))
    }

    @Test
    fun skillTitleFallback() {
        val draft = parseSkillMarkdown("# 查天气\n看预报再答")
        assertEquals("查天气", draft.name)
        assertTrue(draft.desc.contains("看预报"))
    }

    @Test
    fun mcpJsonAndSseParsed() {
        val json = parseMcpResponse(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"ok\":true}}")
        assertTrue(json?.optJSONObject("result")
            ?.optBoolean("ok") == true)
        val sse = parseMcpResponse(
            "event: message\n" +
                "data: {\"jsonrpc\":\"2.0\",\"method\":\"ping\"}\n\n" +
                "event: message\n" +
                "data: {\"jsonrpc\":\"2.0\",\"id\":2," +
                "\"result\":{\"tools\":[]}}\n\n")
        assertTrue(sse?.optJSONObject("result")
            ?.optJSONArray("tools") != null)
        assertTrue(parseMcpResponse("") == null)
        assertTrue(parseMcpResponse("not json") == null)
    }

    @Test
    fun diffCountsLines() {
        assertEquals("内容没变化", diffSummary("a\nb", "a\nb"))
        val d = diffSummary("a\nb\nc", "a\nx\nc\nd")
        assertTrue(d.contains("新增 2 行"))
        assertTrue(d.contains("删除 1 行"))
        assertTrue(d.contains("+ x"))
        assertTrue(d.contains("- b"))
    }

    @Test
    fun sha256Stable() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb924" +
                "27ae41e4649b934ca495991b7852b855",
            sha256Hex(ByteArray(0)))
    }
}
