package com.xlm.aperiolite.core

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
// 核心与界面解耦：拉服务/探活走 UiBridge 契约，
// 不再 import ui/voice 的具体服务类

/**
 * 权限守护：解决「明明开过，重启/覆盖安装/被系统清后台后又像没开」。
 *
 * 做法不是假装保活：
 * 1. 用户真开过的权限记成「想要的状态」；
 * 2. 回前台、开机、覆盖安装后真检测；
 * 3. root 授权状态以前只存在内存，进程一死就丢——现在记住曾经授权，
 *    回来先静默验 su（KernelSU 记住了就直接恢复，不用用户再点）；
 * 4. root/Shizuku 还在时，把掉掉的悬浮窗/无障碍/通知读取等用
 *    appops/settings 真补回去，再复检，补不回的明说；
 * 5. 小窗（自由窗口）开关同样检测恢复，打开小窗前先走这里；
 * 6. 悬浮云朵/唤醒的开关状态持久化，被杀/重启后按原开关拉回来，
 *    用户自己关掉/拖到取消区则记为关，不跟用户对着干。
 *
 * 守护开关在设置→权限，默认开；关掉后不再自动补（手动点检测仍可跑一次）。
 */
object PermissionGuard {
    data class Result(
        val rootReady: Boolean,
        val shellReady: Boolean,
        val freeformReady: Boolean,
        val restored: List<String>,
        val stillMissing: List<String>,
        val summary: String,
        val checkedAt: Long
    )

    data class PermissionState(
        val key: String,
        val label: String,
        val granted: Boolean,
        val desired: Boolean
    )

    data class Diagnostics(
        val guardEnabled: Boolean,
        val checkedAt: Long,
        val lastSummary: String,
        val states: List<PermissionState>
    ) {
        val desiredButMissing: List<PermissionState>
            get() = states.filter { it.desired && !it.granted }
    }

    private const val PREFS = "lite"
    private const val KEY_ENABLED = "perm_guard_enabled"
    private const val KEY_LAST_CHECK = "perm_guard_last_check"
    private const val KEY_LAST_SUMMARY = "perm_guard_last_summary"
    private const val KEY_ROOT_NEXT_PROBE = "perm_guard_root_next_probe"
    private const val KEY_MIGRATED = "perm_guard_migrated"
    private const val KEY_ROOT_REVOKED = "perm_guard_root_revoked_suspected"
    private const val KEY_FLOATING_DESIRED = "perm_guard_floating_desired"
    private const val KEY_WAKE_DESIRED = "perm_guard_wake_desired"

    // 想要的状态：key -> 给用户看的名字
    private val WANTED = linkedMapOf(
        "root" to "根权限",
        "overlay" to "悬浮窗",
        "accessibility" to "无障碍",
        "notification_listener" to "通知读取",
        "usage" to "使用情况",
        "install" to "安装应用",
        "files" to "文件访问",
        "mic" to "麦克风",
        "notifications" to "通知",
        "exact_alarm" to "准时提醒",
        "freeform" to "小窗"
    )

    @Volatile private var checking = false
    @Volatile private var checkedThisProcess = false
    private val lock = Any()
    private val restoreLock = Any()
    private val pendingCallbacks = mutableListOf<(Result) -> Unit>()

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean =
        runCatching { prefs(ctx).getBoolean(KEY_ENABLED, true) }.getOrDefault(true)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun lastSummary(ctx: Context): String =
        runCatching { prefs(ctx).getString(KEY_LAST_SUMMARY, "") }.getOrNull().orEmpty()

