package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog
import org.json.JSONObject
import java.io.File

/**
 * Runtime adapter connecting [MuseMcpTsnetBridge] to the compiled gomobile
 * `app/libs/ap_tsnet.aar` library (`tsnet_bridge.Tsnet_bridge`).
 *
 * Uses reflection so plain JVM unit tests still run when the AAR is absent,
 * while real Android builds call directly into the embedded Tailscale tsnet node.
 */
class ApTsnetBackend : MuseMcpTsnetBridge.Backend {

    private val bridgeClass: Class<*>? by lazy {
        runCatching { Class.forName("tsnet_bridge.Tsnet_bridge") }
            .onFailure { AppLog.swallowed("ApTsnetBackend.load", it) }
            .getOrNull()
    }

    override fun start(
        localPort: Int,
        hostname: String,
        stateDir: File
    ): MuseMcpTsnetBridge.Backend.StartResult {
        val cls = bridgeClass
            ?: return MuseMcpTsnetBridge.Backend.StartResult(
                ok = false,
                error = "未找到内置 ap_tsnet.aar（请在 CI 或本地执行 tools/build_tsnet_aar.sh 后重新构建）"
            )
        return try {
            val method = cls.getMethod(
                "start",
                Long::class.javaPrimitiveType,
                String::class.java,
                String::class.java
            )
            val raw = method.invoke(null, localPort.toLong(), hostname, stateDir.absolutePath) as? String
                ?: return MuseMcpTsnetBridge.Backend.StartResult(false, error = "tsnet 返回空结果")
            val json = JSONObject(raw)
            MuseMcpTsnetBridge.Backend.StartResult(
                ok = json.optBoolean("ok", false),
                publicBaseUrl = json.optString("publicBaseUrl", "").trim(),
                authUrl = json.optString("authUrl", "").trim(),
                error = json.optString("error", "").trim()
            )
        } catch (e: Exception) {
            AppLog.swallowed("ApTsnetBackend.start", e)
            MuseMcpTsnetBridge.Backend.StartResult(
                ok = false,
                error = "tsnet 启动异常：" + (e.cause?.message ?: e.message ?: e.javaClass.simpleName)
            )
        }
    }

    override fun stop() {
        val cls = bridgeClass ?: return
        runCatching {
            val method = cls.getMethod("stop")
            method.invoke(null)
        }.onFailure { AppLog.swallowed("ApTsnetBackend.stop", it) }
    }
}
