package com.xlm.aperiolite

import com.xlm.aperiolite.tools.GithubOAuthDeviceFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GithubOAuthDeviceFlowTest {
    @Test fun acceptsRealisticGitHubOAuthClientIdFormats() {
        assertTrue(GithubOAuthDeviceFlow.isValidClientId("Iv1.0123456789abcdef"))
        assertTrue(GithubOAuthDeviceFlow.isValidClientId("Ov23liExample123"))
        assertTrue(!GithubOAuthDeviceFlow.isValidClientId("client id with spaces"))
    }

    @Test fun parsesPendingAndSlowDownResponses() {
        assertTrue(GithubOAuthDeviceFlow.parsePollResponse(
            """{"error":"authorization_pending"}"""
        ) is GithubOAuthDeviceFlow.PollResult.Pending)
        val slow = GithubOAuthDeviceFlow.parsePollResponse(
            """{"error":"slow_down","interval":5}"""
        ) as GithubOAuthDeviceFlow.PollResult.SlowDown
        assertEquals(10, slow.nextIntervalSeconds)
        val slower = GithubOAuthDeviceFlow.parsePollResponse(
            """{"error":"slow_down"}""", 15
        ) as GithubOAuthDeviceFlow.PollResult.SlowDown
        assertEquals(20, slower.nextIntervalSeconds)
    }


    @Test fun parsesRotatingRefreshTokenAndExpiryMetadata() {
        val authorized = GithubOAuthDeviceFlow.parsePollResponse(
            """{"access_token":"gho_access","refresh_token":"ghr_refresh","expires_in":28800,"refresh_token_expires_in":15897600,"scope":"repo,read:user"}"""
        ) as GithubOAuthDeviceFlow.PollResult.Authorized
        assertEquals("ghr_refresh", authorized.refreshToken)
        assertEquals(28800L, authorized.expiresInSeconds)
        assertEquals(15897600L, authorized.refreshTokenExpiresInSeconds)
    }

    @Test fun parsesExpiredDeniedAndUnsupportedResponses() {
        assertTrue(GithubOAuthDeviceFlow.parsePollResponse(
            """{"error":"expired_token"}"""
        ) is GithubOAuthDeviceFlow.PollResult.Expired)
        assertTrue(GithubOAuthDeviceFlow.parsePollResponse(
            """{"error":"access_denied"}"""
        ) is GithubOAuthDeviceFlow.PollResult.Denied)
        val unsupported = GithubOAuthDeviceFlow.parsePollResponse(
            """{"error":"unsupported_grant_type"}"""
        ) as GithubOAuthDeviceFlow.PollResult.Failed
        assertTrue(unsupported.message.contains("Device Flow"))
    }

    @Test fun parsesAuthorizedTokenAndRejectsMalformedPayload() {
        val authorized = GithubOAuthDeviceFlow.parsePollResponse(
            """{"access_token":"gho_example_token","scope":"repo,read:user"}"""
        ) as GithubOAuthDeviceFlow.PollResult.Authorized
        assertEquals("gho_example_token", authorized.accessToken)
        assertEquals("repo,read:user", authorized.scope)
        assertTrue(GithubOAuthDeviceFlow.parsePollResponse("not-json")
            is GithubOAuthDeviceFlow.PollResult.Failed)
    }
}
