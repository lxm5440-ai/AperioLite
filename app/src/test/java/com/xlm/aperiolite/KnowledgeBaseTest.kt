package com.xlm.aperiolite

import com.xlm.aperiolite.data.KbDoc
import com.xlm.aperiolite.data.KnowledgeBaseLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地知识库：分段、检索带出处、增删、存盘往返。 */
class KnowledgeBaseTest {

    @Test
    fun chunkSplitsLongText() {
        val chunks = KnowledgeBaseLogic.chunk(
            "第一段内容。\n\n" + "长".repeat(1500))
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all {
            it.length <= KnowledgeBaseLogic.CHUNK_CHARS })
    }

    @Test
    fun searchFindsWithCitation() {
        val docs = listOf(
            KbDoc("1", "口腔手册", 0L, listOf(
                "根管治疗后要复诊拍片确认。",
                "洗牙建议半年一次。")),
            KbDoc("2", "价格表", 0L, listOf(
                "全瓷冠修复价格三千元。")))
        val hits = KnowledgeBaseLogic.search(docs,
            "根管治疗后要做什么")
        assertTrue(hits.isNotEmpty())
        assertEquals("口腔手册", hits.first().docName)
        assertTrue(hits.first().citation().contains("口腔手册"))
    }

    @Test
    fun upsertReplacesSameNameAndCaps() {
        var docs = listOf(KbDoc("1", "a", 0L, listOf("旧")))
        val (d2, _) = KnowledgeBaseLogic.upsert(docs,
            KbDoc("2", "a", 1L, listOf("新")))
        assertEquals(1, d2.size)
        assertEquals("新", d2.first().chunks.first())
        docs = d2
        var note: String? = null
        for (i in 0..KnowledgeBaseLogic.MAX_DOCS) {
            val r = KnowledgeBaseLogic.upsert(docs,
                KbDoc("x$i", "doc$i", i.toLong(), listOf("c")))
            docs = r.first; note = r.second
        }
        assertEquals(KnowledgeBaseLogic.MAX_DOCS, docs.size)
        assertTrue(note != null)
    }

    @Test
    fun jsonRoundTripAndBadInput() {
        val docs = listOf(KbDoc("1", "手册", 5L,
            listOf("段一", "段二")))
        val back = KnowledgeBaseLogic.fromJson(
            KnowledgeBaseLogic.toJson(docs))
        assertEquals(docs, back)
        assertTrue(KnowledgeBaseLogic.fromJson("坏数据")
            .isEmpty())
        val (kept, removed) = KnowledgeBaseLogic
            .remove(docs, "手册")
        assertTrue(removed && kept.isEmpty())
    }
}
