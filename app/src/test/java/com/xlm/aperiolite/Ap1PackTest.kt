package com.xlm.aperiolite

import com.xlm.aperiolite.tools.diffSummary
import com.xlm.aperiolite.tools.parseMcpResponse
import com.xlm.aperiolite.tools.parseMcpAddInput
import com.xlm.aperiolite.tools.parseHttpHeaderPairs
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
    fun mcpAddParserSplitsUrlAndTokenWithoutWhitespace() {
        val parsed = parseMcpAddInput(
            "添加MCP副屏 http://127.0.0.1:18766/mcp令牌local-secret")
        assertEquals("副屏", parsed.name)
        assertEquals("http://127.0.0.1:18766/mcp", parsed.url)
        assertEquals("local-secret", parsed.token)
        assertTrue(parsed.error.isBlank())
    }

    @Test
    fun mcpAddParserSupportsSeparatedTokenAndReportsMissingToken() {
        val parsed = parseMcpAddInput(
            "添加MCP 副屏 http://127.0.0.1:18766/mcp 令牌: local-secret")
        assertEquals("副屏", parsed.name)
        assertEquals("http://127.0.0.1:18766/mcp", parsed.url)
        assertEquals("local-secret", parsed.token)
        val missing = parseMcpAddInput(
            "添加MCP副屏 http://127.0.0.1:18766/mcp令牌")
        assertTrue(missing.error.isNotBlank())
        assertEquals("副屏", missing.name)
        assertEquals("http://127.0.0.1:18766/mcp", missing.url)
    }

    @Test
    fun mcpAddParserSupportsChineseLabelPunctuation() {
        val parsed = parseMcpAddInput(
            "添加MCP副屏，地址，http://127.0.0.1:18766/mcp，令牌：avs_xxx")
        assertEquals("副屏", parsed.name)
        assertEquals("http://127.0.0.1:18766/mcp", parsed.url)
        assertEquals("avs_xxx", parsed.token)
        assertTrue(parsed.error.isBlank())
    }

    @Test
    fun httpCommandParserPreservesMultiWordAuthorizationAndAdjacentHeaders() {
        val headers = parseHttpHeaderPairs(
            " Authorization: Bearer abc123 Content-Type: application/json " +
                "Accept: application/json, text/event-stream {\\"ok\\":true}")
        assertEquals("Bearer abc123", headers.first { it.first == "Authorization" }.second)
        assertEquals("application/json", headers.first { it.first == "Content-Type" }.second)
        assertEquals("application/json, text/event-stream",
            headers.first { it.first == "Accept" }.second)
    }

    @Test
    fun mcpJsonAndSseParsedByMatchingRpcId() {
        val json = parseMcpResponse(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"ok\":true}}", 2)
        assertTrue(json?.optJSONObject("result")
            ?.optBoolean("ok") == true)
        val sse = parseMcpResponse(
            "event: message\n" +
                "data: {\"jsonrpc\":\"2.0\",\"method\":\"ping\"}\n\n" +
                "event: message\n" +
                "data: {\"jsonrpc\":\"2.0\",\"id\":2," +
                "\"result\":{\"tools\":[]}}\n\n", 2)
        assertTrue(sse?.optJSONObject("result")
            ?.optJSONArray("tools") != null)
        assertTrue(parseMcpResponse(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}", 2) == null)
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
