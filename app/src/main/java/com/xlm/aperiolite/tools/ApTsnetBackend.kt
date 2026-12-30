package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.NetworkInterface

/**
 * Runtime adapter connecting [MuseMcpTsnetBridge] to the compiled gomobile
 * `app/libs/ap_tsnet.aar` library (`tsnet_bridge.Tsnet_bridge`).
 *
 * Uses reflection so plain JVM unit tests still run when the AAR is absent,
 * while real Android builds call directly into the embedded Tailscale tsnet node.
 *
 * Before starting tsnet, feeds a snapshot from [NetworkInterface.getNetworkInterfaces]
 * into Go's `SetInterfaces(String)` so Tailscale's `netmon` never triggers Android 11+
 * SELinux `route ip+net: netlinkrib: permission denied`.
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
            // Supply permitted Java network interface snapshot before tsnet.Start()
            // to bypass Android 11+ SELinux NETLINK_ROUTE denial.
            runCatching {
                val setter = findBridgeMethod(cls, "setInterfaces", arrayOf(String::class.java))
                setter?.invoke(null, snapshotNetworkInterfacesJson())
            }.onFailure { AppLog.swallowed("ApTsnetBackend.setInterfaces", it) }

            val stringType = String::class.java
            val method = findBridgeMethod(
                cls, "start",
                arrayOf(Long::class.javaPrimitiveType!!, stringType, stringType)
            ) ?: findBridgeMethod(
                cls, "start",
                arrayOf(Int::class.javaPrimitiveType!!, stringType, stringType)
            ) ?: return MuseMcpTsnetBridge.Backend.StartResult(
                false, error = "ap_tsnet.aar 缺少 Start(long/int, String, String) 方法"
            )
            val portArg: Any = if (method.parameterTypes[0] == Int::class.javaPrimitiveType) {
                localPort
            } else {
                localPort.toLong()
            }
            val raw = method.invoke(null, portArg, hostname, stateDir.absolutePath) as? String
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
            val method = findBridgeMethod(cls, "stop", emptyArray())
                ?: error("ap_tsnet.aar 缺少 Stop() 方法")
            method.invoke(null)
        }.onFailure { AppLog.swallowed("ApTsnetBackend.stop", it) }
    }

    private fun snapshotNetworkInterfacesJson(): String {
        val arr = JSONArray()
        val enum = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return arr.toString()
        while (enum.hasMoreElements()) {
            val ni = enum.nextElement() ?: continue
            val addrs = JSONArray()
            val interfaceAddresses = try {
                ni.interfaceAddresses
            } catch (e: Exception) {
                AppLog.swallowed("ApTsnetBackend.interfaceAddresses", e)
                emptyList()
            }
            interfaceAddresses.forEach { ia ->
                val host = ia.address?.hostAddress?.substringBefore('%')?.trim().orEmpty()
                val prefix = ia.networkPrefixLength.toInt()
                if (host.isNotEmpty() && prefix in 1..128) {
                    addrs.put("$host/$prefix")
                }
            }
            val hw = runCatching {
                ni.hardwareAddress?.joinToString(":") { "%02x".format(it) }.orEmpty()
            }.getOrDefault("")
            arr.put(
                JSONObject()
                    .put("index", ni.index)
                    .put("mtu", ni.mtu)
                    .put("name", ni.name.orEmpty())
                    .put("hardwareAddr", hw)
                    .put("up", runCatching { ni.isUp }.getOrDefault(false))
                    .put("loopback", runCatching { ni.isLoopback }.getOrDefault(false))
                    .put("pointToPoint", runCatching { ni.isPointToPoint }.getOrDefault(false))
                    .put("multicast", runCatching { ni.supportsMulticast() }.getOrDefault(false))
                    .put("addrs", addrs)
            )
        }
        return arr.toString()
    }
}

/** Finds a public static gomobile bridge method without relying on identifier casing. */
internal fun findBridgeMethod(
    type: Class<*>,
    exportedName: String,
    parameterTypes: Array<Class<*>>
): Method? = type.methods.firstOrNull { method ->
    Modifier.isStatic(method.modifiers) &&
        method.name.equals(exportedName, ignoreCase = true) &&
        method.parameterTypes.contentEquals(parameterTypes)
}
