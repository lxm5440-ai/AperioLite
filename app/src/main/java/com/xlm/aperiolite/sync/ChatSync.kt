package com.xlm.aperiolite.sync

/**
 * 跨设备对话同步最小设计（本批只落纯逻辑+设计，不接传输）：
 *
 * - 通道：复用现有加密中转（Muse 中转/设备配对令牌），
 *   独立文件模块，不混进工具队列/直控队列。
 * - 粒度：对话页为单位增量同步，每页带版本号（页内
 *   消息条数+最后修改时刻哈希），只传变了的页。
 * - 删除：墓碑记录（页 id + 删除时刻），保留 90 天，
 *   对端见到墓碑删本地页，不复活。
 * - 冲突：同页两边都改，以最后修改时刻新者胜，
 *   输的那版另存「冲突副本」页不静默丢。
 * - 附件本体不同步，只同步附件记录（名称/类型/大小），
 *   对端显示「附件在另一台设备」。
 * - 密钥/令牌永不同步；同步开关默认关，用户开才传。
 *
 * 下面是可单测的合并纯逻辑，传输接线等用户确认再做。
 */
data class SyncPageMeta(
    val pageId: String,
    val title: String,
    val updatedAt: Long,
    val msgCount: Int,
    val contentHash: String
)

data class SyncTombstone(val pageId: String, val deletedAt: Long)

sealed class SyncAction {
    data class Pull(val pageId: String) : SyncAction()
    data class Push(val pageId: String) : SyncAction()
    data class DeleteLocal(val pageId: String) : SyncAction()
    data class KeepConflictCopy(val pageId: String) : SyncAction()
    object InSync : SyncAction()
}

object ChatSyncPlanner {

    /**
     * 对比本地/远端页元数据+墓碑，算同步动作。
     * lastSyncAt 之后两边都改过同一页 = 冲突。
     */
    fun plan(local: List<SyncPageMeta>,
        remote: List<SyncPageMeta>,
        tombstones: List<SyncTombstone>,
        lastSyncAt: Long): List<SyncAction> {
        val actions = mutableListOf<SyncAction>()
        val localById = local.associateBy { it.pageId }
        val remoteById = remote.associateBy { it.pageId }
        val tombById = tombstones.associateBy { it.pageId }
        val ids = localById.keys + remoteById.keys
        for (id in ids.sorted()) {
            val l = localById[id]
            val r = remoteById[id]
            val tomb = tombById[id]
            when {
                tomb != null && l != null &&
                    tomb.deletedAt >= l.updatedAt ->
                    actions += SyncAction.DeleteLocal(id)
                l != null && r == null ->
                    actions += SyncAction.Push(id)
                l == null && r != null -> {
                    if (tomb == null ||
                        r.updatedAt > tomb.deletedAt)
                        actions += SyncAction.Pull(id)
                }
                l != null && r != null -> when {
                    l.contentHash == r.contentHash ->
                        actions += SyncAction.InSync
                    l.updatedAt > lastSyncAt &&
                        r.updatedAt > lastSyncAt ->
                        actions += SyncAction.KeepConflictCopy(id)
                    r.updatedAt > l.updatedAt ->
                        actions += SyncAction.Pull(id)
                    else -> actions += SyncAction.Push(id)
                }
            }
        }
        return actions
    }

    /** 墓碑过期清理（90 天）。 */
    fun pruneTombstones(list: List<SyncTombstone>,
        now: Long): List<SyncTombstone> =
        list.filter { now - it.deletedAt <= 90L * 24 * 3600 * 1000 }
}
