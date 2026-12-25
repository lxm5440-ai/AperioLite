package com.xlm.aperiolite.data

import kotlin.math.exp

/**
 * P3 长期记忆引擎：提供规范化去重、冲突检测/纠错、时间衰减与关键词混合检索。
 * 纯函数与轻量状态设计，可直接与现有 Memory.kt / Store.kt 数据互通。
 */
object MemoryEngine {

    data class Entry(
        val id: String,
        val topic: String,
        val content: String,
        val keyHint: String = "",
        val importance: Int = 3, // 1..5
        val updatedAtMs: Long = System.currentTimeMillis(),
        val supersededBy: String? = null
    )

    data class ConflictReport(
        val existing: Entry,
        val incoming: Entry,
        val reason: String
    )

    data class MergeResult(
        val entries: List<Entry>,
        val deduplicated: Boolean,
        val conflicts: List<ConflictReport>,
        val activeEntry: Entry
    )

    data class SearchHit(
        val entry: Entry,
        val score: Double,
        val matchReason: String
    )

    private val spaceRegex = Regex("\\s+")
    private val punctRegex = Regex("[\\p{Punct}，。！？、；：（）「」【】\\s]+")

    fun normalize(text: String): String =
        text.trim().lowercase().replace(punctRegex, " ").replace(spaceRegex, " ").trim()

    fun tokenize(text: String): Set<String> {
        val norm = normalize(text)
        if (norm.isEmpty()) return emptySet()
        val words = norm.split(' ').filter { it.length >= 2 }
        // 同时加入中文双字滑窗，提高无空格文本召回
        val bigrams = HashSet<String>()
        val compact = norm.replace(" ", "")
        if (compact.length >= 2) {
            for (i in 0 until compact.length - 1) {
                bigrams += compact.substring(i, i + 2)
            }
        }
        return (words + bigrams).toSet()
    }

    fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }.toDouble()
        val union = (a.size + b.size - inter).coerceAtLeast(1.0)
        return inter / union
    }

    /**
     * 写入新记忆：
     * - 文本高度相似（>= 0.85）则去重并保留较新/较高重要度版本；
     * - 同 keyHint 且值不同则判为冲突，将旧条目记为 supersededBy，保留历史可追溯性。
     */
    fun upsert(existing: List<Entry>, incoming: Entry): MergeResult {
        val list = existing.toMutableList()
        val incomingNorm = normalize(incoming.content)
        val incomingTokens = tokenize(incoming.content)

        // 1. 去重检测
        val dupIndex = list.indexOfFirst { e ->
            e.supersededBy == null &&
                (normalize(e.content) == incomingNorm ||
                    jaccard(tokenize(e.content), incomingTokens) >= 0.85)
        }
        if (dupIndex >= 0) {
            val old = list[dupIndex]
            val merged = old.copy(
                importance = maxOf(old.importance, incoming.importance),
                updatedAtMs = maxOf(old.updatedAtMs, incoming.updatedAtMs),
                keyHint = incoming.keyHint.ifBlank { old.keyHint }
            )
            list[dupIndex] = merged
            return MergeResult(list, deduplicated = true, conflicts = emptyList(), activeEntry = merged)
        }

        // 2. 冲突检测（同 topic + 非空 keyHint 且内容不同）
        val conflicts = ArrayList<ConflictReport>()
        if (incoming.keyHint.isNotBlank()) {
            for (i in list.indices) {
                val e = list[i]
                if (e.supersededBy != null) continue
                if (e.keyHint.equals(incoming.keyHint, ignoreCase = true) &&
                    normalize(e.content) != incomingNorm
                ) {
                    conflicts += ConflictReport(
                        existing = e,
                        incoming = incoming,
                        reason = "同键「${incoming.keyHint}」的值发生变化，旧记录已标记为被新记录取代"
                    )
                    list[i] = e.copy(supersededBy = incoming.id)
                }
            }
        }
        list += incoming
        return MergeResult(list, deduplicated = false, conflicts = conflicts, activeEntry = incoming)
    }

    /** 显式纠错：用新内容取代旧记忆条目，保持因果链清晰。 */
    fun correct(
        existing: List<Entry>,
        oldId: String,
        newId: String,
        correctedContent: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<Entry> {
        val old = existing.firstOrNull { it.id == oldId } ?: return existing
        val replacement = old.copy(
            id = newId,
            content = correctedContent.trim(),
            updatedAtMs = nowMs,
            supersededBy = null
        )
        return existing.map {
            if (it.id == oldId) it.copy(supersededBy = newId) else it
        } + replacement
    }

    /** 混合检索：关键词重合 + 主题命中 + 重要度 + 时间衰减。默认排除已取代条目。 */
    fun search(
        entries: List<Entry>,
        query: String,
        limit: Int = 6,
        nowMs: Long = System.currentTimeMillis(),
        includeSuperseded: Boolean = false
    ): List<SearchHit> {
        val qNorm = normalize(query)
        val qTokens = tokenize(query)
        if (qNorm.isEmpty()) return emptyList()
        val halfLifeMs = 30.0 * 24 * 60 * 60 * 1000L

        return entries
            .filter { includeSuperseded || it.supersededBy == null }
            .mapNotNull { e ->
                val cNorm = normalize(e.content)
                val tNorm = normalize(e.topic)
                val cTokens = tokenize(e.content + " " + e.topic + " " + e.keyHint)
                val exactBoost = if (qNorm in cNorm || qNorm in tNorm) 3.0 else 0.0
                val overlap = qTokens.count { it in cTokens }.toDouble()
                val sim = jaccard(qTokens, cTokens) * 4.0
                if (exactBoost == 0.0 && overlap == 0.0) return@mapNotNull null

                val ageMs = (nowMs - e.updatedAtMs).coerceAtLeast(0L).toDouble()
                val recency = exp(-ageMs / halfLifeMs) * 1.5
                val importance = e.importance.coerceIn(1, 5) * 0.4
                val score = exactBoost + overlap * 0.6 + sim + recency + importance
                val reason = when {
                    exactBoost > 0 -> "精确命中"
                    sim >= 0.4 -> "高相似度"
                    else -> "关键词匹配"
                }
                SearchHit(e, score, reason)
            }
            .sortedByDescending { it.score }
            .take(limit.coerceIn(1, 50))
    }
}
