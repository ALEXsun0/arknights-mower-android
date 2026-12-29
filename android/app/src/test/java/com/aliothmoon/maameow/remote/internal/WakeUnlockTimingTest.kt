package com.aliothmoon.maameow.remote.internal

import android.view.Display
import com.aliothmoon.maameow.constant.WakeUnlockResult
import org.junit.Assert.*
import org.junit.Test

class WakeUnlockTimingTest {
    private val controller = WakeUnlockController

    @Test fun interactiveWhileDozingStillRequiresColdWake() {
        for (state in listOf(Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND)) {
            assertTrue(controller.isColdWake(true, state))
            assertFalse(controller.panelReady(true, state))
        }
        assertTrue(controller.isColdWake(false, Display.STATE_ON))
        assertFalse(controller.panelReady(false, Display.STATE_ON))
        assertTrue(controller.panelReady(true, Display.STATE_UNKNOWN))
        assertFalse(controller.isColdWake(true, Display.STATE_ON))
        assertEquals(1200L, controller.bouncerSettleMs(0))
        assertEquals(2200L, controller.bouncerSettleMs(100, true))
        assertEquals(5000L, controller.bouncerSettleMs(4000, true))
        assertEquals(800L, controller.gestureSettleMs(500))
        assertEquals(2600L, controller.gestureSettleMs(100, true))
        assertEquals(3000L, controller.gestureSettleMs(4000, true))
    }

    @Test fun relightOnceAndCheckPanelAndLockAgainBeforeInput() {
        var relights = 0
        var ready = false
        var result: Int? = null
        fun attempt(settle: () -> Int?) =
            controller.beforeInput({ ready }, { result }, { relights++; true }, settle)
        assertEquals(WakeUnlockResult.WAKE_FAILED, attempt { null })
        assertEquals(1, relights)
        assertNull(attempt { ready = true; null })
        assertEquals(2, relights)
        assertNull(attempt { error("already on") })
        ready = false
        assertEquals(WakeUnlockResult.OK, attempt { ready = true; result = WakeUnlockResult.OK; null })
        result = WakeUnlockResult.UNSUPPORTED
        assertEquals(result, attempt { error("unknown lock state") })
        assertEquals(3, relights)
    }
}
