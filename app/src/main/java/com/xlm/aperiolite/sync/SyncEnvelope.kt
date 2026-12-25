package com.xlm.aperiolite.sync

/**
 * P3 跨设备同步增量信封与冲突合并器（LWW + Tombstone）。
 *
 * 安全红线：导出跨设备同步快照时自动剔除设备绑定的密钥与密文字段，
 * 避免泄露或把本机解不开的 Android Keystore 密文覆盖到其他设备。
 */
object SyncEnvelope {

    data class SyncItem(
        val key: String,
        val payload: String,
        val updatedAtMs: Long,
        val deleted: Boolean = false,
        val deviceId: String = ""
    )

    data class MergeSummary(
        val merged: Map<String, SyncItem>,
        val appliedFromRemote: Int,
        val keptLocal: Int,
        val conflictsResolved: Int,
        val strippedSecrets: Int
    )

    private val sensitiveKeyTokens = listOf(
        "token", "secret", "password", "apikey", "api_key",
        "credential", "accesstoken", "refreshtoken", "keystore", "privatekey",
        "oauth_state", "pkce_verifier", "code_verifier"
    )
    private val sensitivePayloadPatterns = listOf(
        Regex("""sk-[A-Za-z0-9_-]{12,}"""),
        Regex("""gh[pousr]_[A-Za-z0-9]{12,}"""),
        Regex("""github_pat_[A-Za-z0-9_]{12,}"""),
        Regex("""(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|password|passwd|secret)\s*[:=]\s*['"]?[A-Za-z0-9_.-]{4,}"""),
        Regex("""(密码|口令|密钥)\s*[:：]?\s*\S+""")
    )

    fun isSensitiveKey(key: String): Boolean {
        val lower = key.trim().lowercase()
        return sensitiveKeyTokens.any { it in lower }
    }

    fun isSensitivePayload(payload: String): Boolean =
        sensitivePayloadPatterns.any { it.containsMatchIn(payload) }

    private fun shouldStrip(item: SyncItem): Boolean =
        isSensitiveKey(item.key) || isSensitivePayload(item.payload)

    /** 合并本地与远端记录：自动过滤敏感键和凭据载荷；同键按 updatedAtMs 取较新值，相同时间戳按 deviceId 确定性裁决。 */
    fun merge(local: List<SyncItem>, remote: List<SyncItem>): MergeSummary {
        val out = LinkedHashMap<String, SyncItem>()
        var stripped = 0
        var appliedRemote = 0
        var keptLocal = 0
        var conflicts = 0

        for (item in local) {
            if (shouldStrip(item)) {
                stripped++
                continue
            }
            out[item.key] = item
        }

        for (rem in remote) {
            if (shouldStrip(rem)) {
                stripped++
                continue
            }
            val cur = out[rem.key]
            if (cur == null) {
                out[rem.key] = rem
                appliedRemote++
                continue
            }
            if (cur.payload == rem.payload && cur.deleted == rem.deleted) {
                if (rem.updatedAtMs > cur.updatedAtMs) out[rem.key] = rem
                keptLocal++
                continue
            }
            conflicts++
            val remoteWins = when {
                rem.updatedAtMs != cur.updatedAtMs -> rem.updatedAtMs > cur.updatedAtMs
                else -> rem.deviceId > cur.deviceId
            }
            if (remoteWins) {
                out[rem.key] = rem
                appliedRemote++
            } else {
                keptLocal++
            }
        }

        return MergeSummary(
            merged = out,
            appliedFromRemote = appliedRemote,
            keptLocal = keptLocal,
            conflictsResolved = conflicts,
            strippedSecrets = stripped
        )
    }

    /** 计算需要推送到远端的增量集合（仅包含 sinceMs 之后变动且非敏感的记录）。 */
    fun diffSince(local: List<SyncItem>, sinceMs: Long): List<SyncItem> =
        local.filter { !shouldStrip(it) && it.updatedAtMs > sinceMs }
}
