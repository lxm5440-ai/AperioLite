package com.xlm.aperiolite

import com.xlm.aperiolite.sync.SyncEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncEnvelopeAuditTest {

    @Test fun filtersSensitiveKeysAndCredentialBearingPayloads() {
        val local = listOf(
            SyncEnvelope.SyncItem("note_clean", "普通笔记内容", 100L, deviceId = "A"),
            SyncEnvelope.SyncItem("note_leak", "临时记录 sk-1234567890abcdef", 200L, deviceId = "A"),
            SyncEnvelope.SyncItem("oauth_state", "xyz", 300L, deviceId = "A")
        )
        val result = SyncEnvelope.merge(local, emptyList())
        assertEquals(2, result.strippedSecrets)
        assertTrue(result.merged.containsKey("note_clean"))
        assertFalse(result.merged.containsKey("note_leak"))
        assertFalse(result.merged.containsKey("oauth_state"))
    }

    @Test fun resolvesEqualTimestampDeterministicallyAndRespectsTombstone() {
        val local = listOf(
            SyncEnvelope.SyncItem("k1", "valA", 500L, deleted = false, deviceId = "devA"),
            SyncEnvelope.SyncItem("k2", "alive", 500L, deleted = false, deviceId = "devA")
        )
        val remote = listOf(
            SyncEnvelope.SyncItem("k1", "valB", 500L, deleted = false, deviceId = "devB"),
            SyncEnvelope.SyncItem("k2", "", 600L, deleted = true, deviceId = "devB")
        )
        val result = SyncEnvelope.merge(local, remote)
        assertEquals("valB", result.merged["k1"]?.payload)
        assertTrue(result.merged["k2"]?.deleted == true)
        assertEquals(2, result.conflictsResolved)
    }

    @Test fun duplicateSyncIsIdempotent() {
        val item = SyncEnvelope.SyncItem("theme", "mint", 100L, deviceId = "devA")
        val result = SyncEnvelope.merge(listOf(item), listOf(item))
        assertEquals(1, result.merged.size)
        assertEquals(0, result.conflictsResolved)
        assertEquals("mint", result.merged["theme"]?.payload)
    }
}
