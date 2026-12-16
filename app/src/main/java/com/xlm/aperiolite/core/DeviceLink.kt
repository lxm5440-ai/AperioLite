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

/**
 * 设备互连：手机/平板之间局域网直连（同 WiFi），陌生人也能连——
 * 主机开互连后生成临时邀请码（6 位、10 分钟、用一次作废，可扫码），
 * 对方凭邀请码换长期令牌；主机按设备管权限（文件/控制/同步）可随时撤销。
 * 令牌主机端只存哈希。服务端在 NodeServer 的 device 接口，
 * 这里是客户端 + 本机执行（控制命令/收文件/同步合并）。
 * 不同网络（不在同一 WiFi）连不上，明说不假装。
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
        addr.matches(Regex("[A-Za-z0-9.\\-]+:[0-9]{1,5}")) &&
            addr.substringAfter(":").toIntOrNull() in 1..65535

    private fun req(peer: PeerDevice, path: String): Request.Builder {
        require(isValidPeerAddress(peer.address)) { "对方地址不对" }
        return Request.Builder().url("http://" + peer.address + path)
            .header("X-AP2-Device-Token", peer.token)
    }

    /** 解析服务端 JSON 回复：ok 才算成功，失败带服务端明说的原因。 */
    private fun parse(resp: okhttp3.Response): Pair<Boolean, JSONObject> {
        val text = SharedHttp.limitedTruncate(resp, 2 * 1024 * 1024)
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: JSONObject().put("error", "对方回复看不懂（" + resp.code + "）")
        return (resp.isSuccessful && o.optBoolean("ok", resp.isSuccessful)) to o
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
        val body = JSONObject().put("code", code.trim())
            .put("id", store.deviceId).put("name", myName(store)).toString()
        return try {
            client(10).newCall(Request.Builder()
                .url("http://$addr/device/pair")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()).execute().use { resp ->
                val (ok, o) = parse(resp)
                if (!ok) return false to o.optString("error")
                    .ifEmpty { "连接失败（" + resp.code + "）" }
                val peer = PeerDevice(
                    o.optString("id").ifEmpty { addr },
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
        } catch (_: Exception) {
            false to "连不上 $addr：两台要在同一 WiFi，对方要开设备互连"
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
                sock.soTimeout = 400
                val msg = ("AP2DISCOVER " + store.deviceId).toByteArray()
                listOf("255.255.255.255").forEach { host ->
                    runCatching {
                        sock.send(DatagramPacket(msg, msg.size,
                            InetAddress.getByName(host), DISCOVER_PORT))
                    }
                }
                // 本机网段广播再补一发（部分路由器不转发全网广播）
                NodeServer.lanAddresses().forEach { a ->
                    val ip = a.substringBefore(":").split(".")
                    if (ip.size == 4) runCatching {
                        val bcast = ip[0] + "." + ip[1] + "." + ip[2] + ".255"
                        sock.send(DatagramPacket(msg, msg.size,
                            InetAddress.getByName(bcast), DISCOVER_PORT))
                    }
                }
                val deadline = System.currentTimeMillis() + 2500
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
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
                    } catch (_: Exception) { /* 超时继续等到截止 */ }
                }
            }
        } catch (_: Exception) { }
        try { lock?.release() } catch (_: Exception) { }
        return found.entries.map { it.key to it.value }
    }

    fun ping(store: Store, peer: PeerDevice): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        return try {
        client(6).newCall(req(peer, "/device/status").build())
            .execute().use { resp ->
                val (ok, o) = parse(resp)
                if (!ok) false to o.optString("error")
                    .ifEmpty { "对方拒绝（" + resp.code + "），可能已被撤销" }
                else {
                    touchPeer(store, peer)
                    true to "「" + peer.name + "」在线" +
                        if (o.has("battery")) " · 电量 " +
                            o.optInt("battery") + "%" else ""
                }
            }
        } catch (_: Exception) {
            false to "「" + peer.name + "」连不上：同一 WiFi、对方开着互连再试"
        }
    }

    /** 控制对方：kind 见 executeCommand。后台线程调用。 */
    fun sendCommand(store: Store, peer: PeerDevice, kind: String,
                    text: String): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        return try {
        val body = JSONObject().put("kind", kind)
            .put("text", text.take(2000)).toString()
        client(20).newCall(req(peer, "/device/command")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()).execute().use { resp ->
            val (ok, o) = parse(resp)
            if (ok) touchPeer(store, peer)
            ok to o.optString(if (ok) "result" else "error")
                .ifEmpty { if (ok) "对方已执行" else "对方拒绝执行" }
        }
        } catch (_: Exception) {
            false to "发不到「" + peer.name + "」：同一 WiFi、对方开着互连再试"
        }
    }

    /** 传文件给对方（先落临时文件再流式发，不整包进内存，上限 50MB）。 */
    fun uploadFile(ctx: Context, store: Store, peer: PeerDevice,
                   uri: Uri): Pair<Boolean, String> {
        if (!isValidPeerAddress(peer.address))
            return false to "对方地址不对，未传：重新配对再试"
        if (peerExpired(peer)) return false to expiredText(peer)
        var name = "ap2-file"
        runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) name = c.getString(ni) ?: name
                }
            }
        }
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
            val url = "http://" + peer.address + "/device/upload?filename=" +
                java.net.URLEncoder.encode(name, "UTF-8")
            return client(120).newCall(Request.Builder().url(url)
                .header("X-AP2-Device-Token", peer.token)
                .post(tmp.asRequestBody(
                    "application/octet-stream".toMediaType()))
                .build()).execute().use { resp ->
                val (ok, o) = parse(resp)
                if (ok) touchPeer(store, peer)
                ok to if (ok) "已传到「" + peer.name + "」：" + name +
                    "（对方在下载/Aperio互连）"
                else o.optString("error").ifEmpty { "对方拒收，未传到" }
            }
        } catch (_: Exception) {
            return false to "传文件失败：连不上「" + peer.name + "」，文件未传到"
        } finally {
            tmp.delete()
        }
    }

    /** 对方已收文件列表（名字+大小）。 */
    fun listFiles(peer: PeerDevice): Pair<Boolean, List<Pair<String, Long>>> {
        if (peerExpired(peer)) return false to emptyList()
        return try {
            client(10).newCall(req(peer, "/device/files").build())
                .execute().use { resp ->
                    val (ok, o) = parse(resp)
                    if (!ok) return false to emptyList()
                    val arr = o.optJSONArray("files") ?: JSONArray()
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
        client(120).newCall(Request.Builder().url(url)
            .header("X-AP2-Device-Token", peer.token).build())
            .execute().use { resp ->
                if (!resp.isSuccessful)
                    return false to "下载失败（" + resp.code +
                        "），对方可能已删这个文件"
                val body = resp.body ?: return false to "对方没发文件内容"
                if (body.contentLength() > MAX_FILE_BYTES)
                    return false to "文件超过 50MB，未下载"
                val dir = receivedDir(ctx)
                val dest = uniqueFile(dir, safeName(name))
                var total = 0L
                body.byteStream().use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_FILE_BYTES) break
                            out.write(buf, 0, n)
                        }
                    }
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
                exportToDownloads(ctx, dest)
                true to "已下载「" + dest.name + "」到下载/Aperio互连"
            }
        } catch (_: Exception) {
            false to "下载失败：连不上「" + peer.name + "」"
        }
    }

    /** 发一段文字到对方（通知栏+对方任务队列留档）。 */
    fun sendText(peer: PeerDevice, text: String): Pair<Boolean, String> {
        if (peerExpired(peer)) return false to expiredText(peer)
        if (text.isBlank()) return false to "先写要发的内容"
        return try {
            val body = JSONObject().put("what", "text")
                .put("text", text.take(2000)).toString()
            client(10).newCall(req(peer, "/device/sync")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()).execute().use { resp ->
                    val (ok, o) = parse(resp)
                    ok to if (ok) "已发到「" + peer.name + "」"
                    else o.optString("error").ifEmpty { "对方拒绝接收" }
                }
        } catch (_: Exception) {
            false to "发不到「" + peer.name + "」：同一 WiFi、对方开着互连再试"
        }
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
                val body = JSONObject().put("what", "clipboard")
                    .put("text", text.take(8000)).toString()
                client(10).newCall(req(peer, "/device/sync")
                    .post(body.toRequestBody(
                        "application/json".toMediaType())).build())
                    .execute().use { resp ->
                        val (ok, o) = parse(resp)
                        ok to if (ok) "剪贴板已同步到「" + peer.name + "」"
                        else o.optString("error").ifEmpty { "对方拒绝同步" }
                    }
            } else {
                client(10).newCall(req(peer, "/device/sync?what=clipboard")
                    .build()).execute().use { resp ->
                    val (ok, o) = parse(resp)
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
                            true to "已取「" + peer.name + "」的剪贴板，可直接粘贴"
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
            val pulled = client(15)
                .newCall(req(peer, "/device/sync?what=favorites-shortcuts")
                    .build()).execute().use { resp ->
                    val (ok, o) = parse(resp)
                    if (!ok) return false to o.optString("error")
                        .ifEmpty { "对方拒绝同步" }
                    o
                }
            val (favAdded, scAdded) = mergeFavoritesShortcuts(store, pulled)
            val mine = favoritesShortcutsJson(store)
            val pushed = client(15).newCall(req(peer, "/device/sync")
                .post(JSONObject().put("what", "favorites-shortcuts")
                    .put("data", mine).toString()
                    .toRequestBody("application/json".toMediaType()))
                .build()).execute().use { resp -> parse(resp).first }
            true to "收藏+快捷已同步：我新增收藏 " + favAdded +
                "、快捷 " + scAdded +
                if (pushed) "，合并结果已推回对方" else "（推回对方失败，对方稍后再同步一次）"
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
        val mergedFav = (myFav + theirFav).distinct().takeLast(200)
        store.saveFavorites(mergedFav)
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
        val added = theirSc.filter {
            (it.kind + "|" + it.target + "|" + it.title) !in known
        }.distinctBy { it.id }
            .take((100 - mySc.size).coerceAtLeast(0))
        if (added.isNotEmpty()) store.saveShortcuts(mySc + added)
        return (mergedFav.size - myFav.size).coerceAtLeast(0) to added.size
    }

    // ---------- 本机执行（服务端调用） ----------
    @Volatile private var ringing: Ringtone? = null

    fun notify(ctx: Context, title: String, text: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(
                    "ap2_device", "设备互连",
                    NotificationManager.IMPORTANCE_HIGH))
            }
            val n = NotificationCompat.Builder(ctx, "ap2_device")
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title.take(60))
                .setContentText(text.take(200))
                .setStyle(NotificationCompat.BigTextStyle()
                    .bigText(text.take(1000)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true).build()
            nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
        } catch (_: Exception) { }
    }

    /**
     * 执行对方发来的控制命令。只做安全集：通知/剪贴板/手电/音量/媒体/
     * 响铃找机/打开应用/查状态；shell 不直执行，进任务队列等本机确认。
     */
    fun executeCommand(ctx: Context, store: Store, fromName: String,
                       kind: String, text: String): Pair<Boolean, String> {
        return try {
            when (kind) {
                "notify" -> {
                    if (text.isBlank()) false to "通知内容是空的"
                    else {
                        notify(ctx, "来自「" + fromName + "」", text)
                        true to "已在对方通知栏显示"
                    }
                }
                "clipboard" -> {
                    if (text.isBlank()) false to "内容是空的"
                    else {
                        val cm = ctx.getSystemService(
                            Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(
                            ClipData.newPlainText("Aperio", text.take(8000)))
                        true to "已复制到对方剪贴板"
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
                    cm.setTorchMode(id, kind == "flashlight-on")
                    true to if (kind == "flashlight-on") "对方手电筒已打开"
                        else "对方手电筒已关闭"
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
                    true to "对方媒体音量 " +
                        (am.getStreamVolume(stream) * 100 /
                            max.coerceAtLeast(1)) + "%"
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
                        true to "已发送媒体控制到对方"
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
                    ringing?.stop(); ringing = null
                    true to "对方已停响铃"
                }
                "open-app" -> {
                    val q = text.trim()
                    if (q.isEmpty()) false to "说清打开哪个应用"
                    else {
                        val pm = ctx.packageManager
                        val pkg = if (q.contains(".")) q else {
                            pm.getInstalledApplications(0).firstOrNull {
                                pm.getApplicationLabel(it).toString()
                                    .equals(q, true) ||
                                    pm.getApplicationLabel(it).toString()
                                        .contains(q)
                            }?.packageName
                        }
                        val intent = pkg?.let {
                            pm.getLaunchIntentForPackage(it)
                        }
                        if (intent == null)
                            false to "对方没装「" + q + "」或打不开"
                        else {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(intent)
                            true to "已在对方打开「" + q + "」"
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
                                .put("id", System.currentTimeMillis()
                                    .toString() + "-dev")
                                .put("type", "cmd")
                                .put("text", text.take(2000))
                                .put("status", "待处理")
                                .put("at", System.currentTimeMillis()))
                            store.saveNodeInbox(arr)
                        }
                        notify(ctx, "「" + fromName + "」发来命令待确认",
                            text.take(120))
                        true to "已送到对方待确认（对方点确认才执行）"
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
            .replace(Regex("[\\u0000-\\u001f]"), "_").trim()
        val clean = base.trim('.', ' ')
        return clean.ifEmpty { "ap2-file" }.take(120)
            .trim('.', ' ').ifEmpty { "ap2-file" }
    }

    fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists()) {
            f = File(dir, stem + " (" + i + ")" + ext); i++
        }
        return f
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
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: return false
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            true
        } catch (_: Exception) { false }
    }
}
