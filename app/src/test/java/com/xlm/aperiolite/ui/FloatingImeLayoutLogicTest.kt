package com.xlm.aperiolite.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FloatingImeLayoutLogicTest {
    @Test fun movesWindowOnlyAsFarAsNeededToClearKeyboard() {
        assertEquals(360, FloatingImeLayoutLogic.fitAboveIme(
            originY = 620, screenHeight = 2400, imeBottomInset = 1320,
            windowHeight = 700, gap = 20))
    }

    @Test fun keepsWindowAtOriginalPositionWhenAlreadyAboveKeyboard() {
        assertEquals(240, FloatingImeLayoutLogic.fitAboveIme(
            originY = 240, screenHeight = 2400, imeBottomInset = 1000,
            windowHeight = 700, gap = 20))
    }

    @Test fun restoresOriginalPositionWhenKeyboardIsHidden() {
        assertEquals(620, FloatingImeLayoutLogic.fitAboveIme(
            originY = 620, screenHeight = 2400, imeBottomInset = 0,
            windowHeight = 700, gap = 20))
    }

    @Test fun clampsToTopWhenKeyboardLeavesInsufficientSpace() {
        assertEquals(20, FloatingImeLayoutLogic.fitAboveIme(
            originY = 620, screenHeight = 1200, imeBottomInset = 900,
            windowHeight = 500, gap = 20))
    }
}
