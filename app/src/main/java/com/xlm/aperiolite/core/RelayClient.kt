package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Altare 直通中转客户端（长轮询，替代队列轮询当主通道）。
 *
 * Muse POST /cmd 发指令，本机 GET /poll?timeout=25 长轮询挂着，
 * 有指令立刻返回（秒级送达，不再等 GitHub 队列同步的十几秒）；
 * 指令原样进收件箱走 ApCommand 现有执行层（闸门/防重放账本/
 * 过期/停止全不变），终局回执 POST /receipt 直推中转，
 * Muse 长轮询秒收。GitHub 加密队列轮询保留当兜底：
 * 中转断线/鉴权失败时指令仍能从队列进来，同 id 只执行一次，
 * 两条通道撞车不重复办。
 *
 * 鉴权：配对密钥 HMAC-SHA256 签名（算法见 RelaySign，
 * 与中转 relay.py / ap_command.py 三方一致），密钥不发出；
 * 中转只见指令明文（HTTPS 由 Altare 反代），所以指令里
 * 不放密钥类参数的规矩不变。没配对只睡不连；断线指数
 * 退避 2→60 秒；进程被杀就停，靠悬浮球/唤醒服务保进程，
 * 不加前台服务。后台线程调用。
 */
object RelayClient {
    const val BASE = "https://ap-relay.go.altare.global"
    const val POLL_PATH = "/poll?timeout=25"
    const val RECEIPT_PATH = "/receipt"

    /**
     * 长轮询响应上限：一条指令 JSON 正常几 KB，256KB 绰绰
     * 有余。以前 body.string() 无限读，中转被攻破/填错地址
     * 回一个超大或慢速无限响应能在读超时前撑爆内存；超限
     * 整条丢弃并退避，不进收件箱、不执行。
     */
    internal const val MAX_POLL_BYTES = 256L * 1024

    private val started = AtomicBoolean(false)

