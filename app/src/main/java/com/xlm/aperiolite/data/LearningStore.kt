package com.xlm.aperiolite.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * AP 独立自主学习库。
 *
 * 与 AutoMemory 使用不同的 SharedPreferences key；不写入普通记忆、
 * 不依赖模型供应商，也不修改模型权重。数据随本机应用数据保留，
 * 模型切换时由当前 Model Adapter 按需检索注入。
 */
data class LearningEntry(
    val id: String,
    val category: String,
    val topic: String,
    val content: String,
    val observations: Int,
    val successes: Int,
    val failures: Int,
    val confidence: Double,
    val createdAt: Long,
    val updatedAt: Long
)

class LearningStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )

    companion object {
        private const val PREFS_NAME = "ap_adaptive_learning"
        private const val KEY_ENTRIES = "entries_v1"
        private const val KEY_ENABLED = "learning_enabled"
        private const val KEY_APPLY = "learning_apply_enabled"
        private const val MAX_ENTRIES = 300
        private const val MAX_CONTENT = 240
        private val lock = Any()
    }

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) { prefs.edit().putBoolean(KEY_ENABLED, value).apply() }

    var applyEnabled: Boolean
        get() = prefs.getBoolean(KEY_APPLY, true)
        set(value) { prefs.edit().putBoolean(KEY_APPLY, value).apply() }

    /** AP 自主管控专用：同步落盘并回读，避免把 apply 的内存可见误报为持久化成功。 */
    fun setEnabledSync(value: Boolean): Boolean = synchronized(lock) {
        runCatching {
            prefs.edit().putBoolean(KEY_ENABLED, value).commit() &&
                prefs.getBoolean(KEY_ENABLED, !value) == value
        }.getOrDefault(false)
    }

    /** AP 自主管控专用：同步落盘并回读经验注入开关。 */
    fun setApplyEnabledSync(value: Boolean): Boolean = synchronized(lock) {
        runCatching {
            prefs.edit().putBoolean(KEY_APPLY, value).commit() &&
                prefs.getBoolean(KEY_APPLY, !value) == value
        }.getOrDefault(false)
    }

    fun entries(): List<LearningEntry> = synchronized(lock) {
        decode(prefs.getString(KEY_ENTRIES, "[]").orEmpty())
            .sortedByDescending { it.updatedAt }
    }

    fun count(): Int = entries().size

    /** 从用户原话提取明确纠错与长期行为偏好；不收集普通个人档案事实。 */
    fun observeUserText(userText: String): List<LearningEntry> {
        if (!enabled || userText.isBlank()) return emptyList()
        val out = mutableListOf<LearningEntry>()
        val correction = SelfLearning.extractCorrection(userText)
        correction?.let {
            record("correction", "用户纠错", it, positive = null)
                ?.let { entry -> out += entry }
        }
        // AutoMemory.extract 会按自身的普通记忆规则筛选句子，可能丢掉
        // 「先给结论」这类依附在逗号后的短偏好。独立学习需要保留用户明确
        // 表达的每一项长期要求，因此同时检查原话分句，再统一做候选过滤。
        val preferenceCandidates = (
            AutoMemory.extract(userText) +
                userText.split(Regex("[，,；;。\\n]+"))
                    .map { it.trim() }
                    .mapNotNull { AutoMemory.cleanText(it) }
            ).distinctBy { it.lowercase().filter(Char::isLetterOrDigit) }
        val correctionNorm = correction?.let(::normalize).orEmpty()
        preferenceCandidates
            .filter(::isIndependentLearningCandidate)
            // 纠错正文已经单独归类；不要把同一段「先检查源码」再次
            // 当作长期偏好写入，否则一次纠错会生成两条重复学习记录。
            .filter { candidate ->
                val candidateNorm = normalize(candidate)
                correctionNorm.isEmpty() ||
                    !(correctionNorm.contains(candidateNorm) ||
                        candidateNorm.contains(correctionNorm))
            }
            .forEach { candidate ->
                record("preference", topicOf(candidate), candidate, positive = null)
                    ?.let { out += it }
            }
        return out.distinctBy { it.id }
    }

    /**
     * 这类明确表达的长期要求/工作习惯属于独立学习，不再重复写入普通记忆。
     * 个人档案事实（姓名、住址、家人、身体数据、设备/单位）不在此列。
     */
    fun isIndependentLearningCandidate(candidate: String): Boolean {
        val profileSignals = listOf(
            "我叫", "住在", "家在", "生日", "身高", "体重", "手机号",
            "手机是", "公司是", "女儿", "儿子", "老婆", "老公"
        )
        if (profileSignals.any { it in candidate }) return false
        return listOf(
            "习惯", "偏好", "喜欢", "不喜欢", "以后", "今后", "下次",
            "每次", "总是", "回复", "回答", "尽量", "直接", "不要", "别",
            "必须", "先给结论", "先检查", "先看源码", "先读源码"
        ).any { it in candidate }
    }

    fun recordManual(content: String, category: String = "strategy"): LearningEntry? {
        if (!enabled) return null
        val clean = AutoMemory.cleanText(content)?.take(MAX_CONTENT) ?: return null
        return record(category, topicOf(clean), clean, positive = null)
    }

    fun recordOutcome(tool: String, ok: Boolean, detail: String): LearningEntry? {
        if (!enabled) return null
        val safeTool = tool.trim().take(40)
        val clean = AutoMemory.cleanText(detail)?.take(160) ?: return null
        if (safeTool.isBlank()) return null
        // 同一工具的成功/失败合并统计，避免拆成两条互不关联的记录。
        return record(
            category = "tool_outcome",
            topic = safeTool,
            content = clean,
            positive = ok
        )
    }

    private fun record(
        category: String,
        topic: String,
        content: String,
        positive: Boolean?
    ): LearningEntry? = synchronized(lock) {
        if (!enabled) return@synchronized null
        val now = System.currentTimeMillis()
        val list = decode(prefs.getString(KEY_ENTRIES, "[]").orEmpty()).toMutableList()
        val norm = normalize(content)
        val index = list.indexOfFirst {
            it.category == category && it.topic.equals(topic, true) &&
                (category == "tool_outcome" ||
                    normalize(it.content) == norm ||
                    similarity(it.content, content) >= 0.72)
        }
        val updated = if (index >= 0) {
            val old = list[index]
            val observations = old.observations + 1
            val successes = old.successes + if (positive == true) 1 else 0
            val failures = old.failures + if (positive == false) 1 else 0
            old.copy(
                observations = observations,
                successes = successes,
                failures = failures,
                confidence = confidence(observations, successes, failures),
                updatedAt = now,
                content = content
            ).also { list[index] = it }
        } else {
            LearningEntry(
                id = UUID.randomUUID().toString(),
                category = category,
                topic = topic,
                content = content,
                observations = 1,
                successes = if (positive == true) 1 else 0,
                failures = if (positive == false) 1 else 0,
                confidence = confidence(1, if (positive == true) 1 else 0,
                    if (positive == false) 1 else 0),
                createdAt = now,
                updatedAt = now
            ).also { list += it }
        }
        val bounded = list.sortedByDescending { it.updatedAt }.take(MAX_ENTRIES)
        val ok = prefs.edit().putString(KEY_ENTRIES, encode(bounded)).commit()
        if (ok) updated else null
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val next = entries().filterNot { it.id == id }
        prefs.edit().putString(KEY_ENTRIES, encode(next)).commit()
    }

    fun clear(): Boolean = synchronized(lock) {
        prefs.edit().putString(KEY_ENTRIES, "[]").commit()
    }

    fun recall(query: String, limit: Int = 5): List<LearningEntry> {
        if (!applyEnabled || query.isBlank()) return emptyList()
        val q = tokens(query)
        if (q.isEmpty()) return emptyList()
        return entries().mapNotNull { entry ->
            val hit = tokens(entry.topic + " " + entry.content).intersect(q).size
            if (hit == 0) null else entry to hit
        }.sortedWith(
            compareByDescending<Pair<LearningEntry, Int>> { it.second }
                .thenByDescending { it.first.confidence }
                .thenByDescending { it.first.updatedAt }
        ).take(limit.coerceIn(1, 10)).map { it.first }
    }

    fun hintForModel(query: String): String {
        if (!applyEnabled) return ""
        // 明确记录的长期偏好不能只靠本轮关键词碰巧命中：
        // 每轮带最近 5 条用户明确偏好；纠错/工具经验仍按话题召回，
        // 避免把某个具体任务的临时纠正扩散成全局规则。
        val pinnedPreferences = entries()
            .filter { it.category == "preference" }
            .take(5)
        val related = recall(query, 4)
            .filterNot { it.id in pinnedPreferences.map(LearningEntry::id).toSet() }
            .take(3)
        val hits = (pinnedPreferences + related).distinctBy { it.id }
        if (hits.isEmpty()) return ""
        return "AP 本地学习经验（独立于普通记忆；用户明确偏好常驻参考，" +
            "任务经验仅在相关时参考；当前用户明确要求优先）：" +
            hits.joinToString("；") {
                "「${it.topic}」${it.content}" +
                    if (it.category == "tool_outcome")
                        "（成功 ${it.successes} 次，失败 ${it.failures} 次）"
                    else if (it.successes + it.failures > 0)
                        "（经验置信度 ${(it.confidence * 100).toInt()}%）"
                    else "（待验证）"
            }.take(900)
    }

    private fun topicOf(text: String): String =
        when {
            listOf("回复", "回答", "简短", "详细", "中文", "语气").any { it in text } -> "表达偏好"
            listOf("修复", "项目", "代码", "构建", "编译").any { it in text } -> "项目工作流"
            else -> "通用策略"
        }

    private fun confidence(n: Int, success: Int, failure: Int): Double =
        ((success + 1.0) / (success + failure + 2.0))
            .coerceIn(0.05, 0.99)

    private fun normalize(s: String): String = s.lowercase()
        .filter { it.isLetterOrDigit() }

    private fun tokens(s: String): Set<String> {
        val clean = normalize(s)
        if (clean.isEmpty()) return emptySet()
        val out = clean.windowed(2).toMutableSet()
        Regex("[a-z0-9]{2,}").findAll(s.lowercase()).forEach { out += it.value }
        return out
    }

    private fun similarity(a: String, b: String): Double {
        val x = tokens(a); val y = tokens(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        return x.intersect(y).size.toDouble() / x.union(y).size.coerceAtLeast(1)
    }

    private fun encode(entries: List<LearningEntry>): String =
        JSONArray().apply {
            entries.forEach { e ->
                put(JSONObject()
                    .put("id", e.id).put("category", e.category)
                    .put("topic", e.topic).put("content", e.content)
                    .put("observations", e.observations)
                    .put("successes", e.successes).put("failures", e.failures)
                    .put("confidence", e.confidence)
                    .put("createdAt", e.createdAt).put("updatedAt", e.updatedAt))
            }
        }.toString()

    private fun decode(raw: String): List<LearningEntry> = runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val content = AutoMemory.cleanText(o.optString("content")) ?: return@mapNotNull null
            LearningEntry(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                category = o.optString("category", "strategy"),
                topic = o.optString("topic", "通用策略"),
                content = content,
                observations = o.optInt("observations", 1).coerceAtLeast(1),
                successes = o.optInt("successes", 0).coerceAtLeast(0),
                failures = o.optInt("failures", 0).coerceAtLeast(0),
                confidence = o.optDouble("confidence", 0.5).coerceIn(0.0, 1.0),
                createdAt = o.optLong("createdAt", 0L),
                updatedAt = o.optLong("updatedAt", 0L)
            )
        }
    }.getOrDefault(emptyList())
}
