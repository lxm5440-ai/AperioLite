package com.xlm.aperiolite

import com.xlm.aperiolite.ui.CircleCardLogic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 圈选卡片位置：框在下半屏卡去顶部，底下按钮不被盖住。 */
class CircleCardTest {

    @Test fun boxInLowerHalfPutsCardOnTop() {
        // 真机截图：方框在屏幕约 75% 处，卡片必须去顶部
        assertTrue(CircleCardLogic.cardAtTop(1500f, 2000f))
        assertTrue(CircleCardLogic.cardAtTop(1101f, 2000f))
    }

    @Test fun boxInUpperHalfKeepsCardAtBottom() {
        assertFalse(CircleCardLogic.cardAtTop(400f, 2000f))
        assertFalse(CircleCardLogic.cardAtTop(1100f, 2000f))
        // 尺寸未知不乱挪，回底部
        assertFalse(CircleCardLogic.cardAtTop(1500f, 0f))
    }
}