    /** 启动长轮询线程（单飞，重复调无副作用）。 */
    fun ensureStarted(ctx: Context) {
        if (!started.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        AppExecutors.newDaemonThread("ap-relay-poll") {
            val store = Store(appCtx)
            // 读超时 35 秒 > 长轮询 25 秒：服务端 204 前不误判死；
            // 半开连接靠 SharedHttp 的 ping 探活早发现
            val client = SharedHttp.client(
                connectSec = 15, readSec = 35,
                writeSec = 10, callSec = 0)
            var failStreak = 0
            while (true) {
                // Retired Muse pairing codes must not keep the legacy HMAC relay alive.
                val secret = if (MuseRelay.hasPairing(store))
                    runCatching { store.museRelaySecret }.getOrDefault("") else ""
                if (secret.length < 12) {
                    sleepQuiet(30_000L)
                    continue
                }
                try {
                    val req = signedRequest(
                        secret, "GET", POLL_PATH, ByteArray(0))
                    client.newCall(req).execute().use { resp ->
                        when (resp.code) {
                            200 -> {
                                val text = SharedHttp.limited(
                                    resp, MAX_POLL_BYTES)
                                if (text == null) {
                                    // 超限不执行、退避再挂，
                                    // 防对端连发大响应紧循环
                                    failStreak++
                                    AppLog.log("直通中转",
                                        "指令超过256KB，已丢弃未执行")
                                } else {
                                    failStreak = 0
                                    if (text.isNotBlank()) {
                                        handleCommand(appCtx,
                                            store, secret, text)
                                    }
                                }
                            }
                            204 -> failStreak = 0 // 超时无指令，立刻再挂
                            401 -> {
                                // 密钥对不上/时钟差太多：重试没用，
                                // 拉长间隔，队列兜底照常工作
                                failStreak = 6
                                AppLog.log("直通中转",
                                    "鉴权失败（401），队列兜底中")
                            }
                            else -> failStreak++
                        }
                    }
                } catch (_: Exception) {
                    failStreak++
                }
                if (failStreak > 0) {
                    sleepQuiet(RelayWake.reconnectDelayMs(failStreak))
                }
            }
        }.apply { start() }
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun signedRequest(secret: String, method: String,
                              path: String, body: ByteArray): Request {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val sig = RelaySign.sign(secret, method, path, ts, nonce, body)
        val b = Request.Builder()
            .url(BASE + path)
            .header("X-AP-Timestamp", ts)
            .header("X-AP-Nonce", nonce)
            .header("X-AP-Signature", sig)
        if (method == "POST") {
            b.post(body.toRequestBody(
                "application/json; charset=utf-8".toMediaType()))
        }
        return b.build()
    }

    /**
     * 收到一条指令：进收件箱（同 id 已在就不重复进，终局的
     * 直接把已有回执再推一次——上次回执没推成功中转才会重投），
     * 走 ApCommand.processPending 真执行，终局回执推回中转。
     * 执行可能被队列通道抢先（同 id），processPending 的并发
     * 守卫 + 已执行账本保证只办一次，这里等到终局再推回执。
     */
    private fun handleCommand(ctx: Context, store: Store,
                              secret: String, text: String) {
        val task = runCatching { JSONObject(text) }.getOrNull() ?: return
        val id = task.optString("id")
        if (id.isEmpty() || task.optString("type") != ApCommand.TYPE) {
            return
        }
        MuseRelay.locked {
            val inbox = store.loadNodeInbox()
            var exists = false
            for (i in 0 until inbox.length()) {
                if (inbox.optJSONObject(i)?.optString("id") == id) {
                    exists = true; break
                }
            }
            if (!exists) {
                if (!task.has("status")) {
                    task.put("status", ApCommand.STATUS_PENDING)
                }
                inbox.put(task)
                store.saveNodeInbox(inbox)
            }
        }
        runCatching { ApCommand.processPending(ctx, store) }.onFailure { AppLog.swallowed("RelayClient", it) }
        // 等终局：自己刚执行完立刻就是终局；被队列通道抢先
        // 执行时等它写完（上限约 5 分钟，工具再慢也够，
        // 超了回执走队列同步，Muse 侧队列兜底能读到）
        var waited = 0L
        while (true) {
            val cur = findTask(store, id)
            if (cur != null &&
                cur.optString("status") in ApCommand.TERMINAL) {
                postReceipt(store, secret, cur)
                return
            }
            if (cur == null || waited >= 300_000L) return
            sleepQuiet(500L)
            waited += 500L
            // 执行线程可能刚释放守卫而指令还待执行，补推一把
            if (waited % 10_000L == 0L) {
                runCatching { ApCommand.processPending(ctx, store) }.onFailure { AppLog.swallowed("RelayClient", it) }
            }
        }
    }

    private fun findTask(store: Store, id: String): JSONObject? {
        val inbox = store.loadNodeInbox()
        for (i in 0 until inbox.length()) {
            val t = inbox.optJSONObject(i) ?: continue
            if (t.optString("id") == id) return t
        }
        return null
    }

    /** 确认后终局回执直推（ApCommand 确认执行完调用）。 */
    fun pushReceipt(store: Store, task: JSONObject) {
        val secret = runCatching { store.museRelaySecret }
            .getOrDefault("")
        if (secret.length >= 12) postReceipt(store, secret, task)
    }

    /** 回执直推中转，失败重试 3 次；再失败靠队列同步兜底。 */
    private fun postReceipt(store: Store, secret: String,
                            task: JSONObject) {
        val body = RelaySign.receiptOf(task).toString()
            .toByteArray(Charsets.UTF_8)
        val client = SharedHttp.client(
            connectSec = 10, readSec = 10,
            writeSec = 10, callSec = 0)
        repeat(3) { attempt ->
            val ok = runCatching {
                val req = signedRequest(
                    secret, "POST", RECEIPT_PATH, body)
                client.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (ok) return
            if (attempt < 2) sleepQuiet(2_000L shl attempt)
        }
        AppLog.log("直通中转", "回执直推失败，走队列同步兜底")
    }
}

/**
 * 中转签名与回执形状纯逻辑（可单测）：与 relay.py 的 sign()
 * 和 ap_command.py 的 relay_headers() 逐字一致——签名串
 * METHOD\nPATH(含query)\nTIMESTAMP\nNONCE\nBODY，HMAC-SHA256 hex。
 */
object RelaySign {
    fun sign(secret: String, method: String, path: String,
             ts: String, nonce: String, body: ByteArray): String {
        val head = "$method\n$path\n$ts\n$nonce\n"
            .toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(
            secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update(head)
        val digest = mac.doFinal(body)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 从收件箱终局任务抽回执：Muse 侧按队列任务同形状读
     * （status/result/receipts/三时间戳），两条通道回执一致。
     */
    fun receiptOf(task: JSONObject): JSONObject {
        val r = JSONObject()
            .put("id", task.optString("id"))
            .put("type", ApCommand.TYPE)
            .put("status", task.optString("status"))
            .put("result", task.optString("result"))
            .put("at", task.optLong("at"))
        task.optJSONArray("receipts")?.let { r.put("receipts", it) }
        for (k in listOf("receivedAt", "finishedAt", "executedAt",
            "verifiedAt", "receiptStage")) {
            if (task.has(k)) r.put(k, task.opt(k))
        }
        return r
    }
}
