package com.xlm.aperiolite.core

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 全应用共用一个 OkHttp 连接池和调度器。
 *
 * 以前每处都 `OkHttpClient.Builder()` 新建：每次都新开连接池和线程池，
 * 同一台服务器（智谱/GitHub/必应）反复 TLS 握手，慢且费电，线程还越攒越多。
 * 现在各处用 [client] 按超时取派生客户端：派生自 [base] 的
 * `newBuilder()` 本就与 base 共享连接池和调度器（OkHttp 语义），
 * 已建好的 HTTPS 连接直接复用，第二次请求省掉握手；再按超时参数
 * 缓存派生结果，同一组超时只建一次 client，不再每请求反复
 * newBuilder().build() 攒一堆等价对象。
 */
object SharedHttp {
    /**
     * 带密钥/令牌的请求头。OkHttp 跨主机重定向只自动摘
     * Authorization，x-goog-api-key、设备令牌这类自定义头
     * 会原样跟到新主机——接口被攻破/填错地址回一个 302，
     * 密钥就漏给第三方。下面两个拦截器堵这条：
     * 应用拦截器记下原始来源（scheme/host/port），网络拦截器
     * 每一跳核对：跨源（或 https 降 http）时 GET/HEAD 摘掉
     * 全部敏感头再跟（GitHub 下载跳 CDN 这类正常场景不受影响），
     * 带正文的方法直接拒绝跟随——正文（提示词/队列内容）也不许
     * 被重定向送到别的源。派生客户端都继承 base 的拦截器，
     * 各调用点不用各自处理。
     */
    private val SENSITIVE_HEADERS = setOf(
        "authorization", "proxy-authorization", "cookie",
        "x-goog-api-key", "x-api-key", "api-key",
        "x-auth-token", "x-access-token", "auth-token",
        "x-ap2-pair-code", "x-ap2-device-token", "x-ap2-queue",
        // 局域网签名头不是秘密，但跨源重定向带过去只会让对方
        // 拿到可重放形状的请求头，一并摘/拒（见 LanAuth）
        "x-ap2-auth-version", "x-ap2-auth-mode", "x-ap2-timestamp",
        "x-ap2-nonce", "x-ap2-body-sha256", "x-ap2-signature",
        "x-ap2-signature-alt")

    fun isSensitiveHeader(name: String): Boolean =
        name.lowercase() in SENSITIVE_HEADERS

    /** 目标与原始来源不同源、或 https 降级 http：敏感头必须摘/拒。 */
    fun redirectLeavesOrigin(
        originScheme: String, originHost: String, originPort: Int,
        target: HttpUrl
    ): Boolean =
        !target.host.equals(originHost, ignoreCase = true) ||
            target.port != originPort ||
            (originScheme.equals("https", ignoreCase = true) &&
                !target.scheme.equals("https", ignoreCase = true)) ||
            !target.scheme.equals(originScheme, ignoreCase = true)

    private class OriginTag(
        val scheme: String, val host: String, val port: Int)

    private val tagOrigin = Interceptor { chain ->
        val req = chain.request()
        val hasSensitive = req.headers.names().any { isSensitiveHeader(it) }
        if (!hasSensitive) chain.proceed(req)
        else chain.proceed(req.newBuilder()
            .tag(OriginTag::class.java,
                OriginTag(req.url.scheme, req.url.host, req.url.port))
            .build())
    }

    private val guardRedirect = Interceptor { chain ->
        val req = chain.request()
        val origin = req.tag(OriginTag::class.java)
        if (origin == null ||
            !redirectLeavesOrigin(origin.scheme, origin.host,
                origin.port, req.url)) {
            chain.proceed(req)
        } else if (req.method == "GET" || req.method == "HEAD") {
            val clean = req.newBuilder()
            SENSITIVE_HEADERS.forEach { clean.removeHeader(it) }
            chain.proceed(clean.build())
        } else {
            throw IOException(
                "带密钥的请求被重定向到别的地址，已拒绝跟随，密钥未外发")
        }
    }

