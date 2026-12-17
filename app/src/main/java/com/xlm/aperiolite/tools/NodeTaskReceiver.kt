package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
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

/** 旧手机节点定时任务：到点把命令发给节点 /task，失败只记日志不假装。 */
class NodeTaskReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")?.take(500) ?: return
        // 网络最长等 30 秒，远超广播超时：8 秒兜底先放行，
        // 发送在共享池里继续，不等系统先 finish 再崩第二次
        val finisher = goAsync().onceFinisher()
        AppExecutors.launch("node-task") {
            try {
                val store = Store(ctx)
                val addr = store.pcAddress.trim()
                // 地址只认 主机:端口，防 @ 把连接码发到别的地址
                if (com.xlm.aperiolite.core.DeviceLink
                        .isValidPeerAddress(addr)) {
                    val client = SharedHttp.base.newBuilder()
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(20, TimeUnit.SECONDS).build()
                    val body = JSONObject().put("cmd", cmd).toString()
                        .toRequestBody("application/json".toMediaType())
                    val rb = Request.Builder()
                        .url("http://$addr/task").post(body)
                    if (store.pcPairCode.isNotEmpty()) {
                        rb.header("X-AP2-Pair-Code", store.pcPairCode)
                    }
                    client.newCall(rb.build()).execute().use { resp ->
                        if (!resp.isSuccessful)
                            AppLog.log("节点任务",
                                "节点返回 " + resp.code + "，命令未送达")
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
