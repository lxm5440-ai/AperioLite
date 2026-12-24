package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.app.ActivityOptions
import android.content.pm.PackageManager
import android.graphics.Rect
import android.provider.Settings
import java.io.File

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexChannel1 by lazy { Regex("(^|[;&|\n]\\s*)(am|pm|settings|input|appops|svc|cmd)\\s") }
private val cachedRegexChannel2 by lazy { Regex(
        "activity not started|permission denial|failure \\[|" +
            "exception occurred|java\\.lang\\.[\\w.]*exception|" +
            "error:|failed to|unknown package|does not exist|" +
            "invalid (argument|option|command)|no such (file|package)|" +
            "not found|usage:",
        RegexOption.IGNORE_CASE) }
private val cachedRegexChannel3 by lazy { Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+/" +
                "[A-Za-z0-9_.$]+$") }

/**
 * Aperio 面向所有人的通道策略（不写死只 Shizuku）：
 * 优先用用户手机上已有的通道；现有通道办不了时，才中文引导开启新权限。
 * 普通用户：直达；其余按需在已授权的根/Shizuku/无障碍里自动择优，不强制某一条。
 * 任何通道都只是 Tool 的执行后端，共用确认闸门与停止开关。
 */
enum class Channel(val label: String) {
    DIRECT("直达"),
    SHIZUKU("Shizuku"),
    ACCESSIBILITY("无障碍"),
    ROOT("根权限")
}

enum class ChannelState { READY, INSTALLED_NEED_ENABLE, NOT_INSTALLED }

data class ChannelStatus(val channel: Channel, val state: ChannelState, val note: String) {
    val ready get() = state == ChannelState.READY
}

/** 任务需要的能力等级，决定通道优先顺序。 */
enum class Need { BASIC, READ_SCREEN, UI_ACTION, VIRTUAL_SCREEN, SHELL }

/**
 * 限长读进程输出：超限返回 null，命令狂喷输出不 OOM。
 * 超限后继续排空丢弃（上限 256MB）：以前一超限就停读，
 * 管道塞满后子进程堵在 write 上，只能等超时杀，
 * 截屏/界面树这类只读命令白白卡满预算。
 */
internal fun readCapped(input: java.io.InputStream, max: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    var total = 0L
    var over = false
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        total += n
        if (total > 256L * 1024 * 1024) return null
        if (!over) {
            if (out.size() + n > max) over = true
            else out.write(buf, 0, n)
        }
    }
    return if (over) null else out.toByteArray()
}

/**
 * 文本输出限长收集：只留前 maxBytes 字节，其余排空丢弃。
 * 以前 forEachLine 读：一条没有换行的无限长行会把整行
 * 读进内存才轮到截断，狂喷输出的命令能 OOM。
 */
internal class CappedTextSink(private val maxBytes: Int = 48 * 1024) {
    private val buf = java.io.ByteArrayOutputStream()
    @Volatile var truncated = false
        private set
    /** 实际流过的总字节（含丢弃的）：截断时告诉模型共多少。 */
    @Volatile var totalBytes = 0L
        private set
    fun drain(input: java.io.InputStream?) {
        if (input == null) return
        val chunk = ByteArray(8192)
        while (true) {
            val n = try { input.read(chunk) } catch (_: Exception) { -1 }
            if (n < 0) break
            totalBytes += n
            synchronized(buf) {
                val room = maxBytes - buf.size()
                if (room > 0) buf.write(chunk, 0, minOf(n, room))
                if (n > room) truncated = true
            }
        }
    }
    fun text(): String = synchronized(buf) {
        String(buf.toByteArray(), Charsets.UTF_8)
    }
}

/**
 * 命令输出给模型看的形状：上限 8000 字（与原生通道工具
 * 结果上限对齐，以前根通道只给 2000 字、尾巴全丢）。
 * 超限保留头 6000 + 尾 2000：报错和结论常在尾巴，
 * 只留头会把失败原因截掉；中间省略并明说总长，
 * 模型可自己加 grep/head/tail 重跑看全。
 */