    val base: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(tagOrigin)
        .addNetworkInterceptor(guardRedirect)
        .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 40
            maxRequestsPerHost = 10
        })
        // 长流式回复时定期探活，死连接早发现早断，不傻等 readTimeout
        .pingInterval(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 派生客户端缓存键：一组超时参数（秒）对应一个 client。 */
    private data class TimeoutKey(
        val connectSec: Long, val readSec: Long,
        val writeSec: Long, val callSec: Long
    )

    // 派生缓存上限：超时参数组合再多也只留最近 MAX_DERIVED 个，
    // 以前无界 ConcurrentHashMap，参数被反复变着传能一直涨
    private const val MAX_DERIVED = 16
    private val derived = object :
        LinkedHashMap<TimeoutKey, OkHttpClient>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<TimeoutKey, OkHttpClient>
        ): Boolean = size > MAX_DERIVED
    }

    /**
     * 超时统一表（秒）：各场景只从这里取命名预设，不再各处
     * newBuilder 各设一套魔法数字。数值与原来一致，只收拢；
     * 新场景先在这里加一行再用。证书锁定不做：接口地址是用户
     * 自选的各家 API，锁证书会在对方轮换证书时把聊天锁死，
     * https + host 精确校验（HostGuard）是这边的取舍。
     * 格式：connect/read/write/call（call=0 不设整请求上限）。
     */
    object Timeouts {
        /** 普通模型聊天/流式：慢模型首字慢也不断。 */
        val CHAT = longArrayOf(15, 120, 30, 0)
        /** 快失败聊天/首字探测：缩短连接与读超时，便于配合 ModelRouter 冷却切换。 */
        val CHAT_FAST_FAIL = longArrayOf(8, 30, 20, 45)
        /** 选工具小模型短请求：挂聊天路径，最多等 12 秒。 */
        val ROUTER = longArrayOf(8, 12, 10, 12)
        /** 能力检测小请求。 */
        val PROBE = longArrayOf(15, 45, 20, 60)
        /** 共享设备中转（含附件上传，写放宽）。 */
        val RELAY = longArrayOf(15, 60, 120, 180)
        /** 生成图片/视频提交（服务端受理慢，给足）。 */
        val MEDIA = longArrayOf(15, 120, 30, 180)
        /** 视频任务轮询查询：小请求短超时，查一次挂住不许
         *  占满 10 分钟轮询窗，超时算一次网络失败接着查。 */
        val MEDIA_POLL = longArrayOf(10, 20, 10, 25)
        /** 生成结果下载（大文件，给足 10 分钟整请求）。 */
        val MEDIA_DOWNLOAD = longArrayOf(15, 120, 30, 600)
        /** 更新包下载（断点续传，读放宽）。 */
        val UPDATE = longArrayOf(15, 120, 30, 0)
        /** 局域网电脑命令：连接 2 秒快失败落中转；读等 75 秒，
         *  覆盖电脑端最长命令（shell/朗读 60 秒），不然命令
         *  还在跑手机先报未确认。 */
        val LAN_PC = longArrayOf(2, 75, 30, 90)
        /** PC 自然语言模型对话：模型可能连续调用工具，给完整推理回执更长等待窗。 */
        val LAN_PC_CHAT = longArrayOf(2, 180, 30, 210)
    }

    /** 按命名预设取共享派生客户端。 */
    fun client(preset: LongArray): OkHttpClient = client(
        connectSec = preset[0], readSec = preset[1],
        writeSec = preset[2], callSec = preset[3])

    /**
     * 按超时取共享派生客户端（秒）。连接池/调度器与 [base] 共享，
     * 同参数反复调用返回同一个 client，可放心在每请求处直接取。
     * [callSec] 为整次调用上限，0 表示不设（与 OkHttp 语义一致）；
     * 其余超时至少 1 秒，传 0/负数按 1 秒兜底不抛异常。
     */
    fun client(
        connectSec: Long = 15, readSec: Long = 60,
        writeSec: Long = 30, callSec: Long = 0
    ): OkHttpClient {
        val key = TimeoutKey(
            connectSec.coerceAtLeast(1), readSec.coerceAtLeast(1),
            writeSec.coerceAtLeast(1), callSec.coerceAtLeast(0))
        synchronized(derived) {
            derived[key]?.let { return it }
            val built = base.newBuilder()
                .connectTimeout(key.connectSec, TimeUnit.SECONDS)
                .readTimeout(key.readSec, TimeUnit.SECONDS)
                .writeTimeout(key.writeSec, TimeUnit.SECONDS)
                .callTimeout(key.callSec, TimeUnit.SECONDS)
                .build()
            derived[key] = built
            return built
        }
    }

    /**
     * 限长读响应体：最多读 maxBytes+1 字节，超限返回 null。
     * 以前多处 body.string() 先把整个响应读进内存再 take() 截断，
     * 大响应/慢速无限响应能在超时前撑爆内存。peekBody 只缓冲
     * 上限大小，调用方仍在 use{} 里关响应。
     */
    fun limited(resp: Response, maxBytes: Long): String? {
        val body = resp.body ?: return null
        if (body.contentLength() > maxBytes) return null
        val bytes = resp.peekBody(maxBytes + 1).bytes()
        return if (bytes.size > maxBytes) null
            else String(bytes, Charsets.UTF_8)
    }

    /** 限长读并截断（脚本/搜索这类只要前一段的场景）。 */
    fun limitedTruncate(resp: Response, maxBytes: Long): String =
        resp.peekBody(maxBytes).string()

    /** 当前共享连接池状态：(总连接数, 空闲可复用连接数)。 */
    fun connectionStats(): Pair<Int, Int> {
        val pool = base.connectionPool
        return pool.connectionCount() to pool.idleConnectionCount()
    }
}
