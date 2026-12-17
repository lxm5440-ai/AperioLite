package com.xlm.aperiolite.core

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.speech.RecognitionService
import com.xlm.aperiolite.tools.ApAccessibilityService

/**
 * 能力探测为主 + ROM 家族引导为辅（2026-12-17 定版，不按具体机型硬编码）。
 *
 * 决定体验差异的不是机型名，是四类可实测的事：音频通路、截屏/操控通道、
 * 系统权限能力、厂商私有设置页路径。前三类一律运行时探测（查系统 API、
 * 记通道成败），不猜机型；只有厂商私有页（自启动/后台省电/锁屏弹窗，
 * 国内 ROM 路径差异大、跳错页用户就放弃）才按 ROM 家族给候选页，
 * 候选逐个 resolve 校验、跳不过去就退回应用设置页并明说手动路径，
 * 绝不假装打开了。真机每踩到一个 ROM 的坑，就在对应家族补一条候选+单测。
 */
enum class RomFamily(val label: String) {
    XIAOMI("小米/HyperOS"),
    COLOROS("OPPO/一加/realme ColorOS"),
    ORIGINOS("vivo/iQOO OriginOS"),
    HUAWEI("华为/荣耀"),
    SAMSUNG("三星 One UI"),
    AOSP("类原生"),
    OTHER("其他系统")
}

object RomDetect {
    /** 纯逻辑：系统属性优先（刷机/移植包厂商名可能对不上），其次厂商/品牌，
     *  再看 DISPLAY/FINGERPRINT 里的 ROM 名；都认不出就是 OTHER，不猜类原生。 */
    fun family(
        manufacturer: String,
        brand: String,
        display: String = "",
        fingerprint: String = "",
        props: Map<String, String> = emptyMap()
    ): RomFamily {
        fun prop(vararg keys: String) =
            keys.any { !props[it].isNullOrBlank() }
        when {
            prop("ro.mi.os.version.name", "ro.miui.ui.version.name") ->
                return RomFamily.XIAOMI
            prop("ro.build.version.oplusrom", "ro.coloros.version") ->
                return RomFamily.COLOROS
            prop("ro.vivo.os.version", "ro.vivo.os.build.display.id") ->
                return RomFamily.ORIGINOS
            prop("ro.build.version.emui", "ro.build.version.magic") ->
                return RomFamily.HUAWEI
            prop("ro.build.version.oneui") -> return RomFamily.SAMSUNG
        }
        val maker = (manufacturer + " " + brand).lowercase()
        when {
            listOf("xiaomi", "redmi", "poco", "blackshark")
                .any { it in maker } -> return RomFamily.XIAOMI
            listOf("oppo", "oneplus", "realme")
                .any { it in maker } -> return RomFamily.COLOROS
            listOf("vivo", "iqoo").any { it in maker } ->
                return RomFamily.ORIGINOS
            listOf("huawei", "honor").any { it in maker } ->
                return RomFamily.HUAWEI
            "samsung" in maker -> return RomFamily.SAMSUNG
            "google" in maker -> return RomFamily.AOSP
        }
        val rom = (display + " " + fingerprint).lowercase()
        return when {
            "hyperos" in rom || "miui" in rom -> RomFamily.XIAOMI
            "coloros" in rom || "oplus" in rom -> RomFamily.COLOROS
            "originos" in rom || "funtouch" in rom -> RomFamily.ORIGINOS
            "emui" in rom || "magicui" in rom || "harmony" in rom ->
                RomFamily.HUAWEI
            "oneui" in rom -> RomFamily.SAMSUNG
            else -> RomFamily.OTHER
        }
    }

    @Volatile private var cached: RomFamily? = null

    fun current(): RomFamily = cached ?: family(
        Build.MANUFACTURER.orEmpty(), Build.BRAND.orEmpty(),
        Build.DISPLAY.orEmpty(), Build.FINGERPRINT.orEmpty(),
        readProps()).also { cached = it }

