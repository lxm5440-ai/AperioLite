package com.xlm.aperiolite.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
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

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexNodeServer1 by lazy { Regex("[A-Za-z0-9._-]+") }
private val cachedRegexNodeServer2 by lazy { Regex("[A-Z]{1,16}") }
private val cachedRegexNodeServer3 by lazy { Regex("[a-z0-9!#$%&'*+.^_`|~-]+") }
private val cachedRegexNodeServer4 by lazy { Regex("[0-9]{1,10}") }

/**
 * 单来源并发连接准入：计数与加入必须同一把锁内完成。
 * 以前计数在锁内、加入在锁外，两个 accept 线程同时
 * 数到上限以下就双双放行，单 IP 上限形同虚设；
 * 释放/清空也走同一把锁，不与计数交错。
 */
internal class NodeClientAdmission<T>(
    private val limit: Int,
    private val keyOf: (T) -> Any?
) {
    private val lock = Any()
    private val active = mutableSetOf<T>()

    /** 同来源未达上限才登记并放行；达上限不登记返回 false。 */
    fun tryClaim(client: T): Boolean = synchronized(lock) {
        val key = keyOf(client)
        if (active.count { keyOf(it) == key } >= limit) false
        else {
            active += client
            true
        }
    }

    fun release(client: T) {
        synchronized(lock) { active -= client }
    }

    /** 取走并清空全部登记（停服/失效时逐个关连接用）。 */
    fun drain(): List<T> = synchronized(lock) {
        active.toList().also { active.clear() }
    }

    fun activeCount(): Int = synchronized(lock) { active.size }
}

/**
 * Aperio 本机节点服务：用户手动开才监听。
 * - 电脑节点：长期连接码（X-AP2-Pair-Code）下任务、回结果、传文件。
 * - 设备互连：陌生人凭临时邀请码 POST /device/pair 换长期令牌
 *   （X-AP2-Device-Token），按设备权限（文件/控制/同步）放行，可撤销；
 *   邀请码 10 分钟、用一次作废，猜码限流。见 DeviceLink。
 * 安全边界：只绑定局域网私有 IPv4（WiFi/热点/有线），不监听蜂窝、
 * VPN、公网 IPv6；传输是局域网明文 HTTP，只应在可信 WiFi 开启，
 * 用完关闭。连接码/令牌靠限流+可撤销，不当公网服务用。
 * 鉴权（LanAuth）：新客户端只发 HMAC 签名（配对秘密派生密钥、
 * ±5 分钟时间窗、nonce 防重放），连接码/令牌/邀请码原文不上网，
 * 响应也签名防伪造回执。旧客户端明文码/令牌默认拒绝，用户在
 * 设备空间开「明文兼容」才接受且明确降级：回包头
 * X-AP2-Auth: legacy-plaintext 明标+记日志，不假装安全；
 * 签名与明文混带、签名残缺一律拒绝，不自动降级。明文 HTTP
 * 正文同网仍可见，签名保真实性+防重放，不保保密性。
 */
object NodeServer {
    const val PORT = 8765
    @Volatile var running = false
        private set
    private var sockets: List<ServerSocket> = emptyList()
    @Volatile private var boundAddresses: List<String> = emptyList()
    @Volatile private var generation = 0
    // 有界线程池：以前无界缓存池，局域网慢连接每 14 秒滴一字节
    // 就能长期占线程，开多条即线程爆炸。满了直接关连接。
    // 每次开启新建、关闭时 shutdown，不残留核心线程。
    @Volatile private var pool: ThreadPoolExecutor? = null
    // 单 IP 并发上限 6：计数+加入同锁（见 NodeClientAdmission）
    private val activeClients =
        NodeClientAdmission<Socket>(6) { it.inetAddress }
    @Volatile private var udpSocket: java.net.DatagramSocket? = null
    // 常驻通知 + 健康监测：节点活着显示已开启/端口/局域网地址，
    // 意外失效（socket 关/accept 线程退出/地址没了）running 置 false
    // 并把通知更新为已失效，点开回应用重新开启；通知里绝不放连接码
    private const val NOTIFY_ID = 8765
    private const val CHANNEL_ID = "ap2_node_server"
    @Volatile private var appContext: Context? = null
    @Volatile private var healthThread: Thread? = null
    // 上次通知内容：相同不重复发，避免刷屏
    @Volatile private var lastNotifiedText = ""
    // 前台服务托管（NodeService）：托管时常驻通知由服务发（带停止按钮），
    // 这里不再重复发一份；状态变化回调服务刷新/自停。
    // 意外失效的通知仍由这里发，服务停了它还在，用户看得到。
    @Volatile private var hostedByService = false
    @Volatile var onHostedStateChanged: (() -> Unit)? = null

