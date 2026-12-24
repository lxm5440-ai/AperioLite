package com.xlm.aperiolite

import com.xlm.aperiolite.core.MediaGen
import com.xlm.aperiolite.core.RelayClient
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.tools.DshLogic
import com.xlm.aperiolite.tools.VideoStudioLogic
import com.xlm.aperiolite.tools.sha256Hex
import com.xlm.aperiolite.ui.EmbeddedBrowserWebView
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 修复批2 单测（本地攒批，未构建）：内嵌 WebView 跳转/
 * 销毁接线、Relay 限长 256KB、MediaGen 定型图限长/采样、
 * VideoStudio 流式/限长、Dsh MANIFEST 限 1MB、Ap1 哈希
 * 流式。真机行为（WebView 销毁、编码、采样解码）另算。
 */
class Batch2GuardTest {

    private fun root(): File = listOf(File("."), File("app"))
        .firstOrNull { File(it, "src/main").isDirectory }
        ?: error("module root not found")

    private fun read(rel: String): String =
        File(root(), rel).readText()

    // ---- 内嵌浏览器跳转判定 ----

    @Test fun embeddedNavDecision() {
        val d = { u: String, m: Boolean, g: Boolean ->
            EmbeddedBrowserWebView.decide(u, m, g) }
        val load = EmbeddedBrowserWebView.Nav.LOAD_IN_VIEW
        val ext = EmbeddedBrowserWebView.Nav.OPEN_EXTERNAL
        val block = EmbeddedBrowserWebView.Nav.BLOCK
        assertEquals(load, d("https://example.com/a", true, false))
        assertEquals(load, d("http://example.com/a", false, false))
        assertEquals(load, d("HTTPS://example.com", true, true))
        assertEquals(load, d("about:blank", true, false))
        // 主框架+手势的电话/邮件/intent 交系统（再经净化）
        assertEquals(ext, d("tel:10086", true, true))
        assertEquals(ext, d("mailto:a@b.c", true, true))
        assertEquals(ext, d("intent://x#Intent;end", true, true))
        // 无手势/子框架偷唤起一律拦
        assertEquals(block, d("tel:10086", true, false))
        assertEquals(block, d("intent://x#Intent;end", false, true))
        // 危险协议即使有手势也不放行
        assertEquals(block, d("file:///sdcard/x", true, true))
        assertEquals(block, d("javascript:alert(1)", true, true))
        assertEquals(block, d("content://com.x/y", true, true))
        assertEquals(block, d("data:text/html,x", true, true))
        assertEquals(block, d("", true, true))
    }

    @Test fun embeddedWebViewWiredInDialogs() {
        // 内嵌浏览器弹窗已随巨型文件拆分从 MainActivity
        // 搬到 AppDialogs.kt（同包），接线断言跟搬家走；
        // MainActivity 行数上限照旧锁
        val main = read(
            "src/main/java/com/xlm/aperiolite/ui/AppDialogs.kt")
        assertTrue(File(root(), "src/main/java/com/xlm/" +
            "aperiolite/ui/MainActivity.kt")
            .readLines().size <= 19700)
        assertTrue(main.contains("onRelease = { w -> " +
            "EmbeddedBrowserWebView.release(w)"))
        assertTrue(main.contains("shouldOverrideUrlLoading"))
        assertTrue(main.contains(
            "EmbeddedBrowserWebView.shouldOverride(ctx, request)"))
        val helper = read("src/main/java/com/xlm/aperiolite/ui/" +
            "EmbeddedBrowserWebView.kt")
        assertTrue(helper.contains("web.destroy()"))
        assertTrue(helper.contains("safeExternalIntent(ctx, url)"))
    }

    // ---- Relay 限长 256KB ----

    private fun responseOf(body: String): Response =
        Response.Builder()
            .request(Request.Builder()
                .url("https://example.com/poll").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody()).build()

    @Test fun relayPollLimitedTo256Kb() {
        assertEquals(256L * 1024, RelayClient.MAX_POLL_BYTES)
        val exact = "x".repeat(256 * 1024)
        assertEquals(exact, SharedHttp.limited(
            responseOf(exact), RelayClient.MAX_POLL_BYTES))
        assertNull(SharedHttp.limited(
            responseOf(exact + "x"), RelayClient.MAX_POLL_BYTES))
        val src = read(
            "src/main/java/com/xlm/aperiolite/core/RelayClient.kt")
        assertTrue(src.contains("SharedHttp.limited("))
        assertFalse(src.contains("body?.string()"))
    }

