package com.xlm.aperiolite.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.xlm.aperiolite.tools.ApAccessibilityService

/**
 * 健康自检探针（第一批）：执行前快速看通道还活着没有，
 * 掉了明说并给恢复入口，不等用户说完指令才静默失败。
 * 探针只报告、不拦截本地工具：查电量/算数这类不依赖通道的
 * 工具，Shizuku 掉了也照常办；只有真依赖通道的工具才在
 * 执行层按探针结果提前明说（见 runToolSafely 接线）。
 */
object HealthProbe {

    data class Snapshot(
        val shizukuPing: Boolean,
        val shizukuAuthorized: Boolean,
        val accessibilityAlive: Boolean,
        val micGranted: Boolean,
        val networkOnline: Boolean
    ) {
        /** 任一命令/界面通道可用。 */
        val channelReady: Boolean
            get() = shizukuAuthorized || accessibilityAlive

        /** 一行人话状态，界面/日志共用。 */
        fun summary(): String {
            val parts = mutableListOf<String>()
            parts += when {
                shizukuAuthorized -> "Shizuku 已授权"
                shizukuPing -> "Shizuku 已启动未授权"
                else -> "Shizuku 未启动"
            }
            parts += if (accessibilityAlive) "无障碍存活"
                else "无障碍未开启"
            parts += if (micGranted) "麦克风已授权"
                else "麦克风未授权"
            parts += if (networkOnline) "网络在线" else "网络离线"
            return parts.joinToString(" · ")
        }

        /** 通道全掉时的恢复引导；通道可用返回空串。 */
        fun recoveryHint(): String = when {
            channelReady -> ""
            shizukuPing ->
                "Shizuku 已启动但没授权：去设置→权限点「请求授权」，" +
                    "或开启无障碍，二选一即可恢复操作类工具"
            else ->
                "操作类通道都不可用：打开青屿/Shizuku 启动并授权，" +
                    "或去设置→权限开启无障碍；本地工具（查电量、" +
                    "算数等）不受影响"
        }
    }

    /** 纯逻辑判定（可单测）：给定各通道状态组装快照。 */
    fun snapshotOf(shizukuPing: Boolean, shizukuAuthorized: Boolean,
                   accessibilityAlive: Boolean, micGranted: Boolean,
                   networkOnline: Boolean): Snapshot = Snapshot(
        shizukuPing, shizukuAuthorized && shizukuPing,
        accessibilityAlive, micGranted, networkOnline)

    /** 真探一次：全是本地快速检查，不联网、不弹框。 */
    fun probe(ctx: Context): Snapshot {
        val ping = runCatching { ShizukuChannel.ping() }
            .getOrDefault(false)
        val authorized = ping && runCatching {
            ShizukuChannel.authorized()
        }.getOrDefault(false)
        val mic = runCatching {
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val online = runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val net = cm?.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            caps?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(false)
        return snapshotOf(ping, authorized,
            ApAccessibilityService.instance != null, mic, online)
    }

    /** 依赖操作通道的工具名（读屏/点击/命令类）。 */
    private val CHANNEL_TOOLS = setOf(
        "screen", "screenshot_save", "screen_elements",
        "app_operate", "terminal", "root_cmd", "shizuku_cmd")
        // 核查 2026-12-21：virtual_screen/tap_text/swipe_screen
        // 不是真实工具名（全仓零注册），已删，不留死名单

    fun needsChannel(nameEn: String): Boolean =
        nameEn in CHANNEL_TOOLS

    /** 仅在工具确实依赖系统操作通道且通道全不可用时返回恢复提示。 */
    fun unavailableReason(nameEn: String, snapshot: Snapshot): String? {
        if (!needsChannel(nameEn) || snapshot.channelReady) return null
        return snapshot.recoveryHint()
    }
}
