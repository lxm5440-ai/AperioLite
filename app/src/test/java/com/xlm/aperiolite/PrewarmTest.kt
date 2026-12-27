package com.xlm.aperiolite

import com.xlm.aperiolite.core.Prewarm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrewarmTest {
    @Test
    fun originDropsPathQueryAndUserInfo() {
        assertEquals("https://api.example.com/",
            Prewarm.originOf("https://u:p@api.example.com/v1?key=abc#x"))
        assertEquals("https://example.com:8443/",
            Prewarm.originOf(" https://example.com:8443/v1/ "))
    }

    @Test
    fun rejectsPlainHttpAndGarbage() {
        assertNull(Prewarm.originOf("http://192.168.1.2:8000/v1"))
        assertNull(Prewarm.originOf(""))
    }
}
