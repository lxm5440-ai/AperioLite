package com.xlm.aperiolite

import com.xlm.aperiolite.core.RelaySign
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Altare 中转签名/回执形状：与 relay.py、ap_command.py 三方一致。 */
class RelayClientTest {

    @Test
    fun signMatchesPythonVector() {
        // 向量由 relay.py sign() 同输入算出（见 ap-relay 测试）
        val sig = RelaySign.sign(
            "test-secret-123456", "GET", "/poll?timeout=25",
            "1797815000", "abc123nonce", ByteArray(0))
        assertEquals(RELAY_SIGN_VECTOR, sig)
        // body 进签名：改一字节签名必变
        val sig2 = RelaySign.sign(
            "test-secret-123456", "POST", "/receipt",
            "1797815000", "abc123nonce",
            "{\"id\":\"x\"}".toByteArray(Charsets.UTF_8))
        assertFalse(sig == sig2)
        // path 含 query 逐字签：换 timeout 签名必变
        val sig3 = RelaySign.sign(
            "test-secret-123456", "GET", "/poll?timeout=5",
            "1797815000", "abc123nonce", ByteArray(0))
        assertFalse(sig == sig3)
    }

    @Test
    fun receiptOfKeepsQueueShape() {
        val task = JSONObject()
            .put("id", "cmd-1")
            .put("type", "ap-command")
            .put("status", "已执行")
            .put("result", "好了")
            .put("at", 1000L)
            .put("receivedAt", 2000L)
            .put("finishedAt", 3000L)
            .put("receipts", JSONArray().put(
                JSONObject().put("tool", "datetime").put("ok", true)))
            .put("args", JSONObject().put("text", "不该带出"))
        val r = RelaySign.receiptOf(task)
        assertEquals("cmd-1", r.optString("id"))
        assertEquals("已执行", r.optString("status"))
        assertEquals("好了", r.optString("result"))
        assertEquals(2000L, r.optLong("receivedAt"))
        assertEquals(1, r.optJSONArray("receipts")?.length())
        // 指令参数不回传，中转少见一份明文
        assertFalse(r.has("args"))
        assertTrue(r.optString("type") == "ap-command")
    }

    companion object {
        // python3 relay.sign('test-secret-123456','GET',
        //   '/poll?timeout=25','1797815000','abc123nonce',b'')
        const val RELAY_SIGN_VECTOR =
            "5ff83c3f128dd9a51b49fc4381a02cf9f540582aa893bb4cf2eed6bf558380b2"
    }
}