    /** SystemProperties 是隐藏 API，反射读不到就退回厂商名判定，不硬闯。 */
    private fun readProps(): Map<String, String> = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java)
        listOf(
            "ro.mi.os.version.name", "ro.miui.ui.version.name",
            "ro.build.version.oplusrom", "ro.coloros.version",
            "ro.vivo.os.version", "ro.vivo.os.build.display.id",
            "ro.build.version.emui", "ro.build.version.magic",
            "ro.build.version.oneui"
        ).associateWith {
            runCatching { get.invoke(null, it) as? String }
                .getOrNull().orEmpty()
        }.filterValues { it.isNotBlank() }
    }.getOrDefault(emptyMap())
}

/** 厂商私有设置页引导：候选按序试，resolve 不到就跳过，最后必有应用设置页兜底。 */
enum class GuideTarget(val label: String) {
    AUTO_START("自启动管理"),
    VENDOR_BATTERY("后台省电管理"),
    LOCK_POPUP("锁屏/后台弹窗")
}

sealed interface GuideCandidate {
    /** extras 值里的 {package} 打开时替换成自家包名。 */
    data class Component(
        val pkg: String,
        val cls: String,
        val extras: Map<String, String> = emptyMap()
    ) : GuideCandidate

    data class Action(
        val action: String,
        val withPackage: Boolean = false
    ) : GuideCandidate

    data object AppDetails : GuideCandidate
}

object RomGuide {
    private fun c(pkg: String, cls: String,
                  extras: Map<String, String> = emptyMap()) =
        GuideCandidate.Component(pkg, cls, extras)

