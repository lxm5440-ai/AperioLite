package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityBatch4Test {

    @Test
    fun aiCoreClassifiesHttpAndNetworkErrorsConsistently() {
        val auth = AiCore.classifyError(401, "Invalid API key")
        assertEquals(AiCore.ErrorKind.AUTH_FAILED, auth.kind)
        assertFalse(auth.retryable)

        val notFound = AiCore.classifyError(404, "model not found")
        assertEquals(AiCore.ErrorKind.MODEL_NOT_FOUND, notFound.kind)
        assertFalse(notFound.retryable)

        val rate = AiCore.classifyError(429, "Too many requests")
        assertEquals(AiCore.ErrorKind.RATE_LIMITED, rate.kind)
        assertTrue(rate.retryable)

        val server = AiCore.classifyError(503, "Service unavailable")
        assertEquals(AiCore.ErrorKind.SERVER_ERROR, server.kind)
        assertTrue(server.retryable)

        val timeout = AiCore.classifyError(0, "Socket timed out")
        assertEquals(AiCore.ErrorKind.TIMEOUT, timeout.kind)
        assertTrue(timeout.retryable)

        val network = AiCore.classifyError(0, "Unable to resolve host api.example.com")
        assertEquals(AiCore.ErrorKind.NETWORK, network.kind)
        assertTrue(network.retryable)
    }

    @Test
    fun aiCoreChecksCapabilityFitWithoutGuessing() {
        val profile = ModelProfile(
            id = "p1",
            name = "Test",
            baseUrl = "https://api.example.com/v1",
            model = "demo-model",
            voiceModel = "",
            thinking = "off",
            caps = ModelCapabilities(
                chat = ModelCapabilities.YES,
                tools = ModelCapabilities.NO,
                vision = ModelCapabilities.UNKNOWN
            )
        )

        val chatRoute = AiCore.Route(AiCore.Task.CHAT, profile, "Custom", AiCore.Protocol.CHAT_COMPLETIONS_COMPATIBLE)
        val toolRoute = AiCore.Route(AiCore.Task.TOOL_SELECTION, profile, "Custom", AiCore.Protocol.CHAT_COMPLETIONS_COMPATIBLE)
        val visionRoute = AiCore.Route(AiCore.Task.VISION, profile, "Custom", AiCore.Protocol.CHAT_COMPLETIONS_COMPATIBLE)

        assertEquals(AiCore.CapabilityFit.VERIFIED, AiCore.checkCapabilityFit(chatRoute))
        assertEquals(AiCore.CapabilityFit.UNSUPPORTED, AiCore.checkCapabilityFit(toolRoute))
        assertEquals(AiCore.CapabilityFit.UNVERIFIED, AiCore.checkCapabilityFit(visionRoute))
    }
}
