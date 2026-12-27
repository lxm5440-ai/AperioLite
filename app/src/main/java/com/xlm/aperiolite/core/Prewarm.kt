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
    private val last = HashMap<String, Long>()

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
        val prev = last[origin]
        if (prev != null && now - prev < MIN_GAP_MS) return false
        last[origin] = now
        return true
    }

    fun warm(baseUrl: String) {
        val origin = originOf(baseUrl) ?: return
        if (!due(origin, System.currentTimeMillis())) return
        val client = SharedHttp.client(
            connectSec = 8, readSec = 8, writeSec = 8, callSec = 10)
        client.newCall(Request.Builder().url(origin).head().build())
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
