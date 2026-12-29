package com.xlm.aperiolite.core

import android.util.Base64
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 电脑远程连接，速度分级、实测为准，不假装直连：
 * 1 同一网络局域网直连（HTTP，最快）
 * 2 不同网络先点对点打洞（STUN 找公网地址、经云端队列交换、UDP 探活，
 *   收到带密钥校验的回包才算通）
 * 3 打洞失败自动切云端中转加密队列（免 VPN、免端口映射）
 * 电脑端程序在仓库 pc/，常驻轮询队列并回心跳。
 * 局域网直连走 LanAuth HMAC 签名（连接码派生密钥、时间窗、
 * nonce 防重放），连接码原文不上网，电脑回执验签才认成功；
 * 电脑端程序太旧不支持签名时局域网路线直接不用、落打洞/云端，
 * 不自动降级发明文连接码（防中间人逼降级偷码）。
 */
object PcRelay {
    @Volatile private var p2pEndpoint: String = ""
    @Volatile private var p2pAt: Long = 0

    // 云端队列轮询退避（秒）：以前固定每 2 秒全量 sync 一次，
    // 等 120 秒就是 60 次拉队列；现在 2→3→5→8→12 封顶，
    // 电脑回得快时前两轮就拿到，慢时不刷 GitHub/流量。
    internal val POLL_BACKOFF_MS = longArrayOf(
        2_000L, 3_000L, 5_000L, 8_000L, 12_000L)

    internal fun pollBackoffMs(attempt: Int): Long =
        POLL_BACKOFF_MS[attempt.coerceIn(0, POLL_BACKOFF_MS.lastIndex)]

    // 单轮询者：同时几条命令在等结果时，只许一个线程真 sync
    // 拉队列，其余只看本地队列（轮询者的 sync 会把大家的结果
    // 一起带回来）；轮询者拿到自己的结果退出后，等待者下一轮
    // 接棒 sync，不会没人拉、也不会 N 条命令 N 倍全量同步。
    private val pollGate = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lanDiagnostic = ThreadLocal<String>()

    /**
     * 轮询等结果：先查本地（结果已到立刻停，不白睡一轮），
     * 再按退避睡、单轮询者 sync、复查。[check] 返回非 null
     * 即停并返回它；到 [deadlineMs] 还没有返回 null。
     * sync 失败不重置退避，越失败等得越久。
     */
    private fun <T> pollUntil(
        store: Store, deadlineMs: Long,
        onProgress: () -> Unit = {}, check: () -> T?
    ): T? {
        check()?.let { return it }
        var attempt = 0
        var holding = false
        try {
            while (System.currentTimeMillis() < deadlineMs) {
                if (Stop.shouldAbort() || Thread.currentThread().isInterrupted())
                    return null
                if (!holding) holding = pollGate.compareAndSet(false, true)
                // 轮询者按退避等再 sync；等待者只短睡查本地，
                // 结果被轮询者带回后 1 秒内就发现，不陪等长退避
                val wait = minOf(
                    if (holding) pollBackoffMs(attempt++) else 1_000L,
                    (deadlineMs - System.currentTimeMillis())
                        .coerceAtLeast(1L))
                try {
                    Thread.sleep(wait)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    AppLog.swallowed("PcRelay.pollUntil", e)
                    return null
                }
                if (Stop.shouldAbort()) return null
                check()?.let { return it }
                if (holding) {
                    if (sync(store).first) onProgress()
                    check()?.let { return it }
                }
            }
            return check()
        } finally {
            if (holding) pollGate.set(false)
        }
    }

    /**
     * 电脑端地址归一化：局域网填 192.168.1.10:8765（http）；
     * 云电脑填转发域名 https://xxx-8765.app.github.dev 或裸域名
     * xxx-8765.app.github.dev（自动 https）。只认主机[:端口]，
     * 带 @/路径/查询一律拒绝，防连接码发到别的地址。
     */
    fun normalizePcBase(raw: String): String? {
        var s = raw.trim().trimEnd('/')
        if (s.isEmpty()) return null
        var scheme = ""
        when {
            s.startsWith("https://", true) -> { scheme = "https"; s = s.substring(8) }
            s.startsWith("http://", true) -> { scheme = "http"; s = s.substring(7) }
        }
        if (s.contains('@') || s.contains('/') || s.contains('?') ||
            s.contains('#') || s.contains(' ')) return null
        val host = s.substringBefore(':')
        val port = s.substringAfter(':', "")
        if (!host.matches(Regex("[A-Za-z0-9.\\-]+")) ||
            host.startsWith('.') || host.endsWith('.') ||
            host.contains("..")) return null
        if (port.isNotEmpty() &&
            (port.toIntOrNull() !in 1..65535)) return null
        if (scheme.isEmpty()) {
            scheme = if (host.endsWith(".app.github.dev")) "https"
                else "http"
        }
        // https 云端域名不带端口（转发层 443）；http 没端口补 8765
        val suffix = when {
            port.isNotEmpty() -> ":$port"
            scheme == "https" -> ""
            else -> ":${PcProtocol.LAN_PORT}"
        }
        return "$scheme://$host$suffix"
    }

