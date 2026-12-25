package com.xlm.aperiolite

import com.xlm.aperiolite.core.AICore
import com.xlm.aperiolite.core.AiCore
import org.junit.Assert.assertEquals
import org.junit.Test

class AICoreTest {
    @Test
    fun routesGeminiNativeOnlyWhenItsNativeSignalsMatch() {
        val route = AICore.route(
            "https://generativelanguage.googleapis.com/v1beta",
            "AIza-test-key",
            "gemini-2.5-flash"
        )
        assertEquals(AICore.Provider.GEMINI_NATIVE, route.provider)
        assertEquals("GEMINI", route.toolFormat.name)
    }

    @Test
    fun routesAnthropicNativeByOfficialEndpoint() {
        val route = AICore.route(
            "https://api.anthropic.com",
            "user-configured-key",
            "claude-sonnet-4"
        )
        assertEquals(AICore.Provider.ANTHROPIC_NATIVE, route.provider)
        assertEquals("ANTHROPIC", route.toolFormat.name)
    }

    @Test
    fun customEndpointsStayOnCompatibleProtocolWithoutCredentialRedirect() {
        val route = AICore.route(
            "https://my-model-gateway.example/v1",
            "custom-secret",
            "my-private-model"
        )
        assertEquals(AICore.Provider.COMPATIBLE, route.provider)
        assertEquals("OPENAI", route.toolFormat.name)
    }

    @Test
    fun taskFacadeUsesSameGeminiProtocolDecisionAsTransportAdapter() {
        assertEquals(
            AiCore.Protocol.GEMINI_NATIVE,
            AiCore.protocolFor(
                "https://generativelanguage.googleapis.com/v1beta",
                "AIza-test-key",
                "gemini-2.5-flash"
            )
        )
    }

    @Test
    fun taskFacadeUsesSameAnthropicProtocolDecisionAsTransportAdapter() {
        assertEquals(
            AiCore.Protocol.ANTHROPIC_NATIVE,
            AiCore.protocolFor(
                "https://api.anthropic.com",
                "user-configured-key",
                "claude-sonnet-4"
            )
        )
    }

    @Test
    fun taskFacadeKeepsCustomEndpointsCompatible() {
        assertEquals(
            AiCore.Protocol.CHAT_COMPLETIONS_COMPATIBLE,
            AiCore.protocolFor(
                "https://gateway.example/v1",
                "private-key",
                "private-model"
            )
        )
    }
}
