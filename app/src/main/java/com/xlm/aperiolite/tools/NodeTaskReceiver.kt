package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.LanAuth
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.onceFinisher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xlm.aperiolite.data.Store
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 旧手机节点定时任务：到点把命令发给节点 /task，失败只记日志不假装。
 * 鉴权走 LanAuth HMAC 签名（连接码派生密钥、时间窗防重放），
 * 连接码原文不上网，成功回包还要响应验签；对方不支持签名
 * 就记日志明说，不降级发明文码。 */
class NodeTaskReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        ServiceGuard.guardUnit("NodeTaskReceiver") {
            onReceiveInner(ctx, intent)
        }
    }

    private fun onReceiveInner(ctx: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")?.take(500) ?: return
        // 网络最长等 30 秒，远超广播超时：8 秒兜底先放行，
        // 发送在共享池里继续，不等系统先 finish 再崩第二次
        val finisher = goAsync().onceFinisher()
        AppExecutors.launch("node-task") {
            try {
                val store = Store(ctx)
                val addr = store.pcAddress.trim()
                // 地址只认 主机:端口，防 @ 把连接码发到别的地址
                if (store.pcPairCode.length < 6) {
                    AppLog.log("节点任务",
                        "连接码至少 6 位才能签名发送，命令未发送")
                } else if (com.xlm.aperiolite.core.DeviceLink
                        .isValidPeerAddress(addr)) {
                    val client = SharedHttp.base.newBuilder()
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(20, TimeUnit.SECONDS).build()
                    val bodyBytes = JSONObject().put("cmd", cmd)
                        .toString().toByteArray(Charsets.UTF_8)
                    val nonce = LanAuth.newNonce()
                    val rb = Request.Builder()
                        .url("http://$addr/task")
                        .post(bodyBytes.toRequestBody(
                            "application/json".toMediaType()))
                    LanAuth.headers(store.pcPairCode,
                        LanAuth.MODE_PAIR, "POST", "/task",
                        LanAuth.bodySha256Hex(bodyBytes),
                        nonce = nonce)
                        .forEach { (k, v) -> rb.header(k, v) }
                    client.newCall(rb.build()).execute().use { resp ->
                        val respBytes = resp.peekBody(4097).bytes()
                        val sig = resp.header(
                            LanAuth.H_RESPONSE_SIGNATURE)
                        val sigOk = sig != null &&
                            respBytes.size <= 4096 &&
                            LanAuth.verifyResponse(store.pcPairCode,
                                LanAuth.MODE_PAIR, "POST", "/task",
                                nonce, resp.code,
                                LanAuth.bodySha256Hex(respBytes), sig)
                        when {
                            !resp.isSuccessful -> AppLog.log("节点任务",
                                "节点返回 " + resp.code +
                                    "，命令未送达（对方版本太旧" +
                                    "不支持签名鉴权时也会这样）")
                            !sigOk -> AppLog.log("节点任务",
                                "节点回执签名不对或没签名，" +
                                    "未确认送达")
                            else -> Unit // 验签通过，送达确认
                        }
                    }
                } else {
                    AppLog.log("节点任务", "节点地址无效，命令未发送")
                }
            } catch (e: Exception) {
                AppLog.log("节点任务", "发送失败：" +
                    e.javaClass.simpleName)
            } finally {
                finisher.finish()
            }
        }
    }
}
