package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Aperio 本机节点服务：用户手动开才监听。
 * - Muse/电脑：长期连接码（X-AP2-Pair-Code）下任务、回结果、传文件。
 * - 设备互连：陌生人凭临时邀请码 POST /device/pair 换长期令牌
 *   （X-AP2-Device-Token），按设备权限（文件/控制/同步）放行，可撤销；
 *   邀请码 10 分钟、用一次作废，猜码限流。见 DeviceLink。
 */
object NodeServer {
    const val PORT = 8765
    @Volatile var running = false
        private set
    private var socket: ServerSocket? = null
    // 有界线程池：以前无界缓存池，局域网慢连接每 14 秒滴一字节
    // 就能长期占线程，开多条即线程爆炸。满了直接关连接
    @Volatile private var udpSocket: java.net.DatagramSocket? = null
    // 邀请码猜测限流：连续错 5 次锁 5 分钟
    @Volatile private var pairFails = 0
    @Volatile private var pairLockUntil = 0L
    private val pool = ThreadPoolExecutor(
        4, 4, 60, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        ThreadPoolExecutor.AbortPolicy())

    fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { ni ->
            ni.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress }
                .mapNotNull { it.hostAddress?.let { h -> h + ":" + PORT } }
        }.distinct()
    } catch (_: Exception) { emptyList() }

    /** 局域网地址（不含 100.64/10 段）。 */
    fun lanAddresses(): List<String> = addresses().filterNot {
        val ip = it.substringBefore(":").split(".")
            .mapNotNull { n -> n.toIntOrNull() }
        ip.size == 4 && ip[0] == 100 && ip[1] in 64..127
    }

    fun start(ctx: Context): String {
        if (running) return "节点服务已开启"
        val store = Store(ctx)
        if (store.pcPairCode.isEmpty()) {
            store.pcPairCode = (100000..999999).random().toString()
        }
        return try {
            val ss = ServerSocket(PORT)
            socket = ss; running = true
            Thread {
                while (running) {
                    try {
                        val client = ss.accept()
                        try {
                            pool.execute { handle(ctx, client) }
                        } catch (_: Exception) {
                            runCatching { client.close() }
                        }
                    } catch (_: Exception) {
                        if (running) Thread.sleep(200)
                    }
                }
            }.start()
            startDiscover(ctx)
            "节点服务已开启"
        } catch (_: Exception) {
            running = false
            "节点服务启动失败：端口被占用或权限不足"
        }
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        try { udpSocket?.close() } catch (_: Exception) { }
        udpSocket = null
    }

    /** 局域网发现应答：只报名字/地址，连接仍要邀请码。 */
    private fun startDiscover(ctx: Context) {
        Thread {
            var lock: android.net.wifi.WifiManager.MulticastLock? = null
            try {
                val wifi = ctx.applicationContext.getSystemService(
                    Context.WIFI_SERVICE)
                    as? android.net.wifi.WifiManager
                lock = wifi?.createMulticastLock("ap2-device-srv")?.apply {
                    setReferenceCounted(false); acquire()
                }
                val sock = java.net.DatagramSocket(DeviceLink.DISCOVER_PORT)
                udpSocket = sock
                val buf = ByteArray(512)
                while (running) {
                    val packet = java.net.DatagramPacket(buf, buf.size)
                    try { sock.receive(packet) } catch (_: Exception) {
                        break
                    }
                    val text = String(buf, 0, packet.length)
                    if (!text.startsWith("AP2DISCOVER")) continue
                    val store = Store(ctx)
                    if (text.removePrefix("AP2DISCOVER").trim() ==
                        store.deviceId) continue
                    val reply = JSONObject().put("app", "AP2")
                        .put("id", store.deviceId)
                        .put("name", DeviceLink.myName(store))
                        .put("port", PORT).toString().toByteArray()
                    runCatching {
                        sock.send(java.net.DatagramPacket(reply, reply.size,
                            packet.address, packet.port))
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { lock?.release() } catch (_: Exception) { }
            }
        }.start()
    }

    private fun replyBytes(out: java.io.OutputStream, code: Int,
                           bytes: ByteArray, name: String) {
        val head = "HTTP/1.1 $code OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename*=UTF-8''" +
            java.net.URLEncoder.encode(name, "UTF-8") + "\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray()); out.write(bytes); out.flush()
    }

    private fun reply(out: java.io.OutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray()); out.write(bytes); out.flush()
    }

    private fun handle(ctx: Context, client: Socket) {
        try {
            client.soTimeout = 15000
            val input = java.io.BufferedInputStream(client.getInputStream())
            val headerBytes = java.io.ByteArrayOutputStream()
            var matched = 0
            val headerDeadline = System.currentTimeMillis() + 15_000
            while (true) {
                // 总截止时间：单次 read 超时挡不住慢滴连接长期占线程
                if (System.currentTimeMillis() > headerDeadline) return
                val b = input.read()
                if (b < 0) break
                headerBytes.write(b)
                matched = when {
                    matched == 0 && b == 13 -> 1
                    matched == 1 && b == 10 -> 2
                    matched == 2 && b == 13 -> 3
                    matched == 3 && b == 10 -> 4
                    b == 13 -> 1
                    else -> 0
                }
                if (matched == 4 || headerBytes.size() > 65536) break
            }
            val headerLines = headerBytes.toString(Charsets.UTF_8.name())
                .split("\r\n")
            val first = headerLines.firstOrNull() ?: return
            val parts = first.split(" ")
            if (parts.size < 2) return
            val method = parts[0]; val rawPath = parts[1]
            val path = rawPath.substringBefore("?")
            val query = rawPath.substringAfter("?", "")
                .split("&").filter { it.contains("=") }.associate {
                    URLDecoder.decode(it.substringBefore("="), "UTF-8") to
                        URLDecoder.decode(it.substringAfter("="), "UTF-8")
                }
            var contentLength = 0
            var pairCode = ""
            var deviceToken = ""
            headerLines.drop(1).forEach { line ->
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
                if (lower.startsWith("x-ap2-pair-code:")) {
                    pairCode = line.substringAfter(":").trim()
                }
                if (lower.startsWith("x-ap2-device-token:")) {
                    deviceToken = line.substringAfter(":").trim()
                }
            }
            val store = Store(ctx)
            val out = client.getOutputStream()
            if (path == "/ping") {
                reply(out, 200, JSONObject().put("ok", true)
                    .put("app", "AP2").put("kind", "device")
                    .put("id", store.deviceId)
                    .put("name", DeviceLink.myName(store))
                    .put("capabilities",
                        JSONArray(DeviceLink.CAPS)).toString()); return
            }
            // 设备互连配对：邀请码换长期令牌（正文在下面统一读，
            // 这里先放行到正文读取，校验在 when 里做）
            val isPair = method == "POST" && path == "/device/pair"
            // 两种授权：电脑/Muse 长期连接码，或设备令牌（按权限放行）
            val legacyOk = store.pcPairCode.isNotEmpty() &&
                pairCode == store.pcPairCode
            val hostDevice = if (deviceToken.isEmpty()) null else
                store.loadHostDevices().firstOrNull {
                    it.tokenHash == DeviceLink.sha256(deviceToken)
                }
            if (!isPair && !legacyOk && hostDevice == null) {
                reply(out, 401, JSONObject().put("ok", false)
                    .put("error", if (deviceToken.isNotEmpty())
                        "设备授权已撤销或令牌不对，重新配对"
                        else "配对码不对").toString()); return
            }
            if (hostDevice != null) {
                // 记最近连接（界面显示），不频繁写盘：1 分钟内只记一次
                if (System.currentTimeMillis() - hostDevice.lastSeen >
                    60_000) {
                    store.saveHostDevices(store.loadHostDevices().map {
                        if (it.id == hostDevice.id) it.copy(
                            lastSeen = System.currentTimeMillis()) else it
                    })
                }
            }
            fun permDenied(perm: String): Boolean {
                // 长期连接码（自己电脑/Muse）全通；设备令牌按开关
                if (legacyOk) return false
                val d = hostDevice ?: return true
                val allowed = when (perm) {
                    "files" -> d.files
                    "control" -> d.control
                    else -> d.sync
                }
                if (!allowed) {
                    reply(out, 403, JSONObject().put("ok", false)
                        .put("error", "对方没给你「" + when (perm) {
                            "files" -> "传文件"
                            "control" -> "控制"
                            else -> "同步"
                        } + "」权限").toString())
                }
                return !allowed
            }
            // 传文件先验权限再读正文，没权限不白收 50MB
            if (method == "POST" && path == "/device/upload" &&
                permDenied("files")) return
            val isUpload = method == "POST" &&
                (path == "/upload" || path == "/device/upload")
            val bodyLimit = if (isUpload) 50 * 1024 * 1024 else 1024 * 1024
            if (contentLength > bodyLimit) {
                reply(out, 413, JSONObject().put("ok", false)
                    .put("error", "内容太大").toString()); return
            }
            // 上传边读边写文件，不整包进内存、更不转 UTF-8 字符串；
            // 其余接口限 1MB 才读成字符串
            var uploadFile: File? = null
            val bodyBytes = if (isUpload && contentLength > 0) {
                val name = DeviceLink.safeName(query["filename"] ?: "file")
                val dir = if (path == "/device/upload")
                    DeviceLink.receivedDir(ctx)
                else File(ctx.filesDir, "node-files").apply { mkdirs() }
                val f = DeviceLink.uniqueFile(dir, name)
                uploadFile = f
                f.outputStream().use { sink ->
                    val buf = ByteArray(64 * 1024)
                    var left = contentLength
                    val deadline = System.currentTimeMillis() + 120_000
                    while (left > 0) {
                        if (System.currentTimeMillis() > deadline) break
                        val n = input.read(buf, 0, minOf(buf.size, left))
                        if (n < 0) break
                        sink.write(buf, 0, n); left -= n
                    }
                }
                ByteArray(0)
            } else if (contentLength > 0) {
                val buf = ByteArray(contentLength)
                var read = 0
                val deadline = System.currentTimeMillis() + 30_000
                while (read < contentLength) {
                    if (System.currentTimeMillis() > deadline) break
                    val n = input.read(buf, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                buf.copyOf(read)
            } else ByteArray(0)
            val body = if (isUpload) "" else String(bodyBytes, Charsets.UTF_8)
            when {
                method == "GET" && path == "/status" -> reply(out, 200,
                    JSONObject().put("ok", true).put("app", "AP2")
                        .put("addresses", JSONArray(addresses()))
                        .put("tasks", store.loadNodeInbox().length())
                        .toString())
                method == "POST" && path == "/task" -> {
                    val o = runCatching { JSONObject(body) }.getOrNull()
                    val text = o?.optString("text")?.ifEmpty { null }
                        ?: o?.optString("cmd") ?: body.take(2000)
                    val type = o?.optString("type")?.ifEmpty { "task" } ?: "task"
                    val id = System.currentTimeMillis().toString() + "-" +
                        (1000 + java.security.SecureRandom().nextInt(9000))
                    MuseRelay.locked {
                        val arr = store.loadNodeInbox()
                        arr.put(JSONObject().put("id", id).put("type", type)
                            .put("text", text.take(4000))
                            .put("status", "待处理")
                            .put("at", System.currentTimeMillis()))
                        store.saveNodeInbox(arr)
                    }
                    reply(out, 200, JSONObject().put("ok", true)
                        .put("id", id).toString())
                }
                method == "GET" && path == "/tasks" -> reply(out, 200,
                    JSONObject().put("ok", true)
                        .put("tasks", store.loadNodeInbox()).toString())
                method == "POST" && path == "/result" -> {
                    val o = runCatching { JSONObject(body) }.getOrNull()
                    val id = o?.optString("id") ?: ""
                    val text = o?.optString("text") ?: ""
                    MuseRelay.locked {
                        val arr = store.loadNodeInbox()
                        var found = false
                        for (i in 0 until arr.length()) {
                            val t = arr.optJSONObject(i) ?: continue
                            if (t.optString("id") == id) {
                                t.put("result", text.take(8000))
                                t.put("status", "已回传"); found = true
                            }
                        }
                        if (!found) {
                            arr.put(JSONObject().put("id",
                                id.ifEmpty {
                                    System.currentTimeMillis().toString()
                                })
                                .put("type", "result").put("text", "")
                                .put("result", text.take(8000))
                                .put("status", "已回传")
                                .put("at", System.currentTimeMillis()))
                        }
                        store.saveNodeInbox(arr)
                    }
                    reply(out, 200, JSONObject().put("ok", true).toString())
                }
                method == "GET" && path == "/files" -> {
                    val dir = File(ctx.filesDir, "node-files").apply { mkdirs() }
                    val names = dir.listFiles()?.map {
                        it.name + " (" + it.length() + "B)"
                    } ?: emptyList()
                    reply(out, 200, JSONObject().put("ok", true)
                        .put("files", JSONArray(names)).toString())
                }
                method == "POST" &&
                    (path == "/upload" || path == "/device/upload") -> {
                    val f = uploadFile
                    if (path == "/device/upload" && permDenied("files")) {
                        f?.delete()
                    } else if (f == null || f.length() == 0L) {
                        f?.delete()
                        reply(out, 400, JSONObject().put("ok", false)
                            .put("error", "没收到文件内容").toString())
                    } else {
                        if (path == "/device/upload") {
                            DeviceLink.exportToDownloads(ctx, f)
                            val from = hostDevice?.name ?: "对方设备"
                            DeviceLink.notify(ctx,
                                "「" + from + "」传来文件",
                                f.name + "（下载/Aperio互连）")
                            MuseRelay.locked {
                                val arr = store.loadNodeInbox()
                                arr.put(JSONObject()
                                    .put("id", System.currentTimeMillis()
                                        .toString() + "-file")
                                    .put("type", "file")
                                    .put("text", "「" + from + "」传来：" +
                                        f.name)
                                    .put("status", "已收到")
                                    .put("at", System.currentTimeMillis()))
                                store.saveNodeInbox(arr)
                            }
                        }
                        reply(out, 200, JSONObject().put("ok", true)
                            .put("name", f.name).toString())
                    }
                }
                // ---- 设备互连 ----
                method == "POST" && path == "/device/pair" -> {
                    val now = System.currentTimeMillis()
                    val o = runCatching { JSONObject(body) }.getOrNull()
                    val code = o?.optString("code")?.trim() ?: ""
                    val peerId = o?.optString("id")?.trim() ?: ""
                    val peerName = o?.optString("name")?.trim()
                        ?.take(32)?.ifEmpty { "对方设备" } ?: "对方设备"
                    when {
                        now < pairLockUntil -> reply(out, 429,
                            JSONObject().put("ok", false).put("error",
                                "邀请码输错太多次，稍后再试（主机可刷新邀请码）")
                                .toString())
                        !DeviceLink.inviteValid(store) -> reply(out, 401,
                            JSONObject().put("ok", false).put("error",
                                "邀请码过期了，让对方刷新邀请码再连")
                                .toString())
                        code != store.deviceInviteCode -> {
                            pairFails++
                            if (pairFails >= 5) {
                                pairLockUntil = now + 5 * 60_000
                                pairFails = 0
                            }
                            reply(out, 401, JSONObject().put("ok", false)
                                .put("error", "邀请码不对").toString())
                        }
                        peerId.isEmpty() -> reply(out, 400,
                            JSONObject().put("ok", false)
                                .put("error", "对方设备信息不全").toString())
                        else -> {
                            // 邀请码用一次作废；同设备重连换新令牌、权限保留
                            store.deviceInviteCode = ""
                            store.deviceInviteExpiry = 0
                            pairFails = 0
                            val token = DeviceLink.newToken()
                            val existing = store.loadHostDevices()
                                .firstOrNull { it.id == peerId }
                            val device = com.xlm.aperiolite.data.HostDevice(
                                peerId, peerName,
                                DeviceLink.sha256(token),
                                existing?.files ?: true,
                                existing?.control ?: true,
                                existing?.sync ?: true,
                                existing?.pairedAt ?: now, now)
                            store.saveHostDevices(
                                store.loadHostDevices()
                                    .filter { it.id != peerId } + device)
                            DeviceLink.notify(ctx, "新设备已连接",
                                "「" + peerName +
                                    "」已连上，可在设备空间管权限/撤销")
                            reply(out, 200, JSONObject().put("ok", true)
                                .put("id", store.deviceId)
                                .put("name", DeviceLink.myName(store))
                                .put("token", token)
                                .put("capabilities",
                                    JSONArray(DeviceLink.CAPS))
                                .toString())
                        }
                    }
                }
                method == "GET" && path == "/device/status" -> reply(out, 200,
                    JSONObject().put("ok", true).put("app", "AP2")
                        .put("id", store.deviceId)
                        .put("name", DeviceLink.myName(store))
                        .put("battery", DeviceLink.batteryPercent(ctx))
                        .put("capabilities", JSONArray(DeviceLink.CAPS))
                        .toString())
                method == "POST" && path == "/device/command" -> {
                    if (!permDenied("control")) {
                        val o = runCatching { JSONObject(body) }.getOrNull()
                        val (ok, result) = DeviceLink.executeCommand(
                            ctx, store, hostDevice?.name ?: "对方设备",
                            o?.optString("kind") ?: "",
                            o?.optString("text") ?: "")
                        reply(out, if (ok) 200 else 400,
                            JSONObject().put("ok", ok)
                                .put(if (ok) "result" else "error", result)
                                .toString())
                    }
                }
                method == "GET" && path == "/device/files" -> {
                    if (!permDenied("files")) {
                        val dir = DeviceLink.receivedDir(ctx)
                        val arr = JSONArray()
                        (dir.listFiles()?.sortedByDescending {
                            it.lastModified()
                        } ?: emptyList()).take(100).forEach { f ->
                            arr.put(JSONObject().put("name", f.name)
                                .put("size", f.length())
                                .put("at", f.lastModified()))
                        }
                        reply(out, 200, JSONObject().put("ok", true)
                            .put("files", arr).toString())
                    }
                }
                method == "GET" && path == "/device/file" -> {
                    if (!permDenied("files")) {
                        val dir = DeviceLink.receivedDir(ctx)
                        val f = File(dir,
                            DeviceLink.safeName(query["name"] ?: ""))
                        if (!f.isFile ||
                            f.canonicalPath !=
                                File(dir.canonicalPath, f.name).canonicalPath ||
                            f.length() > DeviceLink.MAX_FILE_BYTES) {
                            reply(out, 404, JSONObject().put("ok", false)
                                .put("error", "没有这个文件").toString())
                        } else {
                            replyBytes(out, 200, f.readBytes(), f.name)
                        }
                    }
                }
                method == "GET" && path == "/device/sync" -> {
                    if (!permDenied("sync")) {
                        when (query["what"]) {
                            "clipboard" -> {
                                val cm = ctx.getSystemService(
                                    Context.CLIPBOARD_SERVICE)
                                    as android.content.ClipboardManager
                                val text = cm.primaryClip
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)?.coerceToText(ctx)
                                    ?.toString().orEmpty()
                                reply(out, 200, JSONObject().put("ok", true)
                                    .put("text", text.take(8000))
                                    .toString())
                            }
                            "favorites-shortcuts" -> reply(out, 200,
                                JSONObject().put("ok", true)
                                    .put("favorites",
                                        DeviceLink.favoritesShortcutsJson(
                                            store)
                                            .optJSONArray("favorites"))
                                    .put("shortcuts",
                                        DeviceLink.favoritesShortcutsJson(
                                            store)
                                            .optJSONArray("shortcuts"))
                                    .toString())
                            else -> reply(out, 400,
                                JSONObject().put("ok", false)
                                    .put("error", "不知道同步什么").toString())
                        }
                    }
                }
                method == "POST" && path == "/device/sync" -> {
                    if (!permDenied("sync")) {
                        val o = runCatching { JSONObject(body) }.getOrNull()
                        val from = hostDevice?.name ?: "对方设备"
                        when (o?.optString("what")) {
                            "clipboard" -> {
                                val text = o.optString("text").take(8000)
                                if (text.isBlank()) {
                                    reply(out, 400, JSONObject()
                                        .put("ok", false)
                                        .put("error", "剪贴板是空的")
                                        .toString())
                                } else {
                                    val cm = ctx.getSystemService(
                                        Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData
                                        .newPlainText("Aperio", text))
                                    DeviceLink.notify(ctx,
                                        "剪贴板已同步",
                                        "来自「" + from + "」，可直接粘贴")
                                    reply(out, 200, JSONObject()
                                        .put("ok", true).toString())
                                }
                            }
                            "text" -> {
                                val text = o.optString("text").take(2000)
                                if (text.isBlank()) {
                                    reply(out, 400, JSONObject()
                                        .put("ok", false)
                                        .put("error", "内容是空的")
                                        .toString())
                                } else {
                                    DeviceLink.notify(ctx,
                                        "来自「" + from + "」", text)
                                    MuseRelay.locked {
                                        val arr = store.loadNodeInbox()
                                        arr.put(JSONObject()
                                            .put("id", System
                                                .currentTimeMillis()
                                                .toString() + "-msg")
                                            .put("type", "device-msg")
                                            .put("text", "「" + from +
                                                "」：" + text)
                                            .put("status", "已收到")
                                            .put("at", System
                                                .currentTimeMillis()))
                                        store.saveNodeInbox(arr)
                                    }
                                    reply(out, 200, JSONObject()
                                        .put("ok", true).toString())
                                }
                            }
                            "favorites-shortcuts" -> {
                                val data = o.optJSONObject("data")
                                    ?: JSONObject()
                                val (fav, sc) = DeviceLink
                                    .mergeFavoritesShortcuts(store, data)
                                reply(out, 200, JSONObject().put("ok", true)
                                    .put("result", "对方新增收藏 " + fav +
                                        "、快捷 " + sc).toString())
                            }
                            else -> reply(out, 400,
                                JSONObject().put("ok", false)
                                    .put("error", "不知道同步什么").toString())
                        }
                    }
                }
                else -> reply(out, 404, JSONObject().put("ok", false)
                    .put("error", "没有这个接口").toString())
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) { }
        }
    }
}
