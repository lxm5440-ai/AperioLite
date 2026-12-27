package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

// 高频常量正则统一缓存（避免函数内重复编译）
private val cachedOptRegexLongTermMemorySystem1 by lazy { Regex("[。！？!?\\n]+") }

enum class MemoryCategory {
    USER_PREFERENCE,
    PERSONAL_PROFILE,
    PROJECT_FACT,
    TASK_EXPERIENCE,
    CONVERSATION_SUMMARY
}

data class LongTermMemoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val category: MemoryCategory,
    val key: String,
    val content: String,
    val importance: Double = 0.5,      // 0.0 ~ 1.0
    val confidence: Double = 0.8,      // 0.0 ~ 1.0
    val source: String = "conversation", // "user_explicit" | "conversation" | "agent_verified" | "imported" | "untrusted_tool"
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val lastAccessedAtMs: Long = System.currentTimeMillis(),
    val accessCount: Int = 0,
    val supersededById: String? = null,
    val forgotten: Boolean = false,
    val tags: Set<String> = emptySet()
)

data class MemoryQueryResult(
    val entry: LongTermMemoryEntry,
    val score: Double
)

data class MemoryImportReport(
    val imported: Int,
    val merged: Int,
    val skippedSensitive: Int,
    val skippedInvalid: Int,
    val compatible: Boolean = true,
    val warning: String = ""
)

data class CleanupReport(
    val removedForgotten: Int,
    val removedLowValue: Int
)

/**
 * 长期记忆系统（第二部分完整实现）：
 * - 分类管理（偏好 / 档案 / 项目事实 / 任务经验 / 对话摘要）
 * - 对话内容自动提取与摘要整理（本地规则，零额外模型成本）
 * - 敏感凭据拦截 + 权限隔离（不可信工具输出不得写入高权限用户偏好）
 * - 相似度去重与同键冲突取代链（supersededById）
 * - 显式纠错、遗忘与低价值清理
 * - 时间衰减混合检索与上下文注入格式化
 * - 带 schemaVersion 的容错 JSON 导入导出
 * - 旧版 MemoryItem 无损桥接
 */
