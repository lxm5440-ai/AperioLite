package com.xlm.aperiolite.core

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * 单次模型请求的分段计时，只记耗时和长度，不记地址、密钥、正文。
 * 每个请求用一个新实例。
 */
class NetTiming(private val note: String) : EventListener() {
    private var start = 0L
    private var connectAt = 0L
    private var connectMs = -1L
    private var connectionMs = -1L
    private var protocol = ""

    private fun now() = System.nanoTime() / 1_000_000L

    override fun callStart(call: Call) {
        start = now()
    }

    override fun connectStart(
        call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy
    ) {
        connectAt = now()
    }

    override fun connectEnd(
        call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy,
        protocol: okhttp3.Protocol?
    ) {
        connectMs = now() - connectAt
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        connectionMs = now() - start
        protocol = connection.protocol().toString()
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        AppLog.log("NetTiming",
            (if (connectMs < 0) "连接复用" else "新建连接 握手${connectMs}ms") +
                " 拿到连接${connectionMs}ms 响应头${now() - start}ms " +
                "$protocol HTTP${response.code} $note")
    }

    override fun callFailed(call: Call, ioe: IOException) {
        AppLog.log("NetTiming",
            "失败 ${now() - start}ms ${ioe.javaClass.simpleName} $note")
    }
}
