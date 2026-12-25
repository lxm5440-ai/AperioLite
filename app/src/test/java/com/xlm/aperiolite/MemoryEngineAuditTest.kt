package com.xlm.aperiolite

import com.xlm.aperiolite.data.MemoryEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryEngineAuditTest {

    @Test fun upsertDeduplicatesAndKeepsTheStrongerEntry() {
        val first = MemoryEngine.Entry("m1", "偏好", "回复尽量简洁直接", importance = 3, updatedAtMs = 1000L)
        val duplicate = MemoryEngine.Entry("m2", "偏好", "回复尽量简洁直接。", importance = 5, updatedAtMs = 2000L)
        val result = MemoryEngine.upsert(listOf(first), duplicate)
        assertTrue(result.deduplicated)
        assertEquals(1, result.entries.size)
        assertEquals(5, result.activeEntry.importance)
    }

    @Test fun correctionPreservesHistoryAndCreatesReplacement() {
        val old = MemoryEngine.Entry("m1", "偏好", "默认语言英文", keyHint = "language")
        val corrected = MemoryEngine.correct(listOf(old), "m1", "m2", "默认语言中文", nowMs = 2000L)
        assertEquals("m2", corrected.last().id)
        assertEquals("m2", corrected.first().supersededBy)
        assertEquals("默认语言中文", corrected.last().content)
    }

    @Test fun searchRanksRecentMatchingEntriesHigher() {
        val old = MemoryEngine.Entry("old", "习惯", "每天早上喝咖啡", updatedAtMs = 0L)
        val recent = MemoryEngine.Entry("new", "习惯", "每天早上喝美式咖啡", updatedAtMs = 90L * 24 * 60 * 60 * 1000L)
        val hits = MemoryEngine.search(
            listOf(old, recent),
            "早上喝咖啡",
            nowMs = 91L * 24 * 60 * 60 * 1000L
        )
        assertEquals(2, hits.size)
        assertEquals("new", hits.first().entry.id)
    }
}
