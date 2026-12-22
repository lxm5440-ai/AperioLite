package com.xlm.aperiolite

import com.xlm.aperiolite.sync.ChatSyncPlanner
import com.xlm.aperiolite.sync.SyncAction
import com.xlm.aperiolite.sync.SyncPageMeta
import com.xlm.aperiolite.sync.SyncTombstone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 跨设备同步规划：增量、墓碑、冲突副本。 */
class ChatSyncTest {

    private fun page(id: String, at: Long, hash: String) =
        SyncPageMeta(id, id, at, 1, hash)

    @Test
    fun pushPullAndInSync() {
        val actions = ChatSyncPlanner.plan(
            local = listOf(page("a", 100, "h1"),
                page("b", 100, "h2")),
            remote = listOf(page("b", 100, "h2"),
                page("c", 100, "h3")),
            tombstones = emptyList(), lastSyncAt = 50)
        assertTrue(SyncAction.Push("a") in actions)
        assertTrue(SyncAction.Pull("c") in actions)
        assertTrue(SyncAction.InSync in actions)
    }

    @Test
    fun tombstoneDeletesAndBlocksResurrect() {
        val actions = ChatSyncPlanner.plan(
            local = listOf(page("a", 100, "h1")),
            remote = listOf(page("b", 100, "h2")),
            tombstones = listOf(SyncTombstone("a", 200),
                SyncTombstone("b", 200)),
            lastSyncAt = 50)
        assertTrue(SyncAction.DeleteLocal("a") in actions)
        assertTrue(actions.none {
            it is SyncAction.Pull && it.pageId == "b" })
    }

    @Test
    fun bothChangedKeepsConflictCopy() {
        val actions = ChatSyncPlanner.plan(
            local = listOf(page("a", 300, "hl")),
            remote = listOf(page("a", 400, "hr")),
            tombstones = emptyList(), lastSyncAt = 100)
        assertEquals(listOf(SyncAction.KeepConflictCopy("a")),
            actions)
    }

    @Test
    fun pruneOldTombstones() {
        val now = 200L * 24 * 3600 * 1000
        val kept = ChatSyncPlanner.pruneTombstones(
            listOf(SyncTombstone("old", 0),
                SyncTombstone("new", now - 1000)), now)
        assertEquals(listOf("new"), kept.map { it.pageId })
    }
}
