package com.xlm.aperiolite

import com.xlm.aperiolite.core.BrowserAutomation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Browser handoff must invalidate every pre-handoff multi-step remainder. */
class BrowserHandoffTest {

    @Test fun manualTakeoverMarkerIsNeverTreatedAsStaleCleanupData() {
        assertTrue(BrowserAutomation.shouldPreserveDuringCleanup(
            "manual_takeover"))
        assertFalse(BrowserAutomation.shouldPreserveDuringCleanup(
            "handoff_snapshot.txt"))
        assertFalse(BrowserAutomation.shouldPreserveDuringCleanup(
            "result_123.json"))
    }

    @Test fun ordinaryReadDoesNotInvalidateBatchByItself() {
        assertFalse(BrowserAutomation.shouldStopStepsAfterHandoff(
            BrowserAutomation.Outcome(true, "普通页面读取")))
    }

    @Test fun consumedHandoffSnapshotStopsOldBatch() {
        assertTrue(BrowserAutomation.shouldStopStepsAfterHandoff(
            BrowserAutomation.Outcome(
                true, "用户交回时的最新页面",
                handoffSnapshot = true)))
    }
}
