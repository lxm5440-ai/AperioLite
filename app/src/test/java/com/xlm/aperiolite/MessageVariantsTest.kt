package com.xlm.aperiolite

import com.xlm.aperiolite.data.MAX_MSG_VARIANTS
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.MsgVariant
import com.xlm.aperiolite.data.currentVariantIndex
import com.xlm.aperiolite.data.historyForModel
import com.xlm.aperiolite.data.stepVariant
import com.xlm.aperiolite.data.switchVariant
import com.xlm.aperiolite.data.variantCount
import com.xlm.aperiolite.data.withEditedText
import com.xlm.aperiolite.data.withVariantAppended
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 消息变体：旧版不丢、切换对齐、上下文只取当前版。 */
class MessageVariantsTest {

    @Test
    fun appendKeepsOldAsFirstVariant() {
        val old = Msg("assistant", "第一版", at = 100L)
        val m = old.withVariantAppended("第二版", at = 200L)
        assertEquals(2, m.variantCount())
        assertEquals(1, m.currentVariantIndex())
        assertEquals("第二版", m.text)
        assertEquals("第一版", m.switchVariant(0).text)
        assertEquals(100L, m.switchVariant(0).at)
    }

    @Test
    fun stepStopsAtEnds() {
        val m = Msg("assistant", "一")
            .withVariantAppended("二")
            .withVariantAppended("三")
        assertEquals("三", m.stepVariant(1).text)
        assertEquals("二", m.stepVariant(-1).text)
        assertEquals("一", m.stepVariant(-1).stepVariant(-1)
            .stepVariant(-1).text)
    }

    @Test
    fun capDropsOldest() {
        var m = Msg("assistant", "v0")
        for (i in 1..MAX_MSG_VARIANTS + 2)
            m = m.withVariantAppended("v$i")
        assertEquals(MAX_MSG_VARIANTS, m.variantCount())
        assertEquals("v" + (MAX_MSG_VARIANTS + 2), m.text)
        assertTrue(m.switchVariant(0).text != "v0")
    }

    @Test
    fun blankAppendIgnored() {
        val m = Msg("assistant", "原文")
        assertEquals(m, m.withVariantAppended("  "))
        assertEquals(1, m.variantCount())
    }

    @Test
    fun editSyncsCurrentVariant() {
        val m = Msg("assistant", "一")
            .withVariantAppended("二")
            .withEditedText("二改")
        assertEquals("二改", m.text)
        assertEquals("一", m.switchVariant(0).text)
        assertEquals("二改", m.switchVariant(0)
            .switchVariant(1).text)
    }

    @Test
    fun contextOnlyCurrentVariant() {
        val m = Msg("assistant", "旧版内容")
            .withVariantAppended("新版内容")
        val hist = historyForModel(listOf(
            Msg("user", "问"), m))
        assertTrue(hist.any { it.text.contains("新版内容") })
        assertTrue(hist.none { it.text.contains("旧版内容") })
        assertTrue(hist.all { it.variants.isEmpty() })
    }

    @Test
    fun historyBudgetKeepsNewestCompleteTurn() {
        val history = listOf(
            Msg("user", "旧问题"),
            Msg("assistant", "旧回答"),
            Msg("user", "新问题"),
            Msg("assistant", "新回答")
        )
        val prepared = historyForModel(history, maxMsgs = 20,
            maxChars = 6)
        assertEquals(listOf("新问题", "新回答"),
            prepared.map { it.text })
        assertEquals(listOf("user", "assistant"),
            prepared.map { it.role })
    }

    @Test
    fun historyBudgetDoesNotSkipOversizedMiddleTurn() {
        val history = listOf(
            Msg("user", "更早问题"),
            Msg("assistant", "更早回答"),
            Msg("user", "中间这条特别特别长"),
            Msg("assistant", "中间回复"),
            Msg("user", "当前问题"),
            Msg("assistant", "当前回复")
        )
        val prepared = historyForModel(history, maxMsgs = 20,
            maxChars = 10)
        assertEquals(listOf("当前问题", "当前回复"),
            prepared.map { it.text })
        assertTrue(prepared.none { "更早" in it.text || "中间" in it.text })
    }

    @Test
    fun legacySingleHasNoSwitcher() {
        val m = Msg("assistant", "老数据")
        assertEquals(1, m.variantCount())
        assertEquals(0, m.currentVariantIndex())
        assertEquals(m, m.stepVariant(1))
    }

    @Test
    fun switchAlignsTrace() {
        val m = Msg("assistant", "一", trace = "过程一")
            .withVariantAppended("二", trace = "过程二")
        assertEquals("过程二", m.trace)
        assertEquals("过程一", m.switchVariant(0).trace)
        val manual = Msg("assistant", "x",
            variants = listOf(MsgVariant("a"), MsgVariant("b")),
            variantIndex = 99)
        assertEquals(1, manual.currentVariantIndex())
    }

    @Test
    fun blankEditRefusedAndLongEditCappedInSync() {
        val m = Msg("assistant", "一").withVariantAppended("二")
        // 空白编辑不收，当前版不凭空消失
        assertEquals(m, m.withEditedText("  "))
        // 超长编辑按存盘封顶，正文与变体里那版一致
        val edited = m.withEditedText("长".repeat(30_000))
        assertTrue(edited.text.length <= 20_000)
        assertEquals(edited.text,
            edited.switchVariant(0).switchVariant(1).text)
    }
}