    /** 厂商候选页（各 ROM 版本路径会变，所以只当候选、打开前 resolve 校验）。
     *  末尾统一追加标准兜底：电池类先系统电池优化列表，最后应用设置页。 */
    fun candidates(family: RomFamily, target: GuideTarget):
            List<GuideCandidate> {
        val vendor: List<GuideCandidate> = when (family) {
            RomFamily.XIAOMI -> when (target) {
                GuideTarget.AUTO_START -> listOf(c(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart" +
                        ".AutoStartManagementActivity"))
                GuideTarget.VENDOR_BATTERY -> listOf(c(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                    mapOf("package_name" to "{package}",
                        "package_label" to "Aperio")))
                GuideTarget.LOCK_POPUP -> listOf(c(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.permissions" +
                        ".PermissionsEditorActivity",
                    mapOf("extra_pkgname" to "{package}")))
            }
            RomFamily.COLOROS -> when (target) {
                GuideTarget.AUTO_START, GuideTarget.LOCK_POPUP -> listOf(
                    c("com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup" +
                            ".StartupAppListActivity"),
                    c("com.oplus.safecenter",
                        "com.oplus.safecenter.startupapp" +
                            ".StartupAppListActivity"),
                    c("com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startupapp" +
                            ".StartupAppListActivity"))
                GuideTarget.VENDOR_BATTERY -> listOf(
                    c("com.coloros.oppoguardelf",
                        "com.coloros.powermanager.fuelgaue" +
                            ".PowerUsageModelActivity"),
                    c("com.oplus.battery",
                        "com.oplus.powermanager.fuelgaue" +
                            ".PowerUsageModelActivity"))
            }
            RomFamily.ORIGINOS -> when (target) {
                GuideTarget.AUTO_START, GuideTarget.LOCK_POPUP -> listOf(
                    c("com.vivo.permissionmanager",
                        "com.vivo.permissionmanager.activity" +
                            ".BgStartUpManagerActivity"))
                GuideTarget.VENDOR_BATTERY -> listOf(
                    c("com.vivo.abe",
                        "com.vivo.applicationbehaviorengine.ui" +
                            ".ExcessivePowerManagerActivity"),
                    c("com.iqoo.powersaving",
                        "com.iqoo.powersaving.PowerSavingManagerActivity"))
            }
            RomFamily.HUAWEI -> when (target) {
                GuideTarget.AUTO_START, GuideTarget.LOCK_POPUP -> listOf(
                    c("com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui" +
                            ".StartupNormalAppListActivity"),
                    c("com.hihonor.systemmanager",
                        "com.hihonor.systemmanager.startupmgr.ui" +
                            ".StartupNormalAppListActivity"))
                GuideTarget.VENDOR_BATTERY -> listOf(
                    c("com.huawei.systemmanager",
                        "com.huawei.systemmanager.power.ui" +
                            ".HwPowerManagerActivity"),
                    c("com.hihonor.systemmanager",
                        "com.hihonor.systemmanager.power.ui" +
                            ".HwPowerManagerActivity"))
            }
            RomFamily.SAMSUNG -> listOf(
                // 三星没有自启动开关：三类都去电池页，靠休眠名单/不受限制保活
                c("com.samsung.android.lool",
                    "com.samsung.android.sm.ui.battery.BatteryActivity"),
                c("com.samsung.android.sm",
                    "com.samsung.android.sm.ui.battery.BatteryActivity"))
            RomFamily.AOSP, RomFamily.OTHER -> emptyList()
        }
        val fallback = when (target) {
            GuideTarget.VENDOR_BATTERY -> listOf(
                GuideCandidate.Action(
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                GuideCandidate.AppDetails)
            else -> listOf(GuideCandidate.AppDetails)
        }
        return vendor + fallback
    }

    /** 直达页打不开时的手动路径，按家族写人话，不让用户自己猜菜单。 */
    fun steps(family: RomFamily, target: GuideTarget): String =
        when (family) {
            RomFamily.XIAOMI -> when (target) {
                GuideTarget.AUTO_START ->
                    "手机管家→应用管理→权限→自启动管理，打开 Aperio"
                GuideTarget.VENDOR_BATTERY ->
                    "设置→省电与电池→应用智能省电→Aperio→无限制"
                GuideTarget.LOCK_POPUP ->
                    "设置→应用设置→应用管理→Aperio→权限→" +
                        "锁屏显示/后台弹出界面，选允许"
            }
            RomFamily.COLOROS -> when (target) {
                GuideTarget.AUTO_START ->
                    "设置→应用→自启动管理，打开 Aperio"
                GuideTarget.VENDOR_BATTERY ->
                    "设置→应用→应用管理→Aperio→耗电管理→" +
                        "允许完全后台行为"
                GuideTarget.LOCK_POPUP ->
                    "设置→应用→应用管理→Aperio→权限→" +
                        "锁屏/后台弹窗，选允许"
            }
            RomFamily.ORIGINOS -> when (target) {
                GuideTarget.AUTO_START ->
                    "i管家→应用管理→权限管理→自启动，打开 Aperio"
                GuideTarget.VENDOR_BATTERY ->
                    "设置→电池→后台耗电管理→Aperio→允许后台高耗电"
                GuideTarget.LOCK_POPUP ->
                    "设置→应用与权限→权限管理→Aperio→" +
                        "锁屏显示/后台弹出，选允许"
            }
            RomFamily.HUAWEI -> when (target) {
                GuideTarget.AUTO_START ->
                    "手机管家→应用启动管理→Aperio→关闭自动管理，" +
                        "三项全打开"
                GuideTarget.VENDOR_BATTERY ->
                    "设置→电池→更多电池设置，或应用启动管理里" +
                        "允许后台活动"
                GuideTarget.LOCK_POPUP ->
                    "设置→应用和服务→应用管理→Aperio→权限→" +
                        "锁屏显示，选允许"
            }
            RomFamily.SAMSUNG ->
                "三星没有自启动开关：设置→电池→后台使用限制→" +
                    "从不自动休眠的应用加上 Aperio；应用→Aperio→" +
                    "电池选不受限制"
            RomFamily.AOSP, RomFamily.OTHER -> when (target) {
                GuideTarget.AUTO_START ->
                    "系统设置→应用→Aperio，确认没有被限制后台活动"
                GuideTarget.VENDOR_BATTERY ->
                    "系统设置→应用→Aperio→电池→不受限制"
                GuideTarget.LOCK_POPUP ->
                    "系统设置→应用→Aperio→通知，确认允许锁屏显示"
            }
        }

    /** 真打开并明说打开的是哪一页；厂商页不存在就退兜底并给手动路径。 */
    fun open(ctx: Context, target: GuideTarget): String {
        val family = RomDetect.current()
        val pm = ctx.packageManager
        for (cand in candidates(family, target)) {
            val intent = when (cand) {
                is GuideCandidate.Component -> Intent().apply {
                    component = ComponentName(cand.pkg, cand.cls)
                    cand.extras.forEach { (k, v) ->
                        putExtra(k, v.replace("{package}", ctx.packageName))
                    }
                }
                is GuideCandidate.Action -> Intent(cand.action).apply {
                    if (cand.withPackage) data =
                        Uri.parse("package:" + ctx.packageName)
                }
                GuideCandidate.AppDetails -> Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + ctx.packageName))
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pm.resolveActivity(intent, 0) == null) continue
            val opened = runCatching { ctx.startActivity(intent) }
                .isSuccess
            if (!opened) continue
            return if (cand is GuideCandidate.Component)
                "已打开${family.label}的${target.label}，" +
                    "把 Aperio 打开/设为不限制"
            else "这台系统没有${target.label}直达页，已打开应用设置：" +
                steps(family, target)
        }
        return "打不开系统设置页，手动走：" + steps(family, target)
    }
}

