package com.xlm.aperiolite

import com.xlm.aperiolite.ui.CircleDropLogic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 光点拖到屏幕中松手自动圈选：中间区域判定。 */
class CircleDropTest {

    private val w = 1080
    private val h = 2400

    @Test fun centerTriggers() {
        assertTrue(CircleDropLogic.isInZone(540f, 1200f, w, h))
        assertTrue(CircleDropLogic.isInZone(w * 0.20f, h * 0.15f, w, h))
        assertTrue(CircleDropLogic.isInZone(w * 0.80f, h * 0.80f, w, h))
    }

    @Test fun edgesAndBottomDoNotTrigger() {
        // 贴边挪位置
        assertFalse(CircleDropLogic.isInZone(40f, 1200f, w, h))
        assertFalse(CircleDropLogic.isInZone(1040f, 1200f, w, h))
        // 顶部状态栏附近 / 底部取消区一带
        assertFalse(CircleDropLogic.isInZone(540f, 100f, w, h))
        assertFalse(CircleDropLogic.isInZone(540f, 2200f, w, h))
        // 屏幕尺寸异常不误触发
        assertFalse(CircleDropLogic.isInZone(540f, 1200f, 0, h))
    }
}
