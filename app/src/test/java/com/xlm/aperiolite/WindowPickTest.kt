package com.xlm.aperiolite

import com.xlm.aperiolite.tools.WindowPickLogic
import org.junit.Assert.assertEquals
import org.junit.Test

/** 小窗选窗：已接入优先、右侧竖排消歧、位置说法。 */
class WindowPickTest {
    @Test fun connectedSmallWindowBeatsActiveChat() {
        val wins = listOf(
            WindowPickLogic.Win("chat.app", 1000, true, false),
            WindowPickLogic.Win("douyin", 200, false, true),
            WindowPickLogic.Win("other", 5000, false, false))
        assertEquals(listOf("douyin", "chat.app", "other"),
            WindowPickLogic.order(wins).map { it.pkg })
    }

    @Test fun activeBeatsBiggerInactiveWhenNoneConnected() {
        val wins = listOf(
            WindowPickLogic.Win("big", 9000, false, false),
            WindowPickLogic.Win("active", 100, true, false))
        assertEquals("active",
            WindowPickLogic.order(wins).first().pkg)
    }

    @Test fun railPickSingleRightRail() {
        // 评论图标在右侧竖排，另两处在左/中
        val pts = listOf(100 to 2000, 1000 to 1200, 540 to 400)
        assertEquals(1, WindowPickLogic.railPick(pts, 1080, 2400))
    }

    @Test fun railPickAmbiguousReturnsMinusOne() {
        val pts = listOf(1000 to 1200, 1020 to 1600)
        assertEquals(-1, WindowPickLogic.railPick(pts, 1080, 2400))
        assertEquals(-1, WindowPickLogic.railPick(
            listOf(100 to 100, 200 to 200), 1080, 2400))
    }

    @Test fun positionLabels() {
        assertEquals("右下",
            WindowPickLogic.positionLabel(1000, 2200, 1080, 2400))
        assertEquals("右侧",
            WindowPickLogic.positionLabel(1000, 1200, 1080, 2400))
        assertEquals("左上",
            WindowPickLogic.positionLabel(50, 50, 1080, 2400))
        assertEquals("中间",
            WindowPickLogic.positionLabel(540, 1200, 1080, 2400))
    }
}
