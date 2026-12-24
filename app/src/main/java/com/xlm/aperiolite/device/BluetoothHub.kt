package com.xlm.aperiolite.device

import com.xlm.aperiolite.core.AppLog

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 蓝牙扫描/连接中枢（2026-12-22 新增批，攒批未真机验）。
 * 入口是 tools/Ap1DeviceTools.kt 的「蓝牙管理」工具
 * （bluetooth_manage）：自然说法先过 [BluetoothLogic.parseIntent]
 * 防误触发，打开/关闭蓝牙归开关工具、本文件不抢。
 *
 * 分两层：
 * - [BluetoothLogic] 纯逻辑：权限判定、去重排序、超时、连接状态机、
 *   自然说法解析、失败原因说人话。单测只测这一层，不碰 Android。
 * - [BluetoothHub] 真执行：经典发现 + BLE 扫描双路合并、到时自动停；
 *   连接走配对（createBond）+ 音频 profile 反射连接，连没连上以
 *   profile 回读为准，不假报成功；系统不让直连就打开蓝牙设置明说。
 *
 * 权限（Android 12 / SDK31 起）：扫描要 BLUETOOTH_SCAN（清单带
 * neverForLocation，不拿扫描结果推定位），读设备名/配对/连接要
 * BLUETOOTH_CONNECT，两者都在系统「附近的设备」权限组里。
 * Android 11 及以下：旧 BLUETOOTH/BLUETOOTH_ADMIN（清单 maxSdk30）
 * 是普通权限装时即给；但发现/扫描结果在 10/11 上还要定位权限，
 * 没给就扫不到，明说出路不装扫到 0 个。
 */

/** 一台蓝牙设备的信息快照（扫描结果/已配对列表共用）。 */
data class BtDeviceInfo(
    val address: String,
    val name: String = "",
    /** 信号强度 dBm，越接近 0 越强；已配对列表里通常没有。 */
    val rssi: Int? = null,
    val bonded: Boolean = false,
    val connected: Boolean = false
) {
    val displayName: String get() = name.ifBlank { "未知设备" }
}

/** 要办的事，决定要哪几个权限。 */
enum class BtAction { SCAN, CONNECT, LIST_BONDED }

sealed interface BtPermissionState {
    data object Granted : BtPermissionState
    data class Missing(val permissions: List<String>) : BtPermissionState
}

/** 连接失败原因，文案见 [BluetoothLogic.failReasonText]。 */
enum class BtFailReason {
    BLUETOOTH_OFF, NO_PERMISSION, NOT_FOUND, PAIR_REJECTED,
    TIMEOUT, SYSTEM_REFUSED, DISCONNECTED, UNKNOWN
}

/** 连接状态机：未连 / 连接中 / 已连 / 失败（带原因）。 */
sealed interface BtConnState {
    data object Idle : BtConnState
    data class Connecting(
        val address: String, val name: String, val sinceMs: Long
    ) : BtConnState
    data class Connected(val address: String, val name: String) : BtConnState
    data class Failed(
        val address: String, val name: String, val reason: BtFailReason
    ) : BtConnState
}

sealed interface BtConnEvent {
    data class Start(
        val address: String, val name: String, val nowMs: Long
    ) : BtConnEvent
    data object Succeeded : BtConnEvent
    data class Failed(val reason: BtFailReason) : BtConnEvent
    data object Disconnected : BtConnEvent
    /** 周期检查：连接中超过时限自动判超时失败，不无限挂着。 */
    data class Tick(val nowMs: Long) : BtConnEvent
}

/** 自然说法解析结果：疑问/否定/讨论一律 [None]，不误触发。 */
sealed interface BtIntent {
    data object Scan : BtIntent
    /** target 为空 = 没说清连哪个，由连接层按已配对情况定/反问清单。 */
    data class Connect(val target: String) : BtIntent
    data object ListBonded : BtIntent
    data object Status : BtIntent
    data object None : BtIntent
}

/** 按名字/地址找目标设备的结果，多候选不乱连、列出来让用户说清。 */
sealed interface BtTargetMatch {
    data class Found(val device: BtDeviceInfo) : BtTargetMatch
    data class Ambiguous(val candidates: List<BtDeviceInfo>) : BtTargetMatch
    data object NotFound : BtTargetMatch
}

object BluetoothLogic {
    const val PERM_SCAN = "android.permission.BLUETOOTH_SCAN"
    const val PERM_CONNECT = "android.permission.BLUETOOTH_CONNECT"
    const val PERM_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"

    /** 扫描默认 15 秒自动停；太短扫不全、太长费电，用户给值也夹住。 */
    const val DEFAULT_SCAN_TIMEOUT_MS = 15_000L
    const val MIN_SCAN_TIMEOUT_MS = 3_000L
    const val MAX_SCAN_TIMEOUT_MS = 30_000L

    /** 连接/配对等待上限，过了判超时失败并说出路。 */
    const val CONNECT_TIMEOUT_MS = 20_000L

