package com.xlm.aperiolite

import com.xlm.aperiolite.core.MuseRelay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

/** 文字配对码解析：同手机粘贴连接，认 JSON/夹说明/base64，坏串不猜。 */
class MusePairingTextTest {
    private val code = """{"app":"AP2","kind":"muse-connect",""" +
        """"repo":"lxm5440-ai/ap2-muse-relay","secret":"0123456789abcdef"}"""

    @Test
    fun plainJson() {
        val o = MuseRelay.parsePairingText(code)!!
        assertEquals("muse-connect", o.optString("kind"))
        assertEquals("lxm5440-ai/ap2-muse-relay", o.optString("repo"))
    }

    @Test
    fun jsonInsideInstructions() {
        val raw = "AP 配对码（整串复制，不要发给别人）\n" + code + "\n"
        assertEquals("0123456789abcdef",
            MuseRelay.parsePairingText(raw)!!.optString("secret"))
    }

    @Test
    fun base64AndPrefix() {
        val b64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(code.toByteArray(Charsets.UTF_8))
        assertEquals("muse-connect",
            MuseRelay.parsePairingText(b64)!!.optString("kind"))
        assertEquals("muse-connect",
            MuseRelay.parsePairingText("AP2PAIR:" + b64)!!
                .optString("kind"))
    }

    @Test
    fun garbageRejected() {
        assertNull(MuseRelay.parsePairingText(""))
        assertNull(MuseRelay.parsePairingText("随便一句话"))
        assertNull(MuseRelay.parsePairingText("{不是json"))
    }
}
