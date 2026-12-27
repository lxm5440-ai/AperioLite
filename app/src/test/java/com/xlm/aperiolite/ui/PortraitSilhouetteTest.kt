package com.xlm.aperiolite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PortraitSilhouetteTest {
    @Test fun backgroundConfidenceBecomesTransparent() {
        assertEquals(0, PortraitSilhouette.alphaForProbability(0f))
        assertEquals(0, PortraitSilhouette.alphaForProbability(0.28f))
    }

    @Test fun foregroundConfidenceBecomesOpaque() {
        assertEquals(255, PortraitSilhouette.alphaForProbability(0.80f))
        assertEquals(255, PortraitSilhouette.alphaForProbability(1f))
    }

    @Test fun edgeConfidenceIsFeathered() {
        val alpha = PortraitSilhouette.alphaForProbability(0.54f)
        assertTrue(alpha in 1..254)
    }
}
