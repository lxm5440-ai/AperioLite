package com.xlm.aperiolite

import com.xlm.aperiolite.core.CappedTextSink
import com.xlm.aperiolite.core.DeviceLink
import com.xlm.aperiolite.core.GeminiNative
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.Updater
import com.xlm.aperiolite.core.readCapped
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files

/** core 审计高优先修复纯逻辑回归：敏感头、Gemini 地址、更新主机、输出限长、原子占名。 */
class CoreAuditFixTest {

    @Test fun sensitiveHeadersRecognizedCaseInsensitive() {
        assertTrue(SharedHttp.isSensitiveHeader("Authorization"))
        assertTrue(SharedHttp.isSensitiveHeader("x-goog-api-key"))
        assertTrue(SharedHttp.isSensitiveHeader("X-AP2-Device-Token"))
        assertTrue(SharedHttp.isSensitiveHeader("Cookie"))
        assertFalse(SharedHttp.isSensitiveHeader("Content-Type"))
        assertFalse(SharedHttp.isSensitiveHeader("Accept"))
    }

    @Test fun redirectLeavesOriginDetectsCrossHostAndDowngrade() {
        assertFalse(SharedHttp.redirectLeavesOrigin(
            "https", "api.example.com", 443,
            "https://api.example.com/v1/x".toHttpUrl()))
        assertTrue(SharedHttp.redirectLeavesOrigin(
            "https", "api.example.com", 443,
            "https://evil.example.com/v1/x".toHttpUrl()))
        assertTrue(SharedHttp.redirectLeavesOrigin(
            "https", "api.example.com", 443,
            "http://api.example.com/v1/x".toHttpUrl()))
        assertTrue(SharedHttp.redirectLeavesOrigin(
            "https", "api.example.com", 443,
            "https://api.example.com:8443/v1/x".toHttpUrl()))
    }

    @Test fun geminiCustomBaseNotRewrittenToOfficial() {
        assertEquals(GeminiNative.NATIVE_BASE, GeminiNative.nativeBase(""))
        assertEquals("https://proxy.example.com/gemini",
            GeminiNative.nativeBase("https://proxy.example.com/gemini"))
        assertEquals("https://proxy.example.com/gemini",
            GeminiNative.nativeBase(
                "http://proxy.example.com/gemini/openai"))
        // 回环代理保留 http，不强升 https 把本地代理弄坏
        assertEquals("http://127.0.0.1:8080/v1beta",
            GeminiNative.nativeBase("http://127.0.0.1:8080/v1beta"))
        // 官方地址只填域名时补 v1beta
        assertEquals("https://generativelanguage.googleapis.com/v1beta",
            GeminiNative.nativeBase(
                "https://generativelanguage.googleapis.com"))
    }

    @Test fun geminiModelPagesStopsOnFetchFailure() {
        val pages = GeminiNative.modelPages(
            "https://proxy.example.com", "k") { null }
        assertTrue(pages.isEmpty())
        val one = GeminiNative.modelPages(
            "https://proxy.example.com", "k") { "{\"models\":[]}" }
        assertEquals(1, one.size)
        assertEquals("", GeminiNative.nextPageToken("不是json"))
    }

    @Test fun geminiParseNullIsEmptyNotCrash() {
        val parsed = GeminiNative.parseResponse(null)
        assertEquals("", parsed.text)
        assertTrue(parsed.calls.isEmpty())
    }

    @Test fun updaterOnlyAllowsGithubHttpsHosts() {
        assertTrue(Updater.isAllowedUpdateUrl(
            "https://github.com/u/r/releases/download/v1/a.apk"))
        assertTrue(Updater.isAllowedUpdateUrl(
            "https://objects.githubusercontent.com/x/a.apk"))
        assertFalse(Updater.isAllowedUpdateUrl(
            "http://github.com/u/r/a.apk"))
        assertFalse(Updater.isAllowedUpdateUrl(
            "https://github.com.evil.com/a.apk"))
        assertFalse(Updater.isAllowedUpdateUrl(
            "https://user@github.com/a.apk"))
        assertFalse(Updater.isAllowedUpdateUrl(
            "https://192.168.1.1/a.apk"))
        assertFalse(Updater.isAllowedUpdateUrl("不是地址"))
    }

    @Test fun readCappedDrainsAndCaps() {
        val small = ByteArrayInputStream("hello".toByteArray())
        assertEquals("hello", String(readCapped(small, 100)!!))
        val big = ByteArrayInputStream(ByteArray(1000) { 'a'.code.toByte() })
        // 超限整包拒绝（不拿半截数据冒充完整），但仍排空
        assertNull(readCapped(big, 100))
        // 超限部分被排空，流读到尾不堵管道
        assertEquals(-1, big.read())
    }

    @Test fun cappedTextSinkKeepsHeadAndMarksTruncation() {
        val sink = CappedTextSink(maxBytes = 10)
        sink.drain(ByteArrayInputStream(
            "0123456789ABCDEF".toByteArray()))
        assertTrue(sink.truncated)
        assertEquals("0123456789", sink.text())
        val sink2 = CappedTextSink(maxBytes = 100)
        sink2.drain(ByteArrayInputStream("短".toByteArray()))
        assertFalse(sink2.truncated)
        assertEquals("短", sink2.text())
    }

    @Test fun deviceLinkSafeNameAndAtomicUniqueFile() {
        assertEquals("a.txt", DeviceLink.safeName("../../a.txt"))
        assertEquals("ap2-file", DeviceLink.safeName(".."))
        val dir = Files.createTempDirectory("ap2-test").toFile()
        try {
            val first = DeviceLink.uniqueFile(dir, "x.txt")
            val second = DeviceLink.uniqueFile(dir, "x.txt")
            assertNotEquals(first.absolutePath, second.absolutePath)
            assertTrue(first.exists())
            assertTrue(second.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
