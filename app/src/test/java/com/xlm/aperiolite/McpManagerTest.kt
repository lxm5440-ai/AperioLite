package com.xlm.aperiolite

import com.xlm.aperiolite.tools.McpManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class McpManagerTest {

    @Test fun validatesHttpsAndLocalUrls() {
        assertNull(McpManager.validateUrl("https://example.com/mcp", hasToken = true))
        assertNull(McpManager.validateUrl("http://127.0.0.1:8080/mcp", hasToken = false))
        assertNull(McpManager.validateUrl("http://localhost:3000/mcp", hasToken = false))
        assertNotNull(McpManager.validateUrl("http://example.com/mcp", hasToken = false))
        assertNotNull(McpManager.validateUrl("http://example.com/mcp", hasToken = true))
        assertNotNull(McpManager.validateUrl("", hasToken = false))
        assertNotNull(McpManager.validateUrl("ftp://example.com/mcp", hasToken = false))
    }

    @Test fun parsesDiscoveredToolsWithRequiredParams() {
        val result = JSONObject().put(
            "tools",
            JSONArray()
                .put(
                    JSONObject()
                        .put("name", "search_issues")
                        .put("description", "Search GitHub issues")
                        .put(
                            "inputSchema",
                            JSONObject().put("required", JSONArray().put("repo").put("query"))
                        )
                )
                .put(JSONObject().put("name", "   "))
        )
        val parsed = McpManager.parseTools(result)
        assertEquals(1, parsed.size)
        assertEquals("search_issues", parsed[0].name)
        assertEquals(listOf("repo", "query"), parsed[0].requiredParams)
    }
}
