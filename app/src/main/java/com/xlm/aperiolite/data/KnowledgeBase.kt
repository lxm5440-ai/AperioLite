package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地知识库（第二档）：文档导入后分段索引，提问时
 * 检索相关段落带出处。不上传、不联网；零新依赖用
 * 中文双字+英文词的关键词打分（不是向量，如实说：
 * 同义改写召回弱，原文词命中准）。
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
        for (para in text.split(Regex("\n\\s*\n"))) {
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

    /** 检索词：中文双字滑窗 + 英文/数字词，小写。 */
    fun terms(text: String): Set<String> {
        val out = mutableSetOf<String>()
        val lower = text.lowercase()
        Regex("[a-z0-9]{2,}").findAll(lower)
            .forEach { out += it.value }
        val han = lower.filter { it in '一'..'鿿' }
        for (i in 0 until han.length - 1)
            out += han.substring(i, i + 2)
        if (han.length == 1) out += han
        return out
    }

    /** 打分检索：命中词占比为主，命中次数为辅。 */
    fun search(docs: List<KbDoc>, query: String,
        topK: Int = 5): List<KbHit> {
        val q = terms(query)
        if (q.isEmpty() || docs.isEmpty()) return emptyList()
        val hits = mutableListOf<KbHit>()
        for (doc in docs) {
            doc.chunks.forEachIndexed { idx, chunk ->
                val ct = terms(chunk)
                val matched = q.intersect(ct)
                if (matched.isNotEmpty()) {
                    val coverage =
                        matched.size.toDouble() / q.size
                    hits += KbHit(doc.name, idx, chunk,
                        coverage)
                }
            }
        }
        return hits.sortedWith(
            compareByDescending<KbHit> { it.score }
                .thenBy { it.docName }
                .thenBy { it.chunkIndex })
            .take(topK.coerceIn(1, 20))
    }

    /** 导入：同名覆盖旧版，超上限丢最旧并明说由调用方报。 */
    fun upsert(docs: List<KbDoc>, doc: KbDoc):
        Pair<List<KbDoc>, String?> {
        val kept = docs.filter { it.name != doc.name }
        val all = kept + doc
        if (all.size <= MAX_DOCS) return all to null
        val dropped = all.first()
        return all.drop(1) to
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

    fun fromJson(raw: String): List<KbDoc> {
        if (raw.isBlank()) return emptyList()
        return try {
            val a = JSONArray(raw)
            val out = mutableListOf<KbDoc>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val name = o.optString("name").trim()
                if (name.isEmpty()) continue
                val ca = o.optJSONArray("chunks") ?: continue
                val chunks = (0 until ca.length())
                    .mapNotNull { ca.optString(it)
                        .takeIf { s -> s.isNotBlank() } }
                if (chunks.isEmpty()) continue
                out += KbDoc(o.optString("id"), name,
                    o.optLong("at", 0L), chunks)
            }
            out.take(MAX_DOCS)
        } catch (_: Exception) {
            emptyList()
        }
    }
}
