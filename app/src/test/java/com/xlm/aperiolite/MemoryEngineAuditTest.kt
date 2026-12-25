package com.xlm.aperiolite

import com.xlm.aperiolite.data.AutoMemory
import com.xlm.aperiolite.data.MemoryEngine
import com.xlm.aperiolite.data.MemoryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryEngineAuditTest {

    @Test fun rejectsSensitiveDataOnUpsertAndCorrect() {
        val secret = MemoryEngine.Entry("m1", "账号", "我的 API key 是 sk-1234567890abcdef")
        val res = MemoryEngine.upsert(emptyList(), secret)
        assertEquals("sensitive_content_blocked", res.rejectedReason)
        assertTrue(res.entries.isEmpty())

        val valid = MemoryEngine.Entry("m2", "偏好", "回复用中文", updatedAtMs = 1000L)
        val afterBadCorrect = MemoryEngine.correct(listOf(valid), "m2", "m3", "密码是 abc123456")
        assertEquals(1, afterBadCorrect.size)
        assertEquals("m2", afterBadCorrect.single().id)
    }

    @Test fun legacyMemoryItemRoundTripPreservesImportedDowngrade() {
        val legacy = MemoryItem(42L, AutoMemory.downgradeImported("常用简体中文"), 123456L)
        val engineEntry = MemoryEngine.fromLegacy(legacy)
        assertTrue(engineEntry.imported)
        assertEquals("legacy_42", engineEntry.id)
        val back = MemoryEngine.toLegacy(engineEntry)
        assertEquals(42L, back.id)
        assertTrue(AutoMemory.isImported(back.text))
    }

    @Test fun exportAndImportHandlesCorruptionSensitiveFilterAndFutureVersion() {
        val entries = listOf(
            MemoryEngine.Entry("m1", "偏好", "默认简洁输出", importance = 4, updatedAtMs = 1000L),
            MemoryEngine.Entry("m2", "危险", "token ghp_1234567890abcdef", importance = 3, updatedAtMs = 2000L)
        )
        val exported = MemoryEngine.exportJson(entries)
        val report = MemoryEngine.importJson(exported)
        assertTrue(report.compatible)
        assertEquals(1, report.importedCount)
        assertTrue(report.entries.single().imported)
        assertTrue(AutoMemory.isImported(report.entries.single().content))

        val corrupted = MemoryEngine.importJson("{not-valid-json")
        assertFalse(corrupted.compatible)
        assertEquals(0, corrupted.importedCount)

        val future = MemoryEngine.importJson("""{"schemaVersion":99,"items":[]}""")
        assertFalse(future.compatible)
        assertTrue(future.warning.contains("v99"))
    }

    @Test fun searchScoresRecentEntriesHigherThanOldEntries() {
        val old = MemoryEngine.Entry("old", "习惯", "每天早上喝咖啡", updatedAtMs = 0L)
        val recent = MemoryEngine.Entry("new", "习惯", "每天早上喝美式咖啡", updatedAtMs = 90L * 24 * 60 * 60 * 1000L)
        val hits = MemoryEngine.search(listOf(old, recent), "早上喝咖啡", nowMs = 91L * 24 * 60 * 60 * 1000L)
        assertEquals(2, hits.size)
        assertEquals("new", hits.first().entry.id)
    }
}