internal fun formatShellOutput(full: String,
                               truncated: Boolean,
                               totalBytes: Long): String {
    if (full.length <= 8_000 && !truncated) return full
    val head = full.take(6_000)
    val tail = if (full.length > 8_000) full.takeLast(2_000)
        else ""
    return head + "\n…（输出太长，中间省略；共约 " +
        totalBytes + " 字节）…\n" + tail
}

/** 杀进程树：只 destroy su/sh 本体，子命令可能还在跑。 */
internal fun killProcessTree(proc: Process) {
    runCatching {
        val handle = proc.javaClass.getMethod("toHandle").invoke(proc)
        val descendants = handle.javaClass
            .getMethod("descendants").invoke(handle)
        val list = descendants.javaClass.getMethod("toList")
            .invoke(descendants) as? List<*>
        list?.forEach { child ->
            runCatching {
                child?.javaClass?.getMethod("destroyForcibly")
                    ?.invoke(child)
            }.onFailure { AppLog.swallowed("Channel", it) }
        }
    }.onFailure { AppLog.swallowed("Channel", it) }
    runCatching { proc.destroyForcibly() }.onFailure { AppLog.swallowed("Channel", it) }
    runCatching { proc.destroy() }.onFailure { AppLog.swallowed("Channel", it) }
}

/**
 * am/pm/settings/input/appops 这类命令失败也常退出码 0，
 * 只看退出码上层就误报成功。命令里含这类子命令、且输出
 * 出现明确失败字样时，按失败算。任意命令的普通输出里
 * 偶然有 Error 字样不误伤（只查这类子命令）。
 */
internal fun shellOutputFailure(cmd: String, out: String): Boolean {
    if (out.isBlank()) return false
    val sub = cachedRegexChannel1
    if (!sub.containsMatchIn(cmd)) return false
    val fail = cachedRegexChannel2
    return fail.containsMatchIn(out)
}

/** 退出码 0 但输出显示失败：改判失败并明说，不让上层误报。 */
internal fun checkedShellResult(
    cmd: String, result: Pair<Boolean, String>): Pair<Boolean, String> =
    if (result.first && shellOutputFailure(cmd, result.second))
        false to (result.second.trim() +
            "\n（命令退出码 0，但输出显示失败，未算成功）")
    else result

