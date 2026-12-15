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
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
        "/data/adb/ksu/bin/su", "/data/adb/magisk/su", "/data/local/xbin/su"
    )

    /**
     * 探测已有通道，只读不弹窗、不申请权限。
     * Shizuku/根在没有对应接口库时，AP2 无法自动确认「已启动且已授权」，
     * 只能探测到装没装/有没有 su 文件。用户自己确认已授权的通道可通过
     * userConfirmedReady 传入（界面层持久化开关），探测结果才报可用，
     * 免得用户明明授权了还被反复引导开启。无障碍以系统设置记录为准，
     * 不接受用户自报（设置里没开就是没开）。
     */
    fun probe(
        ctx: Context,
        userConfirmedReady: Set<Channel> = emptySet()
    ): List<ChannelStatus> = listOf(
        ChannelStatus(Channel.DIRECT, ChannelState.READY, "系统直达接口，开应用/闹钟不用额外权限"),
        rootStatus(Channel.ROOT in userConfirmedReady)
    )

    /** 根通道真执行：su -c，调用方必须先走确认闸门。 */
    fun runRoot(cmd: String): Pair<Boolean, String> = try {
        val proc = ProcessBuilder("su", "-c", cmd)
            .redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText().take(2000)
        val finished = proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) { proc.destroy(); false to "根命令超时，已停" }
        else (proc.exitValue() == 0) to out.ifBlank {
            if (proc.exitValue() == 0) "已执行，无输出"
            else "执行失败，退出码 " + proc.exitValue()
        }
    } catch (_: Exception) {
        false to "根执行失败：没授权或没有根"
    }

    private fun installed(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0); true
    } catch (e: Exception) { false }

    private fun shizukuStatus(ctx: Context, userConfirmed: Boolean): ChannelStatus = when {
        !installed(ctx, SHIZUKU_PACKAGE) ->
            ChannelStatus(Channel.SHIZUKU, ChannelState.NOT_INSTALLED, "未装 Shizuku")
        userConfirmed ->
            ChannelStatus(Channel.SHIZUKU, ChannelState.READY,
                "已装 Shizuku，你已确认启动并授权（重启手机后需重新启动 Shizuku）")
        else ->
            ChannelStatus(Channel.SHIZUKU, ChannelState.INSTALLED_NEED_ENABLE,
                "已装 Shizuku；AP2 还不能自动确认它是否已启动授权，启动并给 AP2 授权后可用")
    }

    private fun accessibilityStatus(ctx: Context): ChannelStatus {
        // 系统记录是冒号分隔的「包名/服务名」列表，必须按包名精确比，
        // 子串包含会把包名相近的别的应用误认成 AP2 的
        val enabledPkgs = try {
            Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty().split(':').map { it.substringBefore('/').trim() }.toSet()
        } catch (_: Exception) { emptySet() }
        return when {
            ACCESSIBILITY_PACKAGE in enabledPkgs ->
                ChannelStatus(Channel.ACCESSIBILITY, ChannelState.READY, "无障碍独立应用已开启")
            installed(ctx, ACCESSIBILITY_PACKAGE) ->
                ChannelStatus(Channel.ACCESSIBILITY, ChannelState.INSTALLED_NEED_ENABLE,
                    "已装无障碍独立应用，去系统设置里开启它")
            else -> ChannelStatus(Channel.ACCESSIBILITY, ChannelState.NOT_INSTALLED,
                "未装无障碍独立应用")
        }
    }

    private fun rootStatus(userConfirmed: Boolean): ChannelStatus {
        // su 文件探测不可靠（权限/SELinux 挡住时查不到），查不到不等于没根，明说
        val found = rootPaths.any {
            try { File(it).exists() } catch (_: Exception) { false }
        }
        return when {
            userConfirmed ->
                ChannelStatus(Channel.ROOT, ChannelState.READY,
                    "你已确认根权限可用，首次使用时在管理器里给 AP2 授权")
            found ->
                ChannelStatus(Channel.ROOT, ChannelState.INSTALLED_NEED_ENABLE,
                    "检测到根环境，首次使用时在管理器里给 AP2 授权")
            else -> ChannelStatus(Channel.ROOT, ChannelState.NOT_INSTALLED,
                "未检测到根环境（探测不到不等于一定没有）")
        }
    }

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