    /**
     * 某动作在某系统版本上需要的运行时权限。
     * 12+ 扫描要 SCAN+CONNECT（读扫描到的设备名也要 CONNECT）；
     * 11 及以下旧蓝牙权限是普通权限不用申请，扫描结果靠定位权限放行。
     */
    fun requiredPermissions(sdkInt: Int, action: BtAction): List<String> =
        if (sdkInt >= 31) when (action) {
            BtAction.SCAN -> listOf(PERM_SCAN, PERM_CONNECT)
            BtAction.CONNECT, BtAction.LIST_BONDED -> listOf(PERM_CONNECT)
        } else when (action) {
            BtAction.SCAN -> listOf(PERM_FINE_LOCATION)
            BtAction.CONNECT, BtAction.LIST_BONDED -> emptyList()
        }

    fun permissionState(
        sdkInt: Int, granted: Set<String>, action: BtAction
    ): BtPermissionState {
        val missing = requiredPermissions(sdkInt, action)
            .filter { it !in granted }
        return if (missing.isEmpty()) BtPermissionState.Granted
        else BtPermissionState.Missing(missing)
    }

    fun clampScanTimeout(requestedMs: Long?): Long =
        (requestedMs ?: DEFAULT_SCAN_TIMEOUT_MS)
            .coerceIn(MIN_SCAN_TIMEOUT_MS, MAX_SCAN_TIMEOUT_MS)

    /** 扫描是否该自动停：到时即停；时钟回拨（now<start）不误停。 */
    fun shouldStopScan(startMs: Long, nowMs: Long, timeoutMs: Long): Boolean =
        nowMs >= startMs && nowMs - startMs >= timeoutMs

    fun scanRemainingMs(startMs: Long, nowMs: Long, timeoutMs: Long): Long =
        (timeoutMs - (nowMs - startMs)).coerceAtLeast(0L)

    /**
     * 扫描结果去重排序：同地址只留一条（信号取最强那次、名字取
     * 非空的、已配对/已连接任一为真即真）；排序已配对优先，
     * 其次信号强在前（没信号值的排后面），同信号按名字稳定排。
     */
    fun dedupeAndSort(devices: List<BtDeviceInfo>): List<BtDeviceInfo> {
        val byAddress = LinkedHashMap<String, MutableList<BtDeviceInfo>>()
        for (d in devices) {
            val addr = d.address.trim().uppercase()
            if (addr.isEmpty()) continue
            byAddress.getOrPut(addr) { mutableListOf() }.add(d)
        }
        val merged = byAddress.map { (addr, list) ->
            val strongest = list.maxByOrNull { it.rssi ?: Int.MIN_VALUE }
            BtDeviceInfo(
                address = addr,
                name = list.firstOrNull { it.name.isNotBlank() }?.name
                    ?: strongest?.name.orEmpty(),
                rssi = list.mapNotNull { it.rssi }.maxOrNull(),
                bonded = list.any { it.bonded },
                connected = list.any { it.connected })
        }
        return merged.sortedWith(
            compareByDescending<BtDeviceInfo> { it.bonded }
                .thenByDescending { it.connected }
                .thenByDescending { it.rssi ?: Int.MIN_VALUE }
                .thenBy { it.displayName })
    }

    /** 连接状态机迁移：非法迁移保持原状态，不凭空变已连。 */
    fun transition(
        state: BtConnState, event: BtConnEvent,
        connectTimeoutMs: Long = CONNECT_TIMEOUT_MS
    ): BtConnState = when (event) {
        is BtConnEvent.Start ->
            BtConnState.Connecting(event.address, event.name, event.nowMs)
        BtConnEvent.Succeeded -> when (state) {
            is BtConnState.Connecting ->
                BtConnState.Connected(state.address, state.name)
            else -> state
        }
        is BtConnEvent.Failed -> when (state) {
            is BtConnState.Connecting ->
                BtConnState.Failed(state.address, state.name, event.reason)
            else -> state
        }
        BtConnEvent.Disconnected -> when (state) {
            is BtConnState.Connected -> BtConnState.Idle
            is BtConnState.Connecting -> BtConnState.Failed(
                state.address, state.name, BtFailReason.DISCONNECTED)
            else -> state
        }
        is BtConnEvent.Tick -> when {
            state is BtConnState.Connecting &&
                event.nowMs - state.sinceMs >= connectTimeoutMs ->
                BtConnState.Failed(
                    state.address, state.name, BtFailReason.TIMEOUT)
            else -> state
        }
    }

