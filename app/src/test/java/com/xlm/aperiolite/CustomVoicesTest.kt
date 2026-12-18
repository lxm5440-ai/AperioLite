package com.xlm.aperiolite

import com.xlm.aperiolite.data.CustomVoiceProfile
import com.xlm.aperiolite.data.CustomVoices
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomVoicesTest {

    private fun p(
        id: String = "cv-1", base: String = "https://api.example.com/v1",
        keyEnc: String = ""
    ) = CustomVoiceProfile(id, "我的声音", base, "tts-1",
        "alloy", keyEnc, 1_000L, 2_000L)

    @Test fun speechUrlAppendsOnce() {
        assertEquals("https://api.example.com/v1/audio/speech",
            CustomVoices.speechUrl("https://api.example.com/v1"))
        assertEquals("https://api.example.com/v1/audio/speech",
            CustomVoices.speechUrl(
                "https://api.example.com/v1/audio/speech/"))
        assertEquals("https://api.example.com/v1",
            CustomVoices.normalizeBase(
                "api.example.com/v1/audio/speech"))
        assertEquals("https://api.example.com/v1/audio/speech",
            p().endpoint())
    }

    @Test fun urlRulesHttpsAndLanHttp() {
        assertEquals("", CustomVoices.urlProblem(
            "https://api.example.com/v1", hasKey = true))
        // 公网 http 拒；局域网 http 无密钥可、带密钥拒
        assertTrue(CustomVoices.urlProblem(
            "http://api.example.com/v1", false).isNotEmpty())
        assertEquals("", CustomVoices.urlProblem(
            "http://192.168.1.10:8000/v1", false))
        assertTrue(CustomVoices.urlProblem(
            "http://192.168.1.10:8000/v1", true)
            .contains("不能带密钥"))
        assertTrue(CustomVoices.urlProblem(
            "https://user@api.example.com/v1", false)
            .isNotEmpty())
        assertTrue(CustomVoices.urlProblem(
            "https://api.example.com/v1?x=1", false).isNotEmpty())
        assertTrue(CustomVoices.fieldProblem(
            "", "https://a.example/v1", "m", "v", false)
            .contains("名称"))
        assertTrue(CustomVoices.fieldProblem(
            "名", "https://a.example/v1", "", "v", false)
            .contains("模型名"))
        assertTrue(CustomVoices.fieldProblem(
            "名", "https://a.example/v1", "m", "", false)
            .contains("声音名"))
    }

    @Test fun encodeDecodeKeepsOnlyEncryptedKey() {
        val list = listOf(p(keyEnc = "aXY=:Y2lwaGVy"),
            p(id = "cv-2", base = "http://192.168.1.10:8000/v1"))
        val encoded = CustomVoices.encode(list)
        assertFalse(encoded.contains("sk-"))
        val back = CustomVoices.decode(encoded)
        assertEquals(2, back.size)
        assertEquals("aXY=:Y2lwaGVy", back[0].keyEnc)
        assertTrue(back[0].hasKey)
        assertFalse(back[1].hasKey)
        // 坏条目跳过、明文字段不读、整串坏返回空
        val mixed = CustomVoices.decode(
            """[{"id":"a","name":"好","base":"https://a.example/v1",
            "model":"m","voice":"v","key":"sk-plain"},
            {"id":"b","name":"缺字段"},
            {"id":"c","name":"坏地址","base":"http://8.8.8.8/v1",
            "model":"m","voice":"v"}]""")
        assertEquals(1, mixed.size)
        assertEquals("", mixed[0].keyEnc)
        assertTrue(CustomVoices.decode("不是JSON").isEmpty())
        assertTrue(CustomVoices.decode("").isEmpty())
        assertTrue(CustomVoices.decode(null).isEmpty())
    }

    @Test fun requestJsonShapeAndSpeedClamp() {
        val o = JSONObject(CustomVoices.requestJson(
            "tts-1", "alloy", "你好", 9f))
        assertEquals("tts-1", o.getString("model"))
        assertEquals("alloy", o.getString("voice"))
        assertEquals("你好", o.getString("input"))
        assertEquals("mp3", o.getString("response_format"))
        assertEquals(4.0, o.getDouble("speed"), 0.001)
        val slow = JSONObject(CustomVoices.requestJson(
            "m", "v", "hi", 0.01f))
        assertEquals(0.25, slow.getDouble("speed"), 0.001)
    }

    @Test fun httpProblemHumanWithCode() {
        assertTrue(CustomVoices.httpProblem(401, "bad key")
            .contains("HTTP 401"))
        assertTrue(CustomVoices.httpProblem(401, "")
            .contains("密钥"))
        assertTrue(CustomVoices.httpProblem(404, "")
            .contains("地址"))
        assertTrue(CustomVoices.httpProblem(429, "")
            .contains("限流"))
    }
}
