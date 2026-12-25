package com.xlm.aperiolite

import com.xlm.aperiolite.data.MemoryEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryEngineTest {

    @Test fun deduplicatesIdenticalOrNearDuplicateEntries() {
        val first = MemoryEngine.Entry("m1", "偏好", "回复尽量简洁直接", importance = 3, updatedAtMs = 1000L)
        val dup = MemoryEngine.Entry("m2", "偏好", "回复尽量简洁直接。", importance = 5, updatedAtMs = 2000L)
        val merged = MemoryEngine.upsert(listOf(first), dup)
        assertTrue(merged.deduplicated)
        assertEquals(1, merged.entries.size)
        assertEquals(5, merged.activeEntry.importance)
    }

    @Test fun detectsConflictAndSupersedesOlderEntryByKeyHint() {
        val old = MemoryEngine.Entry("m1", "环境", "默认模型是 gpt-4o", keyHint = "default_model", updatedAtMs = 1000L)
        val next = MemoryEngine.Entry("m2", "环境", "默认模型是 claude-sonnet", keyHint = "default_model", updatedAtMs = 2000L)
        val res = MemoryEngine.upsert(listOf(old), next)
        assertEquals(1, res.conflicts.size)
        assertEquals("m2", res.entries.first { it.id == "m1" }.supersededBy)
    }

    @Test fun searchExcludesSupersededEntriesByDefault() {
        val entries = listOf(
            MemoryEngine.Entry("m1", "偏好", "默认语言英文", keyHint = "lang", updatedAtMs = 1000L, supersededBy = "m2"),
            MemoryEngine.Entry("m2", "偏好", "默认语言中文", keyHint = "lang", updatedAtMs = 2000L)
        )
        val hits = MemoryEngine.search(entries, "默认语言", nowMs = 3000L)
        assertEquals(1, hits.size)
        assertEquals("m2", hits.first().entry.id)
    }
}
