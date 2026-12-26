package com.xlm.aperiolite.tools

import org.junit.Assert.assertEquals
import org.junit.Test

class SkillRoutingTest {
    @Test fun explicitNameOutranksKeywordAndDescriptionMatches() {
        val named = skillMatchScore("Android 悬浮助手", "界面设计", "", "优化 Android 悬浮助手交互")
        val keyword = skillMatchScore("UI", "", "悬浮助手,Android", "优化 Android 悬浮助手交互")
        assertEquals(true, named > keyword)
    }

    @Test fun descriptionCanMatchWhenNoExplicitKeywordExists() {
        assertEquals(true,
            skillMatchScore("网页操作", "浏览器 自动化 页面接管", "", "优化浏览器自动化页面接管") > 0)
    }

    @Test fun unrelatedAndEmptyQueriesDoNotLoadSkills() {
        assertEquals(0, skillMatchScore("写作", "文章润色", "文案", ""))
        assertEquals(0, skillMatchScore("写作", "文章润色", "文案", "帮我查电池电量"))
    }

    @Test fun shortEnglishKeywordUsesWordBoundaries() {
        assertEquals(0, skillMatchScore("UI", "", "UI", "build"))
        assertEquals(true, skillMatchScore("UI", "", "UI", "UI design") > 0)
        assertEquals(true, skillMatchScore("API tools", "", "", "use API tools") > 0)
    }

    @Test fun mixedChineseSkillPhrasesKeepSubstringMatching() {
        assertEquals(true,
            skillMatchScore("网页操作", "浏览器自动化", "页面接管",
                "优化浏览器自动化页面接管") > 0)
    }
}
