package com.xlm.aperiolite.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.data.DEVICE_TOKEN_TTL_MS
import com.xlm.aperiolite.data.DeviceTokenHash
import com.xlm.aperiolite.data.HostDevice
import com.xlm.aperiolite.data.PeerDevice
import com.xlm.aperiolite.data.SidebarShortcut
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexDeviceLink1 by lazy { Regex("[A-Za-z0-9.\\-]+:[0-9]{1,5}") }
private val cachedRegexDeviceLink2 by lazy { Regex("[\\u0000-\\u001f]") }

/**
 * 设备互连：手机/平板之间局域网直连（同 WiFi），陌生人也能连——
 * 主机开互连后生成临时邀请码（6 位、10 分钟、用一次作废，可扫码），
 * 对方凭邀请码换长期令牌；主机按设备管权限（文件/控制/同步）可随时撤销。
 * 令牌主机端只存哈希。服务端在 NodeServer 的 device 接口，
 * 这里是客户端 + 本机执行（控制命令/收文件/同步合并）。
 * 不同网络（不在同一 WiFi）连不上，明说不假装。
 * 鉴权走 LanAuth HMAC 签名：令牌/邀请码原文不上网，响应验签
 * 才认成功；对方版本太旧不支持签名会明说拒绝，不自动降级
 * 发明文令牌（防中间人逼降级偷令牌）。服务端对旧客户端的
 * 明文降级策略见 NodeServer。
 */
object DeviceLink {
    const val DISCOVER_PORT = 8766
    const val INVITE_TTL_MS = 10 * 60_000L
    const val MAX_FILE_BYTES = 50L * 1024 * 1024
    val CAPS = listOf("files", "control", "sync", "notify", "ring")

    fun myName(store: Store): String =
        store.deviceName.ifBlank { Build.MODEL ?: "Aperio 设备" }

    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * 令牌哈希（主机端存）：新版带域分隔串，同一令牌在别的
     * 场景算出的裸 sha256 不能拿来冒充设备令牌哈希；
     * 旧版裸 sha256 只为兼容已配对设备，验证成功后自动升级。
     * 不认识的算法返回 null（拒绝，不猜）。
     */
    fun tokenHash(token: String, algo: String): String? = when (algo) {
        DeviceTokenHash.ALGO_DOMAIN_V2 ->
            sha256("AP2-device-token-v2\n" + token)
        DeviceTokenHash.ALGO_LEGACY -> sha256(token)
        else -> null
    }

    fun newTokenHash(token: String): String =
        tokenHash(token, DeviceTokenHash.ALGO_DOMAIN_V2)!!

    /**
     * 主机端验证设备令牌：常量时间逐个比（不提前退出，
     * 不泄露哪台对上了），90 天到期校验，旧哈希/没记到期
     * 的验证成功后顺手升级补记。返回 设备 to 错误种类
     * （"" 成功 / "expired" 到期 / "invalid" 不对或已撤销）。
     */
    fun verifyHostToken(
        store: Store, token: String
    ): Pair<com.xlm.aperiolite.data.HostDevice?, String> {
        if (token.isEmpty()) return null to "invalid"
        val now = System.currentTimeMillis()
        var matched: com.xlm.aperiolite.data.HostDevice? = null
        for (d in store.loadHostDevices()) {
            val candidate = tokenHash(token, d.tokenHashAlgo)
                ?: continue
            val eq = MessageDigest.isEqual(
                candidate.toByteArray(Charsets.UTF_8),
                d.tokenHash.lowercase().toByteArray(Charsets.UTF_8))
            if (eq) matched = d
        }
        val device = matched ?: return null to "invalid"
        val expiry = device.effectiveExpiresAt()
        if (expiry > 0 && now > expiry) return null to "expired"
        // 兼容升级：旧裸哈希换域分隔哈希；没记到期的补记
        // （有配对时刻的按配对+90 天，上面已校验没过期；
        // 都没有的从这次验证起算 90 天）
        val upgraded = device.copy(
            tokenHash = newTokenHash(token),
            tokenHashAlgo = DeviceTokenHash.ALGO_DOMAIN_V2,
            expiresAt = if (expiry > 0) expiry
                else now + DEVICE_TOKEN_TTL_MS)
        if (upgraded != device) {
            store.saveHostDevices(store.loadHostDevices().map {
                if (it.id == device.id) upgraded else it
            })
        }
        return upgraded to ""
    }

    /** 客户端：对方给的令牌到期了没（0=旧配对未知，靠主机拒绝）。 */
    fun peerExpired(peer: PeerDevice): Boolean =
        peer.expiresAt > 0 &&
            System.currentTimeMillis() > peer.expiresAt

    fun expiredText(peer: PeerDevice): String =
        "和「" + peer.name + "」的配对令牌已到期（90 天），" +
            "重新扫码/输邀请码配对一次再试，未发送"

    fun newToken(): String {
        val b = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return android.util.Base64.encodeToString(b,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or
                android.util.Base64.NO_PADDING)
    }

    /** 生成/刷新邀请码（旧码立刻作废）。 */
    fun refreshInvite(store: Store): String {
        val code = (100000 + SecureRandom().nextInt(900000)).toString()
        store.deviceInviteCode = code
        store.deviceInviteExpiry = System.currentTimeMillis() + INVITE_TTL_MS
        return code
    }

    fun inviteValid(store: Store): Boolean =
        store.deviceInviteCode.isNotEmpty() &&
            System.currentTimeMillis() < store.deviceInviteExpiry

    fun invitePayload(store: Store, address: String): String =
        JSONObject().put("app", "AP2").put("kind", "device")
            .put("address", address).put("code", store.deviceInviteCode)
            .put("name", myName(store)).put("id", store.deviceId)
            .toString()

    // ---------- 客户端 ----------
    // 局域网设备互连：读超时按调用方（传文件长/探活短），
    // 其余走统一表思路收拢在这里一处，不再各调用点散设
    private fun client(readSec: Long = 30) = SharedHttp.client(
        connectSec = 4, readSec = readSec, writeSec = 60,
        callSec = readSec + 30)

    /**
     * 地址只认 主机:端口：存档/恢复/扫码里塞 @、路径、空格
     * 会把令牌/连接码发到别的地址（http://真机@evil/ 形状），
     * 带凭据的请求发前一律先过这一关。
     */
    fun isValidPeerAddress(addr: String): Boolean =
        addr.matches(cachedRegexDeviceLink1) &&
            addr.substringAfter(":").toIntOrNull() in 1..65535

    /** 一次签名请求：builder 发请求，其余字段验响应签名。 */
    private class SignedReq(
        val builder: Request.Builder, val secret: String,
        val mode: String, val method: String, val rawPath: String,
        val nonce: String
    )

