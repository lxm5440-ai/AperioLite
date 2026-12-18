package com.xlm.aperiolite

import com.xlm.aperiolite.data.ModelProfile
import com.xlm.aperiolite.data.ModelProfileDelete
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 长按删除模型配置纯逻辑回归：删当前优先切可用配置、
 * 删光回未配置、提示文案分清三种情况。
 */
class ModelProfileDeleteTest {

    private fun prof(
        id: String, base: String = "", model: String = ""
    ) = ModelProfile(id, id, base, model, "", "auto")

    @Test fun pickNextPrefersUsableWithKey() {
        val rest = listOf(
            prof("blank"),
            prof("noKey", "https://a.example/v1", "m1"),
            prof("usable", "https://b.example/v1", "m2"))
        assertEquals("usable", ModelProfileDelete.pickNextId(rest) {
            it == "usable" })
    }

    @Test fun pickNextFallsBackToBaseAndModelThenFirst() {
        val noKeys = listOf(
            prof("blank"),
            prof("filled", "https://a.example/v1", "m1"))
        assertEquals("filled",
            ModelProfileDelete.pickNextId(noKeys) { false })
        val blanks = listOf(prof("b1"), prof("b2", "https://a.example/v1"))
        assertEquals("b1",
            ModelProfileDelete.pickNextId(blanks) { true })
        assertNull(ModelProfileDelete.pickNextId(emptyList()) { true })
    }

    @Test fun unconfiguredOnlyWhenBaseAndModelBlank() {
        assertTrue(ModelProfileDelete.isUnconfigured(prof("x")))
        assertFalse(ModelProfileDelete.isUnconfigured(
            prof("x", "https://a.example/v1")))
        assertFalse(ModelProfileDelete.isUnconfigured(prof("x", "", "m")))
        assertFalse(ModelProfileDelete.isUnconfigured(
            prof("x", "https://a.example/v1", "m")))
    }

    @Test fun noticeCoversThreeCases() {
        // 删当前且有下一份：明说切到哪份
        assertEquals("已删除「智谱」，已自动切到「豆包」",
            ModelProfileDelete.notice("智谱", "豆包", wasCurrent = true))
        // 删非当前：当前不变
        assertEquals("已删除「智谱」，当前配置不变",
            ModelProfileDelete.notice("智谱", "豆包", wasCurrent = false))
        // 删光：回未配置并提示重新添加
        assertTrue(ModelProfileDelete.notice("智谱", "", wasCurrent = true)
            .contains("没有模型配置"))
        assertTrue(ModelProfileDelete.notice("智谱", "", wasCurrent = true)
            .contains("添加供应商"))
    }
}
