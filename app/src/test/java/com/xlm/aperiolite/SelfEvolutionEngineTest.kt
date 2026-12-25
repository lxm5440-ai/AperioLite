package com.xlm.aperiolite

import com.xlm.aperiolite.core.SelfEvolutionEngine
import com.xlm.aperiolite.core.TaskRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfEvolutionEngineTest {
    @Test fun onlyVerifiedSuccessesAndFailuresAffectCalibration() {
        SelfEvolutionEngine.reset()
        repeat(4) { SelfEvolutionEngine.observe("web_search", "搜索", true, true) }
        SelfEvolutionEngine.observe("web_search", "搜索", true, false)
        SelfEvolutionEngine.observe("web_search", "搜索", false, false)
        val p = SelfEvolutionEngine.profiles().single()
        assertEquals(5, p.samples)
        assertEquals(4, p.verifiedSuccesses)
        assertEquals(1, p.failures)
        assertEquals(SelfEvolutionEngine.Signal.HEALTHY, p.signal)
        SelfEvolutionEngine.reset()
    }

    @Test fun poorToolPerformanceProducesReviewSignalOnly() {
        SelfEvolutionEngine.reset()
        repeat(5) { SelfEvolutionEngine.observe("unstable_tool", "文件", false, false) }
        assertEquals(SelfEvolutionEngine.Signal.NEEDS_REVIEW,
            SelfEvolutionEngine.profiles().single().signal)
        assertTrue(SelfEvolutionEngine.summaryText().contains("待复核"))
        assertTrue(SelfEvolutionEngine.summaryText().contains("未自动改变"))
        SelfEvolutionEngine.reset()
    }

    @Test fun unverifiedSuccessesNeverBecomeTrainingSignals() {
        SelfEvolutionEngine.reset()
        repeat(8) { SelfEvolutionEngine.observe("maybe_tool", "其他", true, false) }
        val p = SelfEvolutionEngine.profiles().single()
        assertEquals(0, p.samples)
        assertEquals(null, p.successRate)
        assertEquals(SelfEvolutionEngine.Signal.INSUFFICIENT_DATA, p.signal)
        SelfEvolutionEngine.reset()
    }

    @Test fun existingTaskRecordsCanRebuildProfiles() {
        SelfEvolutionEngine.restore(listOf(
            TaskRecord("local_calc", "算数", true, "结果", 1L,
                domain = "计算", verified = true),
            TaskRecord("local_calc", "算数", false, "失败", 2L,
                domain = "计算")
        ))
        val p = SelfEvolutionEngine.profiles().single()
        assertEquals("local_calc", p.toolName)
        assertEquals(2, p.samples)
        assertEquals(1, p.verifiedSuccesses)
        assertFalse(p.signal == SelfEvolutionEngine.Signal.NEEDS_REVIEW)
        SelfEvolutionEngine.reset()
    }

    @Test fun observationHistoryIsBounded() {
        SelfEvolutionEngine.reset()
        repeat(350) { SelfEvolutionEngine.observe("tool", "test", false, false, it.toLong()) }
        assertEquals(300, SelfEvolutionEngine.snapshot().size)
        SelfEvolutionEngine.reset()
    }
}