    fun failReasonText(reason: BtFailReason, name: String): String {
        val who = name.ifBlank { "这台设备" }
        return when (reason) {
            BtFailReason.BLUETOOTH_OFF ->
                "蓝牙关着，连不了。打开蓝牙后再说一次「连接$who」"
            BtFailReason.NO_PERMISSION ->
                "还没给蓝牙权限，连不了。去应用设置→权限→" +
                    "「附近的设备」选允许，回来再说一次"
            BtFailReason.NOT_FOUND ->
                "没找到「$who」。确认它开机、在附近，耳机先开盖或" +
                    "长按进配对模式，再说「扫蓝牙」看看"
            BtFailReason.PAIR_REJECTED ->
                "配对没成，可能是设备上没点确认或不在配对模式。" +
                    "让「$who」进配对模式（耳机长按/开盖闪灯）再连一次"
            BtFailReason.TIMEOUT ->
                "连「$who」等太久没回应，已停下。靠近一点、确认它" +
                    "没连着别的手机，再连一次"
            BtFailReason.SYSTEM_REFUSED ->
                "系统不让应用直接连「$who」。已打开蓝牙设置，" +
                    "点它的名字手动连一下"
            BtFailReason.DISCONNECTED ->
                "「$who」连接中途断了。确认它有电、在附近再连一次"
            BtFailReason.UNKNOWN ->
                "连「$who」没成，系统没给出原因。先说「扫蓝牙」" +
                    "看它在不在，再连一次"
        }
    }

    fun stateText(state: BtConnState): String = when (state) {
        BtConnState.Idle -> "现在没在连接蓝牙设备"
        is BtConnState.Connecting ->
            "正在连接「${state.name.ifBlank { state.address }}」…"
        is BtConnState.Connected ->
            "已连接「${state.name.ifBlank { state.address }}」"
        is BtConnState.Failed -> failReasonText(state.reason, state.name)
    }

    fun noAdapterText(): String =
        "这台手机读不到蓝牙，没法扫描和连接"

    /** 蓝牙没开的出路：已弹系统开启确认时明说要点允许、未完成。 */
    fun bluetoothOffText(poppedEnableDialog: Boolean): String =
        if (poppedEnableDialog)
            "蓝牙现在关着。已弹出系统开启确认，点「允许」打开后，" +
                "再说一次刚才的话（这次还没执行）"
        else
            "蓝牙现在关着。先打开蓝牙（下拉通知栏点蓝牙图标，" +
                "或说「打开蓝牙」），再说一次刚才的话"

    /** 没权限的出路：说清去哪开、开哪个，回来重说。
     *  openedSettings=false（纯查询没跳界面）时不谎称已打开。 */
    fun permissionMissingText(
        missing: List<String>, openedSettings: Boolean = true
    ): String {
        val opened = if (openedSettings) "已打开应用设置页：" else
            "去应用设置页："
        return when {
            PERM_FINE_LOCATION in missing ->
                "这台是旧系统，扫蓝牙要定位权限才给结果。" + opened +
                    "点「权限」→「位置信息」选允许，回来再说" +
                    "「扫蓝牙」（这次还没扫）"
            else ->
                "还没给蓝牙权限。" + opened + "点「权限」→" +
                    "「附近的设备」选允许，回来再说一次刚才的话" +
                    "（这次还没执行）"
        }
    }

    fun scanEmptyText(timeoutMs: Long): String =
        "扫了 ${timeoutMs / 1000} 秒，附近没扫到蓝牙设备。" +
            "要连的设备先开机进配对模式（耳机开盖或长按到闪灯）、" +
            "靠近手机，再说「扫蓝牙」"

    fun signalText(rssi: Int?): String = when {
        rssi == null -> ""
        rssi >= -55 -> "信号很强"
        rssi >= -70 -> "信号不错"
        rssi >= -85 -> "信号偏弱"
        else -> "信号很弱"
    }

    /** 设备清单文案：一行一台，已配对/已连接/信号都标清。 */
    fun formatDevices(devices: List<BtDeviceInfo>, title: String): String {
        if (devices.isEmpty()) return title + "：没有"
        val lines = devices.map { d ->
            val tags = mutableListOf<String>()
            if (d.connected) tags.add("已连接")
            else if (d.bonded) tags.add("已配对")
            signalText(d.rssi).takeIf { it.isNotEmpty() }
                ?.let { tags.add(it) }
            "- " + d.displayName +
                (if (tags.isEmpty()) "" else "（" + tags.joinToString("，") + "）") +
                " " + d.address
        }
        return title + "共 " + devices.size + " 台：\n" +
            lines.joinToString("\n")
    }

    /**
     * 按用户说的名字找设备：地址精确、名字包含、泛称「耳机」认
     * 耳机类名字；多候选时已配对的优先（只有一个已配对就连它），
     * 还是多个就 Ambiguous 列出来，不乱连错设备。
     */
    fun matchTarget(
        devices: List<BtDeviceInfo>, target: String
    ): BtTargetMatch {
        val t = target.trim()
        if (t.isEmpty()) {
            val bonded = devices.filter { it.bonded }
            return when {
                bonded.size == 1 -> BtTargetMatch.Found(bonded[0])
                bonded.size > 1 -> BtTargetMatch.Ambiguous(bonded)
                else -> BtTargetMatch.NotFound
            }
        }
        val addrHit = devices.firstOrNull {
            it.address.equals(t, ignoreCase = true) ||
                it.address.replace(":", "")
                    .equals(t.replace(":", ""), ignoreCase = true)
        }
        if (addrHit != null) return BtTargetMatch.Found(addrHit)
        var candidates = devices.filter { d ->
            d.name.isNotBlank() && (d.name.contains(t, ignoreCase = true) ||
                (d.name.length >= 2 && t.contains(d.name, ignoreCase = true)))
        }
        if (candidates.isEmpty() &&
            listOf("耳机", "headphone", "earphone", "buds")
                .any { t.contains(it, ignoreCase = true) }) {
            candidates = devices.filter { d ->
                listOf("耳机", "buds", "airpods", "headphone", "earphone")
                    .any { d.name.contains(it, ignoreCase = true) }
            }
        }
        return when {
            candidates.isEmpty() -> BtTargetMatch.NotFound
            candidates.size == 1 -> BtTargetMatch.Found(candidates[0])
            else -> {
                val bonded = candidates.filter { it.bonded }
                if (bonded.size == 1) BtTargetMatch.Found(bonded[0])
                else BtTargetMatch.Ambiguous(
                    dedupeAndSort(candidates))
            }
        }
    }

