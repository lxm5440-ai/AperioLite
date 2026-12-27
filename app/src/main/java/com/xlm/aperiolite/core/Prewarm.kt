package com.xlm.aperiolite.core

import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * 按需预热：只对模型接口的根路径发一个 HEAD，提前完成 DNS/TCP/TLS。
 * 不带密钥、不带正文、不调模型，不产生模型费用。
 * 连接留在 SharedHttp 共享池，紧接着的聊天请求可直接复用。
 */
object Prewarm {
    /** 同一来源的最短间隔；服务端常在一分钟左右回收空闲连接。 */
    private const val MIN_GAP_MS = 45_000L
    /** 预热记录上限，防止长运行进程无限积累来源键。 */
    private const val MAX_TRACKED_ORIGINS = 24
    /** 单次批量预热上限，避免回前台瞬间发过多探测。 */
    private const val MAX_BATCH_WARM = 3
    // 访问顺序 LRU：即使短时间切换大量自定义 API 地址，
    // 也严格限制记录数；旧实现只在 size>上限时清理过期项，
    // 若所有记录都新鲜，集合仍会持续增长。
    private val last = object :
        LinkedHashMap<String, Long>(MAX_TRACKED_ORIGINS, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Long>
        ): Boolean = size > MAX_TRACKED_ORIGINS
    }

    /** 只保留 scheme://host:port/，路径和查询参数（可能含密钥）一律丢掉。 */
    fun originOf(baseUrl: String): String? {
        val u = baseUrl.trim().toHttpUrlOrNull() ?: return null
        if (!u.isHttps) return null
        return u.newBuilder().username("").password("")
            .encodedPath("/").query(null).fragment(null)
            .build().toString()
    }

    @Synchronized
    private fun due(origin: String, now: Long): Boolean {
        if (last.size > MAX_TRACKED_ORIGINS) {
            val it = last.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value >= MIN_GAP_MS) it.remove()
            }
        }
        val prev = last[origin]
        if (prev != null && now - prev < MIN_GAP_MS) return false
        last[origin] = now
        return true
    }

    /** 批量去重预热多个模型接口（如主模型 + 备用候选），自动限流。 */
    fun warmAll(baseUrls: Collection<String>) {
        val seen = LinkedHashSet<String>()
        for (url in baseUrls) {
            val origin = originOf(url) ?: continue
            if (seen.add(origin)) {
                warm(origin)
                if (seen.size >= MAX_BATCH_WARM) break
            }
        }
    }

    fun warm(baseUrl: String) {
        val origin = originOf(baseUrl) ?: return
        if (!due(origin, System.currentTimeMillis())) return
        val client = SharedHttp.client(
            connectSec = 8, readSec = 8, writeSec = 8, callSec = 10)
        client.newCall(
            Request.Builder()
                .url(origin)
                .header("Connection", "keep-alive")
                .head()
                .build()
        )
            .enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    AppLog.log("Prewarm", "预热失败：" + e.javaClass.simpleName)
                }

                // 401/404 都算成功：要的只是连接
                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
    }
}
