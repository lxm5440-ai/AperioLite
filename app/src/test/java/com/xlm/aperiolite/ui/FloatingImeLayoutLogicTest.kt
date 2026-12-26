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


class OrbActivityStateLogicTest {
    @Test fun recognizesListeningAndWaitingStatesBeforeGenericBusyText() {
        assertEquals(OrbActivityState.LISTENING, OrbActivityStateLogic.fromStatus("正在倾听…处理中"))
        assertEquals(OrbActivityState.WAITING_CONFIRMATION, OrbActivityStateLogic.fromStatus("等你确认：发送消息"))
    }
    @Test fun distinguishesThinkingExecutionSpeechAndIdle() {
        assertEquals(OrbActivityState.THINKING, OrbActivityStateLogic.fromStatus("正在思考"))
        assertEquals(OrbActivityState.EXECUTING, OrbActivityStateLogic.fromStatus("正在点击网页按钮"))
        assertEquals(OrbActivityState.SPEAKING, OrbActivityStateLogic.fromStatus("语音回复中"))
        assertEquals(OrbActivityState.IDLE, OrbActivityStateLogic.fromStatus("在线 · 陪你一起"))
    }
    @Test fun activeStatesHaveMotionAndIdleDoesNot() {
        assertEquals(false, OrbActivityState.IDLE.active)
        assertEquals(true, OrbActivityState.EXECUTING.active)
        assertEquals(true, OrbActivityState.WAITING_CONFIRMATION.active)
    }
}