/** 运行时能力探测：全部查系统 API 实测，不按机型猜。 */
data class DeviceCapabilities(
    val romFamily: RomFamily,
    val sdkInt: Int,
    val overlay: Boolean,
    val fullScreenIntent: Boolean,
    val batteryExempt: Boolean,
    val notifications: Boolean,
    val micGranted: Boolean,
    val aec: Boolean,
    val noiseSuppressor: Boolean,
    val agc: Boolean,
    val recognitionEngines: Int,
    val accessibility: Boolean,
    val accessibilityRunning: Boolean,
    val notificationListener: Boolean,
    val usageAccess: Boolean,
    val installUnknown: Boolean,
    val allFiles: Boolean,
    val shellChannelLabel: String
)

object CapabilityProbe {
    fun probe(ctx: Context): DeviceCapabilities {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val pm = ctx.getSystemService(PowerManager::class.java)
        fun secureContains(key: String) = runCatching {
            Settings.Secure.getString(ctx.contentResolver, key)
                ?.contains(ctx.packageName) == true
        }.getOrDefault(false)
        val usage = runCatching {
            val ops = ctx.getSystemService(AppOpsManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29)
                ops.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), ctx.packageName)
            else ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(), ctx.packageName)
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
        // 识别引擎数不含自家注册的圈选识别服务，免得把自己算成可用引擎
        val engines = runCatching {
            ctx.packageManager.queryIntentServices(
                Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .count { it.serviceInfo.packageName != ctx.packageName }
        }.getOrDefault(0)
        return DeviceCapabilities(
            romFamily = RomDetect.current(),
            sdkInt = Build.VERSION.SDK_INT,
            overlay = Settings.canDrawOverlays(ctx),
            fullScreenIntent = Build.VERSION.SDK_INT < 34 ||
                runCatching { nm.canUseFullScreenIntent() }
                    .getOrDefault(false),
            batteryExempt = runCatching {
                pm.isIgnoringBatteryOptimizations(ctx.packageName)
            }.getOrDefault(false),
            notifications = runCatching { nm.areNotificationsEnabled() }
                .getOrDefault(false),
            micGranted = ctx.checkSelfPermission(
                Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
            aec = runCatching { AcousticEchoCanceler.isAvailable() }
                .getOrDefault(false),
            noiseSuppressor = runCatching {
                NoiseSuppressor.isAvailable()
            }.getOrDefault(false),
            agc = runCatching { AutomaticGainControl.isAvailable() }
                .getOrDefault(false),
            recognitionEngines = engines,
            accessibility = secureContains(
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            accessibilityRunning = ApAccessibilityService.instance != null,
            notificationListener =
                secureContains("enabled_notification_listeners"),
            usageAccess = usage,
            installUnknown = Build.VERSION.SDK_INT < 26 ||
                ctx.packageManager.canRequestPackageInstalls(),
            allFiles = Build.VERSION.SDK_INT < 30 ||
                Environment.isExternalStorageManager(),
            shellChannelLabel =
                ChannelPolicy.bestShellChannel()?.label ?: "无"
        )
    }

    fun summary(c: DeviceCapabilities): String {
        fun yn(b: Boolean) = if (b) "有" else "无"
        return "${c.romFamily.label} · Android API ${c.sdkInt} · " +
            "识别引擎 ${c.recognitionEngines} 个 · " +
            "回声消除${yn(c.aec)}/降噪${yn(c.noiseSuppressor)}/" +
            "增益${yn(c.agc)} · 命令通道 ${c.shellChannelLabel}"
    }
}

/** 通道成败记忆纯逻辑：刚失败过的通道冷却期内避开，成功过就恢复优先。 */
object ChannelHealthLogic {
    const val COOLDOWN_MS = 10 * 60_000L

    fun shouldSkip(lastFailAt: Long, lastOkAt: Long, now: Long): Boolean =
        lastFailAt > 0 && lastFailAt >= lastOkAt &&
            now - lastFailAt in 0 until COOLDOWN_MS

    /** 看屏优先无障碍截图：根/Shizuku 刚失败且无障碍没在冷却时才避开，
     *  两边都刚失败就仍走根/Shizuku（原顺序），不两边都躲。 */
    fun preferAccessibility(
        shellFailAt: Long, shellOkAt: Long,
        a11yFailAt: Long, a11yOkAt: Long, now: Long
    ): Boolean = shouldSkip(shellFailAt, shellOkAt, now) &&
        !shouldSkip(a11yFailAt, a11yOkAt, now)
}

object ChannelHealth {
    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(
            "device_profile", Context.MODE_PRIVATE)

    fun record(ctx: Context, key: String, ok: Boolean, reason: String = "") {
        val now = System.currentTimeMillis()
        prefs(ctx).edit().apply {
            if (ok) putLong(key + "_ok", now)
            else {
                putLong(key + "_fail", now)
                putString(key + "_reason", reason.take(120))
            }
        }.apply()
        AppLog.log("通道健康",
            "$key ${if (ok) "成功" else "失败 $reason"}")
    }

    fun lastFailAt(ctx: Context, key: String): Long =
        prefs(ctx).getLong(key + "_fail", 0L)

    fun lastOkAt(ctx: Context, key: String): Long =
        prefs(ctx).getLong(key + "_ok", 0L)

    fun lastReason(ctx: Context, key: String): String =
        prefs(ctx).getString(key + "_reason", "").orEmpty()
}

/** 音频源选择纯逻辑：上次真能录的排第一，刚失败的冷却期内排后；
 *  全部在冷却就保持原顺序照试，不因为记忆把自己锁死没麦可用。 */
object AudioSourcePolicy {
    fun order(
        candidates: List<Int>,
        lastGood: Int,
        badUntil: Map<Int, Long>,
        now: Long
    ): List<Int> {
        val usable = candidates.filter { (badUntil[it] ?: 0L) <= now }
        val pool = usable.ifEmpty { candidates }
        val rest = candidates.filter { it !in pool }
        val sorted = pool.sortedBy { if (it == lastGood) 0 else 1 }
        return sorted + rest
    }
}

object AudioSourceMemory {
    private const val BAD_COOLDOWN_MS = 30 * 60_000L

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(
            "device_profile", Context.MODE_PRIVATE)

    fun order(ctx: Context, candidates: List<Int>): List<Int> {
        val sp = prefs(ctx)
        val badUntil = candidates.associateWith {
            sp.getLong("audio_bad_$it", 0L)
        }
        return AudioSourcePolicy.order(
            candidates, sp.getInt("audio_last_good", -1),
            badUntil, System.currentTimeMillis())
    }

    fun recordGood(ctx: Context, source: Int) {
        prefs(ctx).edit()
            .putInt("audio_last_good", source)
            .remove("audio_bad_$source")
            .apply()
    }

    fun recordBad(ctx: Context, source: Int) {
        prefs(ctx).edit()
            .putLong("audio_bad_$source",
                System.currentTimeMillis() + BAD_COOLDOWN_MS)
            .apply()
        AppLog.log("音频源", "source=$source 创建/启动失败，冷却30分钟")
    }
}
