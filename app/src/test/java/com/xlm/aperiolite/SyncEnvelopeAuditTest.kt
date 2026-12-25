package com.xlm.aperiolite

import com.xlm.aperiolite.sync.SyncEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncEnvelopeAuditTest {

    @Test fun filtersSecretKeysAndSecretBearingPayloads() {
        val local = listOf(
            SyncEnvelope.SyncItem("note_clean", "普通笔记内容", 100L, deviceId = "A"),
            SyncEnvelope.SyncItem("note_leak", "临时记录 sk-1234567890abcdef", 200L, deviceId = "A"),
            SyncEnvelope.SyncItem("oauth_state", "xyz", 300L, deviceId = "A")
        )
        val res = SyncEnvelope.merge(local, emptyList())
        assertEquals(2, res.strippedSecrets)
        assertTrue(res.merged.containsKey("note_clean"))
        assertFalse(res.merged.containsKey("note_leak"))
        assertFalse(res.merged.containsKey("oauth_state"))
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
        val res = SyncEnvelope.merge(local, remote)
        assertEquals("valB", res.merged["k1"]?.payload) // devB > devA
        assertTrue(res.merged["k2"]?.deleted == true) // tombstone wins
        assertEquals(2, res.conflictsResolved)
    }

    @Test fun duplicateSyncIsIdempotentAndRejectsFutureSchema() {
        val item = SyncEnvelope.SyncItem("theme", "mint", 100L, deviceId = "devA")
        val future = SyncEnvelope.SyncItem("new_feat", "{}", 200L, deviceId = "devB", schemaVersion = 99)
        val res = SyncEnvelope.merge(listOf(item), listOf(item, future))
        assertEquals(1, res.duplicatesSkipped)
        assertEquals(1, res.rejectedFutureVersion)
        assertEquals(0, res.conflictsResolved)
        assertFalse(res.merged.containsKey("new_feat"))
    }
}
