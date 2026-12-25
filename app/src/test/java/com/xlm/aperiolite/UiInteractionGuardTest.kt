package com.xlm.aperiolite

import com.xlm.aperiolite.ui.UiInteractionGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiInteractionGuardTest {

    @Test fun protectsSensitiveDialogsFromAccidentalOutsideDismiss() {
        val editPolicy = UiInteractionGuard.policyFor(UiInteractionGuard.OverlayKind.EDIT_CONTENT_DIALOG)
        val deletePolicy = UiInteractionGuard.policyFor(UiInteractionGuard.OverlayKind.DELETE_CONFIRM_DIALOG)
        val clearPolicy = UiInteractionGuard.policyFor(UiInteractionGuard.OverlayKind.CLEAR_CONFIRM_DIALOG)
        assertFalse(editPolicy.dismissOnOutsideTap)
        assertFalse(deletePolicy.dismissOnOutsideTap)
        assertFalse(clearPolicy.dismissOnOutsideTap)
        assertTrue(deletePolicy.requireExplicitAction)
    }

    @Test fun allowsOutsideAndBackDismissForLightweightMenus() {
        val modelMenu = UiInteractionGuard.policyFor(UiInteractionGuard.OverlayKind.MODEL_MENU)
        val attachMenu = UiInteractionGuard.policyFor(UiInteractionGuard.OverlayKind.ATTACHMENT_MENU)
        assertTrue(modelMenu.dismissOnOutsideTap && modelMenu.dismissOnBackPress)
        assertTrue(attachMenu.dismissOnOutsideTap && attachMenu.dismissOnBackPress)
    }

    @Test fun adaptsTopBarForNarrowScreens() {
        val narrow = UiInteractionGuard.topBarSpec(320)
        val wide = UiInteractionGuard.topBarSpec(412)
        assertTrue(narrow.isNarrow)
        assertFalse(narrow.showCallLabelText)
        assertFalse(wide.isNarrow)
        assertTrue(wide.showCallLabelText)
    }
}
