package com.xlm.aperiolite.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpCommandParserTest {
    @Test fun parsesCompactUrlAndTokenWithoutAnyWhitespace() {
        val parsed = parseMcpAddInput(
            "添加MCP副屏 http://127.0.0.1:18766/mcp令牌avs_xxx"
        )
        assertEquals("", parsed.error)
        assertEquals("副屏", parsed.name)
        assertEquals("http://127.0.0.1:18766/mcp", parsed.url)
        assertEquals("avs_xxx", parsed.token)
    }

    @Test fun parsesChinesePunctuationSeparatedAddressAndToken() {
        val parsed = parseMcpAddInput(
            "添加MCP副屏，地址，http://127.0.0.1:18766/mcp，令牌：avs_xxx"
        )
        assertEquals("", parsed.error)
        assertEquals("副屏", parsed.name)
        assertEquals("http://127.0.0.1:18766/mcp", parsed.url)
        assertEquals("avs_xxx", parsed.token)
    }

    @Test fun reportsMissingTokenBeforeAnyNetworkCall() {
        val parsed = parseMcpAddInput(
            "添加MCP副屏 http://127.0.0.1:18766/mcp令牌"
        )
        assertTrue(parsed.error.contains("令牌标记后缺少令牌内容"))
        assertEquals("http://127.0.0.1:18766/mcp", parsed.url)
        assertEquals("", parsed.token)
    }

    @Test fun doesNotTreatOrdinaryTokenUrlPathsAsCredentials() {
        val tokenizer = parseMcpAddInput(
            "添加MCP副屏 https://example.com/tokenizer/mcp")
        assertEquals("副屏", tokenizer.name)
        assertEquals("https://example.com/tokenizer/mcp", tokenizer.url)
        assertEquals("", tokenizer.token)
        assertTrue(tokenizer.error.isBlank())

        val tokenPath = parseMcpAddInput(
            "添加MCP副屏 https://example.com/token/mcp")
        assertEquals("https://example.com/token/mcp", tokenPath.url)
        assertEquals("", tokenPath.token)
    }

    @Test fun parsesEnglishTokenOnlyWhenExplicitlyDelimited() {
        val parsed = parseMcpAddInput(
            "添加MCP副屏 https://example.com/mcp token: secret-value")
        assertEquals("https://example.com/mcp", parsed.url)
        assertEquals("secret-value", parsed.token)
        assertTrue(parsed.error.isBlank())
    }

    @Test fun parsesWhitespaceAndColonLegacySyntax() {
        val parsed = parseMcpAddInput(
            "添加MCP 副屏 http://127.0.0.1:18766/mcp 令牌: avs_xxx"
        )
        assertEquals("", parsed.error)
        assertEquals("副屏", parsed.name)
        assertEquals("http://127.0.0.1:18766/mcp", parsed.url)
        assertEquals("avs_xxx", parsed.token)
    }
}
