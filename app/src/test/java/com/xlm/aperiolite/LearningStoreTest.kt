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
        assertTrue(Store(context).loadMemories().none {
            it.text.contains("以后回复请用简体中文")
        })
    }

    @Test fun correctionAndOutcomeAreTrackedSeparately() {
        val learning = LearningStore(context)
        learning.clear()
        learning.enabled = true
        assertNotNull(learning.observeCorrection("不对，先检查实际源码再修改"))
        val outcome = learning.recordOutcome("web_search", false, "空正文时不要原样重复请求")
        assertNotNull(outcome)
        assertEquals(2, learning.entries().size)
        assertTrue(learning.recall("空正文重复请求").isNotEmpty())
    }
}
