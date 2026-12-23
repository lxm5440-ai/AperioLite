package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexKnowledgeBase1 by lazy { Regex("\n\\s*\n") }
private val cachedRegexKnowledgeBase2 by lazy { Regex("[a-z0-9]{2,}") }
private val cachedRegexKnowledgeBase3 by lazy { Regex("[一-鿿]+") }

/**
 * 本地知识库：文档在本机提取文字（FileTextExtractor）
 * 后分段存下，提问时检索相关段落并带出处。
 * 不上传、不联网、不加新依赖。检索是关键词打分
 * （中文双字+英文词），不是向量语义，如实说：
 * 原文词命中准，换个说法问召回就弱。
 * 入口还没开放，本文件只落分段/检索/存盘纯逻辑。
 */
data class KbDoc(val id: String, val name: String,
    val addedAt: Long, val chunks: List<String>)

data class KbHit(val docName: String, val chunkIndex: Int,
    val text: String, val score: Double) {
    /** 带出处的引用行，回答时贴在段落后。 */
    fun citation(): String = "（出自《" + docName +
        "》第" + (chunkIndex + 1) + "段）"
}

object KnowledgeBaseLogic {
    const val CHUNK_CHARS = 600
    const val MAX_DOCS = 50
    const val MAX_CHUNKS_PER_DOC = 500

    /** 分段：按段落攒，超长段硬切，空段丢。 */
    fun chunk(text: String): List<String> {
        val out = mutableListOf<String>()
        var buf = StringBuilder()
        fun flush() {
            val t = buf.toString().trim()
            if (t.isNotEmpty()) out += t
            buf = StringBuilder()
        }
        for (para in text.split(cachedRegexKnowledgeBase1)) {
            val p = para.trim()
            if (p.isEmpty()) continue
            if (p.length > CHUNK_CHARS) {
                flush()
                var i = 0
                while (i < p.length) {
                    out += p.substring(i,
                        minOf(i + CHUNK_CHARS, p.length))
                    i += CHUNK_CHARS
                }
            } else if (buf.length + p.length + 1 > CHUNK_CHARS) {
                flush(); buf.append(p)
            } else {
                if (buf.isNotEmpty()) buf.append("\n")
                buf.append(p)
            }
            if (out.size >= MAX_CHUNKS_PER_DOC) break
        }
        flush()
        return out.take(MAX_CHUNKS_PER_DOC)
    }

    /**
     * 检索词：中文按连续汉字串双字滑窗（标点隔开的
     * 不拼假词），英文/数字按词，小写。
     */
    fun terms(text: String): Set<String> {
        val out = mutableSetOf<String>()
        val lower = text.lowercase()
        cachedRegexKnowledgeBase2.findAll(lower)
            .forEach { out += it.value }
        for (run in cachedRegexKnowledgeBase3.findAll(lower)) {
            val han = run.value
            if (han.length == 1) out += han
            for (i in 0 until han.length - 1)
                out += han.substring(i, i + 2)
        }
        return out
    }

    /**
     * 打分检索：分数=问题检索词被这一段命中的占比，
     * 同分时命中词多的在前，再按文档名/段序稳定排。
     */
    fun search(docs: List<KbDoc>, query: String,
        topK: Int = 5): List<KbHit> {
        val q = terms(query)
        if (q.isEmpty() || docs.isEmpty()) return emptyList()
        val scored = mutableListOf<Pair<KbHit, Int>>()
        for (doc in docs) {
            doc.chunks.forEachIndexed { idx, chunk ->
                val matched = q.intersect(terms(chunk))
                if (matched.isNotEmpty()) {
                    val coverage =
                        matched.size.toDouble() / q.size
                    scored += KbHit(doc.name, idx, chunk,
                        coverage) to matched.size
                }
            }
        }
        return scored.sortedWith(
            compareByDescending<Pair<KbHit, Int>> {
                it.first.score }
                .thenByDescending { it.second }
                .thenBy { it.first.docName }
                .thenBy { it.first.chunkIndex })
            .take(topK.coerceIn(1, 20))
            .map { it.first }
    }

    /**
     * 导入：同名覆盖旧版；超上限按导入时间丢最旧的，
     * 并返回人话说明由调用方明说，不静默丢。
     */
    fun upsert(docs: List<KbDoc>, doc: KbDoc):
        Pair<List<KbDoc>, String?> {
        val kept = docs.filter { it.name != doc.name }
        val all = kept + doc
        if (all.size <= MAX_DOCS) return all to null
        val dropped = all.minByOrNull { it.addedAt }
            ?: return all to null
        return all - dropped to
            ("知识库满了，最旧的《" + dropped.name + "》已移除")
    }

    fun remove(docs: List<KbDoc>, name: String):
        Pair<List<KbDoc>, Boolean> {
        val kept = docs.filter { it.name != name }
        return kept to (kept.size != docs.size)
    }

    fun toJson(docs: List<KbDoc>): String {
        val a = JSONArray()
        docs.forEach { d ->
            a.put(JSONObject().put("id", d.id)
                .put("name", d.name).put("at", d.addedAt)
                .put("chunks", JSONArray(d.chunks)))
        }
        return a.toString()
    }

    /** 读存盘：坏条目跳过，同名只留最后一份，不整库陪葬。 */
    fun fromJson(raw: String): List<KbDoc> {
        if (raw.isBlank()) return emptyList()
        return try {
            val a = JSONArray(raw)
            val byName = LinkedHashMap<String, KbDoc>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val name = o.optString("name").trim()
                if (name.isEmpty()) continue
                val ca = o.optJSONArray("chunks") ?: continue
                val chunks = (0 until ca.length())
                    .mapNotNull { ca.optString(it)
                        .takeIf { s -> s.isNotBlank() } }
                    .take(MAX_CHUNKS_PER_DOC)
                if (chunks.isEmpty()) continue
                byName[name] = KbDoc(o.optString("id"), name,
                    o.optLong("at", 0L), chunks)
            }
            byName.values.toList().take(MAX_DOCS)
        } catch (_: Exception) {
            emptyList()
        }
    }
}