    /**
     * 构造签名请求。rawPath 取 OkHttp 规范化后的 encodedPath+
     * 查询，和服务端请求行逐字一致（文件名等编码不靠猜）；
     * 每次调用新 nonce，重试必须重新签名，旧签名重发会被
     * 对方防重放拒绝。
     */
    private fun signedReq(
        url: String, secret: String, mode: String, method: String,
        bodySha256Hex: String, altSecret: String? = null
    ): SignedReq {
        val httpUrl = Request.Builder().url(url).build().url
        val rawPath = httpUrl.encodedPath +
            (httpUrl.encodedQuery?.let { "?" + it } ?: "")
        val nonce = LanAuth.newNonce()
        val builder = Request.Builder().url(url)
        LanAuth.headers(secret, mode, method, rawPath, bodySha256Hex,
            nonce = nonce, altSecret = altSecret)
            .forEach { (k, v) -> builder.header(k, v) }
        return SignedReq(builder, secret, mode, method, rawPath, nonce)
    }

    /** 设备签名请求：材料=令牌域分隔哈希，alt=旧裸哈希兼容。 */
    private fun deviceReq(
        peer: PeerDevice, method: String, path: String, body: ByteArray
    ): SignedReq {
        require(isValidPeerAddress(peer.address)) { "对方地址不对" }
        return signedReq("http://" + peer.address + path,
            newTokenHash(peer.token), LanAuth.MODE_DEVICE, method,
            LanAuth.bodySha256Hex(body),
            altSecret = tokenHash(peer.token,
                DeviceTokenHash.ALGO_LEGACY))
    }