    fun ensureSecret(store: Store): String {
        if (store.pcRelaySecret.isNotEmpty()) return store.pcRelaySecret
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val secret = Base64.encodeToString(bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        store.pcRelaySecret = secret
        return secret
    }

    /** 云端中转已配对：GitHub 账号、中转仓库、电脑配对密钥齐全。 */
    fun isPaired(store: Store): Boolean =
        store.accountConfigured("github") &&
            store.pcRelaySecret.isNotEmpty() &&
            store.relayRepo.isNotBlank()

    data class ScreenFetchResult(val bytes: ByteArray? = null, val message: String)
    data class FileFetchResult(
        val bytes: ByteArray? = null,
        val fileName: String = "",
        val mimeType: String = "application/octet-stream",
        val message: String
    )

    /** 独立二进制下载；路径、状态和文件哈希均绑定 HMAC，读取有硬上限。 */
    fun fetchFile(store: Store, remotePath: String): FileFetchResult {
        val base = normalizePcBase(store.pcAddress)
            ?: return FileFetchResult(message = "当前连接方式暂不支持文件直传，请使用局域网电脑连接")
        val code = store.pcPairCode
        if (code.isBlank()) return FileFetchResult(message = "尚未完成电脑配对")
        if (remotePath.isBlank() || remotePath.length > 4096)
            return FileFetchResult(message = "电脑文件路径无效")
        val path = "/download?path=" + URLEncoder.encode(remotePath, "UTF-8")
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        var lastError: Exception? = null
        repeat(2) { attempt ->
            val nonce = LanAuth.newNonce()
            val request = Request.Builder().url(base + path).apply {
                LanAuth.headers(code, LanAuth.MODE_PAIR, "GET", path,
                    LanAuth.bodySha256Hex(ByteArray(0)), nonce = nonce)
                    .forEach { (key, value) -> header(key, value) }
            }.get().build()
            val call = client.newCall(request)
            val unregisterStop = Stop.addListener { call.cancel() }
            try {
                return call.execute().use { response ->
                    val body = response.body
                        ?: return@use FileFetchResult(message = "电脑没有返回文件内容")
                    if (body.contentLength() > PcProtocol.FILE_GET_MAX.toLong())
                        return@use FileFetchResult(message = "电脑文件超过大小限制")
                    val output = ByteArrayOutputStream()
                    body.byteStream().use { stream ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            if (Stop.shouldAbort())
                                return FileFetchResult(message = "文件下载已取消")
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (output.size().toLong() + count >
                                PcProtocol.FILE_GET_MAX.toLong())
                                return FileFetchResult(message = "电脑文件超过大小限制")
                            output.write(buffer, 0, count)
                        }
                    }
                    val bytes = output.toByteArray()
                    val signature = response.header(LanAuth.H_RESPONSE_SIGNATURE)
                        ?: return@use FileFetchResult(message = "电脑文件响应缺少认证签名，已拒绝")
                    if (!LanAuth.verifyResponse(code, LanAuth.MODE_PAIR, "GET",
                            path, nonce, response.code,
                            LanAuth.bodySha256Hex(bytes), signature))
                        return@use FileFetchResult(message = "电脑文件响应验签失败，已拒绝")
                    if (!response.isSuccessful) {
                        val detail = bytes.toString(Charsets.UTF_8).trim()
                        return@use FileFetchResult(message =
                            when (response.code) {
                                400 -> "电脑文件请求无效：$detail"
                                403 -> "电脑拒绝文件下载：$detail"
                                404 -> "电脑上找不到这个文件"
                                413 -> "电脑文件超过大小限制：$detail"
                                else -> "电脑文件下载失败（${response.code}）：$detail"
                            })
                    }
                    val disposition = response.header("Content-Disposition").orEmpty()
                    val encodedName = disposition.substringAfter(
                        "filename*=UTF-8''", "").substringBefore(';').trim()
                    val name = encodedName.takeIf { it.isNotBlank() }?.let {
                        runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull()
                    }?.takeIf { it.isNotBlank() }
                        ?: remotePath.substringAfterLast('/').substringAfterLast('\\')
                            .ifBlank { "电脑文件" }
                    val mime = response.header("Content-Type")
                        ?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
                        ?: "application/octet-stream"
                    store.pcRoute = "lan"
                    store.pcRemoteOnlineAt = System.currentTimeMillis()
                    FileFetchResult(bytes, name, mime,
                        "电脑文件已安全取回（${bytes.size} 字节）")
                }
            } catch (e: Exception) {
                if (Stop.shouldAbort() || Thread.currentThread().isInterrupted()) {
                    Thread.currentThread().interrupt()
                    return FileFetchResult(message = "文件下载已取消")
                }
                lastError = e
                AppLog.swallowed("PcRelay.file", e)
                if (attempt == 0) try {
                    Thread.sleep(220L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return FileFetchResult(message = "文件下载已取消")
                }
            } finally {
                unregisterStop()
            }
        }
        return FileFetchResult(message = "电脑文件连接中断：" +
            (lastError?.message ?: "网络不可达") + "；已自动重试一次")
    }

    /** 获取桌面帧并区分电脑端拒绝、采集失败和网络中断；所有响应仍必须 HMAC 验签。 */
    fun fetchScreen(store: Store): ScreenFetchResult {
        val base = normalizePcBase(store.pcAddress)
            ?: return ScreenFetchResult(message = "当前连接方式暂不支持桌面预览，请使用局域网配对")
        val code = store.pcPairCode
        if (code.isBlank()) return ScreenFetchResult(message = "尚未完成电脑配对")
        val path = "/screen"
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        var lastError: Exception? = null
        // 桌面帧是只读 GET：仅网络中断时短暂重试一次；
        // 每次生成新 nonce 并重新签名，绝不重放认证请求。
        repeat(2) { attempt ->
            val nonce = LanAuth.newNonce()
            val request = Request.Builder().url(base + path).apply {
                LanAuth.headers(code, LanAuth.MODE_PAIR, "GET", path,
                    LanAuth.bodySha256Hex(ByteArray(0)), nonce = nonce)
                    .forEach { (key, value) -> header(key, value) }
            }.get().build()
            val call = client.newCall(request)
            val unregisterStop = Stop.addListener { call.cancel() }
            try {
                return call.execute().use { response ->
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    if (bytes.size > 2 * 1024 * 1024) {
                        return@use ScreenFetchResult(message = "电脑返回的桌面画面超过大小限制")
                    }
                    val signature = response.header(LanAuth.H_RESPONSE_SIGNATURE)
                        ?: return@use ScreenFetchResult(message = "电脑响应缺少认证签名，已拒绝")
                    if (!LanAuth.verifyResponse(code, LanAuth.MODE_PAIR, "GET",
                            path, nonce, response.code,
                            LanAuth.bodySha256Hex(bytes), signature)) {
                        return@use ScreenFetchResult(message = "电脑响应验签失败，已拒绝")
                    }
                    if (!response.isSuccessful) {
                        val detail = bytes.toString(Charsets.UTF_8).trim()
                        val message = when (response.code) {
                            403 -> if (detail.contains("屏幕共享")) "电脑端已关闭屏幕共享"
                                else "电脑端拒绝桌面查看：$detail"
                            404 -> "电脑端版本较旧，不支持桌面预览"
                            413 -> "电脑桌面画面过大，电脑端已拒绝发送"
                            503 -> detail.ifBlank { "电脑端暂时无法采集桌面，请检查是否有活动桌面" }
                            else -> "电脑端返回错误（${response.code}）：$detail"
                        }
                        return@use ScreenFetchResult(message = message)
                    }
                    if (bytes.size < 4 || bytes[0] != 0xFF.toByte() ||
                        bytes[1] != 0xD8.toByte()) {
                        return@use ScreenFetchResult(message = "电脑返回的画面格式无效")
                    }
                    store.pcRoute = "lan"
                    store.pcRemoteOnlineAt = System.currentTimeMillis()
                    ScreenFetchResult(bytes = bytes, message = "电脑桌面画面已取回")
                }
            } catch (e: Exception) {
                if (Stop.shouldAbort() || Thread.currentThread().isInterrupted()) {
                    Thread.currentThread().interrupt()
                    return ScreenFetchResult(message = "桌面刷新已取消")
                }
                lastError = e
                AppLog.swallowed("PcRelay.screen", e)
                if (attempt == 0) try {
                    Thread.sleep(220L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ScreenFetchResult(message = "桌面刷新已取消")
                }
            } finally {
                unregisterStop()
            }
        }
        return ScreenFetchResult(message = "电脑连接中断：" +
            (lastError?.message ?: "网络不可达") + "；已自动重试一次")
    }

    /** 实时远程桌面元数据（与 PC 端 ap2_transport.py /screen/meta 同协议）。 */
    data class ScreenMetaResult(
        val ok: Boolean = false,
        val width: Int = 0,
        val height: Int = 0,
        val allowScreenView: Boolean = false,
        val allowControl: Boolean = false,
        val host: String = "",
        val message: String = ""
    )

    /** 读取电脑桌面分辨率与权限状态（HMAC-v1 双向验签）。 */
    fun fetchScreenMeta(store: Store): ScreenMetaResult {
        val base = normalizePcBase(store.pcAddress)
            ?: return ScreenMetaResult(message = "当前连接方式不支持实时远程桌面，请使用局域网配对")
        val code = store.pcPairCode
        if (code.isBlank()) return ScreenMetaResult(message = "尚未完成电脑配对")
        val path = "/screen/meta"
        val nonce = LanAuth.newNonce()
        val request = Request.Builder().url(base + path).apply {
            LanAuth.headers(code, LanAuth.MODE_PAIR, "GET", path,
                LanAuth.bodySha256Hex(ByteArray(0)), nonce = nonce)
                .forEach { (key, value) -> header(key, value) }
        }.get().build()
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val call = client.newCall(request)
        val unregisterStop = Stop.addListener { call.cancel() }
        return try {
            call.execute().use { response ->
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val sig = response.header(LanAuth.H_RESPONSE_SIGNATURE)
                    ?: return@use ScreenMetaResult(message = "电脑响应缺少认证签名，已拒绝")
                if (!LanAuth.verifyResponse(code, LanAuth.MODE_PAIR, "GET", path, nonce,
                        response.code, LanAuth.bodySha256Hex(bytes), sig)) {
                    return@use ScreenMetaResult(message = "电脑响应验签失败，已拒绝")
                }
                if (!response.isSuccessful) {
                    val detail = bytes.toString(Charsets.UTF_8).trim()
                    return@use ScreenMetaResult(message = when (response.code) {
                        403 -> detail.ifBlank { "电脑端已关闭屏幕共享" }
                        404 -> "电脑端版本较旧，不支持 /screen/meta"
                        else -> "电脑端返回错误（${response.code}）：$detail"
                    })
                }
                val json = JSONObject(bytes.toString(Charsets.UTF_8))
                ScreenMetaResult(
                    ok = json.optBoolean("ok", true),
                    width = json.optInt("width", 0),
                    height = json.optInt("height", 0),
                    allowScreenView = json.optBoolean("allow_screen_view", true),
                    allowControl = json.optBoolean("allow_phone_control", true),
                    host = json.optString("host", ""),
                    message = "已获取桌面元数据"
                )
            }
        } catch (e: Exception) {
            AppLog.swallowed("PcRelay.screenMeta", e)
            ScreenMetaResult(message = "获取桌面信息失败：${e.message ?: "网络不可达"}")
        } finally {
            unregisterStop()
        }
    }

    /** 发送归一化 [0.0, 1.0] 鼠标/键盘输入事件到电脑端 /input（HMAC-v1 双向验签）。 */
    fun sendNormalizedInput(store: Store, eventJson: JSONObject): Pair<Boolean, String> {
        val base = normalizePcBase(store.pcAddress)
            ?: return false to "当前连接方式不支持实时输入回传，请使用局域网配对"
        val code = store.pcPairCode
        if (code.isBlank()) return false to "尚未完成电脑配对"
        val path = "/input"
        val bodyBytes = eventJson.toString().toByteArray(Charsets.UTF_8)
        val bodyHash = LanAuth.bodySha256Hex(bodyBytes)
        val nonce = LanAuth.newNonce()
        val request = Request.Builder().url(base + path).apply {
            LanAuth.headers(code, LanAuth.MODE_PAIR, "POST", path, bodyHash, nonce = nonce)
                .forEach { (key, value) -> header(key, value) }
        }.post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val call = client.newCall(request)
        val unregisterStop = Stop.addListener { call.cancel() }
        return try {
            call.execute().use { response ->
                val respBytes = response.body?.bytes() ?: ByteArray(0)
                val sig = response.header(LanAuth.H_RESPONSE_SIGNATURE)
                    ?: return@use false to "电脑响应缺少认证签名，已拒绝"
                if (!LanAuth.verifyResponse(code, LanAuth.MODE_PAIR, "POST", path, nonce,
                        response.code, LanAuth.bodySha256Hex(respBytes), sig)) {
                    return@use false to "电脑响应验签失败，已拒绝"
                }
                val text = respBytes.toString(Charsets.UTF_8).trim()
                if (!response.isSuccessful) {
                    return@use false to when (response.code) {
                        403 -> text.ifBlank { "电脑端已关闭远程控制" }
                        404 -> "电脑端版本较旧，不支持 /input"
                        else -> "输入回传失败（${response.code}）：$text"
                    }
                }
                val ok = runCatching { JSONObject(text).optBoolean("ok", true) }
                    .getOrDefault(true)
                ok to text
            }
        } catch (e: Exception) {
            AppLog.swallowed("PcRelay.input", e)
            false to "输入发送失败：${e.message ?: "网络不可达"}"
        } finally {
            unregisterStop()
        }
    }

    /** 构造归一化鼠标点击 JSON（供手机触控画面后直接传给 sendNormalizedInput）。 */
    fun buildClickInput(xRatio: Double, yRatio: Double, button: String = "left",
                        doubleClick: Boolean = false): JSONObject =
        JSONObject()
            .put("type", "click")
            .put("x", xRatio.coerceIn(0.0, 1.0))
            .put("y", yRatio.coerceIn(0.0, 1.0))
            .put("button", button)
            .put("double", doubleClick)

    /** 增量解析 multipart/x-mixed-replace MJPEG 视频流（纯函数可单测）。 */
    internal fun parseMjpegFrames(
        input: java.io.InputStream,
        boundary: String = "ap2frame",
        shouldStop: () -> Boolean = { false },
        onFrame: (ByteArray) -> Unit
    ): Int {
        val marker = ("--$boundary").toByteArray(Charsets.US_ASCII)
        val endMarker = ("--$boundary--").toByteArray(Charsets.US_ASCII)
        var frames = 0
        val lineBuf = ByteArrayOutputStream()
        fun readLineAscii(): String? {
            lineBuf.reset()
            while (true) {
                val b = input.read()
                if (b == -1) return if (lineBuf.size() == 0) null else lineBuf.toString("ISO-8859-1")
                if (b == '\n'.code) {
                    val raw = lineBuf.toByteArray()
                    val len = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte())
                        raw.size - 1 else raw.size
                    return String(raw, 0, len, Charsets.US_ASCII)
                }
                lineBuf.write(b)
            }
        }
        val markerStr = String(marker, Charsets.US_ASCII)
        val endMarkerStr = String(endMarker, Charsets.US_ASCII)
        while (!shouldStop()) {
            val line = readLineAscii() ?: break
            val trimmed = line.trim()
            if (trimmed == endMarkerStr) break
            if (!trimmed.startsWith(markerStr)) continue
            var contentLength = -1
            while (true) {
                val header = readLineAscii() ?: return frames
                if (header.isEmpty()) break
                if (header.lowercase().startsWith("content-length:")) {
                    contentLength = header.substringAfter(':').trim().toIntOrNull() ?: -1
                }
            }
            if (contentLength <= 0 || contentLength > 4 * 1024 * 1024) continue
            val frame = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val n = input.read(frame, offset, contentLength - offset)
                if (n <= 0) return frames
                offset += n
            }
            onFrame(frame)
            frames++
        }
        return frames
    }

