package com.xlm.aperiolite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolReplySplitTest {
    @Test
    fun splitsToolReply() {
        val p = ToolReplySplit.split("原始\n\n模型解读（未核实，以上真结果为准）：\n回答")!!
        assertEquals("原始", p.raw)
        assertEquals("回答", p.body)
    }

    @Test
    fun plainTextUntouched() {
        assertNull(ToolReplySplit.split("普通回复"))
        assertEquals("普通回复", ToolReplySplit.answer("普通回复"))
    }
}
