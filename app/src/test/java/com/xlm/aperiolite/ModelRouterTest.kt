package com.xlm.aperiolite

import com.xlm.aperiolite.core.ModelRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ModelRouterTest {
    @Before fun reset() {
        ModelRouter.resetForTest()
    }

    @Test fun healthCacheRemainsBoundedForManyDistinctEndpoints() {
        repeat(100) { index ->
            ModelRouter.recordFailure(
                baseUrl = "https://api-$index.example.com/v1",
                model = "model-$index",
                reason = "temporary failure",
                nowMs = 1_000L + index
            )
        }
        assertEquals(64, ModelRouter.trackedStateCountForTest())
        assertTrue(ModelRouter.isCoolingDown(
            "https://api-99.example.com/v1", "model-99", nowMs = 2_000L
        ))
    }

    @Test fun successfulRequestClearsOnlyItsOwnCooldown() {
        ModelRouter.recordFailure("https://a.example.com", "m", "429", nowMs = 1_000L)
        ModelRouter.recordFailure("https://b.example.com", "m", "503", nowMs = 1_000L)
        ModelRouter.recordSuccess("https://a.example.com", "m", nowMs = 2_000L)
        assertEquals(0L, ModelRouter.remainingCooldownMs(
            "https://a.example.com", "m", nowMs = 2_000L
        ))
        assertTrue(ModelRouter.isCoolingDown(
            "https://b.example.com", "m", nowMs = 2_000L
        ))
    }
}