    private val POLITE_HEADS = listOf(
        "请帮我", "麻烦你", "帮我", "请你", "麻烦", "请", "我想", "我要")
    private val CONCEPT_QUESTIONS = listOf(
        "怎么", "如何", "为什么", "为何", "什么意思", "有什么用",
        "是什么", "教程", "连不上", "连接不上", "扫不到", "没扫到")
    private val SCAN_KEYS = listOf(
        "扫蓝牙", "扫描蓝牙", "蓝牙扫描", "搜蓝牙", "搜索蓝牙",
        "查找蓝牙", "找蓝牙", "附近蓝牙", "周围蓝牙", "蓝牙设备有哪些",
        "有哪些蓝牙", "蓝牙有哪些")

    /**
     * 自然说法解析。查询（连上了吗/配对了哪些）疑问句也放行；
     * 扫描/连接是动作，纯疑问（…吗/能不能…/怎么…）不触发，
     * 请求式疑问（能不能帮我扫蓝牙/可以连接耳机吗）照办；
     * 否定（不要/别/不用）不触发；打开/关闭蓝牙归开关工具不抢。
     */
    fun parseIntent(raw: String): BtIntent {
        var s = raw.trim()
        if (s.isEmpty() || s.length > 200) return BtIntent.None
        val original = s
        var changed = true
        while (changed) {
            changed = false
            for (p in POLITE_HEADS) if (s.startsWith(p)) {
                s = s.removePrefix(p).trim()
                changed = true
            }
        }
        if (s.isEmpty()) return BtIntent.None
        val head = s.replace("别忘了", "").replace("别担心", "")
        if (listOf("不要", "别", "不用", "不想", "禁止", "不许")
                .any { head.startsWith(it) }) return BtIntent.None
        if (CONCEPT_QUESTIONS.any { it in s }) return BtIntent.None
        if ((s.startsWith("打开蓝牙") && "扫" !in s) ||
            s.startsWith("关闭蓝牙") ||
            s.startsWith("关掉蓝牙") || "蓝牙设置" in s) return BtIntent.None

        // 查询类先认：疑问句式本来就是问状态/清单
        if (listOf("连上了吗", "连上了没", "连着吗", "连着没",
                "连接了吗", "连接了没", "连接状态", "蓝牙状态",
                "连着什么", "连接了什么", "连了什么").any { it in s })
            return BtIntent.Status
        if (listOf("配对了哪些", "配对列表", "已配对", "配对过的",
                "配对了什么").any { it in s } ||
            s.trimEnd('。', '？', '?', '吗', ' ') == "蓝牙配对")
            return BtIntent.ListBonded

        val isScan = SCAN_KEYS.any { it in s } ||
            (("扫" in s || "搜" in s) && "蓝牙" in s)
        val connectTarget = connectTargetOf(s)
        if (!isScan && connectTarget == null) return BtIntent.None

        // 动作类疑问闸门：「有哪些蓝牙」是让列出来，不算纯疑问
        val question = (s.endsWith("吗") || s.endsWith("？") ||
            s.endsWith("?") ||
            listOf("能不能", "可不可以", "是否", "是不是", "会不会")
                .any { it in s }) && "有哪些" !in s
        if (question) {
            val request = listOf("帮我", "请", "麻烦").any { it in original } ||
                (s.startsWith("可以") &&
                    listOf("扫", "连接", "连").any { it in s })
            if (!request) return BtIntent.None
        }
        return if (isScan && connectTarget == null) BtIntent.Scan
        else BtIntent.Connect(connectTarget.orEmpty())
    }