object ChannelPolicy {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private val rootPaths = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
        "/data/adb/ksu/bin/su", "/data/adb/magisk/su", "/data/local/xbin/su"
    )

    /**
     * 探测已有通道，只读不弹窗、不申请权限。
     * Shizuku/根在没有对应接口库时，Aperio 无法自动确认「已启动且已授权」，
     * 只能探测到装没装/有没有 su 文件。用户自己确认已授权的通道可通过
     * userConfirmedReady 传入（界面层持久化开关），探测结果才报可用，
     * 免得用户明明授权了还被反复引导开启。无障碍以系统设置记录为准，
     * 不接受用户自报（设置里没开就是没开）。
     */
    fun probe(
        ctx: Context,
        userConfirmedReady: Set<Channel> = emptySet()
    ): List<ChannelStatus> = listOf(
        ChannelStatus(Channel.DIRECT, ChannelState.READY, "系统直达接口，开应用不用额外授权"),
        ShizukuChannel.status(ctx),
        accessibilityStatus(ctx),
        rootStatus(ctx, Channel.ROOT in userConfirmedReady)
    )

    /** 已授权的命令通道择优：根 → Shizuku；都没授权返回 null，不弹窗。 */
    fun bestShellChannel(): Channel? = when {
        isRootGranted() -> Channel.ROOT
        ShizukuChannel.authorized() -> Channel.SHIZUKU
        else -> null
    }

    /**
     * 命令通道真执行：只选已授权里最优的一条（根 → Shizuku）。
     * 任意命令不失败重试换通道，避免命令已部分执行又跑第二遍；确认闸门在调用方。
     *
     * 与 [runShellBytes] 的重跑语义统一说明（同一条规矩，不是分裂）：
     * 「能不能换通道重跑」只看命令幂不幂等——任意/写命令（本函数）
     * 绝不重跑；只读命令（截屏/读界面树，runShellBytes 且
     * retryOnEmpty=true）首选通道失败/超时/没拿到数据才可换
     * 下一条，因为重跑不改变系统状态。runShellBytes 默认
     * retryOnEmpty=false，与本函数一致：根真跑过就不换通道
     * 重跑，失败/超时/空输出/超限都一样。
     */
    fun runShell(cmd: String): Pair<Boolean, String> {
        // 通道层兜底：毁系统命令在最底层也拦，不靠每个调用方
        // 自觉查（2026-12-17 审计）。只拦 BLOCKED 级，
        // 内部固定命令与正常删单文件不受影响。
        val danger = com.xlm.aperiolite.tools.TerminalEngine
            .dangerOf(cmd)
        if (danger.first ==
            com.xlm.aperiolite.tools.TerminalEngine.Danger.BLOCKED)
            return false to danger.second
        return when (bestShellChannel()) {
        Channel.ROOT -> runRoot(cmd)
        Channel.SHIZUKU -> ShizukuChannel.runShell(cmd)
        else -> false to "根和 Shizuku 都没授权，未执行：去设置→权限开启一条"
        }
    }

    /**
     * 用户明确发起的操作才走这里：没有现成已授权通道、但本机有根环境时，
     * 后台验一次 su（以前授权过就静默恢复；没授权会弹 KernelSU 框）。
     * 调用方必须在后台线程，且先走确认闸门。
     */
    fun runShellAuto(ctx: Context, cmd: String): Pair<Boolean, String> {
        if (bestShellChannel() == null) tryRestoreRoot(ctx)
        return runShell(cmd)
    }

    /** 本机像不像有根环境（管理器或 su 文件在），只读探测不弹窗。 */
    fun rootEnvironmentPresent(ctx: Context): Boolean =
        managerPackages.any { installed(ctx, it) } ||
            rootPaths.any { runCatching { File(it).exists() }.getOrDefault(false) }

    @Volatile private var lastRootRestoreFailAt = 0L

    /**
     * 后台恢复根授权状态；没有根环境直接 false，不乱弹框。
     * 刚验失败 30 秒内不重复验，免得一次操作连弹两次授权框。
     */
    fun tryRestoreRoot(ctx: Context): Boolean {
        // 记着可用但很久没实测的不算数：复验一次，真被撤销
        // 就别再假装可用（复验失败有下面冷却防连弹框）
        if (isRootGranted()) return true
        if (!rootEnvironmentPresent(ctx)) return false
        // 从没授权过不主动 su：首次授权走设置→权限的明确入口，
        // 不在工具执行半路突然弹 KernelSU 框。授权成功过会记
        // perm_guard_want_root，之后进程死了才在这里静默恢复。
        val wantedBefore = runCatching {
            ctx.applicationContext
                .getSharedPreferences("lite", Context.MODE_PRIVATE)
                .getBoolean("perm_guard_want_root", false)
        }.getOrDefault(false)
        if (!wantedBefore && rootSu == null) return false
        // 被撤销嫌疑（守护自动验失败过）同样不静默复测，
        // 等用户手动请求授权
        val revoked = runCatching {
            ctx.applicationContext
                .getSharedPreferences("lite", Context.MODE_PRIVATE)
                .getBoolean("perm_guard_root_revoked_suspected", false)
        }.getOrDefault(false)
        if (revoked) return false
        val now = System.currentTimeMillis()
        if (now - lastRootRestoreFailAt < 5 * 60_000L) return false
        val ok = requestRootAccess(ctx, ShellTimeouts.ROOT_RESTORE_SEC)
        if (!ok) lastRootRestoreFailAt = System.currentTimeMillis()
        return ok
    }

    /**
     * 二进制命令输出（截屏 PNG、界面树 XML）：根 → Shizuku。
     * 返回实际用的通道和原始字节；都没有/都失败返回 null。
     *
     * [retryOnEmpty] 是调用方的只读断言（截屏/读界面树才许 true）：
     * 只有只读命令，根失败/超时/空输出才可换 Shizuku 重跑——
     * 重跑不改变系统状态。默认 false：根一旦真跑过（不管成败、
     * 超时还是空输出），绝不换通道把同一条命令再跑一遍，
     * 非幂等命令会重复执行、副作用翻倍。输出超限同样不重跑。
     */
    fun runShellBytes(cmd: String,
                      timeoutSec: Long = ShellTimeouts.SHELL_BYTES_SEC,
                      retryOnEmpty: Boolean = false): Pair<Channel, ByteArray>? {
        val deadline = System.currentTimeMillis() + timeoutSec * 1000
        fun remaining(): Long =
            ((deadline - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
        if (isRootGranted() && remaining() > 0) {
            val rootBudget = (timeoutSec * 3 / 5).coerceAtLeast(2)
            val (ok, bytes) = runRootBytes(cmd, minOf(rootBudget, remaining()))
            if (ok && (bytes?.isNotEmpty() == true || !retryOnEmpty))
                return Channel.ROOT to (bytes ?: ByteArray(0))
            // 非只读：根已跑过就到此为止，失败/超时也绝不换通道重跑
            if (!retryOnEmpty) return null
            if (ok && bytes == null) return null // 已执行但输出超限，不重跑
        }
        if (ShizukuChannel.authorized() && remaining() > 0) {
            val (ok, bytes) = ShizukuChannel.runShellBytesResult(cmd, remaining())
            if (ok && (bytes?.isNotEmpty() == true || !retryOnEmpty))
                return Channel.SHIZUKU to (bytes ?: ByteArray(0))
        }
        return null
    }

    /** 真截屏：screencap 输出 PNG 字节，校验 PNG 头，假数据不算成功。 */
    fun captureScreenPng(
        timeoutSec: Long = ShellTimeouts.SCREENSHOT_SEC): Pair<Channel, ByteArray>? {
        val (channel, bytes) = runShellBytes("screencap -p", timeoutSec, retryOnEmpty = true)
            ?: return null
        val pngHead = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        return if (bytes.size > 8 && pngHead.indices.all { bytes[it] == pngHead[it] })
            channel to bytes else null
    }

    /** (是否真执行成功, 输出字节)；成功但输出超限时字节为 null。 */
    private fun runRootBytes(cmd: String, timeoutSec: Long): Pair<Boolean, ByteArray?> = try {
        val proc = ProcessBuilder(rootSu ?: "su", "-c", cmd).start()
        // 点停止立刻杀进程，不等超时（截屏卡住时停止必须真停）
        val unregisterStop = Stop.addListener { killProcessTree(proc) }
        var bytes: ByteArray? = null
        val reader = AppExecutors.newDaemonThread(
            "ap2-root-reader") {
            bytes = runCatching {
                readCapped(proc.inputStream, 16 * 1024 * 1024)
            }.getOrNull()
        }.apply { start() }
        // stderr 单独排空（只排不存），免得管道塞满把截屏堵死
        AppExecutors.newDaemonThread("ap2-root-stderr") {
            runCatching {
            val buf = ByteArray(8192)
            while (proc.errorStream.read(buf) >= 0) { }
            }.onFailure { AppLog.swallowed("Channel", it) }
        }.apply { start() }
        val finished = try {
            proc.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
        } finally { unregisterStop() }
        if (!finished) {
            killProcessTree(proc)
            proc.waitFor(ShellTimeouts.KILL_GRACE_SEC,
                        java.util.concurrent.TimeUnit.SECONDS)
            false to null
        } else {
            reader.join(ShellTimeouts.READER_JOIN_MS)
            // 读线程还没收尾 = 输出尾巴没读全（子进程占着管道等），
            // 字节不完整不算拿到数据，明说失败不拿半截冒充
            if (reader.isAlive) false to null
            else if (proc.exitValue() == 0) true to bytes else false to null
        }
    } catch (_: Exception) { false to null }

    // AP1 根探测：不看 su 文件在不在，直接 su -c id -u 验 uid=0（KernelSU 授权后才过）
    @Volatile private var rootGranted = false
    @Volatile private var rootSu: String? = null
    @Volatile private var rootVerifiedAt = 0L
    private val managerPackages = listOf(
        "me.weishu.kernelsu", "com.rifsxd.ksunext", "com.topjohnwu.magisk")

    fun requestRootAccess(
        timeoutSec: Long = ShellTimeouts.ROOT_AUTH_SEC): Boolean =
        requestRootAccess(null, timeoutSec)

    /**
     * 真验 su。以前 rootGranted 只存在内存，进程一被杀就显示「待开启」，
     * 像权限掉了；现在成功过的 su 路径和授权事实都持久化，
     * 守护回来先用记住的 su 静默复验，KernelSU 记住了就直接恢复。
     */
    fun requestRootAccess(ctx: Context?,
                          timeoutSec: Long = ShellTimeouts.ROOT_AUTH_SEC): Boolean {
        val savedSu = ctx?.let {
            runCatching {
                it.applicationContext
                    .getSharedPreferences("lite", Context.MODE_PRIVATE)
                    .getString("perm_guard_root_su", null)
            }.getOrNull()
        }
        val candidates = (listOfNotNull(rootSu, savedSu) + listOf("su") +
            rootPaths.filter { runCatching { File(it).canExecute() }.getOrDefault(false) })
            .distinct()
        for (su in candidates) {
            val ok = try {
                val proc = ProcessBuilder(su, "-c", "id -u")
                    .redirectErrorStream(true).start()
                val unregisterStop = Stop.addListener {
                    killProcessTree(proc)
                }
                // 输出放线程限长读：先 waitFor 再读，输出塞满管道会死等；
                // readText 不限长，su 异常狂喷也能撑内存
                val sink = CappedTextSink(4096)
                val reader = AppExecutors.newDaemonThread(
                    "ap2-root-probe-reader") {
                    sink.drain(proc.inputStream)
                }.apply { start() }
                val finished = try {
                    proc.waitFor(timeoutSec,
                        java.util.concurrent.TimeUnit.SECONDS)
                } finally { unregisterStop() }
                if (!finished) {
                    killProcessTree(proc)
                    proc.waitFor(ShellTimeouts.KILL_GRACE_SEC,
                        java.util.concurrent.TimeUnit.SECONDS)
                    false
                } else {
                    reader.join(ShellTimeouts.READER_JOIN_TINY_MS)
                    !reader.isAlive && proc.exitValue() == 0 &&
                        sink.text().trim() == "0"
                }
            } catch (_: Exception) { false }
            if (ok) {
                rootGranted = true; rootSu = su
                rootVerifiedAt = System.currentTimeMillis()
                if (ctx != null) {
                    runCatching {
                        ctx.applicationContext
                            .getSharedPreferences("lite", Context.MODE_PRIVATE)
                            .edit()
                            .putString("perm_guard_root_su", su)
                            .putBoolean("perm_guard_want_root", true)
                            .apply()
                    }.onFailure { AppLog.swallowed("Channel", it) }
                }
                return true
            }
        }
        rootGranted = false
        // 验失败（被拒/超时）记冷却：tryRestoreRoot 短期内
        // 不再复测弹框；用户手动点请求授权走本函数不受冷却限制
        lastRootRestoreFailAt = System.currentTimeMillis()
        return false
    }

    /** root 实测是不是已经过期（守护定期复验用）。 */
    fun rootStale(maxAgeMs: Long = 30 * 60_000L): Boolean =
        rootGranted && System.currentTimeMillis() - rootVerifiedAt > maxAgeMs

    /** 命令明确因没授权失败时清掉内存状态，不再假装可用。 */
    private fun noteRootDenied(out: String) {
        val low = out.lowercase()
        if ("permission denied" in low || "not allowed" in low ||
            "operation not permitted" in low ||
            "su: " in low && ("denied" in low || "not allowed" in low ||
                "permission" in low) ||
            "access denied" in low || "root access denied" in low) {
            rootGranted = false
            // 明确被拒：冷却期内 tryRestoreRoot 不复测，
            // 免得每条命令都弹一次授权框
            lastRootRestoreFailAt = System.currentTimeMillis()
        }
    }

    fun rootManagerIntent(ctx: Context): Intent? =
        managerPackages.firstNotNullOfOrNull {
            ctx.packageManager.getLaunchIntentForPackage(it)
        }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * root 授权有没有过期：实测成功后 30 分钟没再验过，
     * 就不再报可用（期间可能已被撤销），等守护/tryRestoreRoot
     * 复验成功才恢复。rootStale 供守护判断要不要复验。
     */
    fun isRootGranted(): Boolean = rootGranted && !rootStale()

    /**
     * 应用小窗打开（抖音等浮在 Aperio 上滑动观看）：
     * 已授权通道择优（根 → Shizuku）am --windowingMode 5（自由窗口）；
     * 否则系统开放自由窗口时用启动边界请求小窗；都不行明说并普通打开，
     * 不假装窗口化。直达普通打开是最后兜底。
     * 返回 (是否已请求小窗, 给用户看的结果)。
     */
    fun openAppWindowed(ctx: Context, pkg: String, label: String): Pair<Boolean, String> {
        val pm = ctx.packageManager
        val launch = pm.getLaunchIntentForPackage(pkg)
            ?: return false to "「$label」打不开，可能已卸载或被停用"
        val comp = launch.component?.flattenToString()
        // 开小窗前先恢复：进程重启后 rootGranted 已丢、自由窗口开关
        // 可能被系统重置，不先恢复就会悄悄全屏，像窗口化权限掉了。
        // 调用方都在后台线程（工具/快捷），这里同步恢复没问题。
        PermissionGuard.ensureWindowedReady(ctx)
        // 组件名拼 shell 前严格校验形状（包名/类名），
        // 不合规就不走 shell 小窗，落到下面的普通打开
        if (bestShellChannel() != null && comp != null &&
            cachedRegexChannel3.matches(comp)) {
            val (ok, out) = runShell(
                "am start --windowingMode 5 --activity-multiple-task -n '$comp'")
            // am 失败也常退出码 0（Activity not started / Error /
            // Exception 都在输出里），runShell 已按输出改判，
            // 这里再查一遍 detector 兜底，没真打开就落普通打开
            if (ok && !shellOutputFailure("am start", out))
                return true to "已用小窗打开 $label，可滑动观看；系统若不支持会全屏"
        }
        val freeform = pm.hasSystemFeature(
            PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT)
        if (freeform) {
            return try {
                val dm = ctx.resources.displayMetrics
                val w = (dm.widthPixels * 0.86f).toInt()
                val h = (dm.heightPixels * 0.68f).toInt()
                val left = dm.widthPixels - w
                val top = (dm.heightPixels * 0.16f).toInt()
                val opts = ActivityOptions.makeBasic()
                    .setLaunchBounds(Rect(left, top, left + w, top + h))
                // 反射补自由窗口模式：系统开放才走到这里，失败也不影响启动边界
                runCatching {
                    ActivityOptions::class.java
                        .getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                        .invoke(opts, 5)
                }.onFailure { AppLog.swallowed("Channel", it) }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                ctx.startActivity(launch, opts.toBundle())
                true to "已请求系统小窗打开 $label，可滑动观看"
            } catch (_: Exception) {
                val plain = runCatching {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(launch); true
                }.getOrDefault(false)
                if (plain) false to "小窗打开失败，已普通打开 $label"
                else false to "小窗和普通打开都失败，$label 没打开"
            }
        }
        return try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(launch)
            false to "这台手机没开放自由窗口，已普通打开 $label"
        } catch (_: Exception) {
            false to "打开「$label」失败，这个应用可能被停用了"
        }
    }

    /** 根通道真执行：su -c，调用方必须先走确认闸门。 */
    fun runRoot(cmd: String): Pair<Boolean, String> {
        val danger = com.xlm.aperiolite.tools.TerminalEngine
            .dangerOf(cmd)
        if (danger.first ==
            com.xlm.aperiolite.tools.TerminalEngine.Danger.BLOCKED)
            return false to danger.second
        return runRootUnchecked(cmd)
    }

    private fun runRootUnchecked(cmd: String):
        Pair<Boolean, String> = try {
        val proc = ProcessBuilder(rootSu ?: "su", "-c", cmd)
            .redirectErrorStream(true).start()
        // 点停止立刻杀进程树，不等 15 秒超时；停止后进程退出
        // 也不能报成功（命令可能只跑了一半）
        val stopHit = java.util.concurrent.atomic.AtomicBoolean(false)
        val unregisterStop = Stop.addListener {
            stopHit.set(true); killProcessTree(proc)
        }
        // 读输出放线程限长排空：无换行无限长行也不进内存，
        // 超限部分丢弃但继续读，管道不塞满
        val sink = CappedTextSink()
        val reader = AppExecutors.newDaemonThread(
            "ap2-root-cmd-reader") { sink.drain(proc.inputStream) }
            .apply { start() }
        val finished = try {
            proc.waitFor(ShellTimeouts.ROOT_CMD_SEC,
                java.util.concurrent.TimeUnit.SECONDS)
        } finally { unregisterStop() }
        if (stopHit.get()) {
            killProcessTree(proc)
            val stopped = proc.waitFor(ShellTimeouts.KILL_GRACE_SEC,
                java.util.concurrent.TimeUnit.SECONDS)
            false to if (stopped)
                "已停止（命令可能已部分执行）"
            else "已发停止但没确认停下，命令可能还在跑或已部分执行"
        } else if (!finished) {
            killProcessTree(proc)
            val stopped = proc.waitFor(ShellTimeouts.KILL_GRACE_SEC,
                java.util.concurrent.TimeUnit.SECONDS)
            false to if (stopped) "根命令超时，已停（命令可能已部分执行）"
            else "根命令超时，已发停止但没确认停下，" +
                "命令可能还在跑或已部分执行"
        } else {
            reader.join(ShellTimeouts.READER_JOIN_SHORT_MS)
            // 读线程超时还没收尾：尾巴可能丢了，明说输出不完整，
            // 不拿半截输出当完整结果（失败字样可能正在尾巴里）
            val tailLost = reader.isAlive
            val full = sink.text().trim()
            var out = formatShellOutput(full, sink.truncated,
                sink.totalBytes)
            if (tailLost) out += (if (out.isEmpty()) "" else "\n") +
                "…（输出没读全，尾巴可能丢失）"
            noteRootDenied(out)
            val result = (proc.exitValue() == 0 && !tailLost) to
                out.ifBlank {
                    if (proc.exitValue() == 0)
                        "命令已结束（退出码 0），无输出"
                    else "执行失败，退出码 " + proc.exitValue() +
                        "（没授权就去设置→权限请求根授权）"
                }
            // am/pm/settings/input 失败也退 0：输出显示失败就改判
            checkedShellResult(cmd, result)
        }
    } catch (_: Exception) {
        false to "根执行失败：没授权或没有根，去设置→权限请求授权"
    }

    private fun installed(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0); true
    } catch (e: Exception) { AppLog.swallowed("Channel", e); false }


    private fun accessibilityStatus(ctx: Context): ChannelStatus {
        // 系统记录是冒号分隔的「包名/服务名」列表，必须按包名精确比，
        // 子串包含会把包名相近的别的应用误认成 Aperio 的
        val enabledPkgs = try {
            Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty().split(':').map { it.substringBefore('/').trim() }.toSet()
        } catch (_: Exception) { emptySet() }
        return when {
            ctx.packageName in enabledPkgs ->
                ChannelStatus(Channel.ACCESSIBILITY, ChannelState.READY,
                    "已开启，可读屏/代点/虚拟屏截图")
            else -> ChannelStatus(Channel.ACCESSIBILITY,
                ChannelState.INSTALLED_NEED_ENABLE,
                "未开启：去系统无障碍设置打开 Aperio 无障碍")
        }
    }

    private fun rootStatus(ctx: Context, userConfirmed: Boolean): ChannelStatus {
        val manager = managerPackages.any { installed(ctx, it) }
        val found = rootPaths.any {
            try { File(it).exists() } catch (_: Exception) { false }
        }
        return when {
            isRootGranted() ->
                ChannelStatus(Channel.ROOT, ChannelState.READY, "已授权，可用")
            manager || found || userConfirmed ->
                ChannelStatus(Channel.ROOT, ChannelState.INSTALLED_NEED_ENABLE,
                    "点「请求授权」，在 KernelSU 弹窗里允许 Aperio")
            else -> ChannelStatus(Channel.ROOT, ChannelState.NOT_INSTALLED,
                "未检测到根环境，可点「请求授权」试一次")
        }
    }

    /**
     * 按需择优：能直达绝不绕路；其余只在已授权通道里选。
     * 读文字无障碍最准（根/Shizuku 读界面树兜底）；点按/滑动/虚拟屏
     * 根 → Shizuku → 无障碍，不强制开无障碍。执行命令只有根 → Shizuku，
     * 无障碍执行不了任意命令，不作兜底。
     */
    fun order(need: Need): List<Channel> = when (need) {
        Need.BASIC -> listOf(Channel.DIRECT)
        Need.READ_SCREEN ->
            listOf(Channel.ACCESSIBILITY, Channel.ROOT, Channel.SHIZUKU)
        Need.UI_ACTION, Need.VIRTUAL_SCREEN ->
            listOf(Channel.ROOT, Channel.SHIZUKU, Channel.ACCESSIBILITY)
        Need.SHELL -> listOf(Channel.ROOT, Channel.SHIZUKU)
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
        // 都没装时不先推根（普通用户为此刷机不值）：命令类推 Shizuku，
        // 界面类推无障碍；根已装待授权的上面 installed 已优先
        val rec = installed ?: when (need) {
            Need.SHELL -> Channel.SHIZUKU
            Need.UI_ACTION, Need.VIRTUAL_SCREEN, Need.READ_SCREEN ->
                Channel.ACCESSIBILITY
            Need.BASIC -> Channel.DIRECT
        }
        return Pick.NeedGuide(rec, guideSteps(rec, byChannel[rec]?.state))
    }

    /** 中文开启步骤：一步一句，普通用户照着点。 */
    fun guideSteps(channel: Channel, state: ChannelState?): List<String> = when (channel) {
        Channel.DIRECT -> listOf("直达不用开启任何权限，直接说一句话就能办。")
        Channel.SHIZUKU -> buildList {
            if (state == ChannelState.NOT_INSTALLED) add("先安装 Shizuku 应用（官方渠道下载）。")
            add("打开 Shizuku，按它里面的提示启动（无线调试配对或电脑连接，二选一）。")
            add("回到 Aperio，再说一次刚才的话，弹出授权时点「允许」。")
            add("授权一次即可，重启手机后需要重新启动 Shizuku。")
        }
        Channel.ACCESSIBILITY -> buildList {
            add("点下面「去开启」，进入系统无障碍设置。")
            add("找到 Aperio，点进去打开无障碍开关，系统弹窗点「允许」。")
            add("回到 Aperio 再说一次刚才的话。想停用随时回这里关掉。")
        }
        Channel.ROOT -> listOf(
            "点「请求授权」，在 KernelSU 弹窗里允许 Aperio。",
            "没弹窗就打开 KernelSU，在超级用户里给 Aperio 打开授权。",
            "没有根也不影响：直达等通道能办大多数事。"
        )
    }

    /** 引导按钮跳转：能直达设置页就直达，不让用户自己翻菜单。 */
    fun guideIntent(ctx: Context, channel: Channel): Intent = when (channel) {
        Channel.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        Channel.SHIZUKU -> ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/zh-hans/download/"))
        // 根权限打开 KernelSU 管理器，不跳系统设置
        Channel.ROOT -> rootManagerIntent(ctx)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://kernelsu.org/zh_CN/"))
        Channel.DIRECT -> Intent(Settings.ACTION_SETTINGS)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
