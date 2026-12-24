package com.xlm.aperiolite

import com.xlm.aperiolite.ui.DisplayRefresh
import com.xlm.aperiolite.ui.DisplayRefresh.ModeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 高刷新率选模式：同分辨率最高刷、不降分辨率、60Hz 不乱切。 */
class DisplayRefreshTest {

    private fun mode(id: Int, w: Int, h: Int, hz: Float) =
        ModeInfo(id, w, h, hz)

    // S20 Ultra 形态：FHD+ 有 120，WQHD+ 只有 60
    private val s20 = listOf(
        mode(1, 2400, 1080, 60f), mode(2, 2400, 1080, 120f),
        mode(3, 3200, 1440, 60f))

    @Test fun sameResolutionHighestWins() {
        assertEquals(2, DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, 60f), s20))
    }

    @Test fun neverDropsResolutionForHigherRate() {
        // WQHD+ 当前只有 60，宁可不动也不降到 FHD+ 换 120
        assertNull(DisplayRefresh.pickModeId(
            mode(3, 3200, 1440, 60f), s20))
    }

    @Test fun sixtyHertzDeviceUntouched() {
        assertNull(DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, 60f),
            listOf(mode(1, 2400, 1080, 60f))))
        // 59.94/60 标称抖动也不算高刷
        assertNull(DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, 59.94f),
            listOf(mode(1, 2400, 1080, 59.94f),
                mode(2, 2400, 1080, 60f))))
    }

    @Test fun alreadyAtHighestStillPins() {
        // 已在 120 也写 id 钉住，防自适应/别的窗口拉回 60
        assertEquals(2, DisplayRefresh.pickModeId(
            mode(2, 2400, 1080, 120f), s20))
    }

    @Test fun ninetyToOneTwenty() {
        assertEquals(2, DisplayRefresh.pickModeId(
            mode(9, 2400, 1080, 90f),
            s20 + mode(9, 2400, 1080, 90f)))
    }

    @Test fun neverDowngradesRate() {
        assertNull(DisplayRefresh.pickModeId(
            mode(7, 2400, 1080, 144f), s20))
    }

    @Test fun exactHighestBeatsNearRate() {
        assertEquals(2, DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, 60f),
            listOf(mode(1, 2400, 1080, 60f),
                mode(5, 2400, 1080, 119.88f),
                mode(2, 2400, 1080, 120f))))
    }

    @Test fun tiePicksLowerIdDeterministically() {
        assertEquals(2, DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, 60f),
            listOf(mode(6, 2400, 1080, 120f),
                mode(2, 2400, 1080, 120f),
                mode(1, 2400, 1080, 60f))))
    }

    @Test fun brokenDataUntouched() {
        assertNull(DisplayRefresh.pickModeId(null, s20))
        assertNull(DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, 60f), emptyList()))
        assertNull(DisplayRefresh.pickModeId(
            mode(1, 0, 1080, 60f), s20))
        assertNull(DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, Float.NaN), s20))
        assertNull(DisplayRefresh.pickModeId(
            mode(1, 2400, 1080, 60f),
            listOf(mode(2, 2400, 1080, Float.NaN),
                mode(3, 2400, 1080, 0f))))
    }
}
