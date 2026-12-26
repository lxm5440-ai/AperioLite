package com.xlm.aperiolite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityBatch5Test {

    @Test
    fun transientMemoryFilterBlocksOneOffStatementsAndKeepsDurablePreferences() {
        val mem = LongTermMemorySystem()

        assertTrue(mem.isTransientMemory("请记住我今天下午三点去开会"))
        assertTrue(mem.isTransientMemory("记一下待会儿买牛奶"))
        assertTrue(mem.isTransientMemory("请记住刚才那个报错"))
        assertTrue(mem.isTransientMemory("半小时后提醒我取件"))

        assertFalse(mem.isTransientMemory("我习惯用中文简洁回答"))
        assertFalse(mem.isTransientMemory("以后默认用深色主题"))
        assertFalse(mem.isTransientMemory("请记住我每天早上8点提醒我喝水"))

        val transientSaved = mem.extractFromUserUtterance("请记住我今天下午三点去开会。记一下待会儿买牛奶。")
        assertEquals(0, transientSaved.size)

        val durableSaved = mem.extractFromUserUtterance("我习惯用中文简洁回答。请记住我每天早上8点提醒我喝水。")
        assertEquals(2, durableSaved.size)
    }
}