    /** 认连接说法并抽目标名；不是连接说法返回 null。 */
    private fun connectTargetOf(s: String): String? {
        val verbs = listOf("连接", "连上", "配对", "连一下", "连")
        for (v in verbs) {
            val idx = s.indexOf(v)
            if (idx < 0) continue
            val before = s.substring(0, idx)
            var after = s.substring(idx + v.length).trim()
            // 「连接WiFi/连接电脑」不抢：必须有蓝牙/耳机语境，
            // 或目标本身是已知耳机类名字（AirPods/Buds…）
            val mentionsBt = "蓝牙" in s || "耳机" in s ||
                listOf("airpods", "buds", "headphone", "earphone")
                    .any { s.contains(it, ignoreCase = true) }
            if (!mentionsBt) continue
            var stripped = true
            while (stripped) {
                stripped = false
                for (p in listOf("蓝牙", "一下")) {
                    if (after.startsWith(p)) {
                        after = after.removePrefix(p).trim()
                        stripped = true
                    }
                }
            }
            after = after.trimEnd('。', '？', '?', '吗', '吧', ' ')
            // 「蓝牙连着/连接了」是问状态不是下命令，目标只剩
            // 语气词时不认连接（状态说法上面已先认走）
            if (after in listOf("着", "了", "没", "了没", "着没"))
                continue
            // 「把耳机连上」目标在动词前面
            if (after.isBlank() && "耳机" in before) return "耳机"
            return after
        }
        return null
    }
}

/** 真执行结果：ok 只在真办成才 true，text 说人话含出路。 */
data class BtOutcome<T>(
    val ok: Boolean, val text: String, val value: T? = null
)

object BluetoothHub {
    @Volatile
    var connState: BtConnState = BtConnState.Idle
        private set

    @Volatile
    private var lastScan: List<BtDeviceInfo> = emptyList()

    @Volatile
    private var a2dpProxy: BluetoothProfile? = null

    @Volatile
    private var headsetProxy: BluetoothProfile? = null

    fun lastScanResults(): List<BtDeviceInfo> = lastScan