class LongTermMemorySystem(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val SCHEMA_VERSION = 1
        private const val HALF_LIFE_MS = 30.0 * 24 * 60 * 60 * 1000L

        private val SENSITIVE_PATTERNS = listOf(
            Regex("""sk-[A-Za-z0-9_\-]{12,}"""),
            Regex("""gh[pousr]_[A-Za-z0-9]{12,}"""),
            Regex("""github_pat_[A-Za-z0-9_]{12,}"""),
            Regex("""AIza[0-9A-Za-z\-_]{12,}"""),
            Regex("""AKIA[0-9A-Z]{12,}"""),
            Regex("""eyJ[A-Za-z0-9_\-]+\.eyJ[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+"""),
            Regex("""-----BEGIN"""),
            Regex("""(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd)\s*[:=]\s*['"]?[A-Za-z0-9_\-\.]{4,}"""),
            Regex("""(密码|口令|密钥|验证码|动态码|身份证|银行卡|信用卡)\s*[:：]?\s*\S+"""),
            Regex("""(?<![0-9])1[3-9][0-9]{9}(?![0-9])"""),
            Regex("""(?<![0-9])[0-9]{17}[0-9Xx](?![0-9Xx])""")
        )

        private val EPHEMERAL_PATTERNS = listOf(
            Regex("""(今天|明天|后天|今晚|明早|刚才|刚刚|现在|此刻|待会儿|待会|一会儿|一会|马上|这次|这一次|临时|暂且|暂时)"""),
            Regex("""([0-9一二三四五六七八九十半]+\s*(分钟|小时|秒)后)"""),
            Regex("""(今天|明天|今晚).{0,6}(开会|出门|吃饭|买|提醒|取件|出发)""")
        )

        private val DURABLE_OVERRIDE_PATTERNS = listOf(
            Regex("""(每天|每日|每周|每月|每年|长期|一直|总是|向来|默认|以后都|今后都|每次都)""")
        )

        private val EXTRACT_PREF_PATTERNS = listOf(
            Regex("""^(以后|今后|默认|每次)(请|都|要|尽量|不要|别)(.+)$"""),
            Regex("""^(我习惯|我偏好|我喜欢|我不喜欢|我讨厌)(.+)$"""),
            Regex("""^(请)?(记住|记一下|记下来)[:：,，]?\s*(.+)$""")
        )

        private val EXTRACT_PROFILE_PATTERNS = listOf(
            Regex("""^(我叫|我的名字是|我是)(.+)$"""),
            Regex("""^(我住在|我来自|我在.+工作|我公司是)(.+)$""")
        )

        private val PUNCT_REGEX = Regex("""[\p{Punct}，。！？、；：（）「」【】\s]+""")
        private val SPACE_REGEX = Regex("""\s+""")
    }

    private val store = ConcurrentHashMap<String, LongTermMemoryEntry>()

    /** 判定是否属于一次性/临时状态信息，避免误写入长期记忆。 */
    fun isTransientMemory(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true
        if (DURABLE_OVERRIDE_PATTERNS.any { it.containsMatchIn(clean) }) return false
        return EPHEMERAL_PATTERNS.any { it.containsMatchIn(clean) }
    }

    fun containsSensitiveData(text: String): Boolean {
        if (text.isBlank()) return false
        return SENSITIVE_PATTERNS.any { it.containsMatchIn(text) }
    }

    fun size(): Int = store.size

    fun activeEntries(): List<LongTermMemoryEntry> =
        store.values.filter { !it.forgotten && it.supersededById == null }
            .sortedByDescending { it.updatedAtMs }

    fun getById(id: String): LongTermMemoryEntry? = store[id]

    /**
     * 新增或更新记忆。
     * - 敏感信息直接拒绝；
     * - 权限隔离：source="untrusted_tool" 不得写入 USER_PREFERENCE / PERSONAL_PROFILE；
     * - 同 category + key 内容高度相似则合并；冲突则建立 supersededById 取代链；
     * - 同 category 跨键相似度 >= 0.90 直接去重合并。
     */
    fun upsert(
        category: MemoryCategory,
        key: String,
        content: String,
        importance: Double = 0.5,
        confidence: Double = 0.8,
        source: String = "conversation",
        tags: Set<String> = emptySet()
    ): Result<LongTermMemoryEntry> {
        val normKey = normalizeKey(key)
        val normContent = content.trim().take(500)
        if (normKey.isEmpty() || normContent.isEmpty()) {
            return Result.failure(IllegalArgumentException("记忆键或内容不能为空"))
        }
        if (containsSensitiveData(normContent)) {
            return Result.failure(SecurityException("检测到疑似敏感信息，已阻止写入长期记忆"))
        }
        if (source == "untrusted_tool" &&
            (category == MemoryCategory.USER_PREFERENCE || category == MemoryCategory.PERSONAL_PROFILE)
        ) {
            return Result.failure(SecurityException("权限隔离：不可信工具输出不得写入用户偏好或个人档案"))
        }

        val now = clockMs()
        val clampedImp = importance.coerceIn(0.0, 1.0)
        val clampedConf = if (source == "imported") {
            confidence.coerceIn(0.0, 0.55)
        } else {
            confidence.coerceIn(0.0, 1.0)
        }

        val existingSameKey = store.values.firstOrNull {
            !it.forgotten && it.supersededById == null && it.category == category && it.key == normKey
        }
        if (existingSameKey != null) {
            val sim = jaccardSimilarity(existingSameKey.content, normContent)
            if (sim >= 0.82) {
                val merged = existingSameKey.copy(
                    importance = max(existingSameKey.importance, clampedImp),
                    confidence = max(existingSameKey.confidence, clampedConf),
                    updatedAtMs = now,
                    lastAccessedAtMs = now,
                    tags = existingSameKey.tags + tags
                )
                store[merged.id] = merged
                return Result.success(merged)
            }
            val replacement = LongTermMemoryEntry(
                category = category,
                key = normKey,
                content = normContent,
                importance = max(existingSameKey.importance, clampedImp),
                confidence = clampedConf,
                source = source,
                createdAtMs = now,
                updatedAtMs = now,
                lastAccessedAtMs = now,
                tags = tags
            )
            store[existingSameKey.id] = existingSameKey.copy(
                supersededById = replacement.id,
                updatedAtMs = now
            )
            store[replacement.id] = replacement
            return Result.success(replacement)
        }

        val duplicate = store.values.firstOrNull {
            !it.forgotten && it.supersededById == null &&
                it.category == category && jaccardSimilarity(it.content, normContent) >= 0.90
        }
        if (duplicate != null) {
            val merged = duplicate.copy(
                importance = max(duplicate.importance, clampedImp),
                confidence = max(duplicate.confidence, clampedConf),
                updatedAtMs = now,
                lastAccessedAtMs = now,
                tags = duplicate.tags + tags
            )
            store[merged.id] = merged
            return Result.success(merged)
        }

        val entry = LongTermMemoryEntry(
            category = category,
            key = normKey,
            content = normContent,
            importance = clampedImp,
            confidence = clampedConf,
            source = source,
            createdAtMs = now,
            updatedAtMs = now,
            lastAccessedAtMs = now,
            tags = tags
        )
        store[entry.id] = entry
        return Result.success(entry)
    }

    /** 显式纠错：用新内容取代指定记忆，可信度提升至 0.98。 */
    fun correct(
        targetId: String,
        correctedContent: String,
        source: String = "user_correction"
    ): Result<LongTermMemoryEntry> {
        val old = store[targetId]
            ?: return Result.failure(NoSuchElementException("未找到目标记忆: $targetId"))
        val clean = correctedContent.trim().take(500)
        if (clean.isEmpty()) {
            return Result.failure(IllegalArgumentException("纠错内容不能为空"))
        }
        if (containsSensitiveData(clean)) {
            return Result.failure(SecurityException("纠错内容包含疑似敏感信息，已拒绝"))
        }
        val now = clockMs()
        val replacement = old.copy(
            id = UUID.randomUUID().toString(),
            content = clean,
            confidence = 0.98,
            source = source,
            createdAtMs = now,
            updatedAtMs = now,
            lastAccessedAtMs = now,
            accessCount = 0,
            supersededById = null,
            forgotten = false
        )
        store[old.id] = old.copy(supersededById = replacement.id, updatedAtMs = now)
        store[replacement.id] = replacement
        return Result.success(replacement)
    }

    /** 软遗忘指定记忆（保留记录供审计，默认检索不再返回）。 */
    fun forget(targetId: String): Boolean {
        val old = store[targetId] ?: return false
        store[targetId] = old.copy(forgotten = true, updatedAtMs = clockMs())
        return true
    }

    /** 清理已遗忘及超过 maxAgeMs 且低重要度/低访问的旧记忆。 */
    fun cleanup(
        maxAgeMs: Long = 90L * 24 * 60 * 60 * 1000L,
        minImportanceToKeep: Double = 0.4
    ): CleanupReport {
        val now = clockMs()
        var removedForgotten = 0
        var removedLow = 0
        val toRemove = ArrayList<String>()
        for (e in store.values) {
            if (e.forgotten) {
                toRemove += e.id
                removedForgotten++
            } else if (e.supersededById != null && (now - e.updatedAtMs) > maxAgeMs) {
                toRemove += e.id
                removedLow++
            } else if (e.importance < minImportanceToKeep &&
                e.accessCount == 0 &&
                (now - e.lastAccessedAtMs) > maxAgeMs
            ) {
                toRemove += e.id
                removedLow++
            }
        }
        toRemove.forEach { store.remove(it) }
        return CleanupReport(removedForgotten, removedLow)
    }

    /** 从用户对话句子中本地提取长期偏好或档案（零模型调用，自动过滤敏感串）。 */
    fun extractFromUserUtterance(utterance: String): List<LongTermMemoryEntry> {
        val sentences = utterance.split(cachedOptRegexLongTermMemorySystem1)
            .map { it.trim() }
            .filter { it.length in 4..200 }
        val saved = ArrayList<LongTermMemoryEntry>()
        for (s in sentences) {
            if (containsSensitiveData(s) || isTransientMemory(s)) continue
            val isPref = EXTRACT_PREF_PATTERNS.any { it.containsMatchIn(s) }
            val isProfile = EXTRACT_PROFILE_PATTERNS.any { it.containsMatchIn(s) }
            when {
                isPref -> upsert(
                    category = MemoryCategory.USER_PREFERENCE,
                    key = "pref_" + s.take(12),
                    content = s,
                    importance = 0.75,
                    confidence = 0.85,
                    source = "conversation"
                ).getOrNull()?.let { saved += it }

                isProfile -> upsert(
                    category = MemoryCategory.PERSONAL_PROFILE,
                    key = "profile_" + s.take(10),
                    content = s,
                    importance = 0.7,
                    confidence = 0.8,
                    source = "conversation"
                ).getOrNull()?.let { saved += it }
            }
        }
        return saved
    }

    /** 将一段较长对话整理成压缩摘要记忆。 */
    fun summarizeConversation(sessionId: String, turns: List<String>, maxChars: Int = 260): Result<LongTermMemoryEntry> {
        val filtered = turns.map { it.trim() }
            .filter { it.isNotBlank() && !containsSensitiveData(it) }
        if (filtered.isEmpty()) {
            return Result.failure(IllegalArgumentException("没有可用于摘要的安全对话内容"))
        }
        val summary = filtered.takeLast(6).joinToString("；").take(maxChars)
        return upsert(
            category = MemoryCategory.CONVERSATION_SUMMARY,
            key = "summary_$sessionId",
            content = summary,
            importance = 0.55,
            confidence = 0.75,
            source = "conversation"
        )
    }

    /** 时间衰减混合检索：关键词重合 + 相似度 + 重要度 + 可信度 + 时间衰减 + 访问热度。 */
    fun search(
        query: String,
        limit: Int = 6,
        categories: Set<MemoryCategory>? = null,
        minConfidence: Double = 0.0,
        recordAccess: Boolean = true
    ): List<MemoryQueryResult> {
        val qNorm = normalizeText(query)
        val qTokens = tokenize(query)
        val now = clockMs()
        val candidates = store.values.filter { e ->
            !e.forgotten &&
                e.supersededById == null &&
                e.confidence >= minConfidence &&
                (categories == null || e.category in categories)
        }
        if (qNorm.isEmpty()) {
            return candidates
                .sortedByDescending { it.importance * it.confidence }
                .take(limit.coerceIn(1, 50))
                .map { MemoryQueryResult(it, it.importance * it.confidence) }
        }

        val hits = candidates.mapNotNull { e ->
            val hay = normalizeText("${e.key} ${e.content} ${e.tags.joinToString(" ")}")
            val cTokens = tokenize(hay)
            val exact = if (qNorm in hay) 3.0 else 0.0
            val overlap = qTokens.count { it in cTokens }.toDouble()
            val sim = jaccardSimilarity(qTokens, cTokens) * 4.0
            if (exact == 0.0 && overlap == 0.0) return@mapNotNull null

            val ageMs = (now - e.updatedAtMs).coerceAtLeast(0L).toDouble()
            val recency = exp(-ageMs / HALF_LIFE_MS) * 1.4
            val accessBoost = ln(1.0 + e.accessCount.toDouble()) * 0.25
            val weight = (e.importance * 1.2) + (e.confidence * 0.8)
            val total = exact + (overlap * 0.5) + sim + recency + accessBoost + weight
            MemoryQueryResult(e, total)
        }.sortedByDescending { it.score }
            .take(limit.coerceIn(1, 50))

        if (recordAccess) {
            hits.forEach { hit ->
                val cur = store[hit.entry.id] ?: return@forEach
                store[cur.id] = cur.copy(
                    lastAccessedAtMs = now,
                    accessCount = cur.accessCount + 1
                )
            }
        }
        return hits
    }

    /** 格式化为可直接注入模型 system prompt 的紧凑记忆上下文（带字数预算与导入降级标识）。 */
    fun buildContextBlock(query: String, maxChars: Int = 900, limit: Int = 6): String {
        val hits = search(query, limit = limit, minConfidence = 0.35)
        if (hits.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("[长期记忆参考]\n")
        for (h in hits) {
            val e = h.entry
            val prefix = if (e.source == "imported") "（导入参考）" else ""
            val line = "- [${e.category.name}] $prefix${e.content}\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString().trimEnd()
    }

    /** 旧版 MemoryItem 无损桥接（保持 Memory.kt 不被修改）。 */
    fun importLegacyItems(items: List<MemoryItem>): Int {
        var count = 0
        for (item in items) {
            val isImp = AutoMemory.isImported(item.text)
            val res = upsert(
                category = MemoryCategory.PERSONAL_PROFILE,
                key = "legacy_${item.id}",
                content = item.text,
                importance = if (isImp) 0.4 else 0.65,
                confidence = if (isImp) 0.5 else 0.85,
                source = if (isImp) "imported" else "conversation"
            )
            if (res.isSuccess) count++
        }
        return count
    }

    fun exportLegacyItems(): List<MemoryItem> = activeEntries().mapIndexed { idx, e ->
        val id = e.key.removePrefix("legacy_").toLongOrNull() ?: (idx + 1).toLong()
        val text = if (e.source == "imported") AutoMemory.downgradeImported(e.content) else e.content
        MemoryItem(id = id, text = text, createdAt = e.updatedAtMs)
    }

    /** 导出带 schemaVersion 的 JSON 备份（自动排除敏感内容）。 */
    fun exportJson(): String {
        val arr = JSONArray()
        store.values.filterNot { containsSensitiveData(it.content) }.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("category", e.category.name)
                    .put("key", e.key)
                    .put("content", e.content)
                    .put("importance", e.importance)
                    .put("confidence", e.confidence)
                    .put("source", e.source)
                    .put("createdAtMs", e.createdAtMs)
                    .put("updatedAtMs", e.updatedAtMs)
                    .put("lastAccessedAtMs", e.lastAccessedAtMs)
                    .put("accessCount", e.accessCount)
                    .put("supersededById", e.supersededById ?: JSONObject.NULL)
                    .put("forgotten", e.forgotten)
                    .put("tags", JSONArray(e.tags.toList()))
            )
        }
        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("entries", arr)
            .toString()
    }

    /** 容错 JSON 导入：坏 JSON / 未来高版本 / 单条损坏 / 敏感内容均安全处理，导入项统一降级标记。 */
    fun importJson(raw: String): MemoryImportReport {
        val root = runCatching { JSONObject(raw) }.getOrNull()
            ?: return MemoryImportReport(0, 0, 0, 1, compatible = false, warning = "JSON 解析失败")
        val ver = root.optInt("schemaVersion", 1)
        if (ver > SCHEMA_VERSION) {
            return MemoryImportReport(
                0, 0, 0, 0,
                compatible = false,
                warning = "不支持的记忆备份版本 v$ver（当前支持 v$SCHEMA_VERSION）"
            )
        }
        val arr = root.optJSONArray("entries")
            ?: return MemoryImportReport(0, 0, 0, 1, compatible = true, warning = "缺少 entries 数组")
        var imported = 0
        var merged = 0
        var skippedSensitive = 0
        var skippedInvalid = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) {
                skippedInvalid++
                continue
            }
            val key = o.optString("key").trim()
            val content = o.optString("content").trim()
            if (key.isBlank() || content.isBlank()) {
                skippedInvalid++
                continue
            }
            if (containsSensitiveData(content)) {
                skippedSensitive++
                continue
            }
            val cat = runCatching { MemoryCategory.valueOf(o.optString("category")) }
                .getOrDefault(MemoryCategory.CONVERSATION_SUMMARY)
            val tagsArr = o.optJSONArray("tags") ?: JSONArray()
            val tags = (0 until tagsArr.length()).mapNotNull { j ->
                tagsArr.optString(j).takeIf { it.isNotBlank() }
            }.toSet()
            val prevSize = store.size
            val res = upsert(
                category = cat,
                key = key,
                content = content,
                importance = o.optDouble("importance", 0.5),
                confidence = o.optDouble("confidence", 0.5),
                source = "imported",
                tags = tags
            )
            if (res.isSuccess) {
                if (store.size > prevSize) imported++ else merged++
            } else {
                skippedInvalid++
            }
        }
        return MemoryImportReport(imported, merged, skippedSensitive, skippedInvalid)
    }

    private fun normalizeKey(key: String): String =
        key.trim().lowercase().replace(SPACE_REGEX, "_").take(80)

    private fun normalizeText(text: String): String =
        text.trim().lowercase().replace(PUNCT_REGEX, " ").replace(SPACE_REGEX, " ").trim()

    private fun tokenize(text: String): Set<String> {
        val norm = normalizeText(text)
        if (norm.isEmpty()) return emptySet()
        val words = norm.split(' ').filter { it.length >= 2 }
        val bigrams = HashSet<String>()
        val compact = norm.replace(" ", "")
        if (compact.length >= 2) {
            for (i in 0 until compact.length - 1) {
                bigrams += compact.substring(i, i + 2)
            }
        }
        return (words + bigrams).toSet()
    }

    private fun jaccardSimilarity(a: String, b: String): Double =
        jaccardSimilarity(tokenize(a), tokenize(b))

    private fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }.toDouble()
        val union = (a.size + b.size - inter).coerceAtLeast(1.0)
        return inter / union
    }
}