    fun setFloatingDesired(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_FLOATING_DESIRED, on).apply()
    }

    /** 唤醒词常驻检测已下线：旧版本偏好即使为 true 也不再恢复服务。 */
    fun setWakeDesired(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_WAKE_DESIRED, false).apply()
    }

    /**
     * 悬浮云朵默认开启（学 Mimir 主屏悬浮球默认开）：从未设置过
     * 且已有悬浮窗权限时默认想要开启；用户明确关过（键存在且为
     * false）就尊重关闭，守护不跟用户对着干。没权限不假装开。
     */
    fun floatingDesired(ctx: Context): Boolean = runCatching {
        val p = prefs(ctx)
        if (p.contains(KEY_FLOATING_DESIRED))
            p.getBoolean(KEY_FLOATING_DESIRED, false)
        else Build.VERSION.SDK_INT < 23 ||
            Settings.canDrawOverlays(ctx.applicationContext)
    }.getOrDefault(false)

    @Suppress("UNUSED_PARAMETER")
    fun wakeDesired(ctx: Context): Boolean = false

    /** 手动请求 root 成功后记下：以后进程死了先静默恢复，不再显示「待开启」。 */
    fun markRootDesired(ctx: Context) {
        prefs(ctx).edit()
            .putBoolean(wantKey("root"), true)
            .remove(KEY_ROOT_NEXT_PROBE)
            .remove(KEY_ROOT_REVOKED)
            .apply()
    }

    /** 用户真用过小窗就记住：自由窗口开关掉了要补。 */
    fun markFreeformDesired(ctx: Context) {
        prefs(ctx).edit().putBoolean(wantKey("freeform"), true).apply()
    }

    private fun wantKey(key: String) = "perm_guard_want_$key"

    private fun wanted(ctx: Context, key: String): Boolean =
        runCatching { prefs(ctx).getBoolean(wantKey(key), false) }.getOrDefault(false)

    /** 当前真状态（只读检测，不弹窗）。root 以本进程实测为准。 */
    fun snapshot(ctx: Context): Map<String, Boolean> {
        val c = ctx.applicationContext
        return linkedMapOf(
            "root" to ChannelPolicy.isRootGranted(),
            "overlay" to (Build.VERSION.SDK_INT < 23 ||
                Settings.canDrawOverlays(c)),
            "accessibility" to secureListHas(
                c, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "com.xlm.aperiolite.tools.ApAccessibilityService"),
            "notification_listener" to secureListHas(
                c, "enabled_notification_listeners",
                "com.xlm.aperiolite.tools.ApNotificationListener"),
            "usage" to usageAllowed(c),
            "install" to (Build.VERSION.SDK_INT < 26 ||
                c.packageManager.canRequestPackageInstalls()),
            "files" to (Build.VERSION.SDK_INT < 30 ||
                Environment.isExternalStorageManager()),
            "mic" to granted(c, Manifest.permission.RECORD_AUDIO),
            "notifications" to (Build.VERSION.SDK_INT < 33 ||
                granted(c, Manifest.permission.POST_NOTIFICATIONS)),
            "exact_alarm" to exactAlarmAllowed(c),
            "freeform" to freeformReady(c)
        )
    }

    /**
     * 供自我认知/诊断读取的权限状态：同时区分 Android 实测授权、
     * 用户曾明确需要的目标状态，以及守护最近一次检测结果。
     * 只读，不申请权限、不触发系统弹窗，也不尝试恢复权限。
     */
    fun diagnostics(ctx: Context): Diagnostics {
        val app = ctx.applicationContext
        val p = prefs(app)
        val actual = snapshot(app)
        val states = WANTED.map { (key, label) ->
            val desired = when (key) {
                "overlay" -> floatingDesired(app)
                "wake" -> false
                else -> wanted(app, key)
            }
            PermissionState(
                key = key,
                label = label,
                granted = actual[key] == true,
                desired = desired
            )
        }
        return Diagnostics(
            guardEnabled = enabled(app),
            checkedAt = runCatching { p.getLong(KEY_LAST_CHECK, 0L) }.getOrDefault(0L),
            lastSummary = lastSummary(app),
            states = states
        )
    }

    fun freeformReady(ctx: Context): Boolean {
        val c = ctx.applicationContext
        if (c.packageManager.hasSystemFeature(
                PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT)) return true
        val v = runCatching {
            Settings.Global.getInt(c.contentResolver, "enable_freeform_support", 0)
        }.getOrDefault(0)
        return v == 1
    }

    /** 现在真开着的记成想要的状态；已经记过的不会因为这次掉了就忘掉。 */
    fun rememberGranted(ctx: Context) {
        val snap = snapshot(ctx)
        val edit = prefs(ctx).edit()
        var changed = false
        for ((key, ok) in snap) {
            if (ok && !wanted(ctx, key)) {
                edit.putBoolean(wantKey(key), true); changed = true
            }
        }
        if (changed) edit.apply()
    }

    /**
     * 后台检测+恢复。回前台调用不卡界面；10 分钟内不重复跑，
     * force=true（手动点/开机/覆盖安装/开小窗前）立刻跑。
     * onDone 在主线程回调：节流没真跑也回调当前状态明说
     * 「刚检测过」，不让按钮一直转圈等不到结果。
     */
    fun checkAsync(
        ctx: Context,
        force: Boolean = false,
        manual: Boolean = force,
        onDone: ((Result) -> Unit)? = null
    ) {
        val app = ctx.applicationContext
        // 守护关着：开机/回前台等自动路径一律不跑（以前开机广播
        // 传 force=true 把关闭开关绕过去了）；只有用户在权限页
        // 手动点检测（manual=true）才跑一次。关着时也不记
        // 「想要的状态」，免得关期间开的权限日后被自动恢复。
        if (!enabled(app) && !manual) {
            onDone?.let { cb ->
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        cb(Result(ChannelPolicy.isRootGranted(),
                            ChannelPolicy.bestShellChannel() != null,
                            freeformReady(app), emptyList(), emptyList(),
                            "权限守护已关闭，未自动恢复",
                            System.currentTimeMillis()))
                    }.onFailure { AppLog.swallowed("PermissionGuard", it) }
                }
            }
            return
        }
        rememberGranted(app)
        val now = System.currentTimeMillis()
        val last = runCatching { prefs(app).getLong(KEY_LAST_CHECK, 0L) }
            .getOrDefault(0L)
        if (!force && checkedThisProcess && now - last < 10 * 60_000L) {
            restoreServices(app)
            if (onDone != null) {
                val snap = snapshot(app)
                val missing = WANTED.filter { (k, _) ->
                    wanted(app, k) && snap[k] != true
                }.values.toList()
                val mins = ((now - last) / 60_000L).coerceAtLeast(0)
                val result = Result(
                    ChannelPolicy.isRootGranted(),
                    ChannelPolicy.bestShellChannel() != null,
                    freeformReady(app), emptyList(), missing,
                    "刚检测过（" + mins + " 分钟前），未重复检测" +
                        if (missing.isEmpty()) "，权限都在"
                        else "；掉了：" + missing.joinToString("、"),
                    now)
                Handler(Looper.getMainLooper()).post {
                    runCatching { onDone(result) }.onFailure {
                        AppLog.log("权限", "检测回调失败：" +
                            it.javaClass.simpleName) }
                }
            }
            return
        }
        synchronized(lock) {
            if (checking) {
                // 已在检测：回调排队等这次结果，别让按钮一直转圈
                if (onDone != null) pendingCallbacks += onDone
                return
            }
            checking = true
            if (onDone != null) pendingCallbacks += onDone
        }
        // 单飞由 checking 标志保证、不 join/interrupt，走共享池；
        // 提交本身失败仍走下面 catch 复位放行排队回调
        try {
        AppExecutors.launch("perm-guard") {
            var result: Result? = null
            try {
                result = try {
                checkAndRestore(app, force, manual = manual)
            } catch (e: Exception) {
                AppLog.log("权限", "检测恢复失败：" +
                    e.javaClass.simpleName)
                val snap = snapshot(app)
                val missing = WANTED.filter { (k, _) ->
                    wanted(app, k) && snap[k] != true
                }.values.toList()
                Result(
                    ChannelPolicy.isRootGranted(),
                    ChannelPolicy.bestShellChannel() != null,
                    freeformReady(app), emptyList(), missing,
                    if (missing.isEmpty()) "权限都在"
                    else "掉了：" + missing.joinToString("、"),
                    System.currentTimeMillis()
                )
            }
            } finally {
                // 无论检测/恢复服务/回调哪一步抛异常，checking
                // 必须复位：以前 restoreServices 一抛，checking
                // 永远 true，之后所有检测都只排队不跑、按钮转圈。
                checkedThisProcess = true
                val callbacks = synchronized(lock) {
                    checking = false
                    pendingCallbacks.toList()
                        .also { pendingCallbacks.clear() }
                }
                runCatching { restoreServices(app) }
                    .onFailure { AppLog.log("权限",
                        "恢复服务失败：" + it.javaClass.simpleName) }
                val done = result
                if (done != null && callbacks.isNotEmpty()) {
                    Handler(Looper.getMainLooper()).post {
                        callbacks.forEach { cb ->
                            runCatching { cb(done) }.onFailure {
                                AppLog.log("权限", "检测回调失败：" +
                                    it.javaClass.simpleName) } }
                    }
                }
            }
        }
        } catch (_: Exception) {
            // 线程起不来也要复位并放行排队回调，不挂死
            val callbacks = synchronized(lock) {
                checking = false
                pendingCallbacks.toList().also { pendingCallbacks.clear() }
            }
            val fallback = Result(ChannelPolicy.isRootGranted(),
                ChannelPolicy.bestShellChannel() != null,
                freeformReady(app), emptyList(), emptyList(),
                "权限检测没跑起来，稍后再点一次",
                System.currentTimeMillis())
            if (callbacks.isNotEmpty()) {
                Handler(Looper.getMainLooper()).post {
                    callbacks.forEach { runCatching { it(fallback) }.onFailure { AppLog.swallowed("PermissionGuard", it) } }
                }
            }
        }
    }

    /** 同步版（后台线程调用）：开小窗前先把 root/自由窗口恢复好再打开。 */
    fun ensureWindowedReady(ctx: Context): Boolean {
        val app = ctx.applicationContext
        markFreeformDesired(app)
        if (!enabled(app)) {
            // 守护关着就不自动验 su/补开关，只用现成的通道状态
            return ChannelPolicy.bestShellChannel() != null || freeformReady(app)
        }
        val result = checkAndRestore(app, force = false, windowOnly = true)
        return result.shellReady || result.freeformReady
    }

    private fun checkAndRestore(
        ctx: Context,
        force: Boolean,
        windowOnly: Boolean = false,
        manual: Boolean = force
    ): Result = synchronized(restoreLock) {
        checkAndRestoreLocked(ctx, force, windowOnly, manual)
    }

    private fun checkAndRestoreLocked(
        ctx: Context,
        force: Boolean,
        windowOnly: Boolean = false,
        manual: Boolean = force
    ): Result {
        rememberGranted(ctx)
        val before = snapshot(ctx)
        val p = prefs(ctx)
        val migrated = runCatching { p.getBoolean(KEY_MIGRATED, false) }
            .getOrDefault(false)

        // 1) root 恢复：曾经授权过（或旧版迁移第一次、本机有 root 环境）
        //    就静默验 su。KernelSU 记住了直接成功；真被撤销会弹一次框，
        //    失败后冷却，免得每次回前台都弹。
        var rootReady = ChannelPolicy.isRootGranted()
        // 内存里记着可用但很久没实测：复验一次，真掉了就别再假装可用
        if (rootReady && ChannelPolicy.rootStale()) {
            rootReady = ChannelPolicy.requestRootAccess(ctx, ShellTimeouts.ROOT_RESTORE_SEC)
        }
        val rootWanted = wanted(ctx, "root")
        val nextProbe = runCatching { p.getLong(KEY_ROOT_NEXT_PROBE, 0L) }
            .getOrDefault(0L)
        val revokedSuspected = runCatching {
            p.getBoolean(KEY_ROOT_REVOKED, false)
        }.getOrDefault(false)
        // 只在用户真授权过（rootWanted）时才静默验 su：首次安装/
        // 旧版迁移没授权过的不主动弹 KernelSU 框。自动验失败过
        // 一次就当「可能被用户主动撤销」，自动路径不再反复验
        // （撤销后每回前台弹一次框、甚至被管理器记住又恢复，
        // 都跟用户对着干）；用户手动点检测/请求授权才再验。
        val shouldProbeRoot = !rootReady && rootWanted &&
            ChannelPolicy.rootEnvironmentPresent(ctx) &&
            (manual || !revokedSuspected) &&
            (force || System.currentTimeMillis() >= nextProbe)
        if (shouldProbeRoot) {
            rootReady = ChannelPolicy.requestRootAccess(ctx, ShellTimeouts.ROOT_RESTORE_SEC)
            if (rootReady) {
                markRootDesired(ctx)
            } else {
                p.edit()
                    .putBoolean(KEY_ROOT_REVOKED, true)
                    .putLong(KEY_ROOT_NEXT_PROBE,
                        System.currentTimeMillis() + 30 * 60_000L)
                    .apply()
            }
        }
        if (!migrated) p.edit().putBoolean(KEY_MIGRATED, true).apply()

        // 2) 有命令通道（root/Shizuku）就把掉掉的补回去，一条脚本跑完
        val shellReady = ChannelPolicy.bestShellChannel() != null
        if (shellReady) {
            val script = restoreScript(ctx, before, windowOnly, manual)
            if (script.isNotBlank()) {
                ChannelPolicy.runShell(script)
                // appops/settings 写完系统要一小会儿才反映到检测接口
                Thread.sleep(350)
            }
        }

        val after = snapshot(ctx)
        val restored = WANTED.filter { (k, _) ->
            before[k] != true && after[k] == true
        }.values.toList()
        val missing = WANTED.filter { (k, _) ->
            wanted(ctx, k) && after[k] != true &&
                (!windowOnly || k == "root" || k == "freeform")
        }.values.toList()
        val summary = when {
            missing.isEmpty() && restored.isEmpty() -> "权限都在，root/小窗正常"
            missing.isEmpty() -> "已自动恢复：" + restored.joinToString("、")
            restored.isNotEmpty() ->
                "已恢复 " + restored.joinToString("、") +
                    "；还掉着：" + missing.joinToString("、") +
                    "（去权限页点开）"
            else -> "掉了：" + missing.joinToString("、") +
                when {
                    !manual ->
                        "（敏感权限不自动补回：是自己关的就不用管，" +
                            "想恢复去权限页点检测）"
                    shellReady -> "（自动补没成功，去权限页点开）"
                    else -> "（root/Shizuku 都没通，补不了，去权限页开启一条）"
                }
        }
        val now = System.currentTimeMillis()
        if (!windowOnly) {
            p.edit()
                .putLong(KEY_LAST_CHECK, now)
                .putString(KEY_LAST_SUMMARY, summary)
                .apply()
        }
        return Result(
            ChannelPolicy.isRootGranted(),
            ChannelPolicy.bestShellChannel() != null,
            freeformReady(ctx), restored, missing, summary, now
        )
    }

    /**
     * 恢复脚本：只补「曾经开过、现在掉了」的，不给用户没开过的乱开。
     * 小窗开关和后台保活（防系统把悬浮/唤醒服务清掉）每次顺带校准，
     * 都是幂等的，重复跑无副作用。
     */
    private fun restoreScript(
        ctx: Context,
        before: Map<String, Boolean>,
        windowOnly: Boolean,
        manual: Boolean = false
    ): String {
        val pkg = ctx.packageName
        val cmds = mutableListOf<String>()
        // 敏感权限（无障碍/通知读取/悬浮窗/文件/安装/麦克风/
        // 通知/使用情况）只在用户手动点检测时才补：分不清是被
        // 系统清掉还是用户自己在设置里撤销的，自动静默补回等于
        // 撤销无效。自动路径只校准保活/小窗这类非敏感项，
        // 敏感项掉了在摘要里明说、等用户点检测或去权限页开。
        val sensitive = setOf("overlay", "accessibility",
            "notification_listener", "usage", "install", "files",
            "mic", "notifications")
        fun dropped(key: String) = wanted(ctx, key) &&
            before[key] != true && (manual || key !in sensitive)

        if (!windowOnly) {
            if (dropped("overlay")) {
                cmds += "cmd appops set --uid $pkg SYSTEM_ALERT_WINDOW allow"
                cmds += "appops set $pkg SYSTEM_ALERT_WINDOW allow"
            }
            if (dropped("usage")) {
                cmds += "cmd appops set --uid $pkg GET_USAGE_STATS allow"
                cmds += "appops set $pkg GET_USAGE_STATS allow"
            }
            if (dropped("install")) {
                cmds += "cmd appops set --uid $pkg REQUEST_INSTALL_PACKAGES allow"
                cmds += "appops set $pkg REQUEST_INSTALL_PACKAGES allow"
            }
            if (dropped("files")) {
                cmds += "cmd appops set --uid $pkg MANAGE_EXTERNAL_STORAGE allow"
                cmds += "appops set $pkg MANAGE_EXTERNAL_STORAGE allow"
            }
            if (dropped("exact_alarm")) {
                cmds += "cmd appops set --uid $pkg SCHEDULE_EXACT_ALARM allow"
                cmds += "appops set $pkg SCHEDULE_EXACT_ALARM allow"
            }
            if (dropped("mic"))
                cmds += "pm grant $pkg ${Manifest.permission.RECORD_AUDIO}"
            if (dropped("notifications") && Build.VERSION.SDK_INT >= 33)
                cmds += "pm grant $pkg ${Manifest.permission.POST_NOTIFICATIONS}"
            if (dropped("accessibility")) {
                val comp = "$pkg/com.xlm.aperiolite.tools.ApAccessibilityService"
                val merged = mergeSecureList(
                    ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, comp)
                cmds += "settings put secure enabled_accessibility_services " +
                    shellQuote(merged)
                cmds += "settings put secure accessibility_enabled 1"
            }
            if (dropped("notification_listener")) {
                val comp = "$pkg/com.xlm.aperiolite.tools.ApNotificationListener"
                val merged = mergeSecureList(
                    ctx, "enabled_notification_listeners", comp)
                cmds += "settings put secure enabled_notification_listeners " +
                    shellQuote(merged)
                cmds += "cmd notification allow_listener $comp"
            }
            // 后台保活校准：防三星/移植 ROM 把悬浮窗、唤醒服务当睡着应用清掉
            cmds += "cmd appops set --uid $pkg RUN_IN_BACKGROUND allow"
            cmds += "cmd appops set --uid $pkg RUN_ANY_IN_BACKGROUND allow"
            cmds += "dumpsys deviceidle whitelist +$pkg"
        }
        // 小窗（自由窗口）：开关掉了就补；没用过小窗的不乱改系统设置
        if ((wanted(ctx, "freeform") || windowOnly) &&
            before["freeform"] != true) {
            cmds += "settings put global enable_freeform_support 1"
            cmds += "settings put global force_resizable_activities 1"
            cmds += "settings put global enable_non_resizable_multi_window 1"
            cmds += "settings put global multi_window_enabled 1"
        }
        if (cmds.isEmpty()) return ""
        return cmds.joinToString("; ") { "$it >/dev/null 2>&1" } +
            "; echo perm-guard-ok"
    }

    /** 按原开关把悬浮云朵/唤醒拉回来；用户自己关的不会被拉起。 */
    fun restoreServices(ctx: Context) {
        val app = ctx.applicationContext
        if (!enabled(app)) return
        if (floatingDesired(app) && !UiBridge.floatingRunning(app) &&
            (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(app))) {
            UiBridge.startFloating(app)
        }
        if (wakeDesired(app) && !UiBridge.wakeRunning(app) &&
            granted(app, Manifest.permission.RECORD_AUDIO)) {
            UiBridge.startWake(app)
        }
    }

    private fun granted(ctx: Context, permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun exactAlarmAllowed(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        return runCatching { am?.canScheduleExactAlarms() == true }
            .getOrDefault(false)
    }

    private fun usageAllowed(ctx: Context): Boolean = try {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(),
                ctx.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(),
                ctx.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) { false }

    private fun secureList(ctx: Context, key: String): List<String> =
        runCatching {
            Settings.Secure.getString(ctx.contentResolver, key)
        }.getOrNull().orEmpty()
            .split(':').map { it.trim() }.filter { it.isNotEmpty() }

    private fun secureListHas(ctx: Context, key: String, cls: String): Boolean =
        secureList(ctx, key).any {
            it == "${ctx.packageName}/$cls" ||
                it == "${ctx.packageName}/.${cls.substringAfterLast('.')}" ||
                it.substringBefore('/') == ctx.packageName &&
                it.substringAfter('/', "").endsWith(cls.substringAfterLast('.'))
        }

    private fun mergeSecureList(ctx: Context, key: String, comp: String): String {
        val list = secureList(ctx, key).toMutableList()
        if (list.none { it.substringBefore('/') == ctx.packageName }) list += comp
        return list.joinToString(":")
    }

    private fun shellQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"
}

/**
 * 开机/覆盖安装后立刻检测恢复：权限就是在这两个时刻最容易掉。
 * goAsync 等守护跑完再放行，免得进程被系统回收、恢复跑一半。
 */
class PermissionBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ServiceGuard.guardUnit("PermissionGuard") {
            onReceiveInner(context, intent)
        }
    }

    private fun onReceiveInner(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON") return
        // 只放行一次：回调与兜底超时谁先到谁 finish，后到的是空操作。
        // 以前两边各 finish 一次（兜底还排 20 秒、越过系统广播超时），
        // 第二次在系统 queued-work 线程抛 Broadcast already finished
        // 直接崩进程，runCatching 兜不住异步抛的那次。
        val finisher = goAsync().onceFinisher()
        // 开机/覆盖安装是自动路径：守护关着不跑、敏感权限不静默补。
        // 检测拖过 8 秒兜底先放行广播，检测在共享池里继续跑完。
        PermissionGuard.checkAsync(context, force = true, manual = false) {
            finisher.finish()
        }
    }
}