    /**
     * 解析服务端 JSON 回复：必须是 JSON 且 ok 严格等于布尔 true
     * 才算成功，成功还必须带对得上的响应签名（中间人伪造
     * 「已执行」/假令牌验不过）。失败回复不要求签名——伪造
     * 失败只会让这次不成功，不会冒充成功；401/403 且无签名
     * 时补一句对方可能版本太旧。以前 200 + 看不懂/没 ok
     * 字段/ok 是字符串都算成功。
     */
    private fun parse(
        resp: okhttp3.Response, req: SignedReq?
    ): Pair<Boolean, JSONObject> {
        val limit = 2 * 1024 * 1024
        val bytes = runCatching { resp.peekBody(limit + 1L).bytes() }
            .getOrNull() ?: return false to JSONObject().put("error",
                "对方回复读不了（" + resp.code + "），未确认成功")
        if (bytes.size > limit) return false to JSONObject().put(
            "error", "对方回复太大，未确认成功")
        val o = runCatching {
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrNull() ?: return false to JSONObject().put("error",
            "对方回复看不懂（" + resp.code + "），未确认成功")
        val successShape = resp.isSuccessful &&
            o.opt("ok") is Boolean && o.optBoolean("ok")
        if (!successShape) {
            val err = o.optString("error")
            if (err.isNotEmpty() && resp.code in listOf(401, 403) &&
                resp.header(LanAuth.H_RESPONSE_SIGNATURE) == null) {
                o.put("error", err +
                    "（对方版本太旧不支持签名鉴权时也会这样，" +
                    "更新对方 AP2 再试）")
            }
            return false to o
        }
        val sig = resp.header(LanAuth.H_RESPONSE_SIGNATURE)
        if (req == null || sig == null || !LanAuth.verifyResponse(
                req.secret, req.mode, req.method, req.rawPath,
                req.nonce, resp.code, LanAuth.bodySha256Hex(bytes),
                sig)) {
            return false to JSONObject().put("error",
                "对方回执签名不对或没签名，未确认成功" +
                    "（可能不是真对方，或对方版本太旧）")
        }
        return true to o
    }

    private fun touchPeer(store: Store, peer: PeerDevice) {
        store.savePeerDevices(store.loadPeerDevices().map {
            if (it.id == peer.id) it.copy(lastSeen = System.currentTimeMillis())
            else it
        })
    }

    /**
     * 凭邀请码连接对方：换长期令牌存本机。后台线程调用。
     * 地址可只填 IP（自动补 8765）。
     */
    fun pairWith(store: Store, addressRaw: String,
                 code: String): Pair<Boolean, String> {
        var addr = addressRaw.trim().removePrefix("http://")
            .removePrefix("https://").trimEnd('/')
        if (addr.isEmpty() || code.trim().isEmpty())
            return false to "填对方地址和邀请码（或扫对方二维码）"
        if (!addr.contains(":")) addr += ":" + NodeServer.PORT
        if (!isValidPeerAddress(addr))
            return false to "对方地址不对：填对方的 IP 或 IP:8765"
        // 邀请码只用来派生签名密钥，正文不带码原文；回包令牌
        // 必须响应验签通过才存（parse 已保证）
        val bodyBytes = JSONObject()
            .put("id", store.deviceId).put("name", myName(store))
            .toString().toByteArray(Charsets.UTF_8)
        val signed = signedReq("http://$addr/device/pair",
            code.trim(), LanAuth.MODE_INVITE, "POST",
            LanAuth.bodySha256Hex(bodyBytes))
        return try {
            client(10).newCall(signed.builder
                .post(bodyBytes.toRequestBody(
                    "application/json".toMediaType()))
                .build()).execute().use { resp ->
                val (ok, o) = parse(resp, signed)
                if (!ok) return false to o.optString("error")
                    .ifEmpty { "连接失败（" + resp.code + "）" }
                if (o.optString("id").isEmpty())
                    return false to "对方没报设备编号，连接未完成"
                if (o.optString("id") == store.deviceId)
                    return false to "对方报的编号和本机一样，连接未完成"
                val peer = PeerDevice(
                    o.optString("id"),
                    o.optString("name").ifEmpty { "对方设备" },
                    addr, o.optString("token"),
                    System.currentTimeMillis(),
                    o.optLong("expiresAt"))
                if (peer.token.isEmpty())
                    return false to "对方没发令牌，连接未完成"
                store.savePeerDevices(
                    store.loadPeerDevices().filter { it.id != peer.id } + peer)
                true to "已连接「" + peer.name + "」，可以传文件/控制/同步"
            }
        } catch (e: Exception) {
            // 配对是一次性邀请码 POST：超时后不能盲目重发，
            // 主机可能已领取邀请码并生成令牌，只是回执没到手机。
            false to "配对请求未完成：" +
                ErrorText.of(e, "网络连接失败") +
                "。确认两台在同一 Wi-Fi、对方已开启设备互连；" +
                "若主机邀请码已被消耗，请在主机刷新邀请码后重新配对"
        }
    }

    /** 发现附近开了互连的设备（UDP 广播，只发现不连接，连仍要邀请码）。 */
    fun discover(ctx: Context, store: Store): List<Pair<String, String>> {
        val found = LinkedHashMap<String, String>()
        var lock: WifiManager.MulticastLock? = null
        try {
            val wifi = ctx.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            lock = wifi?.createMulticastLock("ap2-device")?.apply {
                setReferenceCounted(false); acquire()
            }
            DatagramSocket().use { sock ->
                sock.broadcast = true
                val msg = ("AP2DISCOVER " + store.deviceId).toByteArray()
                // 收集全网广播和本机网段广播地址；发现窗口内每 700ms
                // 补发一次，避免首次广播恰逢 Wi-Fi 唤醒/路由器丢包。
                // 同一地址只发一次/轮，回应仍按 IP 去重。
                val targets = linkedSetOf("255.255.255.255")
                NodeServer.lanAddresses().forEach { a ->
                    val ip = a.substringBefore(":").split(".")
                    if (ip.size == 4) {
                        targets += ip[0] + "." + ip[1] + "." + ip[2] + ".255"
                    }
                }
                val deadline = System.currentTimeMillis() + 2800
                var nextBroadcastAt = 0L
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    val now = System.currentTimeMillis()
                    if (now >= nextBroadcastAt) {
                        targets.forEach { host ->
                            runCatching {
                                sock.send(DatagramPacket(msg, msg.size,
                                    InetAddress.getByName(host), DISCOVER_PORT))
                            }.onFailure {
                                AppLog.swallowed("DeviceLink.discover.send", it)
                            }
                        }
                        nextBroadcastAt = now + 700L
                    }
                    sock.soTimeout = minOf(400L,
                        (deadline - System.currentTimeMillis())
                            .coerceAtLeast(1L)).toInt()
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        sock.receive(p)
                        val o = JSONObject(String(buf, 0, p.length))
                        if (o.optString("app") != "AP2") continue
                        if (o.optString("id") == store.deviceId) continue
                        val host = p.address.hostAddress ?: continue
                        val addr = host + ":" + NodeServer.PORT
                        found[addr] = o.optString("name")
                            .ifEmpty { "Aperio 设备" }
                    } catch (_: java.net.SocketTimeoutException) {
                        // 正常轮询超时：继续接收，直到发现窗口结束。
                        val remainingMs = (deadline -
                            System.currentTimeMillis()).coerceAtLeast(0L)
                        if (remainingMs == 0L) break
                        continue
                    } catch (apErr: Exception) {
                        AppLog.swallowed("DeviceLink.discover.receive", apErr)
                    }
                }
            }
        } catch (e: Exception) { AppLog.swallowed("DeviceLink", e) }
        try { lock?.release() } catch (e: Exception) { AppLog.swallowed("DeviceLink", e) }
        return found.entries.map { it.key to it.value }
    }

    fun ping(store: Store, peer: PeerDevice): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        // 状态探测是幂等 GET：遇到瞬时 Wi-Fi 切换/丢包时短暂重试，
        // 每次重新签名生成 nonce，不能重放上一轮认证头。
        var lastError: Exception? = null
        repeat(2) { attempt ->
            try {
                val signed = deviceReq(peer, "GET", "/device/status",
                    ByteArray(0))
                return client(6).newCall(signed.builder.build())
                    .execute().use { resp ->
                        val (ok, o) = parse(resp, signed)
                        if (!ok) false to o.optString("error")
                            .ifEmpty { "对方拒绝（" + resp.code + "），可能已被撤销" }
                        else {
                            touchPeer(store, peer)
                            true to "「" + peer.name + "」在线" +
                                if (o.optInt("battery", -1) >= 0)
                                    " · 电量 " + o.optInt("battery") + "%" else ""
                        }
                    }
            } catch (e: Exception) {
                lastError = e
                AppLog.swallowed("DeviceLink.ping", e)
                if (attempt == 0) try {
                    Thread.sleep(180L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false to "连接检测已取消"
                }
            }
        }
        return false to "「" + peer.name + "」连不上：" +
            (lastError?.message ?: "网络暂时不可用") +
            "；已自动短暂重试，请确认同一 Wi-Fi 且对方互连已开启"
    }

    /**
     * 控制对方：kind 见 executeCommand。后台线程调用。
     * 带 requestId 幂等键：网络异常自动用同一请求号重试一次，
     * 服务端去重回放，不会把同一命令执行两遍。
     */
    fun sendCommand(store: Store, peer: PeerDevice, kind: String,
                    text: String,
                    requestId: String = java.util.UUID.randomUUID().toString()): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        if (kind == "shell" && text.length > 2000)
            return false to "命令超过 2000 字，未发送（截断后执行会变义）"
        val truncated = text.length > 2000
        val rid = requestId.trim().ifBlank { java.util.UUID.randomUUID().toString() }
        val body = JSONObject().put("kind", kind)
            .put("text", text.take(2000))
            .put("requestId", rid)
            .toString()
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        repeat(2) {
            try {
                // 重试同 requestId 但重新签名（新 nonce）：
                // 原签名重发会被对方防重放拒绝
                val signed = deviceReq(peer, "POST", "/device/command",
                    bodyBytes)
                return client(20).newCall(signed.builder
                    .post(bodyBytes.toRequestBody(
                        "application/json".toMediaType()))
                    .build()).execute().use { resp ->
                    val (ok, o) = parse(resp, signed)
                    if (ok) touchPeer(store, peer)
                    val msg = o.optString(if (ok) "result" else "error")
                        .ifEmpty { if (ok) "对方已执行" else "对方拒绝执行" }
                    if (truncated && ok) false to msg +
                        "（内容超过 2000 字，只发了前 2000 字，部分完成）"
                    else ok to msg
                }
            } catch (e: Exception) { AppLog.swallowed("DeviceLink", e) }
        }
        return false to "发不到「" + peer.name +
            "」：同一 WiFi、对方开着互连再试（已用同一请求号重试，" +
            "不会重复执行）"
    }

    /** 传文件给对方（先落临时文件再流式发，不整包进内存，上限 50MB）。 */
    fun uploadFile(ctx: Context, store: Store, peer: PeerDevice,
                   uri: Uri): Pair<Boolean, String> {
        if (!isValidPeerAddress(peer.address))
            return false to "对方地址不对，未传：重新配对再试"
        if (peerExpired(peer)) return false to expiredText(peer)
        // file:// 回传（截屏/最新照片）没有 OpenableColumns，原来会退化成
        // ap2-file，接收端因此丢失 .png/.jpg 扩展名，聊天把图片当普通文件/数字显示。
        var name = uri.path?.let { runCatching { File(it).name }.getOrNull() }
            ?.takeIf { it.isNotBlank() } ?: "ap2-file"
        runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) name = c.getString(ni)?.takeIf { it.isNotBlank() } ?: name
                }
            }
        }.onFailure { AppLog.swallowed("DeviceLink", it) }
        name = name.substringAfterLast('/').substringAfterLast('\\\\')
            .replace(Regex("[\\\\\\\\/:*?\\\"<>|]"), "_").take(100)
            .ifBlank { "ap2-file" }
        // 临时文件名带随机后缀：并发传两个文件不互相踩
        val tmp = File(ctx.cacheDir, "device-upload-" +
            System.nanoTime() + ".tmp")
        try {
            var total = 0L
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_FILE_BYTES)
                            return false to "文件超过 50MB，未传"
                        out.write(buf, 0, n)
                    }
                }
            } ?: return false to "这个文件读不了，未传"
            if (total == 0L) return false to "文件是空的，未传"
            // 签名覆盖文件正文哈希：先流式算临时文件哈希
            val digest = LanAuth.BodyDigest()
            tmp.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            val url = "http://" + peer.address + "/device/upload?filename=" +
                java.net.URLEncoder.encode(name, "UTF-8")
            val signed = signedReq(url, newTokenHash(peer.token),
                LanAuth.MODE_DEVICE, "POST", digest.hex(),
                altSecret = tokenHash(peer.token,
                    DeviceTokenHash.ALGO_LEGACY))
            return client(120).newCall(signed.builder
                .post(tmp.asRequestBody(
                    "application/octet-stream".toMediaType()))
                .build()).execute().use { resp ->
                val (ok, o) = parse(resp, signed)
                if (ok) touchPeer(store, peer)
                ok to if (ok) {
                    val receivedName = o.optString("name").ifEmpty { name }
                    val exported = o.optBoolean("exported", true)
                    "已传到「" + peer.name + "」：" + receivedName +
                        if (exported) "（对方下载/Aperio互连均可用）"
                        else "（对方已收到；" +
                            o.optString("warning").ifBlank {
                                "暂未导出到下载目录，可在设备会话查看"
                            } + "）"
                } else o.optString("error").ifEmpty { "对方拒收，未传到" }
            }
        } catch (apErr: Exception) { AppLog.swallowed("DeviceLink", apErr);
            return false to "传文件失败：连不上「" + peer.name + "」，文件未传到"
        } finally {
            tmp.delete()
        }
    }

    /** 对方已收文件列表（名字+大小）。 */
    fun listFiles(peer: PeerDevice): Pair<Boolean, List<Pair<String, Long>>> {
        if (peerExpired(peer)) return false to emptyList()
        return try {
            val signed = deviceReq(peer, "GET", "/device/files",
                ByteArray(0))
            client(10).newCall(signed.builder.build())
                .execute().use { resp ->
                    val (ok, o) = parse(resp, signed)
                    if (!ok) return false to emptyList()
                    val arr = o.optJSONArray("files")
                        ?: return false to emptyList()
                    true to (0 until arr.length()).mapNotNull { i ->
                        val f = arr.optJSONObject(i) ?: return@mapNotNull null
                        f.optString("name") to f.optLong("size")
                    }.filter { it.first.isNotEmpty() }
                }
        } catch (_: Exception) { false to emptyList() }
    }

    /** 从对方下载一个已收文件到本机下载/Aperio互连。 */
    fun downloadFile(ctx: Context, peer: PeerDevice,
                     name: String): Pair<Boolean, String> {
        if (!isValidPeerAddress(peer.address))
            return false to "对方地址不对，未下载：重新配对再试"
        if (peerExpired(peer)) return false to expiredText(peer)
        return try {
        val url = "http://" + peer.address + "/device/file?name=" +
            java.net.URLEncoder.encode(name, "UTF-8")
        val signed = signedReq(url, newTokenHash(peer.token),
            LanAuth.MODE_DEVICE, "GET",
            LanAuth.bodySha256Hex(ByteArray(0)),
            altSecret = tokenHash(peer.token,
                DeviceTokenHash.ALGO_LEGACY))
        client(120).newCall(signed.builder.build())
            .execute().use { resp ->
                if (!resp.isSuccessful)
                    return false to "下载失败（" + resp.code +
                        "），对方可能已删这个文件" +
                        if (resp.code in listOf(401, 403))
                            "（对方版本太旧不支持签名鉴权时也会这样，" +
                                "更新对方 AP2 再试）" else ""
                // 成功必须带响应签名+正文哈希，先验签名再收文件，
                // 下完再核实际哈希，中间人换文件过不了
                val claimedHash = resp.header(LanAuth.H_BODY_SHA256)
                val respSig = resp.header(
                    LanAuth.H_RESPONSE_SIGNATURE)
                if (claimedHash == null || respSig == null ||
                    !LanAuth.verifyResponse(signed.secret, signed.mode,
                        signed.method, signed.rawPath, signed.nonce,
                        resp.code, claimedHash, respSig))
                    return false to "对方文件回执签名不对或没签名，" +
                        "未下载（可能不是真对方，或对方版本太旧）"
                val body = resp.body ?: return false to "对方没发文件内容"
                if (body.contentLength() > MAX_FILE_BYTES)
                    return false to "文件超过 50MB，未下载"
                val dir = receivedDir(ctx)
                // 接收目录总配额（与 NodeServer 上传共用 500MB）
                val used = dir.listFiles()?.sumOf { it.length() } ?: 0L
                if (used + maxOf(body.contentLength(), 0L) >
                    500L * 1024 * 1024)
                    return false to "接收目录已满（配额 500MB），" +
                        "先清理旧文件，未下载"
                val dest = uniqueFile(dir, safeName(name))
                var total = 0L
                val digest = LanAuth.BodyDigest()
                body.byteStream().use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_FILE_BYTES) break
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
                if (total <= MAX_FILE_BYTES &&
                    !LanAuth.bodyHashMatches(claimedHash, digest.hex())) {
                    dest.delete()
                    return false to "下载文件哈希对不上，未保存" +
                        "（内容可能被换过），再试一次"
                }
                if (total > MAX_FILE_BYTES) {
                    dest.delete(); return false to "文件超过 50MB，未下载"
                }
                // 声明长度与实收对不上=半截文件，不假装下完
                if (body.contentLength() > 0 &&
                    total != body.contentLength()) {
                    dest.delete()
                    return false to "文件没下完整，未保存，再试一次"
                }
                if (total == 0L) {
                    dest.delete(); return false to "对方发来的是空文件，未保存"
                }
                if (!dest.isFile || dest.length() != total) {
                    dest.delete()
                    return false to "文件没写完整，未保存，再试一次"
                }
                if (!exportToDownloads(ctx, dest))
                    return false to "文件已下到应用内，但没导出到" +
                        "下载/Aperio互连（部分完成），检查存储权限"
                true to "已下载「" + dest.name + "」到下载/Aperio互连"
            }
        } catch (_: Exception) {
            false to "下载失败：连不上「" + peer.name + "」"
        }
    }

    /** 发一段文字到对方（通知栏+对方任务队列留档）。 */
    fun sendText(peer: PeerDevice, text: String,
                 requestId: String = java.util.UUID.randomUUID().toString()): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        if (text.isBlank()) return false to "先写要发的内容"
        val truncated = text.length > 2000
        val rid = requestId.trim().ifBlank { java.util.UUID.randomUUID().toString() }
        // requestId 幂等：网络异常或手动重试同号重发，服务端去重不重复入队
        val body = JSONObject().put("what", "text")
            .put("text", text.take(2000))
            .put("requestId", rid)
            .toString()
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        repeat(2) {
            try {
                val signed = deviceReq(peer, "POST", "/device/sync",
                    bodyBytes)
                return client(10).newCall(signed.builder
                    .post(bodyBytes.toRequestBody(
                        "application/json".toMediaType()))
                    .build()).execute().use { resp ->
                        val (ok, o) = parse(resp, signed)
                        when {
                            ok && truncated -> false to
                                "已发到「" + peer.name + "」，但内容超过 " +
                                    "2000 字，只发了前 2000 字（部分完成）"
                            ok -> true to "已发到「" + peer.name + "」"
                            else -> false to o.optString("error")
                                .ifEmpty { "对方拒绝接收" }
                        }
                    }
            } catch (e: Exception) { AppLog.swallowed("DeviceLink", e) }
        }
        return false to "发不到「" + peer.name +
            "」：同一 WiFi、对方开着互连再试（已用同一请求号重试，" +
            "不会重复发送）"
    }

    /** 同步：把我的剪贴板发给对方 / 取对方剪贴板到我的。 */
    fun syncClipboard(ctx: Context, peer: PeerDevice,
                      sendMine: Boolean): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        return try {
            if (sendMine) {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                    as ClipboardManager
                val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                if (text.isBlank()) return false to "我的剪贴板是空的，没发"
                val bodyBytes = JSONObject().put("what", "clipboard")
                    .put("text", text.take(8000)).toString()
                    .toByteArray(Charsets.UTF_8)
                val signed = deviceReq(peer, "POST", "/device/sync",
                    bodyBytes)
                client(10).newCall(signed.builder
                    .post(bodyBytes.toRequestBody(
                        "application/json".toMediaType())).build())
                    .execute().use { resp ->
                        val (ok, o) = parse(resp, signed)
                        when {
                            ok && text.length > 8000 -> false to
                                "剪贴板已同步到「" + peer.name +
                                    "」，但超过 8000 字，只同步了前 " +
                                    "8000 字（部分完成）"
                            ok -> true to
                                "剪贴板已同步到「" + peer.name + "」"
                            else -> false to o.optString("error")
                                .ifEmpty { "对方拒绝同步" }
                        }
                    }
            } else {
                val signed = deviceReq(peer, "GET",
                    "/device/sync?what=clipboard", ByteArray(0))
                client(10).newCall(signed.builder
                    .build()).execute().use { resp ->
                    val (ok, o) = parse(resp, signed)
                    val text = o.optString("text")
                    when {
                        !ok -> false to o.optString("error")
                            .ifEmpty { "对方拒绝同步" }
                        text.isBlank() -> false to
                            "对方剪贴板读不到（系统限制：对方打开 Aperio " +
                                "到前台再试，或让对方点「发我的剪贴板」）"
                        else -> {
                            val cm = ctx.getSystemService(
                                Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(
                                ClipData.newPlainText("Aperio", text))
                            val back = cm.primaryClip
                                ?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(ctx)
                                ?.toString()
                            when {
                                back != text -> false to
                                    "取到了对方剪贴板但没写进我的剪贴板" +
                                        "（回读对不上），未确认"
                                o.optBoolean("truncated", false) ->
                                    false to "已取「" + peer.name +
                                        "」的剪贴板，但对方内容超过 " +
                                        "8000 字，只取了前 8000 字" +
                                        "（部分完成）"
                                else -> true to "已取「" + peer.name +
                                    "」的剪贴板，可直接粘贴"
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            false to "同步失败：连不上「" + peer.name + "」"
        }
    }

    /** 同步收藏+快捷：先拉对方合并进我的，再把合并结果推回对方（并集，不覆盖）。 */
    fun syncFavoritesShortcuts(store: Store,
                               peer: PeerDevice): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        return try {
            val pullReq = deviceReq(peer, "GET",
                "/device/sync?what=favorites-shortcuts", ByteArray(0))
            val pulled = client(15)
                .newCall(pullReq.builder
                    .build()).execute().use { resp ->
                    val (ok, o) = parse(resp, pullReq)
                    if (!ok) return false to o.optString("error")
                        .ifEmpty { "对方拒绝同步" }
                    o
                }
            val (favAdded, scAdded) = mergeFavoritesShortcuts(store, pulled)
            val mine = favoritesShortcutsJson(store)
            val pushBytes = JSONObject()
                .put("what", "favorites-shortcuts")
                .put("data", mine).toString()
                .toByteArray(Charsets.UTF_8)
            val pushReq = deviceReq(peer, "POST", "/device/sync",
                pushBytes)
            val pushed = client(15).newCall(pushReq.builder
                .post(pushBytes
                    .toRequestBody("application/json".toMediaType()))
                .build()).execute().use { resp ->
                    parse(resp, pushReq).first }
            pushed to (if (pushed) "收藏+快捷已同步："
                else "部分同步：") +
                "我新增收藏 " + favAdded + "、快捷 " + scAdded +
                if (pushed) "，合并结果已推回对方"
                else "，但推回对方失败，未完全同步，对方稍后再同步一次"
        } catch (_: Exception) {
            false to "同步失败：连不上「" + peer.name + "」"
        }
    }

    fun favoritesShortcutsJson(store: Store): JSONObject {
        val sc = JSONArray()
        store.loadShortcuts().forEach { s ->
            sc.put(JSONObject().put("id", s.id).put("title", s.title)
                .put("kind", s.kind).put("target", s.target)
                .put("arg", s.arg))
        }
        return JSONObject()
            .put("favorites", JSONArray(store.loadFavorites()))
            .put("shortcuts", sc)
    }

    /** 并集合并，返回 新增收藏数 to 新增快捷数。 */
    fun mergeFavoritesShortcuts(store: Store,
                                data: JSONObject): Pair<Int, Int> {
        val myFav = store.loadFavorites()
        val theirFav = data.optJSONArray("favorites")?.let { a ->
            (0 until a.length()).mapNotNull { a.opt(it) as? String }
        } ?: emptyList()
        // 本机收藏一条不挤掉：以前合并后 takeLast(200)，
        // 对方塞满时本机靠前的收藏被悄悄挤没。先保本机，
        // 对方新增只填剩余名额。
        val mySet = myFav.toSet()
        val room = (200 - myFav.size).coerceAtLeast(0)
        val mergedFav = myFav + theirFav
            .filter { it !in mySet }.distinct().take(room)
        if (mergedFav.size != myFav.size) store.saveFavorites(mergedFav)
        val mySc = store.loadShortcuts()
        val known = mySc.map { it.kind + "|" + it.target + "|" + it.title }
            .toSet()
        val theirSc = data.optJSONArray("shortcuts")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val kind = o.optString("kind")
                val title = o.optString("title").trim()
                val target = o.optString("target").trim()
                if (kind !in setOf("app", "script", "command") ||
                    title.isEmpty() || target.isEmpty()) null
                else SidebarShortcut(
                    o.optString("id").ifEmpty {
                        "sync-" + sha256(kind + target + title).take(12)
                    }, title.take(24), kind, target.take(300),
                    o.optString("arg").take(500))
            }
        } ?: emptyList()
        // 快捷总数封顶：同步权限的设备也不能一次塞几千条进来
        val knownIds = mySc.map { it.id }.toSet()
        val added = theirSc.filter {
            (it.kind + "|" + it.target + "|" + it.title) !in known &&
                it.id !in knownIds
        }.distinctBy { it.id }
            .take((100 - mySc.size).coerceAtLeast(0))
        if (added.isNotEmpty()) store.saveShortcuts(mySc + added)
        return (mergedFav.size - myFav.size).coerceAtLeast(0) to added.size
    }

    // ---------- 本机执行（服务端调用） ----------
    @Volatile private var ringing: Ringtone? = null
    private val notifySeq =
        java.util.concurrent.atomic.AtomicInteger(
            (System.currentTimeMillis() % 100000).toInt() + 100000)

    /** 发通知，返回是否真发出去（没权限/开关关着返回 false）。 */
    fun notify(ctx: Context, title: String, text: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED)
                return false
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            if (!nm.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(
                    "ap2_device", "设备互连",
                    NotificationManager.IMPORTANCE_HIGH))
            }
            val n = NotificationCompat.Builder(ctx, "ap2_device")
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                // 通知只说人话：直达标注内部标记不进通知栏
                .setContentTitle(com.xlm.aperiolite.data
                    .FakeToolCallGuard.stripDirectLabels(title)
                    .trim().take(60))
                .setContentText(com.xlm.aperiolite.data
                    .FakeToolCallGuard.stripDirectLabels(text)
                    .trim().take(200))
                .setStyle(NotificationCompat.BigTextStyle()
                    .bigText(com.xlm.aperiolite.data
                        .FakeToolCallGuard.stripDirectLabels(text)
                        .trim().take(1000)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true).build()
            if (Build.VERSION.SDK_INT >= 26 &&
                nm.getNotificationChannel("ap2_device")?.importance ==
                    NotificationManager.IMPORTANCE_NONE) return false
            // 通知 id 全局递增不撞：以前按毫秒取模，
            // 同一时刻两条通知互相覆盖
            nm.notify(notifySeq.incrementAndGet(), n)
            true
        } catch (_: Exception) { false }
    }

    /**
     * 执行对方发来的控制命令。只做安全集：通知/剪贴板/手电/音量/媒体/
     * 响铃找机/打开应用/查状态；shell 不直执行，进任务队列等本机确认。
     */
    fun executeCommand(ctx: Context, store: Store, fromName: String,
                       kind: String, text: String,
                       peerId: String = "",
                       requestId: String = ""): Pair<Boolean, String> {
        return try {
            when (kind) {
                "capabilities" -> true to DeviceDialogController.capabilitiesSummary(ctx, peerId)
                "open-camera" -> DeviceDialogController.openCamera(ctx)
                "open-ap" -> DeviceDialogController.openAp(ctx)
                "latest-photo" -> {
                    val (ok, msg, file) = DeviceDialogController.captureLatestPhoto(ctx)
                    if (ok && file != null && requestId.isNotBlank()) {
                        DeviceDialogController.stashPendingReplyFile(requestId, file)
                    }
                    ok to msg
                }
                "screen-capture" -> {
                    if (!DeviceDialogController.isScreenControlAllowed(ctx, peerId)) {
                        false to "对方尚未开启「允许对方看屏/操控」开关（默认关闭）"
                    } else {
                        val (ok, msg, file) = DeviceDialogController.captureScreen(ctx)
                        if (ok && file != null && requestId.isNotBlank()) {
                            DeviceDialogController.stashPendingReplyFile(requestId, file)
                        }
                        ok to msg
                    }
                }
                "ui-click" -> {
                    if (!DeviceDialogController.isScreenControlAllowed(ctx, peerId))
                        false to "对方尚未开启「允许对方看屏/操控」开关（默认关闭）"
                    else DeviceDialogController.remoteClick(text)
                }
                "ui-swipe" -> {
                    if (!DeviceDialogController.isScreenControlAllowed(ctx, peerId))
                        false to "对方尚未开启「允许对方看屏/操控」开关（默认关闭）"
                    else DeviceDialogController.remoteSwipe(text)
                }
                "ui-key" -> {
                    if (!DeviceDialogController.isScreenControlAllowed(ctx, peerId))
                        false to "对方尚未开启「允许对方看屏/操控」开关（默认关闭）"
                    else DeviceDialogController.remoteKey(text)
                }
                "ui-input" -> {
                    if (!DeviceDialogController.isScreenControlAllowed(ctx, peerId))
                        false to "对方尚未开启「允许对方看屏/操控」开关（默认关闭）"
                    else DeviceDialogController.remoteInput(text)
                }
                "agent-task" -> {
                    val parsed = DeviceDialogController.parseNaturalCommand(text)
                    if (parsed == null) {
                        false to "暂未识别该设备指令：「${text.take(60)}」。可试：打开相机、打开微信、音量50%、查电量、最新照片、截屏、返回、回桌面"
                    } else {
                        executeCommand(ctx, store, fromName, parsed.first, parsed.second, peerId, requestId)
                    }
                }
                "ping" -> {
                    true to "在线：${myName(store)} (${System.currentTimeMillis()})"
                }
                "battery" -> {
                    val pct = batteryPercent(ctx)
                    if (pct in 0..100) true to "对方电量：${pct}%"
                    else false to "读取对方电量失败"
                }
                "device-info", "status" -> {
                    true to statusText(ctx, store)
                }
                "clipboard-get" -> {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    val clip = cm.primaryClip
                    val txt = if (clip != null && clip.itemCount > 0)
                        clip.getItemAt(0).coerceToText(ctx)?.toString().orEmpty()
                    else ""
                    if (txt.isBlank()) true to "对方剪贴板是空的"
                    else true to txt.take(2000)
                }
                "volume-get" -> {
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                        as android.media.AudioManager
                    val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                    val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val pct = Math.round(cur * 100.0 / max).toInt().coerceIn(0, 100)
                    true to "对方当前媒体音量：${pct}%"
                }
                "brightness-set" -> {
                    val pct = text.trim().toIntOrNull()
                    if (pct == null || pct !in 0..100) {
                        false to "亮度百分比需要 0~100 的整数"
                    } else if (!android.provider.Settings.System.canWrite(ctx)) {
                        false to "对方未授予修改系统设置权限，无法调节亮度"
                    } else {
                        val val255 = Math.round(pct * 255.0 / 100.0).toInt().coerceIn(0, 255)
                        android.provider.Settings.System.putInt(
                            ctx.contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS,
                            val255
                        )
                        true to "对方屏幕亮度已设为 ${pct}%"
                    }
                }
                "volume-set" -> {
                    val pct = text.trim().toIntOrNull()
                    if (pct == null || pct !in 0..100) {
                        false to "音量百分比需要 0~100 的整数"
                    } else {
                        val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                            as android.media.AudioManager
                        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                        val target = Math.round(max * pct / 100.0).toInt().coerceIn(0, max)
                        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
                        true to "对方媒体音量已设为 ${pct}%"
                    }
                }
                "vibrate" -> {
                    val ms = text.trim().toLongOrNull()?.coerceIn(80L, 2000L) ?: 350L
                    val vib = ctx.getSystemService(Context.VIBRATOR_SERVICE)
                        as? android.os.Vibrator
                    if (vib == null || !vib.hasVibrator()) {
                        false to "对方设备不支持震动"
                    } else {
                        vib.vibrate(android.os.VibrationEffect.createOneShot(
                            ms, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
                        true to "已让对方震动 ${ms} 毫秒"
                    }
                }
                "screen-wake" -> {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE)
                        as android.os.PowerManager
                    @Suppress("DEPRECATION")
                    val wl = pm.newWakeLock(
                        android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                            android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "aperiolite:remote_wake"
                    )
                    wl.acquire(3000L)
                    true to "已唤醒对方屏幕"
                }
                "open-url" -> {
                    val u = text.trim()
                    if (!u.startsWith("http://", ignoreCase = true) &&
                        !u.startsWith("https://", ignoreCase = true)) {
                        false to "只支持打开 http:// 或 https:// 网址"
                    } else {
                        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ctx.startActivity(intent)
                        true to "已在对方打开网址"
                    }
                }
                "list-apps" -> {
                    val pm = ctx.packageManager
                    val launchIntent = android.content.Intent(
                        android.content.Intent.ACTION_MAIN, null
                    ).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                    val labels = pm.queryIntentActivities(launchIntent, 0)
                        .mapNotNull { ri ->
                            ri.loadLabel(pm)?.toString()?.trim()?.takeIf { it.isNotBlank() }
                        }
                        .distinct()
                        .sorted()
                        .take(40)
                    if (labels.isEmpty()) false to "未读到对方可启动应用列表"
                    else true to "对方常用应用（共 ${labels.size} 个）：" + labels.joinToString("、")
                }
                "notify" -> {
                    if (text.isBlank()) false to "通知内容是空的"
                    else if (notify(ctx, "来自「" + fromName + "」", text))
                        true to "已在对方通知栏显示" +
                            if (text.length > 1000)
                                "（内容太长，通知里只显示前 1000 字）"
                            else ""
                    else false to "对方通知没发出去" +
                        "（通知权限/开关未开），未显示"
                }
                "clipboard" -> {
                    if (text.isBlank()) false to "内容是空的"
                    else {
                        val cm = ctx.getSystemService(
                            Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val wanted = text.take(8000)
                        cm.setPrimaryClip(
                            ClipData.newPlainText("Aperio", wanted))
                        // 回读校验：后台读剪贴板被系统限制时
                        // 读不到就明说未确认，不假报已复制
                        val back = runCatching {
                            cm.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(ctx)
                                ?.toString()
                        }.getOrNull()
                        when {
                            back != wanted -> false to
                                "已写入对方剪贴板但回读不到" +
                                    "（系统限制），未确认复制成功"
                            text.length > 8000 -> false to
                                "已复制到对方剪贴板，但超过 8000 字，" +
                                    "只复制了前 8000 字（部分完成）"
                            else -> true to "已复制到对方剪贴板"
                        }
                    }
                }
                "flashlight-on", "flashlight-off" -> {
                    val cm = ctx.getSystemService(Context.CAMERA_SERVICE)
                        as android.hardware.camera2.CameraManager
                    val id = cm.cameraIdList.firstOrNull { cid ->
                        cm.getCameraCharacteristics(cid).get(
                            android.hardware.camera2.CameraCharacteristics
                                .FLASH_INFO_AVAILABLE) == true
                    } ?: return false to "对方手机没闪光灯"
                    // 等系统回调确认手电真变了状态才报成功
                    val wantOn = kind == "flashlight-on"
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val callback = object :
                        android.hardware.camera2.CameraManager
                            .TorchCallback() {
                        override fun onTorchModeChanged(
                            cameraId: String, enabled: Boolean
                        ) {
                            if (cameraId == id && enabled == wantOn)
                                latch.countDown()
                        }
                    }
                    // 回调单独跑在线程上，避免在主线程等待 latch 时
                    // 回调也排到主线程形成 1.5 秒死等。
                    val callbackThread = AppExecutors.newHandlerThread(
                        "aperio-link-torch").apply { start() }
                    try {
                        cm.registerTorchCallback(callback,
                            android.os.Handler(callbackThread.looper))
                        cm.setTorchMode(id, wantOn)
                        if (latch.await(1500,
                                java.util.concurrent.TimeUnit.MILLISECONDS))
                            true to if (wantOn) "对方手电筒已打开"
                                else "对方手电筒已关闭"
                        else false to "已发手电筒开关指令，" +
                            "但没收到状态确认，未确认" +
                            if (wantOn) "已打开" else "已关闭"
                    } finally {
                        runCatching { cm.unregisterTorchCallback(callback) }
                            .onFailure { AppLog.swallowed("DeviceLink", it) }
                        callbackThread.quitSafely()
                    }
                }
                "volume-up", "volume-down", "volume-mute",
                "volume-unmute" -> {
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                        as AudioManager
                    val stream = AudioManager.STREAM_MUSIC
                    val max = am.getStreamMaxVolume(stream)
                    val now = am.getStreamVolume(stream)
                    val target = when (kind) {
                        "volume-up" -> (now + max / 10 + 1).coerceAtMost(max)
                        "volume-down" -> (now - max / 10 - 1).coerceAtLeast(0)
                        "volume-mute" -> 0
                        else -> max / 2
                    }
                    am.setStreamVolume(stream, target, 0)
                    val actual = am.getStreamVolume(stream)
                    (actual == target) to "对方媒体音量 " +
                        (actual * 100 / max.coerceAtLeast(1)) + "%" +
                        if (actual != target)
                            "（没调到目标值，可能被勿扰/策略限制）"
                        else ""
                }
                "media-play-pause", "media-next", "media-prev",
                "media-stop" -> {
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                        as AudioManager
                    val code = when (kind) {
                        "media-next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                        "media-prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        "media-stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                        else -> if (am.isMusicActive)
                            KeyEvent.KEYCODE_MEDIA_PAUSE
                        else KeyEvent.KEYCODE_MEDIA_PLAY
                    }
                    if (!am.isMusicActive &&
                        code != KeyEvent.KEYCODE_MEDIA_PLAY)
                        false to "对方现在没在放音乐，未执行"
                    else {
                        am.dispatchMediaKeyEvent(
                            KeyEvent(KeyEvent.ACTION_DOWN, code))
                        am.dispatchMediaKeyEvent(
                            KeyEvent(KeyEvent.ACTION_UP, code))
                        // 播放/暂停能用 isMusicActive 回查；
                        // 上一首/下一首/停止查不了，明说未确认
                        when (code) {
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                                Thread.sleep(400)
                                if (!am.isMusicActive)
                                    true to "对方已暂停播放"
                                else false to "已发暂停键，" +
                                    "但对方还在播放，未确认暂停"
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                                Thread.sleep(400)
                                if (am.isMusicActive)
                                    true to "对方已开始播放"
                                else false to "已发播放键，" +
                                    "但对方没开始播放，未确认"
                            }
                            else -> false to "已发送媒体控制到对方，" +
                                "但切歌/停止效果未确认"
                        }
                    }
                }
                "ring" -> {
                    val uri = RingtoneManager.getDefaultUri(
                        RingtoneManager.TYPE_RINGTONE)
                        ?: RingtoneManager.getDefaultUri(
                            RingtoneManager.TYPE_NOTIFICATION)
                    ringing?.stop()
                    ringing = RingtoneManager.getRingtone(ctx, uri)?.apply {
                        if (Build.VERSION.SDK_INT >= 28) {
                            audioAttributes =
                                android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes
                                        .USAGE_ALARM)
                                    .setContentType(android.media
                                        .AudioAttributes
                                        .CONTENT_TYPE_SONIFICATION)
                                    .build()
                        }
                        play()
                    }
                    notify(ctx, "「" + fromName + "」在找这台设备",
                        "响铃中，在 Aperio 设备空间可停")
                    if (ringing?.isPlaying == true) true to "对方正在响铃"
                    else false to "对方响铃失败（可能静音/勿扰）"
                }
                "ring-stop" -> {
                    val was = ringing
                    ringing?.stop(); ringing = null
                    if (was == null) false to "对方本来没在响铃"
                    else if (was.isPlaying)
                        false to "已发停响铃，但对方还在响，未确认停下"
                    else true to "对方已停响铃"
                }
                "open-app" -> {
                    val q = text.trim()
                    if (q.isEmpty()) false to "说清打开哪个应用"
                    else {
                        val pm = ctx.packageManager
                        val apps = pm.getInstalledApplications(0)
                        fun labelOf(pkg: String): String =
                            apps.firstOrNull { it.packageName == pkg }
                                ?.let { pm.getApplicationLabel(it)
                                    .toString() } ?: pkg
                        // 精确名优先；包含匹配多个时明说候选，
                        // 不拿第一个冒充用户要的那个
                        val exact = apps.filter {
                            pm.getApplicationLabel(it).toString()
                                .equals(q, true) }
                        val contains = apps.filter {
                            pm.getApplicationLabel(it).toString()
                                .contains(q, true) }
                        val pkg = when {
                            q.contains(".") &&
                                apps.any { it.packageName == q } -> q
                            exact.size == 1 -> exact[0].packageName
                            exact.size > 1 -> null
                            contains.size == 1 ->
                                contains[0].packageName
                            else -> null
                        }
                        val intent = pkg?.let {
                            pm.getLaunchIntentForPackage(it)
                        }
                        when {
                            pkg == null && (exact.size > 1 ||
                                contains.size > 1) -> false to
                                "对方有多个名字带「" + q + "」的应用：" +
                                    (exact.ifEmpty { contains })
                                        .take(5).joinToString("、") {
                                            pm.getApplicationLabel(it)
                                                .toString() } +
                                    "，说清全名，未打开"
                            intent == null || pkg == null ->
                                false to "对方没装「" + q + "」或打不开"
                            else -> {
                                intent.addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK)
                                ctx.startActivity(intent)
                                // 后台启动可能被系统拦截，查不到
                                // 是否真显示：未确认就不报成功
                                false to "已发出打开「" + labelOf(pkg) +
                                    "」的指令，但未确认已显示" +
                                    "（对方在后台时系统可能拦截）"
                            }
                        }
                    }
                }
                "status" -> true to statusText(ctx, store)
                "shell" -> {
                    // 远程 shell 永不直执行：进任务队列，本机点确认才跑
                    if (text.isBlank()) false to "命令是空的"
                    else {
                        MuseRelay.locked {
                            val arr = store.loadNodeInbox()
                            arr.put(JSONObject()
                                .put("id", java.util.UUID.randomUUID()
                                    .toString())
                                .put("type", "cmd")
                                .put("text", text.take(2000))
                                .put("status", "待处理")
                                .put("at", System.currentTimeMillis()))
                            store.saveNodeInbox(arr)
                        }
                        notify(ctx, "「" + fromName + "」发来命令待确认",
                            text.take(120))
                        // 回查入队真的落盘了才报送达
                        val queued = store.loadNodeInbox().let { arr ->
                            (0 until arr.length()).any {
                                arr.optJSONObject(it)
                                    ?.optString("text") ==
                                    text.take(2000) &&
                                    arr.optJSONObject(it)
                                        ?.optString("status") == "待处理"
                            }
                        }
                        if (queued)
                            true to "已送到对方待确认（对方点确认才执行）"
                        else false to "命令没能送进对方待确认队列，未送达"
                    }
                }
                else -> false to "不支持的控制命令：" + kind
            }
        } catch (e: Exception) {
            false to "对方执行失败：" + ErrorText.of(e, "未知原因")
        }
    }

    fun batteryPercent(ctx: Context): Int = try {
        val intent = ctx.registerReceiver(null,
            android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(
            android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(
            android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) level * 100 / scale else -1
    } catch (_: Exception) { -1 }

    fun statusText(ctx: Context, store: Store): String {
        val b = batteryPercent(ctx)
        return myName(store) + " · " + (Build.MODEL ?: "") +
            if (b >= 0) " · 电量 " + b + "%" else ""
    }

    // ---------- 收文件 ----------
    fun receivedDir(ctx: Context): File =
        File(ctx.filesDir, "device-files").apply { mkdirs() }

    fun safeName(raw: String): String {
        val base = raw.substringAfterLast("/").substringAfterLast("\\")
            .replace(cachedRegexDeviceLink2, "_").trim()
        val clean = base.trim('.', ' ')
        return clean.ifEmpty { "ap2-file" }.take(120)
            .trim('.', ' ').ifEmpty { "ap2-file" }
    }

    /**
     * 原子占名：createNewFile 抢到才算自己的，并发同名
     * 不会选到同一文件互相覆盖。返回的文件已存在（空文件），
     * 调用方直接写/改名覆盖它即可。
     */
    fun uniqueFile(dir: File, name: String): File {
        dir.mkdirs()
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 0
        while (true) {
            val f = if (i == 0) File(dir, name)
                else File(dir, stem + " (" + i + ")" + ext)
            if (runCatching { f.createNewFile() }.getOrDefault(false))
                return f
            i++
            if (i > 10000) return f
        }
    }

    /** 收到的文件再导出一份到系统下载/Aperio互连，用户在文件管理器能直接看到。 */
    fun exportToDownloads(ctx: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Aperio互连")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false
            try {
                val copied = ctx.contentResolver.openOutputStream(uri)
                    ?.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    } ?: return false
                if (copied != file.length()) {
                    ctx.contentResolver.delete(uri, null, null)
                    return false
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                if (ctx.contentResolver.update(
                        uri, values, null, null) != 1) {
                    ctx.contentResolver.delete(uri, null, null)
                    return false
                }
                var verified = false
                ctx.contentResolver.query(uri, arrayOf(
                    MediaStore.Downloads.SIZE), null, null, null)
                    ?.use { c ->
                        if (c.moveToFirst())
                            verified = c.getLong(0) == file.length()
                    }
                if (!verified)
                    ctx.contentResolver.delete(uri, null, null)
                verified
            } catch (_: Exception) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }.onFailure { AppLog.swallowed("DeviceLink", it) }
                false
            }
        } catch (_: Exception) { false }
    }
}
