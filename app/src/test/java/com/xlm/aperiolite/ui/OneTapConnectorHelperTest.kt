package com.xlm.aperiolite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OneTapConnectorHelperTest {

    @Test
    fun detectsGithubPersonalAccessToken() {
        val sample = "ghp_1234567890abcdefghij1234567890"
        val result = OneTapConnectorHelper.parseClipboardCredential(sample)
        assertEquals(OneTapConnectorHelper.DetectedCredential.GithubToken(sample), result)
    }

    @Test
    fun detectsGithubFineGrainedToken() {
        val sample = "github_pat_11ABCDE1234567890_abcdefgHIJKLMN"
        val result = OneTapConnectorHelper.parseClipboardCredential(sample)
        assertEquals(OneTapConnectorHelper.DetectedCredential.GithubToken(sample), result)
    }

    @Test
    fun detectsGithubOAuthClientId() {
        val sample = "Ov23liAbCdEf12345678"
        val result = OneTapConnectorHelper.parseClipboardCredential(sample)
        assertEquals(OneTapConnectorHelper.DetectedCredential.GithubClientId(sample), result)
    }

    @Test
    fun detectsGoogleOAuthClientId() {
        val sample = "123456789012-abc123def456.apps.googleusercontent.com"
        val result = OneTapConnectorHelper.parseClipboardCredential(sample)
        assertEquals(OneTapConnectorHelper.DetectedCredential.GmailClientId(sample), result)
    }

    @Test
    fun detectsHttpsMcpUrlAndSuggestsName() {
        val url = "https://mcp.example.com/v1/mcp"
        val result = OneTapConnectorHelper.parseClipboardCredential(url)
        assertTrue(result is OneTapConnectorHelper.DetectedCredential.McpEndpoint)
        val mcp = result as OneTapConnectorHelper.DetectedCredential.McpEndpoint
        assertEquals("example", mcp.name)
        assertEquals(url, mcp.url)
    }

    @Test
    fun rejectsPublicPlainHttpMcpUrl() {
        assertFalse(OneTapConnectorHelper.isValidMcpUrl("http://example.com/mcp"))
        assertNull(OneTapConnectorHelper.parseClipboardCredential("http://example.com/mcp"))
    }

    @Test
    fun allowsLocalPlainHttpMcpUrl() {
        assertTrue(OneTapConnectorHelper.isValidMcpUrl("http://127.0.0.1:8080/mcp"))
        assertTrue(OneTapConnectorHelper.isValidMcpUrl("http://localhost:3000/mcp"))
    }

    @Test
    fun parsesMcpServersJsonWithBearerToken() {
        val json = """
            {
              "mcpServers": {
                "notes": {
                  "url": "https://notes.example.org/mcp",
                  "headers": {
                    "Authorization": "Bearer secret-token-123"
                  }
                }
              }
            }
        """.trimIndent()
        val result = OneTapConnectorHelper.parseClipboardCredential(json)
        assertEquals(
            OneTapConnectorHelper.DetectedCredential.McpEndpoint(
                name = "notes",
                url = "https://notes.example.org/mcp",
                token = "secret-token-123"
            ),
            result
        )
    }

    @Test
    fun returnsNullForPlainTextOrBlank() {
        assertNull(OneTapConnectorHelper.parseClipboardCredential(""))
        assertNull(OneTapConnectorHelper.parseClipboardCredential("   "))
        assertNull(OneTapConnectorHelper.parseClipboardCredential("你好世界"))
    }

    @Test
    fun buildsCanonicalRedirectUri() {
        assertEquals(
            "com.xlm.aperiolite://oauth2redirect/gmail",
            OneTapConnectorHelper.defaultRedirectUri("gmail")
        )
        assertEquals(
            "com.xlm.aperiolite://oauth2redirect/outlook",
            OneTapConnectorHelper.defaultRedirectUri("OUTLOOK")
        )
    }
}
