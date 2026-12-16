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

/** Aperio 本机节点服务：用户手动开才监听，配对码授权。给 Muse/电脑/旧手机下任务、回结果、传文件。 */
object NodeServer {
    const val PORT = 8765
    @Volatile var running = false
        private set
    private var socket: ServerSocket? = null
    // 有界线程池：以前无界缓存池，局域网慢连接每 14 秒滴一字节
    // 就能长期占线程，开多条即线程爆炸。满了直接关连接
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
            headerLines.drop(1).forEach { line ->
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
                if (lower.startsWith("x-ap2-pair-code:")) {
                    pairCode = line.substringAfter(":").trim()
                }
            }
            val store = Store(ctx)
            val out = client.getOutputStream()
            if (path == "/ping") {
                reply(out, 200, JSONObject().put("ok", true)
                    .put("app", "AP2").toString()); return
            }
            if (store.pcPairCode.isEmpty() || pairCode != store.pcPairCode) {
                reply(out, 401, JSONObject().put("ok", false)
                    .put("error", "配对码不对").toString()); return
            }
            val isUpload = method == "POST" && path == "/upload"
            val bodyLimit = if (isUpload) 50 * 1024 * 1024 else 1024 * 1024
            if (contentLength > bodyLimit) {
                reply(out, 413, JSONObject().put("ok", false)
                    .put("error", "内容太大").toString()); return
            }
            // 上传边读边写文件，不整包进内存、更不转 UTF-8 字符串；
            // 其余接口限 1MB 才读成字符串
            var uploadFile: File? = null
            val bodyBytes = if (isUpload && contentLength > 0) {
                val name = (query["filename"] ?: "file")
                    .replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
                val dir = File(ctx.filesDir, "node-files").apply { mkdirs() }
                val f = File(dir, name)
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
                method == "POST" && path == "/upload" -> {
                    val f = uploadFile
                    if (f == null || f.length() == 0L) {
                        reply(out, 400, JSONObject().put("ok", false)
                            .put("error", "没收到文件内容").toString())
                    } else reply(out, 200, JSONObject().put("ok", true)
                        .put("name", f.name).toString())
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
