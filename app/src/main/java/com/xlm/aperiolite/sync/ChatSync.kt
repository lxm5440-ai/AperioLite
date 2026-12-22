package com.xlm.aperiolite.sync

import com.xlm.aperiolite.data.ChatPage
import java.security.MessageDigest

/**
 * 跨设备对话同步：先落合并判定，传输还没接，
 * 入口未开放，不冒充已经能同步。
 *
 * 按 AP 现有结构定规矩：
 * - 粒度是对话页 ChatPage，一页一段对话；工作页
 *   WorkPage 是本机工作区，不同步。
 * - 每页带内容哈希（标题/改名标记/每条消息的
 *   角色+正文+时刻），哈希一样就不传，只传变了的页。
 * - 删除靠墓碑记录（页 id + 删除时刻），保留 90 天，
 *   对端见到墓碑删本地页，旧副本不许复活；
 *   删除后又真改过的新版（时刻晚于墓碑）才拉回来。
 * - 同页两边在上次同步后都改过 = 冲突，输的那版
 *   另存「冲突副本」页，不静默丢任何一版。
 * - 附件本体不同步，只随消息同步附件记录
 *   （名称/类型/大小，见 MsgAttachment），对端
 *   显示「附件在另一台设备」。
 * - 模型密钥/设备令牌永不同步；同步开关默认关，
 *   用户打开才传。通道复用现有设备配对/加密中转，
 *   不混进工具队列和直控队列。
 *
 * 待接线时处理：ChatPage.id 是本机按时刻生成的
 * Long，两台设备同毫秒新建的页 id 会撞。传输接线
 * 前要给页加来源设备标记，同步 id 以标记+页 id
 * 为准；在那之前本文件只做判定，不真传。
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

    /** 墓碑保留天数：过期清掉，太旧的删除不再追。 */
    const val TOMBSTONE_KEEP_DAYS = 90L

    /** 本机对话页 → 同步元数据，哈希口径两边必须一致。 */
    fun metaOf(page: ChatPage): SyncPageMeta {
        val digest = MessageDigest.getInstance("SHA-256")
        fun feed(s: String) {
            digest.update(s.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        feed(page.title)
        feed(if (page.renamed) "renamed" else "auto")
        for (m in page.msgs) {
            feed(m.role)
            feed(m.text)
            feed(m.at.toString())
        }
        val hash = digest.digest()
            .joinToString("") { "%02x".format(it) }
        return SyncPageMeta(
            pageId = page.id.toString(),
            title = page.displayTitle(),
            updatedAt = page.updatedAt,
            msgCount = page.msgs.size,
            contentHash = hash)
    }

    /**
     * 对比本地/远端页元数据+墓碑，算同步动作。
     * lastSyncAt 之后两边都改过同一页 = 冲突；
     * 只有一边改过就拉新推旧，不打扰用户。
     */
    fun plan(local: List<SyncPageMeta>,
        remote: List<SyncPageMeta>,
        tombstones: List<SyncTombstone>,
        lastSyncAt: Long): List<SyncAction> {
        val actions = mutableListOf<SyncAction>()
        val localById = local.associateBy { it.pageId }
        val remoteById = remote.associateBy { it.pageId }
        // 同页多条墓碑只认最新一次删除。
        val tombById = tombstones
            .groupBy { it.pageId }
            .mapValues { (_, list) ->
                list.maxByOrNull { it.deletedAt } }
        val ids = localById.keys + remoteById.keys
        for (id in ids.sorted()) {
            val l = localById[id]
            val r = remoteById[id]
            val tomb = tombById[id]
            when {
                // 本地这版不比删除新：删掉，不复活。
                tomb != null && l != null &&
                    tomb.deletedAt >= l.updatedAt &&
                    (r == null ||
                        tomb.deletedAt >= r.updatedAt) ->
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
        list.filter {
            now - it.deletedAt <=
                TOMBSTONE_KEEP_DAYS * 24 * 3600 * 1000 }
}
