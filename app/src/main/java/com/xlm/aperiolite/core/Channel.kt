package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import java.io.File

/**
 * AP2 面向所有人的通道策略（不写死只 Shizuku）：
 * 优先用用户手机上已有的通道；现有通道办不了时，才中文引导开启新权限。
 * 普通用户：直达；装了 Shizuku 的：Shizuku；无障碍走独立小应用；有根的：根。
 * 任何通道都只是 Tool 的执行后端，共用确认闸门与停止开关。
 */
enum class Channel(val label: String) {
    DIRECT("直达"),
    SHIZUKU("Shizuku"),
    ACCESSIBILITY("无障碍独立应用"),
    ROOT("根权限")
}

enum class ChannelState { READY, INSTALLED_NEED_ENABLE, NOT_INSTALLED }

data class ChannelStatus(val channel: Channel, val state: ChannelState, val note: String) {
    val ready get() = state == ChannelState.READY
}

/** 任务需要的能力等级，决定通道优先顺序。 */
enum class Need { BASIC, READ_SCREEN, UI_ACTION, SHELL }

object ChannelPolicy {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    /** 无障碍独立小应用包名（核心不塞无障碍服务，用户自己装自己开）。 */
    const val ACCESSIBILITY_PACKAGE = "com.xlm.aperiolite.accessibility"

    private val rootPaths = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"
    )

    /** 探测已有通道，只读不弹窗、不申请权限。 */
    fun probe(ctx: Context): List<ChannelStatus> = listOf(
        ChannelStatus(Channel.DIRECT, ChannelState.READY, "系统直达接口，开应用/闹钟/天气不用额外权限"),
        shizukuStatus(ctx),
        accessibilityStatus(ctx),
        rootStatus()
    )

    private fun installed(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0); true
    } catch (e: Exception) { false }

    private fun shizukuStatus(ctx: Context) =
        if (installed(ctx, SHIZUKU_PACKAGE))
            ChannelStatus(Channel.SHIZUKU, ChannelState.INSTALLED_NEED_ENABLE,
                "已装 Shizuku，启动它并给 AP2 授权后可用")
        else ChannelStatus(Channel.SHIZUKU, ChannelState.NOT_INSTALLED, "未装 Shizuku")

    private fun accessibilityStatus(ctx: Context): ChannelStatus {
        val enabled = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return when {
            enabled.contains(ACCESSIBILITY_PACKAGE) ->
                ChannelStatus(Channel.ACCESSIBILITY, ChannelState.READY, "无障碍独立应用已开启")
            installed(ctx, ACCESSIBILITY_PACKAGE) ->
                ChannelStatus(Channel.ACCESSIBILITY, ChannelState.INSTALLED_NEED_ENABLE,
                    "已装无障碍独立应用，去系统设置里开启它")
            else -> ChannelStatus(Channel.ACCESSIBILITY, ChannelState.NOT_INSTALLED,
                "未装无障碍独立应用")
        }
    }

    private fun rootStatus() =
        if (rootPaths.any { File(it).exists() })
            ChannelStatus(Channel.ROOT, ChannelState.INSTALLED_NEED_ENABLE,
                "检测到根环境，首次使用时在管理器里给 AP2 授权")
        else ChannelStatus(Channel.ROOT, ChannelState.NOT_INSTALLED, "未检测到根环境")

    /** 每种需要的优先顺序：能直达绝不绕路；读界面/点界面优先无障碍；命令优先 Shizuku。 */
    fun order(need: Need): List<Channel> = when (need) {
        Need.BASIC -> listOf(Channel.DIRECT)
        Need.READ_SCREEN, Need.UI_ACTION ->
            listOf(Channel.ACCESSIBILITY, Channel.SHIZUKU, Channel.ROOT)
        Need.SHELL -> listOf(Channel.SHIZUKU, Channel.ROOT)
    }

    sealed interface Pick {
        data class Ready(val channel: Channel) : Pick
        /** 现有通道办不了：推荐最省事的一条，给中文开启步骤，不假装能办。 */
        data class NeedGuide(val recommended: Channel, val steps: List<String>) : Pick
    }

    fun pick(need: Need, statuses: List<ChannelStatus>): Pick {
        val byChannel = statuses.associateBy { it.channel }
        for (c in order(need)) if (byChannel[c]?.ready == true) return Pick.Ready(c)
        // 没有现成可用的：已装待开启的优先引导开启（不用新装），其次推荐顺序第一条。
        val installed = order(need).firstOrNull {
            byChannel[it]?.state == ChannelState.INSTALLED_NEED_ENABLE
        }
        val rec = installed ?: order(need).first()
        return Pick.NeedGuide(rec, guideSteps(rec, byChannel[rec]?.state))
    }

    /** 中文开启步骤：一步一句，普通用户照着点。 */
    fun guideSteps(channel: Channel, state: ChannelState?): List<String> = when (channel) {
        Channel.DIRECT -> listOf("直达不用开启任何权限，直接说一句话就能办。")
        Channel.SHIZUKU -> buildList {
            if (state == ChannelState.NOT_INSTALLED) add("先安装 Shizuku 应用（官方渠道下载）。")
            add("打开 Shizuku，按它里面的提示启动（无线调试配对或电脑连接，二选一）。")
            add("回到 AP2，再说一次刚才的话，弹出授权时点「允许」。")
            add("授权一次即可，重启手机后需要重新启动 Shizuku。")
        }
        Channel.ACCESSIBILITY -> buildList {
            if (state == ChannelState.NOT_INSTALLED) add("先安装 AP2 无障碍独立小应用。")
            add("点下面「去开启」，进入系统无障碍设置。")
            add("找到 AP2 无障碍，点进去打开开关，系统弹窗点「允许」。")
            add("回到 AP2 再说一次刚才的话。想停用随时回这里关掉。")
        }
        Channel.ROOT -> listOf(
            "根权限需要手机已解锁并刷入 KernelSU 或 Magisk，普通用户不建议为此刷机。",
            "已有的：再说一次刚才的话，在管理器弹窗里给 AP2 授权。",
            "没有根也不影响：直达、Shizuku、无障碍都能办大多数事。"
        )
    }

    /** 引导按钮跳转：能直达设置页就直达，不让用户自己翻菜单。 */
    fun guideIntent(ctx: Context, channel: Channel): Intent = when (channel) {
        Channel.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        Channel.SHIZUKU -> ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/zh-hans/download/"))
        Channel.ROOT, Channel.DIRECT -> Intent(Settings.ACTION_SETTINGS)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