    // ---- MediaGen 定型图限长/采样 ----

    @Test fun mediaGenLimitedRead() {
        val data = ByteArray(1000) { (it % 251).toByte() }
        val ok = MediaGen.readLimitedBytes(
            ByteArrayInputStream(data), 1000)
        assertTrue(data.contentEquals(ok))
        assertNull(MediaGen.readLimitedBytes(
            ByteArrayInputStream(data), 999))
        assertEquals(0, MediaGen.readLimitedBytes(
            ByteArrayInputStream(ByteArray(0)), 10)?.size)
        assertEquals(4_500_000L,
            MediaGen.MAX_FIRST_FRAME_PASSTHROUGH)
    }

    @Test fun mediaGenFirstFrameSampleSize() {
        val portrait = 9f / 16f
        // 生成定型图常见尺寸不采样（画质口径不变）
        assertEquals(1, MediaGen.firstFrameSampleSize(
            1024, 1792, portrait))
        // 手机大图：采样后裁宽仍 ≥1080
        assertEquals(2, MediaGen.firstFrameSampleSize(
            3000, 4000, portrait))
        assertEquals(2, MediaGen.firstFrameSampleSize(
            6000, 4000, portrait))
        // 超大图多级采样，像素封顶
        assertEquals(8, MediaGen.firstFrameSampleSize(
            12000, 9000, 16f / 9f))
        // 全景图靠像素封顶兜底
        assertEquals(2, MediaGen.firstFrameSampleSize(
            20000, 1000, 16f / 9f))
        assertEquals(1, MediaGen.firstFrameSampleSize(
            0, 0, portrait))
        // 源码锁：readImageB64 不再整图读入
        val src = read(
            "src/main/java/com/xlm/aperiolite/core/MediaGen.kt")
        val fn = src.substringAfter("private fun readImageB64")
            .substringBefore("private fun sniffImageMime")
        assertFalse(fn.contains("readBytes"))
        assertTrue(fn.contains("inJustDecodeBounds"))
        assertTrue(fn.contains("inSampleSize = sample"))
    }

    // ---- VideoStudio 流式/限长 ----

    @Test fun videoCopyLimited() {
        val data = ByteArray(5000) { (it % 253).toByte() }
        val out = ByteArrayOutputStream()
        assertEquals(5000L, VideoStudioLogic.copyLimited(
            ByteArrayInputStream(data), out, 5000))
        assertTrue(data.contentEquals(out.toByteArray()))
        val out2 = ByteArrayOutputStream()
        assertEquals(-1L, VideoStudioLogic.copyLimited(
            ByteArrayInputStream(data), out2, 4999))
        assertTrue(out2.size() <= 4999)
        assertEquals(0L, VideoStudioLogic.copyLimited(
            ByteArrayInputStream(ByteArray(0)),
            ByteArrayOutputStream(), 10))
        assertEquals(256L * 1024, VideoStudioLogic.MAX_API_BYTES)
        assertEquals(512L * 1024 * 1024,
            VideoStudioLogic.MAX_TRANSFER_BYTES)
        val src = read("src/main/java/com/xlm/aperiolite/tools/" +
            "VideoStudioTools.kt")
        assertFalse(src.contains("wav.readBytes"))
        assertFalse(src.contains("file.readBytes"))
        assertFalse(src.contains("body?.bytes()"))
        assertFalse(src.contains("body?.string()"))
        assertTrue(src.contains("asRequestBody"))
        assertTrue(src.contains("SharedHttp.limited("))
    }

