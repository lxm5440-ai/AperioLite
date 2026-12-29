package com.xlm.aperiolite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcDesktopGestureLogicTest {
    @Test fun mapsCenterAndCornersAtFitScale() {
        assertEquals(5000 to 5000,
            PcDesktopGestureLogic.mapPoint(500f, 500f, 1000, 1000,
                1920, 1080, 1f, 0f, 0f))
        assertEquals(0 to 0,
            PcDesktopGestureLogic.mapPoint(0f, 218.75f, 1000, 1000,
                1920, 1080, 1f, 0f, 0f))
        assertEquals(10000 to 10000,
            PcDesktopGestureLogic.mapPoint(1000f, 781.25f, 1000, 1000,
                1920, 1080, 1f, 0f, 0f))
    }

    @Test fun toleratesOnlySubpixelRoundingAtImageEdges() {
        assertEquals(0 to 0,
            PcDesktopGestureLogic.mapPoint(-0.25f, 218.5f, 1000, 1000,
                1920, 1080, 1f, 0f, 0f))
        assertNull(PcDesktopGestureLogic.mapPoint(-1f, 218.75f, 1000, 1000,
            1920, 1080, 1f, 0f, 0f))
    }

    @Test fun inverseMapsTouchAfterZoomAndPan() {
        // A source point at the center remains the center after zooming.
        assertEquals(5000 to 5000,
            PcDesktopGestureLogic.mapPoint(500f, 500f, 1000, 1000,
                1920, 1080, 2f, 0f, 0f))
        // Pan is reversed before converting back to desktop coordinates.
        assertEquals(5000 to 5000,
            PcDesktopGestureLogic.mapPoint(560f, 520f, 1000, 1000,
                1920, 1080, 2f, 60f, 20f))
    }

    @Test fun rejectsLetterboxAndClampsPanToImageBounds() {
        assertNull(PcDesktopGestureLogic.mapPoint(500f, 50f, 1000, 1000,
            1920, 1080, 1f, 0f, 0f))
        assertEquals(0f to 0f, PcDesktopGestureLogic.clampPan(
            200f, -200f, 1f, 1000, 1000, 1920, 1080))
        val p = PcDesktopGestureLogic.clampPan(
            900f, -900f, 2f, 1000, 1000, 1920, 1080)
        assertEquals(500f, p.first, 0.01f)
        assertEquals(-62.5f, p.second, 0.01f)
    }
}
