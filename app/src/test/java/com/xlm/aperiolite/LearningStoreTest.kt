package com.xlm.aperiolite

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.xlm.aperiolite.data.LearningStore
import com.xlm.aperiolite.data.Store
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LearningStoreTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun learningIsStoredOutsideOrdinaryMemory() {
        val learning = LearningStore(context)
        assertTrue(learning.clear())
        learning.enabled = true
        learning.applyEnabled = true

        val saved = learning.recordManual("项目修复先检查源码，再做最小补丁")
        assertNotNull(saved)
        assertEquals(1, learning.entries().size)
        assertTrue(Store(context).loadMemories().none {
            it.text.contains("项目修复先检查源码")
        })
    }

    @Test fun learningCanBePausedWithoutDeletingAndThenCleared() {
        val learning = LearningStore(context)
        learning.clear()
        learning.enabled = true
        assertNotNull(learning.recordManual("回答先给结论，再解释原因"))
        learning.applyEnabled = false
        assertTrue(learning.recall("回答原因").isEmpty())
        learning.enabled = false
        assertNull(learning.recordManual("以后先给结论"))
        assertEquals(1, learning.entries().size)
        assertTrue(learning.clear())
        assertTrue(learning.entries().isEmpty())
    }

    @Test fun durablePreferencesAreLearnedIndependentlyOfOrdinaryMemory() {
        val learning = LearningStore(context)
        learning.clear()
        learning.enabled = true
        val saved = learning.observeUserText("记住：以后回复请用简体中文，先给结论")
        assertTrue(saved.isNotEmpty())
        assertTrue(saved.any { it.category == "preference" })
        assertTrue(saved.all { it.successes == 0 && it.failures == 0 })
        assertTrue(Store(context).loadMemories().none {
            it.text.contains("以后回复请用简体中文")
        })
    }

    @Test fun learnedPreferencesAreMarkedForIsolationFromOrdinaryMemory() {
        val learning = LearningStore(context)
        assertTrue(learning.isIndependentLearningCandidate(
            "以后回复请用简体中文"))
        assertTrue(learning.isIndependentLearningCandidate(
            "我喜欢先看源码再修改"))
        assertFalse(learning.isIndependentLearningCandidate(
            "我叫小明"))
        assertFalse(learning.isIndependentLearningCandidate(
            "我住在新加坡"))
    }

    @Test fun correctionAndOutcomeAreTrackedSeparately() {
        val learning = LearningStore(context)
        learning.clear()
        learning.enabled = true
        assertTrue(learning.observeUserText("不对，先检查实际源码再修改").any { it.category == "correction" })
        assertNotNull(learning.recordOutcome("web_search", true, "搜索成功"))
        assertNotNull(learning.recordOutcome("web_search", false, "搜索超时"))
        assertEquals(2, learning.entries().size)
        val stats = learning.entries().first { it.category == "tool_outcome" }
        assertEquals(2, stats.observations)
        assertEquals(1, stats.successes)
        assertEquals(1, stats.failures)
        assertTrue(learning.recall("web_search").isNotEmpty())
    }

    @Test fun explicitLearnedPreferencesAreInjectedEvenWhenTopicDoesNotMatch() {
        val learning = LearningStore(context)
        learning.clear()
        learning.enabled = true
        learning.applyEnabled = true
        learning.observeUserText("以后回复请用简体中文，先给结论")
        val hint = learning.hintForModel("讲一个笑话")
        assertTrue(hint.contains("简体中文"))
        assertTrue(hint.contains("先给结论"))
    }
}
