package com.xlm.aperiolite.core

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * 全应用共用一个 OkHttp 连接池和调度器。
 *
 * 以前每处都 `OkHttpClient.Builder()` 新建：每次都新开连接池和线程池，
 * 同一台服务器（智谱/GitHub/必应）反复 TLS 握手，慢且费电，线程还越攒越多。
 * 现在各处用 `SharedHttp.base.newBuilder()` 只改自己的超时，
 * 连接池/调度器与 base 共享（OkHttp newBuilder 语义），已建好的
 * HTTPS 连接直接复用，第二次请求省掉握手。
 */
object SharedHttp {
    val base: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 8
        })
        // 长流式回复时定期探活，死连接早发现早断，不傻等 readTimeout
        .pingInterval(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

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
}
