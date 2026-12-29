package com.xlm.aperiolite

import com.xlm.aperiolite.core.LanAuth
import com.xlm.aperiolite.core.PcProtocol
import com.xlm.aperiolite.core.PcRelay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 局域网 HMAC 签名防重放纯逻辑：跨语言向量与 pc/ap2_pc.py
 * test_lan_auth.py 同一组数，两边算不一致这里先红。
 */
class LanAuthTest {
    private val secret = "12345678"
    private val ts = 1_700_000_000_000L
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val body = "{\"kind\":\"ping\"}".toByteArray(Charsets.UTF_8)

    @Test fun pbkdf2KnownVector() {
        // 标准 PBKDF2-HMAC-SHA256 向量（password/salt/1 轮）
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            LanAuth.toHex(LanAuth.pbkdf2(
                "password".toByteArray(Charsets.UTF_8),
                "salt".toByteArray(Charsets.UTF_8), 1)))
    }

    @Test fun crossLanguageVector() {
        // 与 python hashlib.pbkdf2_hmac + hmac 同输入同输出
        assertEquals(
            "39d4f928efd31add4455135a2715fc3cc1768bc98c698ffa19b5b919b415c3c8",
            LanAuth.toHex(LanAuth.deriveKey(secret, LanAuth.MODE_PAIR)))
        val bodyHash = LanAuth.bodySha256Hex(body)
        assertEquals(
            "0f60140b408057470bf3d9c055aeb8a8580c4eb182d76e06a9eda55d710a9b5c",
            bodyHash)
        assertEquals(
            "db08d644aad1a31a10b652b8e95dcdbd2868418d05c796d63795a679c547e32a",
            LanAuth.sign(secret, LanAuth.MODE_PAIR, "POST", "/command",
                ts, nonce, bodyHash))
    }

    @Test fun deriveKeyDiffersByModeAndSecret() {
        val pair = LanAuth.toHex(LanAuth.deriveKey(secret, LanAuth.MODE_PAIR))
        val device = LanAuth.toHex(
            LanAuth.deriveKey(secret, LanAuth.MODE_DEVICE))
        val invite = LanAuth.toHex(
            LanAuth.deriveKey(secret, LanAuth.MODE_INVITE))
        assertTrue(pair != device && pair != invite && device != invite)
        assertTrue(pair != LanAuth.toHex(
            LanAuth.deriveKey("87654321", LanAuth.MODE_PAIR)))
        // 缓存命中同结果
        assertEquals(pair, LanAuth.toHex(
            LanAuth.deriveKey(secret, LanAuth.MODE_PAIR)))
    }

    private fun verify(
        headers: Map<String, String>,
        candidates: List<LanAuth.Candidate> =
            listOf(LanAuth.Candidate("pair", secret)),
        mode: String = LanAuth.MODE_PAIR,
        method: String = "POST", rawPath: String = "/command",
        nowMs: Long = ts,
        cache: LanAuth.NonceCache = LanAuth.NonceCache()
    ): Pair<LanAuth.Verified?, LanAuth.Fail> = LanAuth.verify(
        candidates, mode, method, rawPath,
        headers[LanAuth.H_VERSION] ?: "",
        headers[LanAuth.H_TIMESTAMP] ?: "",
        headers[LanAuth.H_NONCE] ?: "",
        headers[LanAuth.H_BODY_SHA256] ?: "",
        headers[LanAuth.H_SIGNATURE] ?: "",
        headers[LanAuth.H_SIGNATURE_ALT] ?: "",
        nowMs, cache)

    private fun signedHeaders(
        sec: String = secret, mode: String = LanAuth.MODE_PAIR,
        method: String = "POST", rawPath: String = "/command",
        bodyBytes: ByteArray = body, at: Long = ts,
        n: String = nonce, altSecret: String? = null
    ): Map<String, String> = LanAuth.headers(sec, mode, method, rawPath,
        LanAuth.bodySha256Hex(bodyBytes), nowMs = at, nonce = n,
        altSecret = altSecret)

    @Test fun signVerifyOkAndHeadersHideSecret() {
        val headers = signedHeaders()
        // 秘密原文不出现在任何头值里（nonce 恰含数字子串，只查整值）
        assertTrue(headers.values.none { it == secret })
        val (verified, fail) = verify(headers)
        assertEquals(LanAuth.Fail.NONE, fail)
        assertNotNull(verified)
        assertEquals("pair", verified!!.candidateId)
        assertFalse(verified.toString().contains(secret))
    }

    @Test fun tamperBodyPathMethodModeRejected() {
        val headers = signedHeaders()
        // 正文被换：声明哈希与实际对不上（服务端收完正文核）
        assertFalse(LanAuth.bodyHashMatches(
            headers[LanAuth.H_BODY_SHA256]!!,
            LanAuth.bodySha256Hex("{\"kind\":\"shell\"}"
                .toByteArray(Charsets.UTF_8))))
        assertTrue(LanAuth.bodyHashMatches(
            headers[LanAuth.H_BODY_SHA256]!!,
            LanAuth.bodySha256Hex(body)))
        // 路径/方法/模式任一被改验不过
        assertEquals(LanAuth.Fail.BAD_SIGNATURE,
            verify(headers, rawPath = "/upload").second)
        assertEquals(LanAuth.Fail.BAD_SIGNATURE,
            verify(headers, method = "GET").second)
        assertEquals(LanAuth.Fail.BAD_SIGNATURE,
            verify(headers, mode = LanAuth.MODE_DEVICE).second)
        // 查询串在签名内：改文件名过不了
        val up = signedHeaders(rawPath = "/device/upload?filename=a.txt",
            mode = LanAuth.MODE_DEVICE)
        assertEquals(LanAuth.Fail.BAD_SIGNATURE, verify(up,
            candidates = listOf(LanAuth.Candidate("d1", secret)),
            mode = LanAuth.MODE_DEVICE,
            rawPath = "/device/upload?filename=b.txt").second)
    }

    @Test fun wrongSecretRejected() {
        val headers = signedHeaders(sec = "87654321")
        val (verified, fail) = verify(headers)
        assertNull(verified)
        assertEquals(LanAuth.Fail.BAD_SIGNATURE, fail)
    }

    @Test fun timeWindowPlusMinusFiveMinutes() {
        val headers = signedHeaders()
        assertEquals(LanAuth.Fail.NONE,
            verify(headers, nowMs = ts + LanAuth.WINDOW_MS).second)
        assertEquals(LanAuth.Fail.NONE,
            verify(headers, nowMs = ts - LanAuth.WINDOW_MS).second)
        assertEquals(LanAuth.Fail.STALE,
            verify(headers, nowMs = ts + LanAuth.WINDOW_MS + 1).second)
        assertEquals(LanAuth.Fail.STALE,
            verify(headers, nowMs = ts - LanAuth.WINDOW_MS - 1).second)
    }

    @Test fun replayRejectedButFreshNonceOk() {
        val cache = LanAuth.NonceCache()
        val headers = signedHeaders()
        assertEquals(LanAuth.Fail.NONE,
            verify(headers, cache = cache).second)
        // 同一签名原样重发 = 重放
        assertEquals(LanAuth.Fail.REPLAY,
            verify(headers, cache = cache).second)
        // 同命令新 nonce（客户端重试重签）放行，靠 requestId 去重
        val retry = signedHeaders(n = "fedcba9876543210fedcba9876543210")
        assertEquals(LanAuth.Fail.NONE,
            verify(retry, cache = cache).second)
        // 不同身份同 nonce 不互相误伤
        val other = signedHeaders(sec = "device-secret")
        assertEquals(LanAuth.Fail.NONE, verify(other,
            candidates = listOf(
                LanAuth.Candidate("d1", "device-secret")),
            cache = cache).second)
    }

    @Test fun badSignatureDoesNotBurnNonce() {
        val cache = LanAuth.NonceCache()
        val bad = signedHeaders(sec = "87654321")
        assertEquals(LanAuth.Fail.BAD_SIGNATURE,
            verify(bad, cache = cache).second)
        // 未授权请求没占缓存，真请求同 nonce 仍能过
        assertEquals(0, cache.size())
        assertEquals(LanAuth.Fail.NONE,
            verify(signedHeaders(), cache = cache).second)
    }

    @Test fun nonceCacheExpiryAndFullFailClosed() {
        val cache = LanAuth.NonceCache(maxEntries = 2)
        assertTrue(cache.checkAndRecord("pair", "n1", ts, ts))
        assertFalse(cache.checkAndRecord("pair", "n1", ts, ts))
        assertTrue(cache.checkAndRecord("pair", "n2", ts, ts))
        // 满且未过期：拒新，不挤掉旧的给重放开门
        assertFalse(cache.checkAndRecord("pair", "n3", ts, ts))
        // 过了 时间戳+窗 后条目过期可再记
        val later = ts + LanAuth.WINDOW_MS + 1
        assertTrue(cache.checkAndRecord("pair", "n1", later, later))
    }

    @Test fun badFormatRejected() {
        val headers = signedHeaders().toMutableMap()
        headers[LanAuth.H_VERSION] = "2"
        assertEquals(LanAuth.Fail.BAD_FORMAT, verify(headers).second)
        headers[LanAuth.H_VERSION] = "1"
        headers[LanAuth.H_NONCE] = "short"
        assertEquals(LanAuth.Fail.BAD_FORMAT, verify(headers).second)
        headers[LanAuth.H_NONCE] = nonce
        headers[LanAuth.H_SIGNATURE] = "zz"
        assertEquals(LanAuth.Fail.BAD_FORMAT, verify(headers).second)
        headers[LanAuth.H_SIGNATURE] =
            signedHeaders()[LanAuth.H_SIGNATURE]!!
        headers[LanAuth.H_TIMESTAMP] = "not-a-number"
        assertEquals(LanAuth.Fail.BAD_FORMAT, verify(headers).second)
    }

    @Test fun deviceAltSignatureForLegacyHash() {
        // 主机存旧裸哈希时选 alt 签名；存新哈希选主签名
        val headers = signedHeaders(mode = LanAuth.MODE_DEVICE,
            rawPath = "/device/command", sec = "v2-hash",
            altSecret = "legacy-hash")
        val legacyHost = listOf(
            LanAuth.Candidate("d1", "legacy-hash", alt = true))
        val (v1, f1) = verify(headers, candidates = legacyHost,
            mode = LanAuth.MODE_DEVICE, rawPath = "/device/command")
        assertEquals(LanAuth.Fail.NONE, f1)
        assertEquals("d1", v1!!.candidateId)
        val v2Host = listOf(LanAuth.Candidate("d1", "v2-hash"))
        assertEquals(LanAuth.Fail.NONE, verify(headers,
            candidates = v2Host, mode = LanAuth.MODE_DEVICE,
            rawPath = "/device/command").second)
        // 拿 alt 材料冒充主签名过不了
        val forged = signedHeaders(mode = LanAuth.MODE_DEVICE,
            rawPath = "/device/command", sec = "legacy-hash")
        assertEquals(LanAuth.Fail.BAD_SIGNATURE, verify(forged,
            candidates = v2Host, mode = LanAuth.MODE_DEVICE,
            rawPath = "/device/command").second)
    }

    @Test fun multipleCandidatesPickMatchingDevice() {
        val headers = signedHeaders(mode = LanAuth.MODE_DEVICE,
            rawPath = "/device/status", method = "GET",
            bodyBytes = ByteArray(0), sec = "hash-b")
        val candidates = listOf(
            LanAuth.Candidate("d-a", "hash-a"),
            LanAuth.Candidate("d-b", "hash-b"),
            LanAuth.Candidate("d-c", "hash-c", alt = true))
        val (verified, fail) = verify(headers, candidates = candidates,
            mode = LanAuth.MODE_DEVICE, method = "GET",
            rawPath = "/device/status")
        assertEquals(LanAuth.Fail.NONE, fail)
        assertEquals("d-b", verified!!.candidateId)
    }

    @Test fun responseSignatureBindsNonceStatusBody() {
        val respBody = "{\"ok\":true}".toByteArray(Charsets.UTF_8)
        val hash = LanAuth.bodySha256Hex(respBody)
        val sig = LanAuth.signResponse(secret, LanAuth.MODE_PAIR,
            "POST", "/command", nonce, 200, hash)
        assertTrue(LanAuth.verifyResponse(secret, LanAuth.MODE_PAIR,
            "POST", "/command", nonce, 200, hash, sig))
        // 换正文/状态/nonce/秘密任一都验不过（伪造回执）
        assertFalse(LanAuth.verifyResponse(secret, LanAuth.MODE_PAIR,
            "POST", "/command", nonce, 200,
            LanAuth.bodySha256Hex("{\"ok\":false}"
                .toByteArray(Charsets.UTF_8)), sig))
        assertFalse(LanAuth.verifyResponse(secret, LanAuth.MODE_PAIR,
            "POST", "/command", nonce, 500, hash, sig))
        assertFalse(LanAuth.verifyResponse(secret, LanAuth.MODE_PAIR,
            "POST", "/command", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            200, hash, sig))
        assertFalse(LanAuth.verifyResponse("87654321",
            LanAuth.MODE_PAIR, "POST", "/command", nonce, 200,
            hash, sig))
        assertFalse(LanAuth.verifyResponse(secret, LanAuth.MODE_PAIR,
            "POST", "/command", nonce, 200, hash, ""))
    }

    @Test fun emptyBodyHashIsSha256OfEmpty() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            LanAuth.bodySha256Hex(ByteArray(0)))
        val digest = LanAuth.BodyDigest()
        digest.update(body, 0, 5)
        digest.update(body, 5, body.size - 5)
        assertEquals(LanAuth.bodySha256Hex(body), digest.hex())
    }
    @Test fun pairCodeLengthAndPcDefaultPortUseSharedProtocol() {
        assertEquals(PcProtocol.PAIR_CODE_LENGTH, LanAuth.PAIR_CODE_LENGTH)
        repeat(20) {
            val code = LanAuth.newPairCode()
            assertEquals(PcProtocol.PAIR_CODE_LENGTH, code.length)
            assertTrue(code.all { it in "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" })
        }
        assertEquals(
            "http://example.com:${PcProtocol.LAN_PORT}",
            PcRelay.normalizePcBase("example.com")
        )
    }

}
