package com.xlm.aperiolite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityFix20261226Test {

    @Test
    fun imagePreviewPolicyAllowsBackAndOutsideDismiss() {
        val policy = UiInteractionGuard.policyFor(UiInteractionGuard.OverlayKind.IMAGE_PREVIEW)
        assertTrue(policy.dismissOnOutsideTap)
        assertTrue(policy.dismissOnBackPress)
        assertFalse(policy.requireExplicitAction)
        assertTrue(ImagePreviewStateLogic.shouldDismissOnOutsideTap(policy))
        assertTrue(ImagePreviewStateLogic.shouldDismissOnBack(policy))
    }

    @Test
    fun imagePreviewZoomClampsAndResetsCleanly() {
        val initial = ImagePreviewStateLogic.ViewerState()
        val zoomed = ImagePreviewStateLogic.applyZoomPan(initial, panX = 120f, panY = -80f, zoomFactor = 2.5f)
        assertEquals(2.5f, zoomed.zoom, 0.001f)
        assertEquals(120f, zoomed.offsetX, 0.001f)
        assertEquals(-80f, zoomed.offsetY, 0.001f)

        val overZoomed = ImagePreviewStateLogic.applyZoomPan(zoomed, panX = 9999f, panY = -9999f, zoomFactor = 10f)
        assertEquals(ImagePreviewStateLogic.MAX_ZOOM, overZoomed.zoom, 0.001f)
        assertEquals(1800f, overZoomed.offsetX, 0.001f)
        assertEquals(-1800f, overZoomed.offsetY, 0.001f)

        val reset = ImagePreviewStateLogic.applyZoomPan(overZoomed, panX = 50f, panY = 50f, zoomFactor = 0.1f)
        assertEquals(ImagePreviewStateLogic.MIN_ZOOM, reset.zoom, 0.001f)
        assertEquals(0f, reset.offsetX, 0.001f)
        assertEquals(0f, reset.offsetY, 0.001f)
    }

    @Test
    fun floatingPanelStaysInPanelModeOnSend() {
        assertTrue(FloatingPanelStateLogic.shouldStayInPanelOnSend("PANEL", keepPanelGeometry = true))
        assertTrue(FloatingPanelStateLogic.shouldStayInPanelOnSend("PANEL", keepPanelGeometry = false))
        assertTrue(FloatingPanelStateLogic.shouldStayInPanelOnSend("WAKE", keepPanelGeometry = true))
        assertFalse(FloatingPanelStateLogic.shouldStayInPanelOnSend("WAKE", keepPanelGeometry = false))

        assertEquals("PANEL", FloatingPanelStateLogic.resolvePostSendModeName("PANEL", keepPanelGeometry = true))
        assertEquals("WAKE", FloatingPanelStateLogic.resolvePostSendModeName("WAKE", keepPanelGeometry = false))

        assertTrue(FloatingPanelStateLogic.shouldSyncReplyToPanel("PANEL", keepPanelGeometry = false))
        assertTrue(FloatingPanelStateLogic.shouldSyncReplyToPanel("WAKE", keepPanelGeometry = true))
        assertFalse(FloatingPanelStateLogic.shouldSyncReplyToPanel("WAKE", keepPanelGeometry = false))
    }
}