    fun setHostedByService(v: Boolean) {
        hostedByService = v
        if (v) cancelNodeNotification()
    }
    // 猜码计数必须同步：多连接并发猜码时非原子 ++ 会少计数、绕限流
    private val authLock = Any()
    // 邀请码猜测限流：连续错 5 次锁 5 分钟
    private var pairFails = 0
    private var pairFailWindowStart = 0L
    @Volatile private var pairLockUntil = 0L
    // 长期连接码猜码限流：5 分钟窗口内错 5 次锁 5 分钟（新自动
    // 生成的码 16 位；用户已设的旧码不强改，避免电脑端突然连不上）。
    // 成功不立刻清零：否则猜 4 次等真客户端成功清零可无限续猜，
    // 失败只随窗口过期。
    private var legacyFails = 0
    private var legacyFailWindowStart = 0L
    @Volatile private var legacyLockUntil = 0L
    private fun constEq(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** 常驻通知：内容没变不重复发；没通知权限就静默跳过，绝不崩。 */
    private fun notifyNode(title: String, text: String) {
        val ctx = appContext ?: return
        val key = title + "\n" + text
        if (key == lastNotifiedText) return
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            if (!nm.areNotificationsEnabled()) return
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(
                    CHANNEL_ID, "节点服务",
                    NotificationManager.IMPORTANCE_LOW))
            }
            // 点通知回应用（用类名不 import ui，避免 core->ui 耦合）
            val openIntent = Intent().setClassName(ctx.packageName,
                "com.xlm.aperiolite.ui.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(ctx, NOTIFY_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(ctx, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION") Notification.Builder(ctx)
            }
            val notification = builder
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pending)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            nm.notify(NOTIFY_ID, notification)
            lastNotifiedText = key
        } catch (e: Exception) { AppLog.swallowed("NodeServer", e) }
    }

    private fun notifyRunning() {
        if (hostedByService) {
            // 服务的常驻通知负责显示地址+停止，这里只通知它刷新
            runCatching { onHostedStateChanged?.invoke() }.onFailure { AppLog.swallowed("NodeServer", it) }
            return
        }
        val addrs = boundAddresses.joinToString("、")
            .ifEmpty { "局域网地址待确认" }
        notifyNode("Aperio 节点服务已开启",
            "端口 " + PORT + " · 局域网 " + addrs +
                "。用完记得在设备空间关闭。")
    }

    private fun cancelNodeNotification() {
        lastNotifiedText = ""
        try {
            val nm = appContext?.getSystemService(
                Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIFY_ID)
        } catch (e: Exception) { AppLog.swallowed("NodeServer", e) }
    }

    /**
     * 节点意外失效：running 置 false、关掉残余 socket/线程，
     * 常驻通知更新为已失效（不假装还活着）。gen 对不上说明是
     * 主动 stop/新一轮开启后的旧线程退出，不处理、不刷屏。
     */
    @Synchronized
    private fun markFailed(gen: Int, reason: String) {
        if (!running || generation != gen) return
        running = false
        generation++
        val lastAddrs = boundAddresses.joinToString("、")
        sockets.forEach { runCatching { it.close() }.onFailure { AppLog.swallowed("NodeServer", it) } }
        sockets = emptyList()
        try { udpSocket?.close() } catch (e: Exception) { AppLog.swallowed("NodeServer", e) }
        udpSocket = null
        activeClients.drain().forEach {
            runCatching { it.close() }
                .onFailure { e -> AppLog.swallowed("NodeServer", e) }
        }
        pool?.shutdownNow(); pool = null
        healthThread?.interrupt(); healthThread = null
        notifyNode("Aperio 节点服务已失效",
            "节点服务已停止（" + reason + "），端口 " + PORT +
                (if (lastAddrs.isNotEmpty()) " · 原局域网 " + lastAddrs
                 else "") +
                "。点开应用到设备空间重新开启。")
        // 托管服务收到后撤前台通知自停，失效通知（上面这条）保留
        if (hostedByService)
            runCatching { onHostedStateChanged?.invoke() }.onFailure { AppLog.swallowed("NodeServer", it) }
    }

    /** 健康监测：每 30 秒核对监听 socket 还开着、绑定地址还在
     *  局域网接口上；全没了判失效，部分没了更新通知地址。 */
    private fun startHealthMonitor(gen: Int) {
        healthThread?.interrupt()
        val t = AppExecutors.newDaemonThread(
            "ap2-node-health") {
            while (running && generation == gen) {
                try { Thread.sleep(30_000L) }
                catch (apErr: InterruptedException) { AppLog.swallowed("NodeServer", apErr); break }
                if (!running || generation != gen) break
                try {
                    val openSockets = sockets.filter { !it.isClosed }
                    if (openSockets.isEmpty()) {
                        markFailed(gen, "监听已关闭")
                        break
                    }
                    val currentIps = lanBindAddresses()
                        .mapNotNull { it.hostAddress }.toSet()
                    val alive = boundAddresses.filter {
                        it.substringBefore(":") in currentIps }
                    when {
                        alive.isEmpty() ->
                            markFailed(gen, "局域网地址已失效")
                        alive != boundAddresses -> {
                            boundAddresses = alive
                            notifyRunning()
                        }
                    }
                } catch (e: Exception) {
                    // 一轮核对出错不让监测线程无声死掉：记日志，下一轮再查
                    AppLog.log("节点", "健康监测一轮失败：" +
                        e.javaClass.simpleName)
                }
            }
        }
        healthThread = t
        t.start()
    }

    /** 只认局域网私有 IPv4（10/172.16-31/192.168），且排除蜂窝/VPN 接口。 */
    private fun lanBindAddresses(): List<Inet4Address> = try {
        val excluded = listOf("tun", "ppp", "clat", "rmnet", "ccmni",
            "dummy", "sit", "ip6tnl", "vpn", "lo")
        val preferred = listOf("wlan", "swlan", "ap", "eth", "usb", "rndis")
        val all = NetworkInterface.getNetworkInterfaces().toList()
            .filter { ni ->
                runCatching { ni.isUp && !ni.isLoopback }
                    .getOrDefault(false) &&
                    excluded.none { ni.name.lowercase().startsWith(it) }
            }
            .flatMap { ni ->
                ni.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress && !it.isLoopbackAddress }
                    .map { ni.name.lowercase() to it }
            }
            .distinctBy { it.second.hostAddress }
        val pref = all.filter { (name, _) ->
            preferred.any { name.startsWith(it) } }
        (if (pref.isNotEmpty()) pref else all).map { it.second }
    } catch (_: Exception) { emptyList() }

    fun addresses(): List<String> =
        if (running && boundAddresses.isNotEmpty()) boundAddresses
        else lanBindAddresses().mapNotNull {
            it.hostAddress?.let { h -> h + ":" + PORT } }

    /** 局域网地址（只含私有网段，不含蜂窝/VPN/公网地址）。 */
    fun lanAddresses(): List<String> = addresses()

    @Synchronized
    fun start(ctx: Context): String {
        appContext = ctx.applicationContext
        if (running) {
            notifyRunning()
            return "节点服务已开启"
        }
        val bindAddrs = lanBindAddresses()
        if (bindAddrs.isEmpty()) {
            return "节点服务没开启：没找到局域网地址，先连上可信 WiFi 再开"
        }
        val store = Store(ctx)
        if (store.pcPairCode.isEmpty()) {
            store.pcPairCode = LanAuth.newPairCode()
            store.pcPairCodeRotatedAt = System.currentTimeMillis()
        }
        val opened = mutableListOf<ServerSocket>()
        val bound = mutableListOf<String>()
        for (addr in bindAddrs) {
            runCatching {
                val ss = ServerSocket()
                ss.reuseAddress = true
                // 只绑局域网私有地址，绝不 0.0.0.0 全网卡监听
                ss.bind(java.net.InetSocketAddress(addr, PORT))
                opened += ss
                addr.hostAddress?.let { bound += it + ":" + PORT }
            }.onFailure { AppLog.swallowed("NodeServer", it) }
        }
        if (opened.isEmpty()) {
            opened.forEach { runCatching { it.close() }.onFailure { AppLog.swallowed("NodeServer", it) } }
            running = false
            return "节点服务启动失败：端口被占用或权限不足"
        }
        val gen = ++generation
        val executor = ThreadPoolExecutor(
            4, 4, 60, TimeUnit.SECONDS, ArrayBlockingQueue(16),
            AppExecutors.daemonFactory("ap2-node-conn"),
            ThreadPoolExecutor.AbortPolicy())
        sockets = opened; boundAddresses = bound
        pool = executor; running = true
        opened.forEach { ss ->
            AppExecutors.newDaemonThread("ap2-node-accept") {
                try {
                    while (running && generation == gen) {
                        try {
                            val client = ss.accept()
                            // 单 IP 并发上限：一个慢连接源占不满
                            // 4 线程+16 队列，真设备还有路进来。
                            // 计数+登记同锁原子完成，并发 accept
                            // 不再双双数到上限以下一起放行
                            if (!activeClients.tryClaim(client)) {
                                runCatching { client.close() }.onFailure { AppLog.swallowed("NodeServer", it) }
                                continue
                            }
                            try {
                                executor.execute {
                                    try { handle(ctx, client) }
                                    finally {
                                        activeClients.release(client)
                                    }
                                }
                            } catch (e: Exception) {
                                // 池满拒绝/受理失败以前无声丢连接
                                AppLog.log("节点", "连接未受理：" +
                                    e.javaClass.simpleName)
                                activeClients.release(client)
                                runCatching { client.close() }.onFailure { AppLog.swallowed("NodeServer", it) }
                            }
                        } catch (_: Exception) {
                            if (!running || generation != gen) break
                            // socket 意外关闭不是暂时错误：判失效，
                            // 不再每 200ms 空转假装还活着
                            if (ss.isClosed) {
                                markFailed(gen, "监听 socket 已关闭")
                                break
                            }
                            Thread.sleep(200)
                        }
                    }
                } finally {
                    // accept 线程意外退出（非主动 stop/换代）判失效
                    if (running && generation == gen)
                        markFailed(gen, "监听线程已退出")
                }
            }.apply { start() }
        }
        startDiscover(ctx, gen)
        notifyRunning()
        startHealthMonitor(gen)
        return "节点服务已开启"
    }

    @Synchronized
    fun stop() {
        running = false
        generation++
        healthThread?.interrupt(); healthThread = null
        sockets.forEach { runCatching { it.close() }.onFailure { AppLog.swallowed("NodeServer", it) } }
        sockets = emptyList(); boundAddresses = emptyList()
        // 主动关闭就取消常驻通知，不留「还活着」的假象
        cancelNodeNotification()
        try { udpSocket?.close() } catch (e: Exception) { AppLog.swallowed("NodeServer", e) }
        udpSocket = null
        activeClients.drain().forEach {
            runCatching { it.close() }
                .onFailure { e -> AppLog.swallowed("NodeServer", e) }
        }
        pool?.shutdownNow(); pool = null
        if (hostedByService)
            runCatching { onHostedStateChanged?.invoke() }.onFailure { AppLog.swallowed("NodeServer", it) }
    }

    /** 局域网发现应答：只报名字/地址，连接仍要邀请码。 */
    private fun startDiscover(ctx: Context, gen: Int) {
        AppExecutors.newDaemonThread("ap2-node-discover") {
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
                while (running && generation == gen) {
                    val packet = java.net.DatagramPacket(buf, buf.size)
                    try { sock.receive(packet) } catch (apErr: Exception) { AppLog.swallowed("NodeServer", apErr);
                        break
                    }
                    // 发现应答也只回局域网私有地址，公网/蜂窝来源不理
                    if (!packet.address.isSiteLocalAddress) continue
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
                    }.onFailure { AppLog.swallowed("NodeServer", it) }
                }
            } catch (e: Exception) {
                // 发现线程死了以前无声：只在仍是本代运行时记一笔
                if (running && generation == gen)
                    AppLog.log("节点", "局域网发现线程退出：" +
                        e.javaClass.simpleName)
            } finally {
                try { lock?.release() } catch (e: Exception) { AppLog.swallowed("NodeServer", e) }
            }
        }.apply { start() }
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        403 -> "Forbidden"; 404 -> "Not Found"
        408 -> "Request Timeout"; 413 -> "Payload Too Large"
        417 -> "Expectation Failed"
        429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        501 -> "Not Implemented"; 503 -> "Service Unavailable"
        else -> "Error"
    }

    // 写响应看门狗：对方不读响应时 out.write 会无限堵住线程
    // （soTimeout 只管读）。写之前挂一个定时关 socket 的任务，
    // 写完取消；超时关掉连接，堵住的 write 立刻抛异常退出。
    private val writeWatchdog =
        AppExecutors.newScheduled("ap2-node-write-watchdog")
    private val currentClient = ThreadLocal<Socket>()
    private val replied = ThreadLocal<Boolean>()

    /**
     * 本请求鉴权上下文（响应签名/降级明标用）：verified 非空=
     * HMAC 签名通过，响应带 X-AP2-Response-Signature；legacy=
     * 旧客户端明文降级，响应只明标不签名（没有可信密钥语境，
     * 签了反而假装安全）。handle 的 finally 必清，不串请求。
     */
    private class RespAuth(
        val verified: LanAuth.Verified?,
        val method: String, val rawPath: String,
        val legacy: Boolean
    )
    private val respAuth = ThreadLocal<RespAuth?>()
    // 降级日志节流：旧客户端轮询 /tasks 每几秒一条会冲掉日志环
    @Volatile private var lastLegacyLogAt = 0L

    private fun noteLegacyDowngrade(what: String, path: String) {
        val now = System.currentTimeMillis()
        synchronized(authLock) {
            if (now - lastLegacyLogAt < 10 * 60_000L) return
            lastLegacyLogAt = now
        }
        AppLog.log("节点", "旧客户端明文" + what + "降级通道 " + path +
            "（无签名防重放，更新对方版本后自动走 HMAC 签名）")
    }

    /** 响应鉴权头：签名通过带响应签名，明文降级明标，未鉴权标 none。 */
    private fun authResponseHeaders(code: Int, bodySha256Hex: String): String {
        val ctx = respAuth.get()
            ?: return LanAuth.H_AUTH + ": " + LanAuth.AUTH_NONE + "\r\n"
        val verified = ctx.verified
        if (verified == null) {
            return LanAuth.H_AUTH + ": " +
                (if (ctx.legacy) LanAuth.AUTH_LEGACY
                 else LanAuth.AUTH_NONE) + "\r\n"
        }
        val sig = LanAuth.signResponse(verified.secret,
            verified.mode, ctx.method, ctx.rawPath,
            verified.nonce, code, bodySha256Hex)
        return LanAuth.H_AUTH + ": " + LanAuth.AUTH_HMAC + "\r\n" +
            LanAuth.H_RESPONSE_SIGNATURE + ": " + sig + "\r\n"
    }

    /**
     * 客户端 requestId 去重回放：同一请求号重试（网络异常后
     * 同号重发）直接回放上次结果，不重复执行命令/入队。
     * 内存缓存，10 分钟过期，最多留 200 条。
     */
    private data class DedupEntry(
        val code: Int, val body: String, val at: Long,
        val digest: String, val inProgress: Boolean = false)
    private val dedupCache =
        java.util.Collections.synchronizedMap(
            LinkedHashMap<String, DedupEntry>())

    private enum class DedupClaim { CLAIMED, REPLAY, IN_PROGRESS, CONFLICT }

    /**
     * 原子占位：以前先查缓存、执行完再写缓存，两条同号并发
     * 请求都能查到「没有」然后各执行一遍。改成先在锁里占位
     * 再执行：同号同内容（摘要一致）第二条要么回放结果、
     * 要么明说正在处理；同号不同内容直接冲突拒绝，不拿旧
     * 结果冒充新请求。占位 3 分钟没完成视为执行方已死，
     * 允许同号重新占位；完成结果留 10 分钟回放。
     */
    private fun dedupClaim(
        key: String, digest: String
    ): Pair<DedupClaim, DedupEntry?> {
        if (key.isEmpty()) return DedupClaim.CLAIMED to null
        synchronized(dedupCache) {
            val now = System.currentTimeMillis()
            val e = dedupCache[key]
            if (e != null) {
                val expired = if (e.inProgress)
                    now - e.at > 3 * 60_000L
                else now - e.at > 10 * 60_000L
                if (!expired) {
                    return when {
                        e.digest != digest ->
                            DedupClaim.CONFLICT to e
                        e.inProgress -> DedupClaim.IN_PROGRESS to e
                        else -> DedupClaim.REPLAY to e
                    }
                }
                dedupCache.remove(key)
            }
            dedupCache[key] = DedupEntry(0, "", now, digest,
                inProgress = true)
            while (dedupCache.size > 200) {
                val first = dedupCache.entries.firstOrNull {
                    !it.value.inProgress
                }?.key ?: break
                dedupCache.remove(first)
            }
            return DedupClaim.CLAIMED to null
        }
    }

    private fun dedupComplete(
        key: String, digest: String, code: Int, body: String
    ) {
        if (key.isEmpty()) return
        synchronized(dedupCache) {
            dedupCache[key] = DedupEntry(code, body,
                System.currentTimeMillis(), digest)
        }
    }

    /** 执行抛异常时撤占位，同号重试还能真执行，不被假占位堵死。 */
    private fun dedupAbandon(key: String, digest: String) {
        if (key.isEmpty()) return
        synchronized(dedupCache) {
            val e = dedupCache[key]
            if (e != null && e.inProgress && e.digest == digest)
                dedupCache.remove(key)
        }
    }
    // 上传目录配额：单文件 50MB 上限之外再封总盘，
    // 否则有文件权限的设备反复传 50MB 能把手机存储写满。
    // 预留量计入并发上传，两个同时传不互相绕过配额。
    private const val UPLOAD_DIR_QUOTA = 500L * 1024 * 1024
    private val uploadLock = Any()
    private val uploadReserved = HashMap<String, Long>()

    private fun reserveUpload(dir: File, bytes: Long): Boolean {
        synchronized(uploadLock) {
            val used = (dir.listFiles()?.sumOf { it.length() } ?: 0L) +
                (uploadReserved[dir.absolutePath] ?: 0L)
            if (used + bytes > UPLOAD_DIR_QUOTA) return false
            uploadReserved[dir.absolutePath] =
                (uploadReserved[dir.absolutePath] ?: 0L) + bytes
            return true
        }
    }

    private fun releaseUpload(dir: File?, bytes: Long) {
        if (dir == null || bytes <= 0) return
        synchronized(uploadLock) {
            val left = (uploadReserved[dir.absolutePath] ?: 0L) - bytes
            if (left <= 0) uploadReserved.remove(dir.absolutePath)
            else uploadReserved[dir.absolutePath] = left
        }
    }

    // 设备令牌猜测按来源 IP 计数锁定（全局锁会误伤真设备）
    private val tokenFailsByIp = HashMap<String, LongArray>()

    private fun tokenLocked(ip: String): Boolean =
        synchronized(authLock) {
            val e = tokenFailsByIp[ip] ?: return false
            System.currentTimeMillis() < e[1]
        }

    private fun noteTokenFail(ip: String) {
        synchronized(authLock) {
            val now = System.currentTimeMillis()
            if (tokenFailsByIp.size > 64) {
                tokenFailsByIp.entries.removeAll { now >= it.value[1] }
            }
            val e = tokenFailsByIp.getOrPut(ip) {
                longArrayOf(0, 0, now)
            }
            if (now - e[2] > 5 * 60_000L) { e[0] = 0; e[2] = now }
            if (++e[0] >= 20) {
                e[1] = now + 5 * 60_000L; e[0] = 0; e[2] = 0
            }
        }
    }

    private fun validRequestId(raw: String): String =
        raw.trim().takeIf {
            it.length in 8..80 &&
                it.matches(cachedRegexNodeServer1)
        } ?: ""

    private fun writeGuarded(timeoutMs: Long = 30_000, block: () -> Unit) {
        val client = currentClient.get()
        val killer = if (client == null) null else
            writeWatchdog.schedule({
                runCatching { client.close() }.onFailure { AppLog.swallowed("NodeServer", it) }
            }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
            block()
        } finally {
            killer?.cancel(false)
        }
    }

    private fun reply(out: java.io.OutputStream, code: Int, body: String) {
        replied.set(true)
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${reason(code)}\r\nContent-Type: application/json; charset=utf-8\r\n" +
            authResponseHeaders(code, LanAuth.bodySha256Hex(bytes)) +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        writeGuarded {
            out.write(head.toByteArray()); out.write(bytes); out.flush()
        }
    }

    private fun replyError(out: java.io.OutputStream, code: Int,
                           message: String) {
        reply(out, code, JSONObject().put("ok", false)
            .put("error", message).toString())
    }

    /**
     * 严格 HTTP 请求头解析：CRLF 和 LF 行尾都认（以前只认
     * CRLFCRLF，LF 客户端会挂到超时）；请求行必须
     * 方法 路径 HTTP/1.x 三段；头行必须 名:值，折行/控制
     * 字符/超长/太多行一律 400 明拒，不猜着解析。
     * 返回 (请求行三段, 头列表)；解析失败已回复并返回 null。
     */
    private fun readHeaders(
        input: java.io.BufferedInputStream,
        out: java.io.OutputStream
    ): Pair<List<String>, List<Pair<String, String>>>? {
        val deadline = System.currentTimeMillis() + 15_000
        val lines = mutableListOf<String>()
        var total = 0
        while (true) {
            if (System.currentTimeMillis() > deadline) {
                replyError(out, 408, "请求头超时，未处理"); return null
            }
            val line = java.io.ByteArrayOutputStream()
            var sawLf = false
            while (true) {
                if (System.currentTimeMillis() > deadline) {
                    replyError(out, 408, "请求头超时，未处理")
                    return null
                }
                val b = try { input.read() } catch (_: Exception) { -1 }
                if (b < 0) return null // 对方断开，静默收尾
                total++
                if (total > 65536) {
                    replyError(out, 431, "请求头太大，未处理")
                    return null
                }
                if (b == 10) { sawLf = true; break }
                line.write(b)
                if (line.size() > 8192) {
                    replyError(out, 431, "请求头一行太长，未处理")
                    return null
                }
            }
            if (!sawLf) return null
            var text = line.toString(Charsets.UTF_8.name())
            if (text.endsWith("\r")) text = text.dropLast(1)
            // 裸 CR/控制字符混在行里 = 形状不对，明拒不猜
            if (text.any { it.code < 32 || it.code == 127 }) {
                replyError(out, 400, "请求格式不对，未处理"); return null
            }
            if (text.isEmpty()) break
            lines += text
            if (lines.size > 100) {
                replyError(out, 431, "请求头太多，未处理"); return null
            }
        }
        if (lines.isEmpty()) {
            replyError(out, 400, "请求格式不对，未处理"); return null
        }
        val parts = lines[0].split(" ")
        if (parts.size != 3 ||
            !parts[0].matches(cachedRegexNodeServer2) ||
            !parts[1].startsWith("/") ||
            parts[2] !in listOf("HTTP/1.0", "HTTP/1.1")) {
            replyError(out, 400, "请求行格式不对，未处理"); return null
        }
        val headers = mutableListOf<Pair<String, String>>()
        for (line in lines.drop(1)) {
            // 折行（行首空白）老式写法直接拒，防解析歧义
            if (line.firstOrNull() == ' ' || line.firstOrNull() == '\t') {
                replyError(out, 400, "请求头格式不对，未处理"); return null
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                replyError(out, 400, "请求头格式不对，未处理"); return null
            }
            val name = line.substring(0, colon).trim().lowercase()
            if (!name.matches(cachedRegexNodeServer3)) {
                replyError(out, 400, "请求头格式不对，未处理"); return null
            }
            headers += name to line.substring(colon + 1).trim()
        }
        return parts to headers
    }

    private fun handle(ctx: Context, client: Socket) {
        currentClient.set(client)
        replied.set(false)
        respAuth.remove()
        // 上传临时文件/配额预留：任何出口（异常/断线/拒收）
        // 都在 finally 清理，不留半截文件、不漏预留量
        var uploadTemp: File? = null
        var uploadDir: File? = null
        var uploadReservedBytes = 0L
        var uploadCommitted = false
        try {
            client.soTimeout = 15000
            val input = java.io.BufferedInputStream(client.getInputStream())
            val out = client.getOutputStream()
            val (parts, headers) = readHeaders(input, out) ?: return
            val method = parts[0]; val rawPath = parts[1]
            val path = rawPath.substringBefore("?")
            // 畸形 % 转义（如 %zz）明回 400，不让解码异常静默断连
            val query = runCatching {
                rawPath.substringAfter("?", "")
                    .split("&").filter { it.contains("=") }.associate {
                        URLDecoder.decode(it.substringBefore("="),
                            "UTF-8") to
                            URLDecoder.decode(it.substringAfter("="),
                                "UTF-8")
                    }
            }.getOrNull()
            if (query == null) {
                replyError(out, 400, "查询参数不对，未处理"); return
            }
            // 关键头只许出现一次：重复 Content-Length/令牌头
            // 是请求走私的经典形状，一律 400 不取其一猜
            fun singleHeader(name: String): String? {
                val values = headers.filter { it.first == name }
                    .map { it.second }
                if (values.size > 1) return null
                return values.firstOrNull() ?: ""
            }
            val clRaw = singleHeader("content-length")
            val pairCode = singleHeader("x-ap2-pair-code")
            val deviceToken = singleHeader("x-ap2-device-token")
            val expect = singleHeader("expect")
            // HMAC 签名头（LanAuth）：重复出现同样一律 400
            val sigVersion = singleHeader("x-ap2-auth-version")
            val sigMode = singleHeader("x-ap2-auth-mode")
            val sigTimestamp = singleHeader("x-ap2-timestamp")
            val sigNonce = singleHeader("x-ap2-nonce")
            val sigBodyHash = singleHeader("x-ap2-body-sha256")
            val signature = singleHeader("x-ap2-signature")
            val signatureAlt = singleHeader("x-ap2-signature-alt")
            if (clRaw == null || pairCode == null ||
                deviceToken == null || expect == null ||
                sigVersion == null || sigMode == null ||
                sigTimestamp == null || sigNonce == null ||
                sigBodyHash == null || signature == null ||
                signatureAlt == null) {
                replyError(out, 400, "请求头重复，未处理"); return
            }
            val signed = listOf(sigVersion, sigMode, sigTimestamp,
                sigNonce, sigBodyHash, signature, signatureAlt)
                .any { it.isNotEmpty() }
            // 签名头残缺（带了部分）明拒，不猜、不降级到明文：
            // 降级必须由旧客户端整套明文来，中间人摘掉签名头
            // 也变不成明文放行（明文码它没有）
            if (signed && (sigVersion.isEmpty() || sigMode.isEmpty() ||
                    sigTimestamp.isEmpty() || sigNonce.isEmpty() ||
                    sigBodyHash.isEmpty() || signature.isEmpty())) {
                replyError(out, 400, "签名头不全，未处理"); return
            }
            if (signed && sigMode !in LanAuth.MODES) {
                replyError(out, 400, "签名模式不对，未处理"); return
            }
            // 签名与明文秘密不许混带：混带形状只会来自改包或
            // 旧新逻辑打架，明拒不取其一
            if (signed && (pairCode.isNotEmpty() ||
                    deviceToken.isNotEmpty())) {
                replyError(out, 400,
                    "签名与明文令牌不能混用，未处理"); return
            }
            // 签名模式与接口对位：invite 只配对、device 只设备
            // 接口、pair 不进配对接口，错位明拒不验签
            if (signed && ((sigMode == LanAuth.MODE_INVITE) !=
                    (method == "POST" && path == "/device/pair") ||
                    (sigMode == LanAuth.MODE_DEVICE &&
                        !path.startsWith("/device/")))) {
                replyError(out, 403, "签名模式与接口不对位，未处理")
                return
            }
            // 两种令牌不许混用：连接码对了就全通、设备令牌错了
            // 也不计数，以前混带能绕过设备权限和猜码限流；
            // 配对接口更不许带任何长期令牌
            if (pairCode.isNotEmpty() && deviceToken.isNotEmpty()) {
                replyError(out, 400, "两种令牌不能混用，未处理"); return
            }
            if (method == "POST" && path == "/device/pair" &&
                (pairCode.isNotEmpty() || deviceToken.isNotEmpty())) {
                replyError(out, 400, "配对不能带长期令牌，未处理"); return
            }
            // Transfer-Encoding（chunked 等）一律明拒：本服务只认
            // Content-Length 定长正文，不做分块解码猜长度
            if (headers.any { it.first == "transfer-encoding" }) {
                replyError(out, 501,
                    "不支持分块传输（Transfer-Encoding），请用 Content-Length")
                return
            }
            // Content-Length 唯一且合法：纯数字、无符号无逗号
            val contentLength: Long = when {
                clRaw.isEmpty() -> 0L
                !clRaw.matches(cachedRegexNodeServer4) -> {
                    replyError(out, 400, "内容长度不对，未处理"); return
                }
                else -> clRaw.toLong()
            }
            if (contentLength > 50L * 1024 * 1024) {
                replyError(out, 413, "内容太大，未处理"); return
            }
            val expect100 = when {
                expect.isEmpty() -> false
                expect.equals("100-continue", ignoreCase = true) -> true
                else -> {
                    replyError(out, 417, "不支持这个 Expect，未处理")
                    return
                }
            }
            val store = Store(ctx)
            // 双保险：哪怕绑定层被改动，非局域网来源一律不服务
            if (!client.inetAddress.isSiteLocalAddress) {
                replyError(out, 403, "只接受局域网连接"); return
            }
            // /ping 只是未鉴权发现探活（回包 X-AP2-Auth: none），
            // 带签名头也不验、不当已鉴权；真鉴权走 /device/status
            if (path == "/ping") {
                reply(out, 200, JSONObject().put("ok", true)
                    .put("app", "AP2").put("kind", "device")
                    .put("id", store.deviceId)
                    .put("name", DeviceLink.myName(store))
                    // 明说支持签名鉴权，旧客户端明文仍是降级
                    .put("lanAuth", LanAuth.AUTH_HMAC)
                    .put("capabilities",
                        JSONArray(DeviceLink.CAPS)).toString()); return
            }
            // 设备互连配对：邀请码换长期令牌（正文在下面统一读，
            // 明文邀请码在 when 里校验；签名邀请码在这里先验）
            val isPair = method == "POST" && path == "/device/pair"
            val clientIp = client.inetAddress.hostAddress ?: ""
            // legacyOk=全权通道（连接码明文或 pair 签名），
            // hostDevice=设备身份（令牌明文或 device 签名）
            var legacyOk = false
            var hostDevice: com.xlm.aperiolite.data.HostDevice? = null
            // 签名配对验过的邀请码：when 里原子领取时与当前码核对，
            // 防验签后邀请码被刷新还拿旧码领令牌
            var inviteVerifiedSecret = ""
            fun countLegacyFail() {
                synchronized(authLock) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs >= legacyLockUntil) {
                        if (nowMs - legacyFailWindowStart > 5 * 60_000) {
                            legacyFailWindowStart = nowMs
                            legacyFails = 0
                        }
                        if (++legacyFails >= 5) {
                            legacyLockUntil = nowMs + 5 * 60_000
                            legacyFails = 0
                            legacyFailWindowStart = 0L
                        }
                    }
                }
            }
            fun countInviteFail() {
                synchronized(authLock) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - pairFailWindowStart > 5 * 60_000) {
                        pairFailWindowStart = nowMs
                        pairFails = 0
                    }
                    if (++pairFails >= 5) {
                        pairLockUntil = nowMs + 5 * 60_000
                        pairFails = 0
                        pairFailWindowStart = 0L
                    }
                }
            }
            fun sigFailText(fail: LanAuth.Fail, badSig: String): String =
                when (fail) {
                    LanAuth.Fail.STALE ->
                        "签名已过期或两台设备时间差太多（±5分钟），" +
                            "对时后重试，未处理"
                    LanAuth.Fail.REPLAY, LanAuth.Fail.CACHE_FULL ->
                        "这个请求已用过（防重放），未重复处理"
                    LanAuth.Fail.BAD_FORMAT -> "签名格式不对，未处理"
                    else -> badSig
                }
            if (signed) {
                // HMAC 签名优先：秘密原文不上网。验签用请求头
                // 声明的正文哈希，正文收完后再核实际哈希（下面）。
                val nowMs = System.currentTimeMillis()
                fun verifyWith(
                    candidates: List<LanAuth.Candidate>
                ): Pair<LanAuth.Verified?, LanAuth.Fail> =
                    LanAuth.verify(candidates, sigMode, method, rawPath,
                        sigVersion, sigTimestamp, sigNonce, sigBodyHash,
                        signature, signatureAlt, nowMs)
                when (sigMode) {
                    LanAuth.MODE_PAIR -> {
                        if (nowMs < legacyLockUntil) {
                            replyError(out, 401,
                                "配对码输错太多次，稍后再试"); return
                        }
                        val candidates = if (store.pcPairCode.isEmpty())
                            emptyList() else listOf(LanAuth.Candidate(
                                "pair", store.pcPairCode))
                        val (verified, fail) = verifyWith(candidates)
                        if (verified == null) {
                            // 签名不对按猜码计数同明文；过期/重放
                            // 不是猜码，不计数免误锁真客户端
                            if (fail == LanAuth.Fail.BAD_SIGNATURE)
                                countLegacyFail()
                            replyError(out, 401,
                                sigFailText(fail, "配对码不对")); return
                        }
                        legacyOk = true
                        respAuth.set(RespAuth(verified, method, rawPath,
                            legacy = false))
                    }
                    LanAuth.MODE_DEVICE -> {
                        if (tokenLocked(clientIp)) {
                            replyError(out, 401,
                                "令牌输错太多次，稍后再试"); return
                        }
                        // 主机只存令牌哈希：签名材料就是哈希本身，
                        // 客户端由令牌算同一哈希；旧裸哈希配对走
                        // alt 签名兼容。逐台候选验，不提前退出。
                        val candidates = store.loadHostDevices()
                            .mapNotNull { d ->
                                when (d.tokenHashAlgo) {
                                    com.xlm.aperiolite.data
                                        .DeviceTokenHash.ALGO_DOMAIN_V2 ->
                                        LanAuth.Candidate(d.id, d.tokenHash)
                                    com.xlm.aperiolite.data
                                        .DeviceTokenHash.ALGO_LEGACY ->
                                        LanAuth.Candidate(d.id, d.tokenHash,
                                            alt = true)
                                    else -> null
                                }
                            }
                        val (verified, fail) = verifyWith(candidates)
                        if (verified == null) {
                            if (fail == LanAuth.Fail.BAD_SIGNATURE)
                                noteTokenFail(clientIp)
                            replyError(out, 401, sigFailText(fail,
                                "设备授权已撤销或令牌不对，重新配对"))
                            return
                        }
                        val device = store.loadHostDevices()
                            .firstOrNull { it.id == verified.candidateId }
                        if (device == null) {
                            replyError(out, 401,
                                "设备授权已撤销，重新配对"); return
                        }
                        val expiry = device.effectiveExpiresAt()
                        if (expiry > 0 && nowMs > expiry) {
                            replyError(out, 401,
                                "配对令牌已到期（90 天），" +
                                    "重新扫码/输邀请码配对"); return
                        }
                        hostDevice = device
                        respAuth.set(RespAuth(verified, method, rawPath,
                            legacy = false))
                    }
                    else -> { // MODE_INVITE，模式/接口对位已保证 isPair
                        if (nowMs < pairLockUntil) {
                            reply(out, 429, JSONObject().put("ok", false)
                                .put("error", "邀请码输错太多次，稍后再试" +
                                    "（主机可刷新邀请码）").toString())
                            return
                        }
                        if (!DeviceLink.inviteValid(store)) {
                            reply(out, 401, JSONObject().put("ok", false)
                                .put("error", "邀请码过期了，" +
                                    "让对方刷新邀请码再连").toString())
                            return
                        }
                        val (verified, fail) = verifyWith(listOf(
                            LanAuth.Candidate("invite",
                                store.deviceInviteCode)))
                        if (verified == null) {
                            if (fail == LanAuth.Fail.BAD_SIGNATURE)
                                countInviteFail()
                            replyError(out, 401,
                                sigFailText(fail, "邀请码不对")); return
                        }
                        inviteVerifiedSecret = verified.secret
                        respAuth.set(RespAuth(verified, method, rawPath,
                            legacy = false))
                    }
                }
            } else {
                // 明文兼容默认关：没显式开就不接受原文码/令牌，
                // 明说去哪开，不静默降级、不假装是码不对。
                if (!store.allowLegacyPlaintext) {
                    replyError(out, 403,
                        "明文兼容未开启：旧客户端请更新到签名版，" +
                            "或在手机设备空间打开「明文兼容」再连")
                    return
                }
                // 旧客户端明文降级：连接码/设备令牌/邀请码原文。
                // 开关开着才接受，回包明标+记日志，不假装安全。
                // 令牌比较全走常量时间（连接码 constEq、设备令牌
                // verifyHostToken 逐个常量比+90 天到期校验）
                legacyOk = store.pcPairCode.isNotEmpty() &&
                    pairCode.isNotEmpty() &&
                    System.currentTimeMillis() >= legacyLockUntil &&
                    constEq(pairCode, store.pcPairCode)
                val (device, tokenError) = when {
                    deviceToken.isEmpty() -> null to "invalid"
                    tokenLocked(clientIp) -> null to "locked"
                    else -> DeviceLink.verifyHostToken(store, deviceToken)
                }
                hostDevice = device
                if (!isPair && !legacyOk && hostDevice == null) {
                    // 设备令牌猜错按 IP 计数（到期不算猜错）
                    if (deviceToken.isNotEmpty() &&
                        tokenError == "invalid")
                        noteTokenFail(clientIp)
                    // 连接码猜错计数限流：连错 5 次锁 5 分钟。
                    // 锁定期间不重复计数延长锁定；码对但被锁也拒，
                    // 免得借锁定状态探出正确码
                    if (pairCode.isNotEmpty() &&
                        System.currentTimeMillis() >= legacyLockUntil &&
                        !constEq(pairCode, store.pcPairCode))
                        countLegacyFail()
                    replyError(out, 401, when {
                        tokenError == "locked" ->
                            "令牌输错太多次，稍后再试"
                        tokenError == "expired" ->
                            "配对令牌已到期（90 天），重新扫码/输邀请码配对"
                        deviceToken.isNotEmpty() ->
                            "设备授权已撤销或令牌不对，重新配对"
                        else -> "配对码不对"
                    }); return
                }
                respAuth.set(RespAuth(null, method, rawPath,
                    legacy = true))
                noteLegacyDowngrade(when {
                    isPair -> "邀请码"
                    hostDevice != null -> "设备令牌"
                    else -> "连接码"
                }, path)
            }
            // legacyOk 不清失败计数（见 legacyFails 注释）：
            // 窗口过期自然清，防借真客户端成功续猜
            // 旧接口（/task /tasks /result /files /upload /status）是
            // 电脑节点的旧版全权通道：设备令牌哪怕三项权限全关，
            // 以前也能走旧接口投任务/传文件/伪造结果，绕过权限开关。
            // 现在旧接口只认长期连接码，设备只走 /device/*
            if (!legacyOk && !isPair && !path.startsWith("/device/")) {
                replyError(out, 403, "设备互连只能用设备接口"); return
            }
            // 恢复门闩：恢复中不接新任务/控制/同步写入
            if (com.xlm.aperiolite.data.RestoreGate.isRestoring &&
                method == "POST" && path in listOf(
                    "/task", "/result", "/device/command",
                    "/device/sync", "/upload", "/device/upload")) {
                replyError(out, 503,
                    com.xlm.aperiolite.data.RestoreGate.BLOCKED_TEXT)
                return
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
                    replyError(out, 403,
                        "对方没给你「" + when (perm) {
                            "files" -> "传文件"
                            "control" -> "控制"
                            else -> "同步"
                        } + "」权限")
                }
                return !allowed
            }
            // 传文件先验权限再读正文，没权限不白收 50MB
            if (method == "POST" && path == "/device/upload" &&
                permDenied("files")) return
            val isUpload = method == "POST" &&
                (path == "/upload" || path == "/device/upload")
            val bodyLimit = if (isUpload) 50L * 1024 * 1024
                else 1024L * 1024
            if (contentLength > bodyLimit) {
                replyError(out, 413, "内容太大，未处理"); return
            }
            // Expect: 100-continue：校验全过、真要读正文了才回
            // 100，对方等到确认再发正文；没回之前不收正文
            if (expect100) {
                writeGuarded {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            }
            // 正文必须读满 Content-Length：断线/超时/提前 EOF
            // 一律明拒不处理半截（以前非上传接口半截也照常执行）
            var uploadFile: File? = null
            var uploadComplete = false
            var bodyComplete = true
            // 签名请求正文实际哈希（上传流式算）：验签用的是
            // 头里声明值，收完必须核实际值，声明与实发不一致
            // 说明正文被换过，整请求作废不执行/不落盘
            val uploadDigest = LanAuth.BodyDigest()
            val bodyBytes = if (isUpload && contentLength > 0) {
                val dir = if (path == "/device/upload")
                    DeviceLink.receivedDir(ctx)
                else File(ctx.filesDir, "node-files").apply { mkdirs() }
                // 配额先预留再收正文：目录已有+并发预留+本次
                // 超 500MB 直接拒，不收一半才发现盘满
                if (!reserveUpload(dir, contentLength)) {
                    replyError(out, 413,
                        "接收目录已满（配额 500MB），先清理旧文件再传")
                    return
                }
                uploadDir = dir
                uploadReservedBytes = contentLength
                // 先写临时文件，收完整才原子改名成正式文件：
                // 半截/断线不出现在文件列表、不能被下载走
                val f = File(dir, ".upload-" +
                    java.util.UUID.randomUUID() + ".tmp")
                uploadTemp = f
                uploadFile = f
                f.outputStream().use { sink ->
                    val buf = ByteArray(64 * 1024)
                    var left = contentLength
                    val deadline = System.currentTimeMillis() + 120_000
                    while (left > 0) {
                        if (System.currentTimeMillis() > deadline) break
                        val n = try {
                            input.read(buf, 0,
                                minOf(buf.size.toLong(), left).toInt())
                        } catch (_: Exception) { -1 }
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        if (signed) uploadDigest.update(buf, 0, n)
                        left -= n
                    }
                    uploadComplete = left == 0L
                    bodyComplete = uploadComplete
                }
                ByteArray(0)
            } else if (contentLength > 0) {
                val buf = ByteArray(contentLength.toInt())
                var read = 0
                val deadline = System.currentTimeMillis() + 30_000
                while (read < contentLength) {
                    if (System.currentTimeMillis() > deadline) break
                    val n = try {
                        input.read(buf, read,
                            (contentLength - read).toInt())
                    } catch (_: Exception) { -1 }
                    if (n < 0) break
                    read += n
                }
                bodyComplete = read.toLong() == contentLength
                buf.copyOf(read)
            } else ByteArray(0)
            if (!bodyComplete) {
                uploadFile?.delete()
                replyError(out, 400, "内容没传完整，未处理"); return
            }
            if (signed) {
                val actualHash = if (isUpload && contentLength > 0)
                    uploadDigest.hex()
                else LanAuth.bodySha256Hex(bodyBytes)
                if (!LanAuth.bodyHashMatches(sigBodyHash, actualHash)) {
                    uploadFile?.delete()
                    replyError(out, 400,
                        "签名与正文对不上，未处理"); return
                }
            }
            val body = if (isUpload) "" else String(bodyBytes, Charsets.UTF_8)
            when {
                method == "GET" && path == "/status" -> reply(out, 200,
                    JSONObject().put("ok", true).put("app", "AP2")
                        .put("lanAuth", LanAuth.AUTH_HMAC)
                        .put("addresses", JSONArray(addresses()))
                        .put("tasks", store.loadNodeInbox().length())
                        .toString())
                method == "POST" && path == "/task" -> {
                    val o = runCatching { JSONObject(body) }.getOrNull()
                    val rawText = o?.optString("text")
                        ?.ifEmpty { null } ?: o?.optString("cmd")
                    if (o == null || rawText.isNullOrBlank()) {
                        replyError(out, 400,
                            "任务正文不对：要 JSON 且 text 非空，未入队")
                    } else {
                        val text = rawText
                        val type = o.optString("type")
                            .ifEmpty { "task" }
                        // 客户端可带 requestId（或 id）做幂等键：
                        // 同号重试不重复入队，回放同一任务号。
                        // 以前服务端每次生成新 UUID，去重永远不撞
                        val clientId = validRequestId(
                            o.optString("requestId")
                                .ifEmpty { o.optString("id") })
                        val id = clientId.ifEmpty {
                            java.util.UUID.randomUUID().toString() }
                        var duplicate = false
                        var conflict = false
                        MuseRelay.locked {
                            val arr = store.loadNodeInbox()
                            for (i in 0 until arr.length()) {
                                val item = arr.optJSONObject(i)
                                    ?: continue
                                if (item.optString("id") == id) {
                                    // 同号不同内容不是重试，是冲突：
                                    // 不回放旧任务号冒充新任务已入队
                                    if (item.optString("type") != type ||
                                        item.optString("text") !=
                                            text.take(4000))
                                        conflict = true
                                    else duplicate = true
                                    break
                                }
                            }
                            if (!duplicate && !conflict) {
                                arr.put(JSONObject().put("id", id)
                                    .put("type", type)
                                    .put("text", text.take(4000))
                                    .put("status", "待处理")
                                    .put("at",
                                        System.currentTimeMillis()))
                                while (arr.length() > 100) {
                                    var drop = -1
                                    for (i in 0 until arr.length()) {
                                        val item =
                                            arr.optJSONObject(i)
                                        if (item != null &&
                                            MuseRelay.isAcked(item)) {
                                            drop = i; break
                                        }
                                    }
                                    if (drop < 0) break
                                    arr.remove(drop)
                                }
                                store.saveNodeInbox(arr)
                            }
                        }
                        if (conflict) replyError(out, 409,
                            "请求号已用于不同任务，未入队；换个请求号")
                        else reply(out, 200, JSONObject().put("ok", true)
                            .put("id", id)
                            .put("duplicate", duplicate)
                            .put("truncated", text.length > 4000)
                            .toString())
                    }
                }
                method == "GET" && path == "/tasks" -> reply(out, 200,
                    JSONObject().put("ok", true)
                        .put("tasks", store.loadNodeInbox()).toString())
                method == "POST" && path == "/result" -> {
                    val o = runCatching { JSONObject(body) }.getOrNull()
                    val id = o?.optString("id")?.trim() ?: ""
                    val okValue = o?.opt("ok")
                    when {
                        o == null || id.isEmpty() ->
                            replyError(out, 400,
                                "结果正文不对：要 JSON 且带任务 id，未记录")
                        okValue !is Boolean ->
                            replyError(out, 400,
                                "结果必须带 ok（true/false）说明成败，未记录")
                        else -> {
                            val okBool = okValue as Boolean
                            val text = o.optString("text")
                            var found = false
                            MuseRelay.locked {
                                val arr = store.loadNodeInbox()
                                for (i in 0 until arr.length()) {
                                    val t = arr.optJSONObject(i)
                                        ?: continue
                                    if (t.optString("id") == id) {
                                        t.put("result", text.take(8000))
                                        t.put("resultOk", okBool)
                                        t.put("status",
                                            if (okBool) "已回传"
                                            else "执行失败")
                                        found = true
                                    }
                                }
                                if (found) store.saveNodeInbox(arr)
                            }
                            // id 不存在不新建假任务报成功
                            if (found) reply(out, 200,
                                JSONObject().put("ok", true)
                                    .put("id", id)
                                    .put("truncated",
                                        text.length > 8000)
                                    .toString())
                            else replyError(out, 404,
                                "没有这个任务（id 对不上），结果未记录")
                        }
                    }
                }
                method == "GET" && path == "/files" -> {
                    val dir = File(ctx.filesDir, "node-files").apply { mkdirs() }
                    val names = dir.listFiles()
                        ?.filter { !it.name.startsWith(".upload-") }
                        ?.map {
                            it.name + " (" + it.length() + "B)"
                        } ?: emptyList()
                    reply(out, 200, JSONObject().put("ok", true)
                        .put("files", JSONArray(names)).toString())
                }
                method == "POST" &&
                    (path == "/upload" || path == "/device/upload") -> {
                    var f = uploadFile
                    if (path == "/device/upload" && permDenied("files")) {
                        f?.delete()
                    } else if (f == null || f.length() == 0L ||
                        !uploadComplete) {
                        // 半截文件不算收到：以前断线/超时也回成功
                        f?.delete()
                        reply(out, 400, JSONObject().put("ok", false)
                            .put("error", "文件没传完整，未保存").toString())
                    } else if (!run {
                            // 原子提交：锁里选唯一名+改名，
                            // 并发同名上传不互相覆盖
                            val tempFile = f
                            val dir = uploadDir ?: tempFile.parentFile
                            val name = DeviceLink.safeName(
                                query["filename"] ?: "file")
                            synchronized(uploadLock) {
                                val dest = if (dir == null) null
                                    else DeviceLink.uniqueFile(dir, name)
                                // dest 是 uniqueFile 原子占下的空文件，
                                // 原子移动替换它即可（见 AtomicFileStore）
                                val moved = dest != null &&
                                    AtomicFileStore.moveAtomic(
                                        tempFile, dest)
                                if (moved && dest != null) {
                                    uploadFile = dest
                                    uploadTemp = null
                                    uploadCommitted = true
                                    f = dest
                                }
                                moved
                            }
                        }) {
                        f?.delete()
                        reply(out, 500, JSONObject().put("ok", false)
                            .put("error", "文件保存失败，未保存").toString())
                    } else {
                        val committed = uploadFile
                            ?: error("upload commit lost")
                        var exported = true
                        if (path == "/device/upload") {
                            exported =
                                DeviceLink.exportToDownloads(ctx, committed)
                            val from = hostDevice?.name ?: "对方设备"
                            DeviceLink.notify(ctx,
                                "「" + from + "」传来文件",
                                committed.name + if (exported)
                                    "（下载/Aperio互连）"
                                else "（已收到，但没导出到下载目录）")
                            MuseRelay.locked {
                                val arr = store.loadNodeInbox()
                                arr.put(JSONObject()
                                    .put("id", java.util.UUID
                                        .randomUUID().toString())
                                    .put("type", "file")
                                    .put("text", "「" + from + "」传来：" +
                                        committed.name)
                                    .put("status", "已收到")
                                    .put("at", System.currentTimeMillis()))
                                store.saveNodeInbox(arr)
                            }
                            runCatching {
                                com.xlm.aperiolite.data.DeviceChatStore.appendIncomingFile(
                                    ctx, hostDevice?.id ?: "legacy", committed
                                )
                            }.onFailure {
                                AppLog.swallowed("NodeServer.appendIncomingFile", it)
                            }
                        }
                        // 文件已原子提交到接收目录就算传输成功。导出到
                        // 公共下载目录是后续步骤，单独回报 exported=false；
                        // 否则发送端会把已收文件标成失败并重传出重复文件。
                        reply(out,  200,
                            JSONObject().put("ok", true)
                                .put("name", committed.name)
                                .put("size", committed.length())
                                .put("exported", exported)
                                .put("warning", if (exported) "" else
                                    "文件已收到并保存在 Aperio 私有互连目录，" +
                                    "但未能导出到下载目录")
                                .toString())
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
                    // 签名配对正文不带邀请码，领取核对验签时的码；
                    // 明文配对（降级）用正文里的码
                    val effectiveCode = inviteVerifiedSecret
                        .ifEmpty { code }
                    when {
                        inviteVerifiedSecret.isNotEmpty() &&
                            code.isNotEmpty() -> reply(out, 400,
                            JSONObject().put("ok", false).put("error",
                                "签名配对正文不能再带邀请码，未处理")
                                .toString())
                        now < pairLockUntil -> reply(out, 429,
                            JSONObject().put("ok", false).put("error",
                                "邀请码输错太多次，稍后再试（主机可刷新邀请码）")
                                .toString())
                        !DeviceLink.inviteValid(store) -> reply(out, 401,
                            JSONObject().put("ok", false).put("error",
                                "邀请码过期了，让对方刷新邀请码再连")
                                .toString())
                        inviteVerifiedSecret.isEmpty() &&
                            !constEq(code, store.deviceInviteCode) -> {
                            countInviteFail()
                            reply(out, 401, JSONObject().put("ok", false)
                                .put("error", "邀请码不对").toString())
                        }
                        peerId.isEmpty() -> reply(out, 400,
                            JSONObject().put("ok", false)
                                .put("error", "对方设备信息不全").toString())
                        else -> {
                            // 邀请码原子领取：校验+作废在同一把锁里，
                            // 两条并发请求拿同一邀请码只有一条能领走，
                            // 防一次邀请码发两张令牌
                            val claimed = synchronized(authLock) {
                                val cur = store.deviceInviteCode
                                if (cur.isEmpty() ||
                                    System.currentTimeMillis() >=
                                        store.deviceInviteExpiry ||
                                    !constEq(effectiveCode, cur)) false
                                else {
                                    store.deviceInviteCode = ""
                                    store.deviceInviteExpiry = 0
                                    pairFails = 0
                                    pairFailWindowStart = 0L
                                    true
                                }
                            }
                            if (!claimed) {
                                reply(out, 401, JSONObject()
                                    .put("ok", false).put("error",
                                        "邀请码已用过或过期了，让对方刷新邀请码再连")
                                    .toString())
                                return
                            }
                            // 同设备重连换新令牌、权限保留
                            val token = DeviceLink.newToken()
                            val existing = store.loadHostDevices()
                                .firstOrNull { it.id == peerId }
                            val expiresAt = now +
                                com.xlm.aperiolite.data
                                    .DEVICE_TOKEN_TTL_MS
                            val device = com.xlm.aperiolite.data.HostDevice(
                                peerId, peerName,
                                DeviceLink.newTokenHash(token),
                                // 新设备默认最小权限：三项全关，
                                // 主机在设备空间逐项开；重连保留原权限
                                existing?.files ?: false,
                                existing?.control ?: false,
                                existing?.sync ?: false,
                                existing?.pairedAt ?: now, now,
                                com.xlm.aperiolite.data.DeviceTokenHash
                                    .ALGO_DOMAIN_V2,
                                expiresAt)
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
                                .put("expiresAt", expiresAt)
                                .put("lanAuth", LanAuth.AUTH_HMAC)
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
                        .put("lanAuth", LanAuth.AUTH_HMAC)
                        .put("capabilities", JSONArray(DeviceLink.CAPS))
                        .toString())
                method == "POST" && path == "/device/command" -> {
                    if (permDenied("control")) {
                        // 控制权限拒绝也要进入被控端会话，避免主控只看到失败、
                        // 本机却没有任何请求记录。permDenied 已负责返回 403。
                        if (hostDevice != null) runCatching {
                            val denied = runCatching { JSONObject(body) }.getOrNull()
                            val deniedId = validRequestId(
                                denied?.optString("requestId").orEmpty())
                            val deniedKind = denied?.optString("kind")
                                ?.trim().orEmpty().ifBlank { "未识别指令" }
                            val deniedText = denied?.optString("text").orEmpty()
                            com.xlm.aperiolite.data.DeviceChatStore
                                .appendIncomingCommand(
                                    ctx, hostDevice!!.id, deniedId,
                                    deniedKind + if (deniedText.isBlank()) "" else " · " + deniedText,
                                    "执行失败：本机未授予主控「控制」权限"
                                )
                        }.onFailure {
                            AppLog.swallowed("NodeServer.commandDeniedReceipt", it)
                        }
                    } else {
                        val o = runCatching { JSONObject(body) }
                            .getOrNull()
                        val kind = o?.optString("kind")?.trim() ?: ""
                        if (o == null || kind.isEmpty()) {
                            replyError(out, 400,
                                "命令正文不对：要 JSON 且 kind 非空，未执行")
                        } else if (
                            !legacyOk &&
                            DeviceDialogController.requiresScreenControlPermission(kind) &&
                            !DeviceDialogController.isScreenControlAllowed(
                                ctx, hostDevice?.id ?: "legacy")
                        ) {
                            val deniedId = validRequestId(o.optString("requestId"))
                            runCatching {
                                com.xlm.aperiolite.data.DeviceChatStore
                                    .appendIncomingCommand(
                                        ctx, hostDevice?.id ?: "legacy", deniedId,
                                        kind + if (o.optString("text").isBlank()) "" else " · " + o.optString("text"),
                                        "执行失败：本机未允许此设备看屏/操控（默认关闭）"
                                    )
                            }.onFailure {
                                AppLog.swallowed("NodeServer.screenPermissionReceipt", it)
                            }
                            replyError(out, 403,
                                "本机未允许此设备看屏/操控（默认关闭），请在被控端设备对话页开启")
                        } else {
                            // requestId 去重回放：同号重试不重复执行
                            val requestId = validRequestId(
                                o.optString("requestId"))
                            val dedupKey = if (requestId.isEmpty()) ""
                                else "cmd|" +
                                    (hostDevice?.id ?: "legacy") +
                                    "|" + requestId
                            val digest = DeviceLink.sha256(
                                kind + "\n" + o.optString("text"))
                            val (claim, cached) =
                                dedupClaim(dedupKey, digest)
                            when (claim) {
                                DedupClaim.REPLAY ->
                                    reply(out, cached!!.code, cached.body)
                                DedupClaim.IN_PROGRESS -> replyError(
                                    out, 409,
                                    "同一请求正在处理，未重复执行；" +
                                        "稍后用同请求号重试看结果")
                                DedupClaim.CONFLICT -> replyError(
                                    out, 409,
                                    "请求号已用于不同命令，未执行；" +
                                        "换个请求号")
                                DedupClaim.CLAIMED -> {
                                    try {
                                        val callerId = hostDevice?.id ?: "legacy"
                                        val (ok, result) =
                                            DeviceLink.executeCommand(
                                                ctx, store,
                                                hostDevice?.name
                                                    ?: "对方设备",
                                                kind, o.optString("text"),
                                                peerId = callerId,
                                                requestId = requestId)
                                        // 被控端也写入同一设备会话：收到什么指令、实际执行结果如何。
                                        // 仅在首次 CLAIMED 执行后记录；同 requestId 重试走 REPLAY，不会重复入账。
                                        runCatching {
                                            com.xlm.aperiolite.data.DeviceChatStore
                                                .appendIncomingCommand(
                                                    ctx,
                                                    callerId,
                                                    requestId,
                                                    kind + if (o.optString("text").isBlank()) "" else " · " + o.optString("text"),
                                                    if (ok) "执行成功：$result" else "执行失败：$result"
                                                )
                                        }.onFailure {
                                            AppLog.swallowed("NodeServer.commandReceipt", it)
                                        }
                                        val replyFile = DeviceDialogController
                                            .consumePendingReplyFile(requestId)
                                        var finalResult = result
                                        if (ok && replyFile != null && replyFile.exists()) {
                                            val callerPeer = store.loadPeerDevices()
                                                .firstOrNull { it.id == callerId }
                                            if (callerPeer != null) {
                                                // 必须等待图片实际上传完成再返回命令回执。
                                                // 以前 fire-and-forget 会先显示成功，图片可能稍后失败，
                                                // 用户只看到文件名/数字，无法判断画面是否真的到达。
                                                val (imageSent, imageReceipt) = DeviceLink.uploadFile(
                                                    ctx, store, callerPeer,
                                                    android.net.Uri.fromFile(replyFile)
                                                )
                                                finalResult = if (imageSent) {
                                                    "$result（画面原图已回传到本设备会话）"
                                                } else {
                                                    "$result（截屏已生成，但图片回传失败：$imageReceipt）"
                                                }
                                            } else {
                                                finalResult = "$result（截屏已生成，但找不到发起设备的有效连接，图片未回传）"
                                            }
                                            replyFile.delete()
                                        }
                                        val code = if (ok) 200 else 400
                                        val respBody = JSONObject()
                                            .put("ok", ok)
                                            .put(if (ok) "result"
                                                else "error", finalResult)
                                            .put("requestId", requestId)
                                            .toString()
                                        dedupComplete(dedupKey, digest,
                                            code, respBody)
                                        reply(out, code, respBody)
                                    } catch (e: Exception) {
                                        dedupAbandon(dedupKey, digest)
                                        throw e
                                    }
                                }
                            }
                        }
                    }
                }
                method == "GET" && path == "/device/files" -> {
                    if (!permDenied("files")) {
                        val dir = DeviceLink.receivedDir(ctx)
                        val arr = JSONArray()
                        (dir.listFiles()
                            ?.filter { !it.name.startsWith(".upload-") }
                            ?.sortedByDescending {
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
                            // 签名请求先流式预哈希（≤50MB），正文
                            // 哈希进响应签名，客户端下完核对防换文件；
                            // 明文降级不多付这次 IO，只明标降级
                            val fileHash = if (respAuth.get()
                                    ?.verified == null) ""
                            else {
                                val digest = LanAuth.BodyDigest()
                                f.inputStream().use { input ->
                                    val buf = ByteArray(64 * 1024)
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        digest.update(buf, 0, n)
                                    }
                                }
                                digest.hex()
                            }
                            // 流式发，不把 50MB 整包读进内存
                            val head = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/octet-stream\r\n" +
                                "Content-Disposition: attachment; " +
                                "filename*=UTF-8''" +
                                java.net.URLEncoder.encode(f.name, "UTF-8") +
                                "\r\n" +
                                (if (fileHash.isEmpty()) ""
                                 else LanAuth.H_BODY_SHA256 + ": " +
                                     fileHash + "\r\n") +
                                authResponseHeaders(200, fileHash) +
                                "Content-Length: ${f.length()}" +
                                "\r\nConnection: close\r\n\r\n"
                            writeGuarded {
                                out.write(head.toByteArray())
                            }
                            // 分块写、每块挂看门狗：对方不读就断，
                            // 不无限占线程；慢但在读的照常传完
                            f.inputStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    writeGuarded { out.write(buf, 0, n) }
                                }
                            }
                            writeGuarded { out.flush() }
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
                                    .put("truncated",
                                        text.length > 8000)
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
                                val rawText = o.optString("text")
                                val text = rawText.take(8000)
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
                                    val back = runCatching {
                                        cm.primaryClip
                                            ?.takeIf { it.itemCount > 0 }
                                            ?.getItemAt(0)
                                            ?.coerceToText(ctx)?.toString()
                                    }.getOrNull()
                                    if (back != text) {
                                        reply(out, 400, JSONObject()
                                            .put("ok", false)
                                            .put("error",
                                                "剪贴板写入后回读不到" +
                                                    "（系统限制），未确认同步")
                                            .toString())
                                    } else {
                                        DeviceLink.notify(ctx,
                                            "剪贴板已同步",
                                            "来自「" + from +
                                                "」，可直接粘贴")
                                        reply(out, 200, JSONObject()
                                            .put("ok",
                                                rawText.length <= 8000)
                                            .put("truncated",
                                                rawText.length > 8000)
                                            .toString())
                                    }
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
                                    // requestId 去重：同号重试不重复
                                    // 通知/入队，直接回放成功
                                    val requestId = validRequestId(
                                        o.optString("requestId"))
                                    val dedupKey =
                                        if (requestId.isEmpty()) ""
                                        else "sync-text|" +
                                            (hostDevice?.id ?: "legacy") +
                                            "|" + requestId
                                    val digest =
                                        DeviceLink.sha256(text)
                                    val (claim, cached) =
                                        dedupClaim(dedupKey, digest)
                                    if (claim == DedupClaim.REPLAY) {
                                        reply(out, cached!!.code,
                                            cached.body)
                                    } else if (claim ==
                                        DedupClaim.IN_PROGRESS) {
                                        replyError(out, 409,
                                            "同一请求正在处理，" +
                                                "未重复发送")
                                    } else if (claim ==
                                        DedupClaim.CONFLICT) {
                                        replyError(out, 409,
                                            "请求号已用于不同内容，" +
                                                "未发送；换个请求号")
                                    } else {
                                      try {
                                        DeviceLink.notify(ctx,
                                            "来自「" + from + "」", text)
                                        MuseRelay.locked {
                                            val arr =
                                                store.loadNodeInbox()
                                            arr.put(JSONObject()
                                                // 入队 id 必须全局唯一：
                                                // 请求号只在单设备内去重，
                                                // 两台设备同号会撞 id
                                                .put("id",
                                                    java.util.UUID
                                                        .randomUUID()
                                                        .toString())
                                                .put("requestId",
                                                    requestId)
                                                .put("type", "device-msg")
                                                .put("text", "「" + from +
                                                    "」：" + text)
                                                .put("status", "已收到")
                                                .put("at", System
                                                    .currentTimeMillis()))
                                            store.saveNodeInbox(arr)
                                        }
                                        runCatching {
                                            com.xlm.aperiolite.data.DeviceChatStore.appendIncomingText(
                                                ctx, hostDevice?.id ?: "legacy", requestId, text
                                            )
                                        }.onFailure {
                                            AppLog.swallowed("NodeServer.appendIncomingText", it)
                                        }
                                        val respBody = JSONObject()
                                            .put("ok", true)
                                            .put("requestId", requestId)
                                            .toString()
                                        dedupComplete(dedupKey, digest,
                                            200, respBody)
                                        reply(out, 200, respBody)
                                      } catch (e: Exception) {
                                        dedupAbandon(dedupKey, digest)
                                        throw e
                                      }
                                    }
                                }
                            }
                            "favorites-shortcuts" -> {
                                val data = o.optJSONObject("data")
                                if (data == null) {
                                    reply(out, 400, JSONObject()
                                        .put("ok", false)
                                        .put("error",
                                            "同步数据不对，未合并")
                                        .toString())
                                } else {
                                val (fav, sc) = DeviceLink
                                    .mergeFavoritesShortcuts(store, data)
                                reply(out, 200, JSONObject().put("ok", true)
                                    .put("result", "对方新增收藏 " + fav +
                                        "、快捷 " + sc).toString())
                                }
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
            // 没回复过就明回 500，不让对方干等到超时还以为成功
            if (replied.get() != true) runCatching {
                replyError(client.getOutputStream(), 500,
                    "处理失败，未执行")
            }.onFailure { AppLog.swallowed("NodeServer", it) }
        } finally {
            // 未提交的上传临时文件必删、配额预留必释放
            if (!uploadCommitted) runCatching { uploadTemp?.delete() }.onFailure { AppLog.swallowed("NodeServer", it) }
            releaseUpload(uploadDir, uploadReservedBytes)
            currentClient.remove()
            replied.remove()
            respAuth.remove()
            try { client.close() } catch (e: Exception) { AppLog.swallowed("NodeServer", e) }
        }
    }
}