    private fun adapter(ctx: Context): BluetoothAdapter? = runCatching {
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE)
            as? BluetoothManager)?.adapter
    }.getOrNull()

    private fun grantedPerms(ctx: Context): Set<String> =
        listOf(BluetoothLogic.PERM_SCAN, BluetoothLogic.PERM_CONNECT,
            BluetoothLogic.PERM_FINE_LOCATION)
            .filter {
                runCatching {
                    ctx.checkSelfPermission(it) ==
                        PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
            }.toSet()

    fun permissionState(ctx: Context, action: BtAction): BtPermissionState =
        BluetoothLogic.permissionState(
            Build.VERSION.SDK_INT, grantedPerms(ctx), action)

    /** 打开应用设置页让用户开权限，返回是否真打开了。 */
    fun openAppSettings(ctx: Context): Boolean = runCatching {
        ctx.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /** 弹系统蓝牙开启确认，返回是否真弹出来了。 */
    fun requestEnable(ctx: Context): Boolean = runCatching {
        ctx.startActivity(
            Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    fun openBluetoothSettings(ctx: Context): Boolean = runCatching {
        ctx.startActivity(
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /**
     * 办前检查：没蓝牙/没开/没权限直接给出路文案（并顺手弹开启
     * 确认或打开应用设置页），返回 null 才继续真办。
     */
    private fun precheck(
        ctx: Context, action: BtAction, guide: Boolean = true
    ): BtOutcome<Nothing>? {
        val adapter = adapter(ctx)
            ?: return BtOutcome(false, BluetoothLogic.noAdapterText())
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) {
            // guide=false（纯查询状态）不弹开启确认、不跳设置页，
            // 只把出路说清，用户没下动作命令就不替他跳界面
            val popped = guide && requestEnable(ctx)
            return BtOutcome(false,
                BluetoothLogic.bluetoothOffText(popped))
        }
        val perm = permissionState(ctx, action)
        if (perm is BtPermissionState.Missing) {
            if (guide) openAppSettings(ctx)
            return BtOutcome(false, BluetoothLogic
                .permissionMissingText(perm.permissions, guide))
        }
        return null
    }

    private fun deviceName(device: BluetoothDevice): String =
        runCatching { device.name }.getOrNull().orEmpty()

    private fun registerReceiver(
        ctx: Context, receiver: BroadcastReceiver, filter: IntentFilter
    ) {
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter,
                Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            ctx.registerReceiver(receiver, filter)
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceExtra(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(
                BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    /** 已配对列表（带已连接标记，profile 代理没就绪时连接标记可能缺）。 */
    fun bondedDevices(ctx: Context): BtOutcome<List<BtDeviceInfo>> =
        bondedDevices(ctx, guide = true)

    private fun bondedDevices(
        ctx: Context, guide: Boolean
    ): BtOutcome<List<BtDeviceInfo>> {
        precheck(ctx, BtAction.LIST_BONDED, guide)?.let {
            return BtOutcome(it.ok, it.text)
        }
        val adapter = adapter(ctx)
            ?: return BtOutcome(false, BluetoothLogic.noAdapterText())
        ensureProfileProxies(ctx, waitMs = 0)
        val connected = connectedAddresses()
        val bonded = try {
            adapter.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            if (guide) openAppSettings(ctx)
            return BtOutcome(false, BluetoothLogic.permissionMissingText(
                listOf(BluetoothLogic.PERM_CONNECT), guide))
        }
        val list = BluetoothLogic.dedupeAndSort(bonded.map { d ->
            BtDeviceInfo(
                address = d.address.orEmpty(),
                name = deviceName(d),
                bonded = true,
                connected = d.address?.uppercase() in connected)
        })
        val text = if (list.isEmpty())
            "蓝牙开着，还没有配对过的设备。让耳机进配对模式后" +
                "说「扫蓝牙」，再说「连接蓝牙耳机」"
        else BluetoothLogic.formatDevices(list, "蓝牙开着，已配对")
        return BtOutcome(true, text, list)
    }

    /** 状态一句话：开没开、配对几个、连着谁、连接状态机在哪。 */
    fun statusText(ctx: Context): BtOutcome<String> {
        val adapter = adapter(ctx)
            ?: return BtOutcome(false, BluetoothLogic.noAdapterText())
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) {
            return BtOutcome(true, "蓝牙现在关着。说「打开蓝牙」" +
                "或下拉通知栏点蓝牙图标打开")
        }
        connState = BluetoothLogic.transition(
            connState, BtConnEvent.Tick(System.currentTimeMillis()))
        // 状态是纯查询：没权限只说清出路，不跳设置页
        val bonded = bondedDevices(ctx, guide = false)
        if (!bonded.ok) return BtOutcome(false, bonded.text)
        val list = bonded.value.orEmpty()
        val connected = list.filter { it.connected }
        val sb = StringBuilder("蓝牙开着，已配对 ${list.size} 台")
        if (connected.isNotEmpty()) {
            sb.append("，正连着：")
                .append(connected.joinToString("、") { it.displayName })
        } else if (connState is BtConnState.Connecting ||
            connState is BtConnState.Failed) {
            sb.append("。").append(BluetoothLogic.stateText(connState))
        } else {
            sb.append("，现在没连着设备")
        }
        return BtOutcome(true, sb.toString(), sb.toString())
    }

    /**
     * 扫描附近蓝牙：经典发现 + BLE 双路同时扫、合并去重，
     * 到 [timeoutMs] 自动停（默认 15 秒）。阻塞调用，放后台线程跑。
     * 两路都起不来才报失败；一路失败另一路照扫并在文案里不装全。
     */
    fun scan(
        ctx: Context, timeoutMs: Long = BluetoothLogic.DEFAULT_SCAN_TIMEOUT_MS
    ): BtOutcome<List<BtDeviceInfo>> {
        val timeout = BluetoothLogic.clampScanTimeout(timeoutMs)
        precheck(ctx, BtAction.SCAN)?.let { return BtOutcome(it.ok, it.text) }
        val adapter = adapter(ctx)
            ?: return BtOutcome(false, BluetoothLogic.noAdapterText())
        val bondedAddrs = runCatching {
            adapter.bondedDevices.orEmpty()
                .mapNotNull { it.address?.uppercase() }.toSet()
        }.getOrDefault(emptySet())
        val found = ConcurrentHashMap<String, BtDeviceInfo>()
        fun record(device: BluetoothDevice?, rssi: Int?, name: String = "") {
            val addr = device?.address?.uppercase() ?: return
            val info = BtDeviceInfo(
                address = addr,
                name = name.ifBlank { device?.let { deviceName(it) }.orEmpty() },
                rssi = rssi,
                bonded = addr in bondedAddrs)
            found.merge(addr, info) { old, new ->
                BluetoothLogic.dedupeAndSort(listOf(old, new)).first()
            }
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == BluetoothDevice.ACTION_FOUND) {
                    val rssi = intent.getShortExtra(
                        BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                        .toInt().takeIf { it != Short.MIN_VALUE.toInt() }
                    record(deviceExtra(intent), rssi)
                }
            }
        }
        var classicStarted = false
        var leStarted = false
        var leCallback: ScanCallback? = null
        try {
            runCatching {
                registerReceiver(ctx, receiver,
                    IntentFilter(BluetoothDevice.ACTION_FOUND))
            }.onFailure { AppLog.swallowed("BluetoothHub", it) }
            classicStarted = runCatching {
                if (adapter.isDiscovering) adapter.cancelDiscovery()
                adapter.startDiscovery()
            }.getOrDefault(false)
            val scanner = runCatching { adapter.bluetoothLeScanner }
                .getOrNull()
            if (scanner != null) {
                val cb = object : ScanCallback() {
                    override fun onScanResult(
                        callbackType: Int, result: ScanResult?
                    ) {
                        val dev = result?.device ?: return
                        record(dev, result.rssi,
                            runCatching {
                                result.scanRecord?.deviceName
                            }.getOrNull().orEmpty())
                    }
                }
                leCallback = cb
                leStarted = runCatching {
                    scanner.startScan(null,
                        ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build(), cb)
                    true
                }.getOrDefault(false)
            }
            if (!classicStarted && !leStarted) {
                return BtOutcome(false,
                    "蓝牙扫描没启动起来，系统可能拦了。确认蓝牙开着、" +
                        "「附近的设备」权限给了，再说「扫蓝牙」")
            }
            val start = System.currentTimeMillis()
            while (!BluetoothLogic.shouldStopScan(
                    start, System.currentTimeMillis(), timeout)) {
                Thread.sleep(200)
            }
        } catch (_: SecurityException) {
            openAppSettings(ctx)
            return BtOutcome(false, BluetoothLogic.permissionMissingText(
                listOf(BluetoothLogic.PERM_SCAN,
                    BluetoothLogic.PERM_CONNECT)))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { adapter.cancelDiscovery() }.onFailure { AppLog.swallowed("BluetoothHub", it) }
            leCallback?.let { cb ->
                runCatching { adapter.bluetoothLeScanner?.stopScan(cb) }.onFailure { AppLog.swallowed("BluetoothHub", it) }
            }
            runCatching { ctx.unregisterReceiver(receiver) }.onFailure { AppLog.swallowed("BluetoothHub", it) }
        }
        val list = BluetoothLogic.dedupeAndSort(found.values.toList())
        lastScan = list
        if (list.isEmpty()) {
            return BtOutcome(true, BluetoothLogic.scanEmptyText(timeout),
                list)
        }
        val partial = if (!classicStarted || !leStarted)
            "（有一路扫描没启动，结果可能不全）" else ""
        return BtOutcome(true,
            BluetoothLogic.formatDevices(list, "扫到附近蓝牙") + partial +
                "\n要连哪台就说「连接蓝牙」加它的名字",
            list)
    }

    /** 音频 profile 代理：判已连接/反射连接都靠它，异步就绪。 */
    private fun ensureProfileProxies(ctx: Context, waitMs: Long) {
        val adapter = adapter(ctx) ?: return
        val need = mutableListOf<Int>()
        if (a2dpProxy == null) need.add(BluetoothProfile.A2DP)
        if (headsetProxy == null) need.add(BluetoothProfile.HEADSET)
        if (need.isEmpty()) return
        val latch = CountDownLatch(need.size)
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(
                profile: Int, proxy: BluetoothProfile?
            ) {
                when (profile) {
                    BluetoothProfile.A2DP -> a2dpProxy = proxy
                    BluetoothProfile.HEADSET -> headsetProxy = proxy
                }
                latch.countDown()
            }
            override fun onServiceDisconnected(profile: Int) {
                when (profile) {
                    BluetoothProfile.A2DP -> a2dpProxy = null
                    BluetoothProfile.HEADSET -> headsetProxy = null
                }
            }
        }
        for (p in need) {
            runCatching { adapter.getProfileProxy(ctx, listener, p) }.onFailure { AppLog.swallowed("BluetoothHub", it) }
        }
        if (waitMs > 0) {
            runCatching { latch.await(waitMs, TimeUnit.MILLISECONDS) }.onFailure { AppLog.swallowed("BluetoothHub", it) }
        }
    }

    private fun connectedAddresses(): Set<String> {
        val out = mutableSetOf<String>()
        for (proxy in listOfNotNull(a2dpProxy, headsetProxy)) {
            runCatching {
                proxy.connectedDevices.orEmpty()
                    .mapNotNull { it.address?.uppercase() }
                    .forEach { out.add(it) }
            }.onFailure { AppLog.swallowed("BluetoothHub", it) }
        }
        return out
    }

    private fun isConnected(address: String): Boolean =
        address.uppercase() in connectedAddresses()

    /** 反射调 profile 的 connect（系统隐藏方法），成败回读为准。 */
    private fun profileConnect(device: BluetoothDevice): Boolean {
        var invoked = false
        for (proxy in listOfNotNull(a2dpProxy, headsetProxy)) {
            val ok = runCatching {
                val m = proxy.javaClass.getMethod(
                    "connect", BluetoothDevice::class.java)
                m.invoke(proxy, device) as? Boolean ?: false
            }.getOrDefault(false)
            if (ok) invoked = true
        }
        return invoked
    }

    private fun waitConnected(address: String, waitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            if (isConnected(address)) return true
            Thread.sleep(400)
        }
        return isConnected(address)
    }

    /**
     * 连接一台设备：先在已配对+上次扫描里按名字找，多候选不乱连；
     * 没配对先 createBond 等系统配对结果；已配对走音频 profile
     * 连接并回读确认。没确认连上绝不报成功，给出路。阻塞调用。
     */
    fun connect(ctx: Context, target: String): BtOutcome<BtDeviceInfo> {
        // 办前检查没过 = 根本没开始连，状态机不动（不编一个
        // 空地址的失败挂着，下次查状态还得解释它）
        precheck(ctx, BtAction.CONNECT)?.let {
            return BtOutcome(it.ok, it.text)
        }
        val adapter = adapter(ctx)
            ?: return BtOutcome(false, BluetoothLogic.noAdapterText())
        val bonded = bondedDevices(ctx).value.orEmpty()
        val candidates = BluetoothLogic.dedupeAndSort(bonded + lastScan)
        val deviceInfo = when (val m =
            BluetoothLogic.matchTarget(candidates, target)) {
            is BtTargetMatch.Found -> m.device
            is BtTargetMatch.Ambiguous -> return BtOutcome(false,
                "有几台都像，说清连哪台：\n" +
                    m.candidates.joinToString("\n") {
                        "- " + it.displayName + " " + it.address
                    } + "\n说「连接蓝牙」加完整名字")
            BtTargetMatch.NotFound -> return BtOutcome(false,
                if (target.isBlank())
                    "还没配对过设备，不知道连哪台。先让耳机进配对" +
                        "模式说「扫蓝牙」，再说「连接蓝牙耳机」"
                else BluetoothLogic.failReasonText(
                    BtFailReason.NOT_FOUND, target))
        }
        val device = runCatching {
            adapter.getRemoteDevice(deviceInfo.address)
        }.getOrNull() ?: return BtOutcome(false,
            BluetoothLogic.failReasonText(
                BtFailReason.NOT_FOUND, deviceInfo.displayName))
        ensureProfileProxies(ctx, waitMs = 2_000)
        if (isConnected(deviceInfo.address)) {
            connState = BtConnState.Connected(
                deviceInfo.address, deviceInfo.displayName)
            return BtOutcome(true,
                "「${deviceInfo.displayName}」已经连着了",
                deviceInfo.copy(connected = true))
        }
        connState = BluetoothLogic.transition(connState,
            BtConnEvent.Start(deviceInfo.address, deviceInfo.displayName,
                System.currentTimeMillis()))
        runCatching { if (adapter.isDiscovering) adapter.cancelDiscovery() }.onFailure { AppLog.swallowed("BluetoothHub", it) }

        val bondState = runCatching { device.bondState }
            .getOrDefault(BluetoothDevice.BOND_NONE)
        if (bondState != BluetoothDevice.BOND_BONDED) {
            val paired = pairAndWait(ctx, device)
            if (!paired) {
                connState = BluetoothLogic.transition(connState,
                    BtConnEvent.Failed(BtFailReason.PAIR_REJECTED))
                return BtOutcome(false, BluetoothLogic.failReasonText(
                    BtFailReason.PAIR_REJECTED, deviceInfo.displayName))
            }
            // 配对刚成，音频通常自动连，给它一点时间回读确认
            if (waitConnected(deviceInfo.address, 6_000)) {
                connState = BluetoothLogic.transition(
                    connState, BtConnEvent.Succeeded)
                return BtOutcome(true,
                    "已配对并连上「${deviceInfo.displayName}」",
                    deviceInfo.copy(bonded = true, connected = true))
            }
            // 配对已结束、连接未确认：状态机回空闲，不挂在
            // 「连接中」等超时误报
            connState = BtConnState.Idle
            return BtOutcome(false,
                "「${deviceInfo.displayName}」配对成功了，但还没确认" +
                    "连上。等几秒没声就去蓝牙设置点它的名字连一下")
        }

        val invoked = profileConnect(device)
        if (invoked && waitConnected(deviceInfo.address, 10_000)) {
            connState = BluetoothLogic.transition(
                connState, BtConnEvent.Succeeded)
            return BtOutcome(true,
                "已连上「${deviceInfo.displayName}」",
                deviceInfo.copy(connected = true))
        }
        connState = BluetoothLogic.transition(connState,
            BtConnEvent.Failed(BtFailReason.SYSTEM_REFUSED))
        openBluetoothSettings(ctx)
        return BtOutcome(false, BluetoothLogic.failReasonText(
            BtFailReason.SYSTEM_REFUSED, deviceInfo.displayName) +
            "（这次还没确认连上）")
    }

    /** 发起配对并等系统结果：配对成功 true，被拒/超时 false。 */
    private fun pairAndWait(ctx: Context, device: BluetoothDevice): Boolean {
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val seenBonding = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val changed = intent?.let { deviceExtra(it) } ?: return
                if (changed.address != device.address) return
                when (intent.getIntExtra(
                    BluetoothDevice.EXTRA_BOND_STATE,
                    BluetoothDevice.BOND_NONE)) {
                    BluetoothDevice.BOND_BONDED -> {
                        result.set(true); latch.countDown()
                    }
                    BluetoothDevice.BOND_BONDING -> seenBonding.set(true)
                    BluetoothDevice.BOND_NONE -> {
                        // 刚发起时可能先收到 NONE，只在进入过
                        // 配对中之后回落 NONE 才认失败（被拒/取消）
                        if (seenBonding.get()) {
                            result.set(false); latch.countDown()
                        }
                    }
                }
            }
        }
        return try {
            registerReceiver(ctx, receiver,
                IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
            val started = runCatching { device.createBond() }
                .getOrDefault(false)
            if (!started) {
                runCatching { device.bondState }
                    .getOrDefault(BluetoothDevice.BOND_NONE) ==
                    BluetoothDevice.BOND_BONDED
            } else {
                latch.await(BluetoothLogic.CONNECT_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS)
                result.get() || runCatching { device.bondState }
                    .getOrDefault(BluetoothDevice.BOND_NONE) ==
                    BluetoothDevice.BOND_BONDED
            }
        } catch (_: SecurityException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            runCatching { ctx.unregisterReceiver(receiver) }.onFailure { AppLog.swallowed("BluetoothHub", it) }
        }
    }
}