    private fun wavFile(declaredData: Int,
                        actualData: Int): File {
        val f = File.createTempFile("batch2", ".wav")
        val out = ByteArrayOutputStream()
        fun ascii(s: String) = out.write(s.toByteArray(
            Charsets.US_ASCII))
        fun le16(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        }
        fun le32(v: Int) { le16(v and 0xFFFF); le16(v shr 16) }
        ascii("RIFF"); le32(0); ascii("WAVE")
        // 奇数大小的杂 chunk 在 fmt 前，验 padding 跳过
        ascii("JUNK"); le32(3); out.write(byteArrayOf(1, 2, 3, 0))
        ascii("fmt "); le32(16); le16(1); le16(2)
        le32(44100); le32(44100 * 4); le16(4); le16(16)
        ascii("data"); le32(declaredData)
        out.write(ByteArray(actualData) { it.toByte() })
        f.writeBytes(out.toByteArray())
        return f
    }

    @Test fun videoWavHeaderParsedBySeeking() {
        val f = wavFile(declaredData = 8, actualData = 8)
        try {
            val info = VideoStudioLogic.parseWavHeader(f)
            assertEquals(2, info?.channels)
            assertEquals(44100, info?.sampleRate)
            assertEquals(16, info?.bits)
            assertEquals(8L, info?.dataLen)
            // data 段在文件尾 8 字节处
            assertEquals(f.length() - 8, info?.dataOff)
        } finally { f.delete() }
        // 声明比实际大：按实际收口，不越界喂编码器
        val g = wavFile(declaredData = 1_000_000, actualData = 8)
        try {
            assertEquals(8L,
                VideoStudioLogic.parseWavHeader(g)?.dataLen)
        } finally { g.delete() }
        val tiny = File.createTempFile("batch2", ".wav")
        try {
            tiny.writeBytes(ByteArray(10))
            assertNull(VideoStudioLogic.parseWavHeader(tiny))
        } finally { tiny.delete() }
    }

    // ---- Dsh MANIFEST 限 1MB ----

    @Test fun dshManifestLimitedTo1Mb() {
        assertEquals(1024 * 1024, DshLogic.MAX_MANIFEST_BYTES)
        val big = ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() }
        val read = DshLogic.readLimitedBytes(
            ByteArrayInputStream(big), DshLogic.MAX_MANIFEST_BYTES)
        assertEquals(DshLogic.MAX_MANIFEST_BYTES, read.size)

        fun jarWithManifest(manifest: String): File {
            val f = File.createTempFile("batch2", ".jar")
            ZipOutputStream(f.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("com/example/Main.class"))
                zip.write("hello".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            return f
        }
        val pad = "a".repeat(1_100_000)
        // Main-Class 在 1MB 内：超大清单也找得到
        val early = jarWithManifest(
            "Main-Class: com.example.Early\nX-Pad: $pad\n")
        try {
            assertEquals("com.example.Early",
                DshLogic.inspectArchive(early).mainClass)
        } finally { early.delete() }
        // Main-Class 在 1MB 外：不整读，找不到也不撑爆
        val late = jarWithManifest(
            "X-Pad: $pad\nMain-Class: com.example.Late\n")
        try {
            val info = DshLogic.inspectArchive(late)
            assertEquals("", info.mainClass)
            assertEquals(2, info.entries)
        } finally { late.delete() }
        val src = read("src/main/java/com/xlm/aperiolite/tools/" +
            "DshPackTools.kt")
        assertFalse(src.contains("it.readBytes()"))
    }

    // ---- Ap1 哈希流式 ----

    @Test fun ap1Sha256StreamingMatchesWhole() {
        // 超过一块 64KB，验分块喂摘要与整份一致
        val data = ByteArray(200_000) { (it * 31 % 251).toByte() }
        val whole = sha256Hex(data)
        assertEquals(whole, sha256Hex(ByteArrayInputStream(data)))
        val f = File.createTempFile("batch2", ".bin")
        try {
            f.writeBytes(data)
            assertEquals(whole, sha256Hex(f))
        } finally { f.delete() }
        val empty = File.createTempFile("batch2", ".bin")
        try {
            assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb924" +
                    "27ae41e4649b934ca495991b7852b855",
                sha256Hex(empty))
        } finally { empty.delete() }
        val src = read("src/main/java/com/xlm/aperiolite/tools/" +
            "Ap1PackTools.kt")
        assertFalse(src.contains("sha256Hex(cur.readBytes())"))
        assertFalse(src.contains("sha256Hex(dest.readBytes())"))
        assertFalse(src.contains("sha256Hex(f.readBytes())"))
        assertTrue(src.contains("val destSha = sha256Hex(dest)"))
    }
}
