package com.xlm.aperiolite

import com.xlm.aperiolite.ui.InPlaceTranslateLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 圈选/整页原位翻译纯逻辑：要不要盖、编号批量拼拆、底色配字色。 */
class InPlaceTranslateTest {

@Test fun needsTranslationSkipsChineseAndNumbers() {
assertTrue(InPlaceTranslateLogic
.needsTranslation("But I can use this for my current ROM right?"))
assertTrue(InPlaceTranslateLogic.needsTranslation("Okay thanks"))
assertTrue(InPlaceTranslateLogic
.needsTranslation("Open Mini App 打开小程序"))
assertFalse(InPlaceTranslateLogic.needsTranslation("7459条消息"))
assertFalse(InPlaceTranslateLogic.needsTranslation("置顶消息"))
assertFalse(InPlaceTranslateLogic.needsTranslation("10:57"))
assertFalse(InPlaceTranslateLogic.needsTranslation("#s20-twrp-kit"))
}

@Test fun numberedPromptAndParseRoundTrip() {
val prompt = InPlaceTranslateLogic.numberedPrompt(
listOf("Okay thanks", "You can give it a try."))
assertEquals("【1】Okay thanks\n【2】You can give it a try.", prompt)
val parsed = InPlaceTranslateLogic.parseNumbered(
"【1】好的，谢谢\n【2】你可以试试。")
assertEquals("好的，谢谢", parsed[1])
assertEquals("你可以试试。", parsed[2])
}

@Test fun parseNumberedToleratesBracketsAndMissing() {
val parsed = InPlaceTranslateLogic.parseNumbered(
"[2] 第二段\n\u30104\u3011第四段 [Beta] 保留")
assertEquals("第二段", parsed[2])
assertEquals("第四段 [Beta] 保留", parsed[4])
assertTrue(InPlaceTranslateLogic
.parseNumbered("没有编号的整段译文").isEmpty())
}

@Test fun textColorFollowsBackgroundLuminance() {
// 白气泡配深字，深色气泡配白字
assertEquals(0xFF1B2733.toInt(),
InPlaceTranslateLogic.textColorFor(0xFFFFFFFF.toInt()))
assertEquals(0xFFFFFFFF.toInt(),
InPlaceTranslateLogic.textColorFor(0xFF22303C.toInt()))
}

@Test fun planChunksFirstSmallAndCoversAll() {
// 40 段：首批 8（顶部先出），后续每批至多 14，不重不漏
val ranges = InPlaceTranslateLogic.planChunks(List(40) { 50 })
assertEquals(0..7, ranges.first())
assertTrue(ranges.all { it.last - it.first + 1 <= 14 })
assertEquals((0 until 40).toList(), ranges.flatMap { it.toList() })
}

@Test fun planChunksRespectsCharLimitAndLongBlock() {
// 字数上限切批；单段超长也自成一批不丢
val ranges = InPlaceTranslateLogic.planChunks(
listOf(2000, 2000, 5000, 100))
assertEquals((0 until 4).toList(), ranges.flatMap { it.toList() })
assertTrue(ranges.any { it == 2..2 })
assertTrue(InPlaceTranslateLogic.planChunks(emptyList()).isEmpty())
}
}