    /** 订阅电脑端实时桌面视频流 /screen/stream（同局域网直连、免费、无服务器）。 */
    fun streamScreenFrames(
        store: Store,
        fps: Int = 10,
        quality: Int = 55,
        maxWidth: Int = 1280,
        shouldStop: () -> Boolean = { false },
        onFrame: (ByteArray) -> Unit
    ): String {
        val base = normalizePcBase(store.pcAddress)
            ?: return "当前连接方式不支持实时视频流，请使用局域网配对"
        val code = store.pcPairCode
        if (code.isBlank()) return "尚未完成电脑配对"
        val fpsC = fps.coerceIn(1, 24)
        val qC = quality.coerceIn(25, 90)
        val wC = maxWidth.coerceIn(480, 1920)
        val path = "/screen/stream?fps=$fpsC&q=$qC&w=$wC"
        val nonce = LanAuth.newNonce()
        val request = Request.Builder().url(base + path).apply {
            LanAuth.headers(code, LanAuth.MODE_PAIR, "GET", path,
                LanAuth.bodySha256Hex(ByteArray(0)), nonce = nonce)
                .forEach { (key, value) -> header(key, value) }
        }.get().build()
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val call = client.newCall(request)
        val unregisterStop = Stop.addListener { call.cancel() }
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val detail = response.body?.string()?.trim().orEmpty()
                    return@use when (response.code) {
                        403 -> detail.ifBlank { "电脑端已关闭屏幕共享" }
                        404 -> "电脑端版本较旧，不支持 /screen/stream"
                        else -> "视频流连接失败（${response.code}）：$detail"
                    }
                }
                val stream = response.body?.byteStream()
                    ?: return@use "电脑端返回空视频流"
                val count = parseMjpegFrames(stream, "ap2frame",
                    { shouldStop() || Stop.shouldAbort() }, onFrame)
                "实时视频流已结束（共收到 $count 帧）"
            }
        } catch (e: Exception) {
            if (shouldStop() || Stop.shouldAbort()) "实时视频流已停止"
            else {
                AppLog.swallowed("PcRelay.screenStream", e)
                "视频流断开：${e.message ?: "网络不可达"}"
            }
        } finally {
            unregisterStop()
        }
    }
    /** 存电脑端能力清单+版本（心跳/capabilities/打洞回包共用）。 */
    fun saveCapabilities(store: Store, caps: JSONArray?, version: String,
                          protocol: Int? = null) {
        if (protocol != null) {
            store.pcRemoteProtocol = protocol
            if (protocol != PcProtocol.PROTOCOL_VERSION) {
                // 版本不匹配时清掉旧能力表，不能继续显示过期的电脑快捷入口。
                store.pcCapabilities = ""
                if (version.isNotBlank()) store.pcRemoteVersion = version.take(32)
                return
            }
        }
        if (caps == null || caps.length() == 0) return
        // 丢弃电脑端未知 kind，避免旧/异常数据污染手机快捷入口。
        val list = (0 until caps.length()).map { caps.optString(it) }
            .filter { it in PcProtocol.ALL_KINDS }.distinct()
        if (list.isEmpty()) return
        store.pcCapabilities = list.joinToString(",")
        if (version.isNotBlank()) store.pcRemoteVersion = version.take(32)
    }

    /** 解析 capabilities 命令的 JSON 结果并存下，解析不了不乱存。 */
    fun saveCapabilitiesJson(store: Store, json: String) {
        runCatching {
            val o = JSONObject(json)
            val protocol = if (o.has("protocol"))
                o.optInt("protocol", -1) else null
            if (protocol != null && protocol != PcProtocol.PROTOCOL_VERSION)
                AppLog.log("PcRelay", "电脑协议版本不匹配，已清除旧能力清单")
            saveCapabilities(store, o.optJSONArray("capabilities"),
                o.optString("version"), protocol)
        }.onFailure { AppLog.swallowed("PcRelay", it) }
    }

    /**
     * 同步电脑队列一次，返回是否成功和说明。后台线程调用。
     * 与共享中转队列共用同一把防并发锁（同一仓库分支同时写不同文件
     * 也会 409）；上传前拉最新合并，冲突退避重拉重试最多 5 次，
     * 内容没变不重复上传。
     */
    fun sync(store: Store): Pair<Boolean, String> =
        MuseRelay.locked { syncLocked(store) }

    private fun syncLocked(store: Store): Pair<Boolean, String> {
        val secret = ensureSecret(store)
        val t0 = System.currentTimeMillis()
        var lastErr = "电脑中转同步失败：检查网络和 GitHub 账号后重试"
        for (attempt in 1..5) {
            try {
                val transport =
                    MuseRelay.transport(store, "ap2-pc-queue.enc")
                val remoteText = transport.remote
                // 云端+本地都没变就跳过解密/合并/写盘（心跳在线时刻
                // 上次已记）；本地有新命令指纹就变，不会漏发
                val fp = MuseRelay.sha256Hex(secret) + ":" +
                    MuseRelay.sha256Hex(remoteText ?: "") + ":" +
                    MuseRelay.sha256Hex(store.loadPcQueue().toString())
                if (fp == MuseRelay.pcFingerprint()) {
                    return true to "电脑云端中转已同步"
                }
                val remote = if (remoteText.isNullOrBlank()) JSONArray() else {
                    val plain = MuseRelay.decrypt(secret, remoteText)
                        ?: return false to
                            "电脑队列解不开：配对密钥不一致，先重新配对"
                    // 损坏的云端队列不覆盖：当空队列上传会冲掉
                    // 电脑已执行/待执行的记录，明说等修复
                    runCatching { JSONArray(plain) }.getOrNull()
                        ?: return false to
                            "云端电脑队列已损坏，未覆盖它；稍后再试"
                }
                val merged = MuseRelay.merge(store.loadPcQueue(), remote)
                val outcome = if (!remoteText.isNullOrBlank() &&
                        MuseRelay.sameQueue(merged, remote)) {
                    MuseRelay.UploadOutcome(null)
                } else {
                    transport.upload(
                        MuseRelay.encrypt(secret, merged.toString()))
                }
                if (outcome.error == null) {
                    store.savePcQueue(merged)
                    MuseRelay.setPcFingerprint(
                        MuseRelay.sha256Hex(secret) + ":" +
                            MuseRelay.sha256Hex(remoteText ?: "") + ":" +
                            MuseRelay.sha256Hex(store.loadPcQueue().toString()))
                    store.pcRelayLastSync = System.currentTimeMillis()
                    for (i in 0 until merged.length()) {
                        val o = merged.optJSONObject(i) ?: continue
                        if (o.optString("type") == "heartbeat") {
                            store.pcRemoteOnlineAt = o.optLong("at")
                            saveCapabilities(store,
                                o.optJSONArray("capabilities"),
                                o.optString("version"),
                                if (o.has("protocol"))
                                    o.optInt("protocol", -1) else null)
                        }
                    }
                    if (store.pcRoute == "cloud") {
                        store.pcRouteLatencyMs =
                            System.currentTimeMillis() - t0
                    }
                    return true to "电脑云端中转已同步"
                }
                if (!outcome.conflict) return false to outcome.error
                lastErr = "电脑队列同时在更新，自动重试几次还没成功，稍后再试"
            } catch (_: Exception) {
                lastErr = "电脑中转同步失败：检查网络和 GitHub 账号后重试"
                if (attempt >= 2) return false to lastErr
            }
            if (attempt < 5) {
                Thread.sleep(250L * attempt +
                    System.currentTimeMillis() % 200)
            }
        }
        return false to lastErr
    }

    private fun enqueue(store: Store, kind: String, text: String,
                        confirmed: Boolean,
                        requestId: String = java.util.UUID.randomUUID().toString()): String {
        // 调用方生成的 requestId 同时用于 PC 端任务取消与云端幂等。
        val id = requestId
        MuseRelay.locked {
            val arr = store.loadPcQueue()
            var exists = false
            for (i in 0 until arr.length()) {
                if (arr.optJSONObject(i)?.optString("id") == id) {
                    exists = true; break
                }
            }
            if (!exists) {
                val now = System.currentTimeMillis()
                arr.put(JSONObject().put("id", id).put("type", "pc")
                    .put("kind", kind)
                    .put("text", text.take(PcProtocol.CLOUD_TEXT_MAX))
                    .put("confirmed", confirmed)
                    .put("status", "待电脑处理")
                    .put("at", now)
                    // 过期不执行：手机等 120 秒没回执就报未确认，
                    // 电脑几小时后开机不能把旧命令（删文件/关机）
                    // 悄悄执行了；电脑端见过期直接标失败不跑
                    .put("expiresAt", now + PcProtocol.COMMAND_EXPIRE_MS))
                store.savePcQueue(arr)
            }
        }
        return id
    }

    /** 直连结果记进队列，电脑对话页才有完整记录；云端走 enqueue 本身。 */
    private fun record(store: Store, kind: String, text: String,
                       result: String, ok: Boolean,
                       confirmed: Boolean = true) {
        MuseRelay.locked {
            val arr = store.loadPcQueue()
            arr.put(JSONObject()
                .put("id", java.util.UUID.randomUUID().toString())
                .put("type", "pc").put("kind", kind)
                .put("text", text.take(PcProtocol.CLOUD_TEXT_MAX))
                .put("confirmed", confirmed)
                .put("status", if (ok) "已执行" else if (
                    kind == "agent-chat" &&
                    ("已停止" in result || "停止请求" in result)
                ) "已停止" else "执行失败")
                .put("result", if (result.length >
                        PcProtocol.RESULT_MAX)
                    result.take(PcProtocol.RESULT_MAX) +
                        "…（结果太长已截断，共 " +
                        result.length + " 字）" else result)
                .put("at", System.currentTimeMillis()))
            store.savePcQueue(arr)
        }
    }

    /** 同步没发出去时把本地队列里的命令作废，防它事后被同步上去执行。 */
    private fun cancelQueued(store: Store, id: String) {
        MuseRelay.locked {
            val arr = store.loadPcQueue()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == id &&
                    o.optString("status") == "待电脑处理") {
                    o.put("status", "执行失败")
                        .put("result", "已尝试取消（同步失败时电脑" +
                            "可能已收到并执行，未确认）")
                        .put("at", System.currentTimeMillis())
                }
            }
            store.savePcQueue(arr)
        }
    }

    private fun cloudStatusOf(store: Store, id: String): String {
        val queue = store.loadPcQueue()
        return (0 until queue.length()).firstNotNullOfOrNull { i ->
            queue.optJSONObject(i)?.takeIf {
                it.optString("id") == id
            }?.optString("status")
        }.orEmpty()
    }

    /** 云端结果带成败：只认电脑端明确标的终局状态，异常状态不算成功。 */
    private fun resultOf(store: Store, id: String): Pair<Boolean, String>? {
        val arr = store.loadPcQueue()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                return when (o.optString("status")) {
                    "已执行" -> true to o.optString("result")
                    "执行失败", "已停止" -> false to o.optString("result")
                    // 长对话先回处理中：继续等/稍后刷新，不把中间态误判为失败。
                    "处理中", "待电脑处理" -> null
                    // 状态不对劲（旧数据/被改过）：不冒充成功
                    else -> if (o.optString("result").isNotEmpty())
                        false to "电脑回执状态异常（" + o.optString("status") +
                            "），未确认执行结果：" + o.optString("result")
                    else null
                }
            }
        }
        return null
    }

    /** capabilities 结果顺手存能力清单，其余原样返回。 */
    private fun finish(store: Store, kind: String,
                       r: Pair<Boolean, String>): Pair<Boolean, String> {
        if (r.first) store.pcRemoteOnlineAt = System.currentTimeMillis()
        if (kind == "capabilities" && r.first) {
            saveCapabilitiesJson(store, r.second)
        }
        return r
    }

    /**
     * 发命令给电脑，按速度分级选路线。后台线程调用。
     * 返回 是否成功 to 结果或失败原因；路线和延迟写进 store 供界面显示。
     */
    fun sendCommand(store: Store, kind: String, text: String,
                    confirmed: Boolean,
                    requestId: String = java.util.UUID.randomUUID().toString(),
                    onProgress: () -> Unit = {}): Pair<Boolean, String> {
        val commandThread = Thread.currentThread()
        val wasInterrupted = commandThread.isInterrupted
        // 覆盖局域网、打洞、云端同步与回执轮询整个命令周期。
        // stop 时既取消活动 Call（LAN 内部），也打断当前等待线程。
        val unregisterStop = Stop.addListener { commandThread.interrupt() }
        return try {
            sendCommandInternal(store, kind, text, confirmed, requestId, onProgress)
        } finally {
            unregisterStop()
            if (wasInterrupted) commandThread.interrupt()
            else Thread.interrupted()
        }
    }

    private fun sendCommandInternal(store: Store, kind: String, text: String,
                                    confirmed: Boolean, requestId: String,
                                    onProgress: () -> Unit): Pair<Boolean, String> {
        if (Stop.shouldAbort())
            return false to "已停止，电脑命令未继续发送"
        lanDiagnostic.remove()
        // 1 局域网直连：同网最快，ping 通才走。
        // 用户选了「云端远程」就尊重选择，不偷偷先打局域网
        if (store.pcLinkMode != "remote" &&
            store.pcAddress.isNotBlank()) {
            val lan = lanCommand(store, kind, text, confirmed, requestId)
            if (lan != null) {
                record(store, kind, text, lan.second, lan.first, confirmed)
                onProgress()
                return finish(store, kind, lan)
            }
        }
        if (!isPaired(store)) {
            store.pcRoute = "none"; store.pcRouteLatencyMs = -1
            val diagnostic = lanDiagnostic.get()?.let {
                "；局域网诊断：" + it
            }.orEmpty()
            return false to "云端远程尚未配对：先在设备空间连接电脑" + diagnostic
        }
        // 2 点对点打洞：探活收到校验回包才算通。
        // 超长内容（file-put 的 base64 等）云端队列只装 4000 字，
        // 以前静默截断发过去，电脑收到半截命令/坏文件还报执行；
        // 现在超长只走局域网/打洞（打洞包上限约 6 万字），
        // 两条都不通就明说未发送，不截断凑合。
        // 手机对话使用可取消的 requestId 通道；旧 UDP 包不携带任务号，
        // 因此 agent-chat/确认/停止不走 P2P，避免停止时找不到远端任务。
        val p2p = if (kind !in setOf("agent-chat", "agent-chat-confirm",
                "agent-chat-cancel") && text.length <= PcProtocol.P2P_TEXT_MAX)
            tryP2p(store) else null
        if (p2p != null) {
            val r = udpCommand(store, p2p, kind, text, confirmed)
            if (r != null) {
                record(store, kind, text, r.second, r.first, confirmed)
                onProgress()
                return finish(store, kind, r)
            }
            p2pEndpoint = ""
        }
        if (text.length > PcProtocol.CLOUD_TEXT_MAX) {
            return false to "内容太长（" + text.length +
                " 字），云端队列装不下，未发送（没截断）；" +
                "连同一 WiFi 走局域网直连再试"
        }
        // 3 云端中转兜底
        store.pcRoute = "cloud"
        val id = enqueue(store, kind, text, confirmed, requestId)
        onProgress()
        val (ok, msg) = sync(store)
        onProgress()
        if (!ok) {
            // 没同步上去就作废本地这条再试同步一次取消标记；
            // 还失败也有过期时间兜底，电脑开机后不会执行旧命令
            cancelQueued(store, id)
            val cancelSynced = sync(store).first
            val diagnostic = lanDiagnostic.get()?.let {
                "；局域网诊断：" + it
            }.orEmpty()
            return false to (msg + if (cancelSynced)
                "；取消标记已同步，电脑还没执行的不会再执行" +
                    "（已执行的无法撤销）"
            else "；已尝试取消但取消标记没同步上去，电脑可能" +
                "已收到并执行，未确认；命令 3 分钟后过期，" +
                "过期后不会再执行") + diagnostic
        }
        val deadline = System.currentTimeMillis() +
            PcProtocol.REPLY_WAIT_MS
        pollUntil(store, deadline, onProgress) {
            resultOf(store, id)
        }?.let { return finish(store, kind, it) }
        if (Stop.shouldAbort() || Thread.currentThread().isInterrupted())
            return false to "已停止等待电脑回执；命令可能已送达，执行结果未确认"
        val queueState = cloudStatusOf(store, id)
        if (kind == "agent-chat" && queueState == "处理中") {
            return true to "电脑 AP 仍在处理这条对话；本条已提交且不会自动重发。" +
                "稍后刷新对话记录查看最终回复，不要重复发送同一句。"
        }
        val diagnostic = lanDiagnostic.get()?.let {
            "；局域网诊断：" + it
        }.orEmpty()
        return false to ("命令已发到云端队列，电脑还没回，未确认是否执行：" +
            "确认家里电脑开着、电脑端程序在运行；命令 3 分钟后过期，" +
            "过期后电脑不会再执行") + diagnostic
    }

    private fun lanCommand(store: Store, kind: String, text: String,
                           confirmed: Boolean,
                           requestId: String): Pair<Boolean, String>? {
        // 局域网 http 主机:端口 / 云电脑 https 转发域名都认
        val base = normalizePcBase(store.pcAddress) ?: return null
        // 没设连接码不走局域网：否则同网任何设备冒充电脑都能
        // 收到命令并回假成功。没码就落到云端中转（有密钥校验）
        if (store.pcPairCode.isEmpty()) return null
        val timeoutPreset = if (kind == "agent-chat")
            SharedHttp.Timeouts.LAN_PC_CHAT else SharedHttp.Timeouts.LAN_PC
        val client = SharedHttp.client(timeoutPreset)
            .newBuilder().followRedirects(false).followSslRedirects(false).build()
        // 签名请求构造：返回 builder to nonce（验响应签名用）
        fun signedReq(path: String, method: String,
                      bodyBytes: ByteArray): Pair<Request.Builder, String> {
            val nonce = LanAuth.newNonce()
            val builder = Request.Builder().url(base + path)
            LanAuth.headers(store.pcPairCode, LanAuth.MODE_PAIR,
                method, path, LanAuth.bodySha256Hex(bodyBytes),
                nonce = nonce).forEach { (k, v) -> builder.header(k, v) }
            return builder to nonce
        }
        fun respSigOk(resp: okhttp3.Response, method: String,
                      path: String, nonce: String,
                      bodyBytes: ByteArray): Boolean {
            val sig = resp.header(LanAuth.H_RESPONSE_SIGNATURE)
                ?: return false
            return LanAuth.verifyResponse(store.pcPairCode,
                LanAuth.MODE_PAIR, method, path, nonce, resp.code,
                LanAuth.bodySha256Hex(bodyBytes), sig)
        }
        // 电脑首次接入或升级后，自动拉取并校准能力清单。
        // 只有版本提示变化/本地没有能力表时才额外请求，不增加常规命令延迟。
        // 版本提示头只用来触发刷新；真正的版本、协议和能力必须来自
        // HMAC 验证通过的 /capabilities 正文。
        var pingPcVersion = ""
        fun refreshCapabilitiesIfNeeded(): String? {
            val hintedVersion = pingPcVersion
            if (store.pcCapabilities.isNotBlank() &&
                (hintedVersion.isBlank() ||
                    hintedVersion == store.pcRemoteVersion)) return null
            if (Stop.shouldAbort()) return "已停止同步电脑端能力信息"
            val capPath = "/capabilities"
            val (builder, capNonce) = signedReq(capPath, "GET", ByteArray(0))
            val call = client.newCall(builder.build())
            val unregisterStop = Stop.addListener { call.cancel() }
            try {
                call.execute().use { response ->
                    val body = response.peekBody(65537L).bytes()
                    if (!response.isSuccessful || body.size > 65536 ||
                        !respSigOk(response, "GET", capPath, capNonce, body))
                        return null
                    val json = runCatching {
                        JSONObject(String(body, Charsets.UTF_8))
                    }.getOrNull() ?: return null
                    val remoteProtocol = if (json.has("protocol"))
                        json.optInt("protocol", -1) else null
                    val caps = json.optJSONArray("capabilities")
                        ?: return null
                    val version = json.optString("version")
                    val headerVersion = response.header("X-AP2-PC-Version")
                    if (version.isBlank() || caps.length() == 0 ||
                        (headerVersion != null && headerVersion != version))
                        return null
                    if (remoteProtocol != null &&
                        remoteProtocol != PcProtocol.PROTOCOL_VERSION) {
                        saveCapabilities(store, caps, version, remoteProtocol)
                        return "手机与电脑协议版本不一致（手机 " +
                            PcProtocol.PROTOCOL_VERSION + "，电脑 " +
                            remoteProtocol + "），请将电脑端更新到与手机配套的版本"
                    }
                    saveCapabilities(store, caps, version, remoteProtocol)
                }
            } catch (e: Exception) {
                if (Stop.shouldAbort() || Thread.currentThread().isInterrupted())
                    return "已停止同步电脑端能力信息"
                AppLog.swallowed("PcRelay.capabilities", e)
            } finally {
                unregisterStop()
            }
            return null
        }
        val t0 = System.currentTimeMillis()
        var pingOk = false
        // 首次连接探测是只读 GET：只对超时/IO 瞬断补探测一次，
        // 每轮重新签名生成 nonce；401/404/验签失败等明确结果不重试。
        repeat(2) { attempt ->
            if (pingOk) return@repeat
            var retryableNetworkError = false
            try {
                val (builder, nonce) = signedReq("/ping", "GET",
                    ByteArray(0))
                val pingCall = client.newCall(builder.build())
                val unregisterPingStop = Stop.addListener { pingCall.cancel() }
                try {
                    pingOk = pingCall.execute().use { resp ->
                    val bytes = resp.peekBody(4097).bytes()
                    when {
                        resp.code in 300..399 -> {
                            lanDiagnostic.set("HTTP " + resp.code +
                                " 重定向：云电脑 8765 端口可能被设为 Private，请设为 Public")
                            false
                        }
                        resp.code == 401 -> {
                            lanDiagnostic.set("HTTP 401：16 位配对码不匹配或电脑端拒绝认证")
                            false
                        }
                        resp.code == 404 -> {
                            lanDiagnostic.set("HTTP 404：8765 可达，但电脑遥控服务未启动或路由不匹配")
                            false
                        }
                        !resp.isSuccessful -> {
                            lanDiagnostic.set("电脑端探测返回 HTTP " + resp.code)
                            false
                        }
                        else -> {
                            val body = String(bytes, Charsets.UTF_8)
                            val valid = bytes.size <= 4096 &&
                                body.startsWith("电脑在线") &&
                                respSigOk(resp, "GET", "/ping", nonce, bytes)
                            if (valid) pingPcVersion =
                                resp.header("X-AP2-PC-Version")?.trim()
                                    ?.take(32).orEmpty()
                            if (!valid) lanDiagnostic.set(
                                if (resp.header(LanAuth.H_RESPONSE_SIGNATURE).isNullOrBlank())
                                    "在线探测回执缺少签名或格式不匹配"
                                else "在线探测响应签名验证失败")
                            valid
                        }
                    }
                    }
                } finally {
                    unregisterPingStop()
                }
            } catch (e: java.net.SocketTimeoutException) {
                retryableNetworkError = true
                lanDiagnostic.set("连接超时：电脑服务可能未启动、8765 未监听或转发不可达")
            } catch (e: java.io.IOException) {
                retryableNetworkError = true
                lanDiagnostic.set("网络连接失败：" + (e.message ?: "电脑服务不可达"))
            } catch (e: Exception) {
                lanDiagnostic.set("探测失败：" + (e.message ?: e.javaClass.simpleName))
            }
            if (pingOk) return@repeat
            if (attempt == 0 && retryableNetworkError) {
                try {
                    Thread.sleep(180L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    lanDiagnostic.set("电脑连接探测已取消")
                    return null
                }
            }
        }
        if (!pingOk) return null
        // 已收到带有效 HMAC 的在线探测回包：即时刷新在线时间，
        // 不再让 UI 只看云端心跳而把实际可控的电脑显示成离线。
        store.pcRemoteOnlineAt = System.currentTimeMillis()
        val capabilityError = refreshCapabilitiesIfNeeded()
        if (capabilityError != null) return false to capabilityError
        val latency = System.currentTimeMillis() - t0
        val bodyBytes = JSONObject().put("kind", kind).put("text", text)
            .put("confirmed", confirmed)
            // 请求号去重：电脑端同号重试回放结果不重复执行
            .put("requestId", requestId)
            .toString().toByteArray(Charsets.UTF_8)
        return runCatching {
            val (builder, nonce) = signedReq("/command", "POST",
                bodyBytes)
            val call = client.newCall(builder
                .post(bodyBytes.toRequestBody(
                    "application/json".toMediaType())).build())
            // Stop 必须取消真实 OkHttp Call，而不只是让工具线程继续等超时。
            val unregisterStop = Stop.addListener { call.cancel() }
            try {
                call.execute().use { resp ->
                    val respBytes = resp.peekBody(2 * 1024 * 1024 + 1L)
                        .bytes()
                    val out = String(respBytes, Charsets.UTF_8)
                    // 成功回执必须验签：伪造「已执行」不认。
                    // 命令可能已真执行，不换路线重发，明说未确认
                    if (resp.isSuccessful &&
                        (respBytes.size > 2 * 1024 * 1024 ||
                            !respSigOk(resp, "POST", "/command",
                                nonce, respBytes))) {
                        store.pcRoute = "lan"
                        store.pcRouteLatencyMs = latency
                        return@use false to
                            "电脑回执签名不对或没签名，未确认是否执行；" +
                                "为防重复执行，没有换路线重发" +
                                "（更新电脑端程序后再试）"
                    }
                    store.pcRoute = "lan"
                    store.pcRouteLatencyMs = latency
                    // 结构化回执 {ok,result}：以 ok 字段为准，
                    // 不拿 HTTP 200 猜成功（成功已先验响应签名）。
                    val structured = runCatching {
                        JSONObject(out)
                    }.getOrNull()?.takeIf { it.opt("ok") is Boolean }
                    if (structured != null) {
                        val responseId = structured.optString("requestId")
                        if (responseId.isNotBlank() && responseId != requestId) {
                            return@use false to
                                "电脑回执编号与本次命令不一致，未确认执行结果；为防重复执行，没有换路线重发"
                        }
                        val ok = structured.optBoolean("ok")
                        val result = structured.optString("result")
                        return@use ok to result.ifBlank {
                            if (ok) "电脑已执行（无结果文本）"
                            else "电脑端执行失败（无原因文本）"
                        }
                    }
                    // 电脑已收到并明确拒绝/失败（500 等）：如实报，
                    // 不再切云端重复执行同一条
                    if (!resp.isSuccessful) {
                        return@use false to out.ifBlank {
                            "电脑端拒绝执行（" + resp.code + "）" }
                    }
                    // 200 但没回执正文：不能编「电脑已执行」
                    if (out.isBlank()) false to
                        "电脑回了空结果，未确认是否执行"
                    else true to out
                }
            } finally {
                unregisterStop()
            }
        }.getOrElse {
            if (Stop.shouldAbort() || Thread.currentThread().isInterrupted())
                return false to "已停止等待电脑回执；命令可能已送达，执行结果未确认"
            // ping 通了、命令已发出后断线/超时：电脑可能已执行，
            // 绝不返回 null 让上层换云端路线把同一条再执行一遍
            false to "命令已发给电脑但没收到回执，未确认是否执行；" +
                "为防重复执行，没有换路线重发"
        }
    }

    private fun hmac(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return Base64.encodeToString(mac.doFinal(data.toByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** STUN 找本机公网地址，失败返回空。 */
    private fun stunEndpoint(): String {
        return try {
            DatagramSocket().use { sock ->
                sock.soTimeout = 3000
                val tx = ByteArray(12).also { SecureRandom().nextBytes(it) }
                val req = ByteArray(20)
                req[1] = 1 // binding request
                System.arraycopy(byteArrayOf(0x21, 0x12, 0xA4.toByte(),
                    0x42), 0, req, 4, 4)
                System.arraycopy(tx, 0, req, 8, 12)
                val addr = InetAddress.getByName("stun.l.google.com")
                sock.send(DatagramPacket(req, req.size, addr, 19302))
                val buf = ByteArray(512)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                var i = 20
                while (i + 4 <= resp.length) {
                    val type = ((buf[i].toInt() and 0xFF) shl 8) or
                        (buf[i + 1].toInt() and 0xFF)
                    val len = ((buf[i + 2].toInt() and 0xFF) shl 8) or
                        (buf[i + 3].toInt() and 0xFF)
                    if (type == 0x0020 && len >= 8) { // XOR-MAPPED-ADDRESS
                        val port = (((buf[i + 6].toInt() and 0xFF) shl 8) or
                            (buf[i + 7].toInt() and 0xFF)) xor 0x2112
                        val ip = (0..3).joinToString(".") { k ->
                            ((buf[i + 8 + k].toInt() and 0xFF) xor
                                intArrayOf(0x21, 0x12, 0xA4, 0x42)[k])
                                .toString()
                        }
                        return "$ip:$port"
                    }
                    i += 4 + ((len + 3) / 4) * 4
                }
                ""
            }
        } catch (apErr: Exception) { AppLog.swallowed("PcRelay", apErr); "" }
    }

    /**
     * 打洞：经云端队列交换公网地址，UDP 探活。
     * 收到带密钥校验的回包才返回电脑地址，否则返回 null 走云端。
     */
    private fun tryP2p(store: Store): String? {
        val cached = p2pEndpoint
        if (cached.isNotEmpty() &&
            System.currentTimeMillis() - p2pAt < 10 * 60_000L &&
            udpProbe(store, cached) != null) {
            return cached
        }
        val mine = stunEndpoint()
        if (mine.isEmpty()) return null
        val offerAt = System.currentTimeMillis()
        enqueue(store, "p2p-offer", mine, true)
        if (!sync(store).first) return null
        val deadline = System.currentTimeMillis() + 25_000L
        // 找到电脑地址就停轮询去探活；探不通返回 null 走云端，
        // 不再继续轮询等下一条（与旧行为一致）
        val found = pollUntil(store, deadline) {
            val arr = store.loadPcQueue()
            var ep: String? = null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("type") == "p2p" &&
                    o.optLong("at") >= offerAt &&
                    o.optString("text").contains(":")) {
                    ep = o.optString("text").trim(); break
                }
            }
            ep
        } ?: return null
        // 两边同时发包打洞，多试几次
        repeat(5) {
            udpProbe(store, found)?.let { ms ->
                p2pEndpoint = found
                p2pAt = System.currentTimeMillis()
                store.pcRoute = "p2p"
                store.pcRouteLatencyMs = ms
                return found
            }
            Thread.sleep(500)
        }
        return null
    }

    /** 新鲜随机数：时间戳+随机，电脑端验时效并防重放。 */
    private fun freshNonce(): String =
        System.currentTimeMillis().toString() + "-" +
            java.security.SecureRandom().nextInt(1_000_000_000)

    /** UDP 探活，通了返回延迟毫秒。 */
    private fun udpProbe(store: Store, endpoint: String): Long? {
        val host = endpoint.substringBefore(":")
        val port = endpoint.substringAfter(":").toIntOrNull() ?: return null
        val nonce = freshNonce()
        val secret = store.pcRelaySecret
        val msg = "AP2PING $nonce ${hmac(secret, nonce)}"
        return try {
            DatagramSocket().use { sock ->
                sock.soTimeout = 2000
                val t0 = System.currentTimeMillis()
                val data = msg.toByteArray()
                sock.send(DatagramPacket(data, data.size,
                    InetAddress.getByName(host), port))
                val buf = ByteArray(512)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                val text = String(buf, 0, resp.length)
                val parts = text.split(" ")
                if (parts.size == 3 && parts[0] == "AP2PONG" &&
                    parts[1] == nonce &&
                    parts[2] == hmac(secret, nonce + "pong")) {
                    System.currentTimeMillis() - t0
                } else null
            }
        } catch (_: Exception) { null }
    }

    private fun udpCommand(store: Store, endpoint: String, kind: String,
                           text: String,
                           confirmed: Boolean): Pair<Boolean, String>? {
        val host = endpoint.substringBefore(":")
        val port = endpoint.substringAfter(":").toIntOrNull() ?: return null
        val nonce = freshNonce()
        val secret = store.pcRelaySecret
        val payload = JSONObject().put("kind", kind).put("text", text)
            .put("confirmed", confirmed).put("nonce", nonce)
            // confirmed 也进签名：中间人改不了确认标记
            .put("auth", hmac(secret,
                nonce + kind + text + confirmed)).toString()
        if (payload.length > PcProtocol.UDP_PAYLOAD_MAX) return null
        // 命令一旦发出，超时/验签失败都不能返回 null 换云端重发：
        // 电脑可能已执行（打字/删文件/关机），重发就是执行两遍。
        // 只有发出前失败（地址不对/包太大）才返回 null 走云端。
        val unconfirmed = false to
            "命令已发给电脑但没收到可信回执，未确认是否执行；" +
                "为防重复执行，没有换路线重发"
        return try {
            DatagramSocket().use { sock ->
                // Stop closes the actual UDP socket; interrupting the waiting
                // worker alone does not reliably unblock DatagramSocket.receive.
                val unregisterStop = Stop.addListener {
                    if (!sock.isClosed) sock.close()
                }
                try {
                    if (Stop.shouldAbort())
                        return@use false to "已停止，电脑命令未发送"
                    sock.soTimeout = 30_000
                    val t0 = System.currentTimeMillis()
                    val data = payload.toByteArray()
                    sock.send(DatagramPacket(data, data.size,
                        InetAddress.getByName(host), port))
                    val buf = ByteArray(65535)
                    val resp = DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    val o = JSONObject(String(buf, 0, resp.length))
                    val result = o.optString("result")
                    // 回执必须带明确 ok：缺了就不是真电脑端回执
                    if (!o.has("ok")) return@use unconfirmed
                    val ok = o.optBoolean("ok", false)
                    val version = o.optString("version")
                    val caps = o.optJSONArray("capabilities")
                    val protocol = if (o.has("protocol"))
                        o.optInt("protocol", -1) else null
                    val capsText = caps?.let { a ->
                        (0 until a.length()).map { a.optString(it) }
                            .joinToString(",")
                    }.orEmpty()
                    val auth2Payload = nonce + "|" +
                        result.toByteArray(Charsets.UTF_8).size + ":" +
                        result + "|" + ok.toString() + "|" + version + "|" +
                        (protocol?.toString() ?: "") + "|" + capsText
                    val auth2 = o.optString("auth2")
                    val authValid = if (auth2.isNotBlank()) {
                        auth2 == hmac(secret, auth2Payload)
                    } else {
                        // 兼容尚未升级的电脑端：旧签名不认证能力字段，
                        // 因此不采信旧包附带的 capabilities/protocol。
                        o.optString("auth") == hmac(secret, nonce + result + ok)
                    }
                    if (!authValid) return@use unconfirmed
                    if (auth2.isNotBlank()) {
                        saveCapabilities(store, caps, version, protocol)
                    }
                    store.pcRoute = "p2p"
                    store.pcRouteLatencyMs = System.currentTimeMillis() - t0
                    ok to result
                } finally {
                    unregisterStop()
                }
            }
        } catch (_: Exception) {
            if (Stop.shouldAbort())
                false to "已停止等待电脑回执；命令可能已送达，执行结果未确认"
            else unconfirmed
        }
    }
}
