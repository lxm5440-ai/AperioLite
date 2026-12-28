package com.xlm.aperiolite.tools

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.onceFinisher
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.RestoreGate
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

// 从 Tools.kt 拆出（2026-12-24 攒批）：打开应用/应用内操作，
// 包名与签名不变；foregroundPkg/shellForegroundPkg 还被 Tools.kt
// 的读屏工具用，故 internal。
// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexTools4 by lazy { Regex("([A-Za-z][A-Za-z0-9_.]*)/[A-Za-z0-9_.\$]+") }
private val cachedRegexTools5 by lazy { Regex("^把(.{1,20}?)(打开|开启|启动)(一下)?$") }

// 问原理/问方式/假设句不是办事指令，三工具共用这一道防误触发：
// 基础词表在 DirectRouter.isConceptQuestion，这里只留特有词
private val CONCEPT_EXTRA_WORDS = listOf(
    "怎么形成", "为何", "什么意思", "系统怎么", "历史",
    "是否", "会不会", "步骤")

/**
 * 前台包名校验：startActivity 不抛异常只说明请求发出，
 * 应用可能被系统拦下/秒退。无障碍在时看当前窗口包名+
 * 最近窗口切换包名；没开无障碍返回 null=没法确认，
 * 调用方必须明说「已发出、没确认」，不许报已打开。
 */
internal fun foregroundPkg(): String? {
    val svc = ApAccessibilityService.instance ?: return null
    val win = runCatching {
        svc.rootInActiveWindow?.packageName?.toString()
    }.getOrNull()
    if (!win.isNullOrEmpty() && win != "com.android.systemui") return win
    return ApAccessibilityService.lastPackage.ifEmpty { null }
}

/** 等目标应用真到前台：true=到了，false=等满没到，null=没无障碍没法确认。 */
private fun waitForeground(pkg: String, timeoutMs: Long = 2500): Boolean? {
    if (ApAccessibilityService.instance == null) return null
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        if (foregroundPkg() == pkg ||
            ApAccessibilityService.lastPackage == pkg) return true
        if (System.currentTimeMillis() >= deadline) return false
        Thread.sleep(100)
    }
}

/** 没无障碍时用命令通道查前台包名（dumpsys），查不到返回 null。 */
internal fun shellForegroundPkg(): String? {
    if (ChannelPolicy.bestShellChannel() == null) return null
    val (ok, out) = ChannelPolicy.runShell(
        "dumpsys activity activities | " +
            "grep -m 1 -E 'topResumedActivity|mResumedActivity'")
    if (!ok) return null
    return cachedRegexTools4
        .find(out)?.groupValues?.get(1)
}

/** 打开应用后的统一收口：验到前台才报已打开，验不到明说。 */
private fun openedResult(label: String, pkg: String, msg: String): ToolResult =
    when (waitForeground(pkg)) {
        true -> ToolResult(true, msg)
        false -> ToolResult(false,
            "已发出打开「$label」，但前台没变成它" +
                (foregroundPkg()?.let { "（现在是 $it）" } ?: "") +
                "，没确认打开，可能被系统拦了")
        null -> if (shellForegroundPkg() == pkg)
            ToolResult(true, msg)
        else ToolResult(true,
            "$msg（没开无障碍，无法确认是否真到前台）")
    }

/**
 * 隐式 Intent 打开系统页（相机/相册/设置/日历等）的统一收口：
 * 先解析目标包名再发出，验到前台才报已打开；解析不到或
 * 只到选择器（chooser）就明说无法确认，不假报已打开。
 * startActivity 抛异常照旧抛给调用方报打不开。
 */
internal fun openedIntentResult(
    ctx: Context, label: String, intent: Intent, msg: String
): ToolResult {
    val pkg = runCatching {
        ctx.packageManager.resolveActivity(intent, 0)
            ?.activityInfo?.packageName
    }.getOrNull()
    ctx.startActivity(intent)
    return if (pkg.isNullOrEmpty() || pkg == "android" ||
        pkg == "com.android.intentresolver")
        ToolResult(true,
            "已发出打开$label，无法确认是否真到前台")
    else openedResult(label, pkg, msg)
}

/** 系统开关名不是应用名：打开手电筒/WiFi/蓝牙走真工具，不找应用。 */
internal fun isSystemSwitchName(raw: String): Boolean {
    val n = raw.trim().replace(" ", "").lowercase()
        .removeSuffix("开关").removeSuffix("功能")
    return n in setOf("手电筒", "手电", "闪光灯", "闪光", "灯",
        "wifi", "wi-fi",
        "无线网", "无线网络", "无线", "蓝牙", "勿扰", "勿扰模式", "亮度",
        "屏幕亮度", "音量", "声音", "静音", "飞行模式", "移动数据",
        "数据", "热点", "定位", "gps", "nfc", "自动旋转", "旋转",
        "省电模式", "护眼模式", "深色模式", "暗黑模式", "夜间模式")
}

class OpenAppTool : Tool {
    override val name = "开应用"
    override val nameEn = "open_app"
    override val risk = Risk.CONFIRM
    override val description = "打开用户已在应用接入里授权的应用，未接入不操作"
    override val paramsSchema =
        """{"type":"object","properties":{"app":{"type":"string","description":"应用名字"}},"required":["app"]}"""

    override fun match(t: String): Boolean {
        // 问原理/问方式/否定/疑问句不是开应用，别乱开
        if (t.trim().length > 40) return false
        if (com.xlm.aperiolite.core.DirectRouter
                .isConceptQuestion(t, CONCEPT_EXTRA_WORDS) ||
            "方式" in t) return false
        if (listOf("不要", "别打开", "不用", "无需", "取消").any { it in t }) return false
        return appName(t).isNotEmpty()
    }

    /** 虚拟屏后跟的是代码/效果不是应用：让给代码预览。 */
    private fun isVirtualCodeContext(rest: String): Boolean =
        listOf("代码", "效果", "动画", "预览", "跑", "烟花",
            "雪花", "星空", "爱心", "粒子", "时钟", "弹球",
            "樱花", "代码雨", "彩虹", "波浪").any { it in rest }

    /** 这句是不是虚拟屏语境开应用（真认出应用名才算）。 */
    internal fun hasVirtualContext(t: String): Boolean =
        ("虚拟屏" in t || "预览屏" in t) && appName(t).isNotEmpty()

    private fun appName(t: String): String {
        var s = t.trim()
        // 礼貌/意愿前缀可叠加（「麻烦你帮我打开…」），循环剥到动词为止
        var changed = true
        while (changed) {
            changed = false
            listOf(
                "请帮我", "麻烦你", "帮我", "请你", "麻烦", "请", "我想", "我要",
                "帮忙", "给我", "替我", "现在", "马上", "立刻"
            ).forEach {
                if (s.startsWith(it)) { s = s.removePrefix(it).trim(); changed = true }
            }
        }
        // 虚拟屏语境（2026-12-23 真机「打开虚拟屏微信」
        // 被当应用名「虚拟屏微信」找）：虚拟屏/预览屏是
        // 打开方式不是应用名的一部分，剥掉再认应用；
        // 「在虚拟屏打开微信/虚拟屏打开微信」同理。光说
        // 打开虚拟屏不进这里（剥完没应用名，落当前屏幕
        // 工具）；虚拟屏跑代码/效果不抢（代码预览语境）。
        s = s.replace(Regex(
            "^(?:在|用)?(?:虚拟屏|预览屏)(?:里|中|上)?" +
                "(?=打开|开启|启动)"), "")
        // 「把微信打开」：把+应用名+打开/开启/启动
        val baMatch = cachedRegexTools5
            .matchEntire(s.trimEnd('。', '！', '!', '吧'))
        if (baMatch != null) {
            var n = baMatch.groupValues[1].trim()
            val hadVirtual = "虚拟屏" in n || "预览屏" in n
            n = n.replace(Regex(
                "^(?:虚拟屏|预览屏)(?:里|中|上)?的?"), "")
                .replace(Regex(
                    "(?:在)?(?:虚拟屏|预览屏)(?:里|中|上)?$"), "")
                .trim()
            if (hadVirtual && isVirtualCodeContext(n)) return ""
            if (n.isNotEmpty() && n.none { it in "，。；：、？?！! " } &&
                listOf("的", "打开", "开启", "启动").none { it in n } &&
                n !in listOf("相机", "相册", "日历", "下载目录",
                    "文件管理器", "设置", "系统设置") &&
                !isSystemSwitchName(n))
                return n
            return ""
        }
        val verb = listOf("打开", "开启", "启动").firstOrNull { s.startsWith(it) }
            ?: return ""
        s = s.removePrefix(verb).trim()
        listOf("一下", "下").forEach { s = s.removePrefix(it).trim() }
        s = s.trimEnd('。', '！', '？', '.', '!', '?', '，', ',', '、')
            .removeSuffix("谢谢").removeSuffix("看一下").removeSuffix("看看")
            .removeSuffix("一下").removeSuffix("吧").removeSuffix("呢")
            .removeSuffix("啊")
            .removeSuffix("行不行").removeSuffix("好不好")
            .removeSuffix("可以吗").removeSuffix("行吗")
            .removeSuffix("好吗").removeSuffix("成不成")
            .removeSuffix("吗").trim()
        // 打开虚拟屏微信/打开虚拟屏里的微信：剥虚拟屏前缀
        if (s.startsWith("虚拟屏") || s.startsWith("预览屏")) {
            s = s.replace(Regex(
                "^(?:虚拟屏|预览屏)(?:里|中|上)?的?"), "").trim()
            if (s.isEmpty() || isVirtualCodeContext(s)) return ""
        }
        // 名字里带分句/从属说法，多半是「打开微信的通知」这类整句，不是应用名。
        // 不禁「里」字：「阿里云盘」这类真应用名带里，禁了会漏触发。
        if (s.isEmpty() || s.length > 20) return ""
        // 系统入口名让给对应插件工具(相机/相册/日历/设置/下载目录),
        // 不抢去找已接入应用报"还没接入"
        if (s in listOf("相机", "相册", "日历", "下载目录", "文件管理器",
                "设置", "系统设置", "WiFi设置", "wifi设置", "WIFI设置",
                "蓝牙设置", "显示设置", "声音设置", "电池设置") ||
            isSystemSwitchName(s)) return ""
        if (s.any { it in "，。；：、？?！!" }) return ""
        if (listOf("的", "打开", "开启", "启动").any { it in s }) return ""
        // 后续动作尾巴不是应用名：「打开微信发消息给
        // 张三/打开微信查电量」直达会把整段当应用名报
        // 没找到，模型没机会拆解；不直达，整句交模型
        // 多步办（先开应用再办后件）
        if (listOf("发消息", "发信息", "发短信", "打电话",
                "看消息", "查电量", "查一下", "搜索", "播放",
                "删除", "发送", "回复", "上滑", "下滑",
                "刷视频", "刷抖音", "点一下", "截图", "保存",
                "转账", "付款", "扫码", "拍照", "发给")
                .any { it in s }) return ""
        return s
    }

    override fun describe(t: String): String {
        val name = appName(t)
        return when {
            name.isEmpty() ->
                "打开应用（没听清名字：${t.trim().take(30)}）"
            hasVirtualContext(t) -> "在虚拟屏打开应用「$name」"
            else -> "打开应用「$name」"
        }
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val r = runPlain(ctx, t)
        // 虚拟屏语境：应用真打开后再开虚拟屏小窗盖上去
        // 操作；小窗没起来如实明说，不假报已在虚拟屏打开
        if (!r.ok || !hasVirtualContext(t)) return r
        val (ok, msg) =
            com.xlm.aperiolite.ui.VirtualScreenService.start(ctx)
        if (!ok) return ToolResult(false,
            r.text + "；但虚拟屏没打开：" + msg)
        val deadline = System.currentTimeMillis() + 1500
        while (!com.xlm.aperiolite.ui.VirtualScreenService.running &&
            System.currentTimeMillis() < deadline)
            Thread.sleep(80)
        return if (com.xlm.aperiolite.ui.VirtualScreenService.running)
            ToolResult(true, r.text + "，虚拟屏已打开：点画面真点按")
        else ToolResult(false,
            r.text + "；但虚拟屏没确认打开，未打开")
    }

    private fun runPlain(ctx: Context, t: String): ToolResult {
        val name = appName(t)
        if (name.isEmpty()) return ToolResult(false, "没听清要打开哪个应用")
        val pm = ctx.packageManager
        // 清单已声明 QUERY_ALL_PACKAGES（自用），Android 11+ 也能看到全部应用
        val apps = try { pm.getInstalledApplications(0) } catch (apErr: Exception) { AppLog.swallowed("Tools", apErr);
            return ToolResult(false, "读取应用列表失败，稍后再试")
        }
        // 名字只查一遍；单个应用标签读不出来只跳过它
        val launchable = apps.mapNotNull { app ->
            try {
                if (pm.getLaunchIntentForPackage(app.packageName) == null) null
                else app to pm.getApplicationLabel(app).toString()
            } catch (_: Exception) { null }
        }.filter { it.second.isNotBlank() }
        // 名称匹配分层：全名 > 常见简称/品牌别名 > 唯一包含。
        // 别名只映射到本机实际安装且有启动入口的应用；多命中绝不猜。
        fun norm(s: String) = s.lowercase(Locale.ROOT)
            .replace(Regex("[\\s·・._-]+"), "")
            .replace("（", "(").replace("）", ")")
        val aliases = mapOf(
            "微信" to listOf("wechat", "weixin"),
            "wechat" to listOf("微信", "weixin"),
            "微聊" to listOf("微信", "wechat"),
            "qq" to listOf("腾讯qq"),
            "腾讯qq" to listOf("qq"),
            "b站" to listOf("哔哩哔哩", "bilibili"),
            "哔哩" to listOf("哔哩哔哩", "bilibili"),
            "bilibili" to listOf("哔哩哔哩", "b站"),
            "红书" to listOf("小红书", "red"),
            "小红书" to listOf("red"),
            "支付宝" to listOf("alipay"),
            "alipay" to listOf("支付宝"),
            "淘宝" to listOf("手机淘宝", "taobao"),
            "京东" to listOf("京东", "jd"),
            "抖音" to listOf("douyin"),
            "快手" to listOf("kuaishou"),
            "微博" to listOf("weibo"),
            "谷歌" to listOf("google"),
            "谷歌浏览器" to listOf("chrome", "googlechrome"),
            "浏览器" to listOf("chrome", "browser")
        )
        val wanted = buildSet {
            add(norm(name))
            aliases[norm(name)].orEmpty().forEach { add(norm(it)) }
        }
        fun matches(app: Pair<android.content.pm.ApplicationInfo, String>): Boolean {
            val labelNorm = norm(app.second)
            val packageNorm = norm(app.first.packageName.substringAfterLast('.'))
            return wanted.any { it == labelNorm || it == packageNorm ||
                (it.length >= 2 && (it in labelNorm || it in packageNorm)) } ||
                (labelNorm.length >= 2 && labelNorm in norm(name))
        }
        val exact = launchable.filter { app ->
            val labelNorm = norm(app.second)
            val packageNorm = norm(app.first.packageName.substringAfterLast('.'))
            wanted.any { it == labelNorm || it == packageNorm }
        }
        val aliasHits = if (exact.isEmpty())
            launchable.filter(::matches) else emptyList()
        val hit = when {
            exact.size == 1 -> exact[0]
            exact.size > 1 -> return ToolResult(false,
                "有 ${exact.size} 个应用符合「$name」，Aperio 分不清，没打开")
            aliasHits.size == 1 -> aliasHits[0]
            aliasHits.size > 1 -> return ToolResult(false,
                "「$name」可能是多个应用：" +
                    aliasHits.take(5).joinToString("、") { it.second } +
                    "，说全名再打开，没打开")
            else -> {
                val partial = if (name.length >= 2)
                    launchable.filter { norm(name) in norm(it.second) ||
                        norm(it.second) in norm(name) } else emptyList()
                when {
                    partial.size == 1 -> partial[0]
                    partial.size > 1 -> return ToolResult(false,
                        "「$name」对上多个应用：" +
                            partial.take(5).joinToString("、") { it.second } +
                            "，说全名再打开，没打开")
                    else -> return ToolResult(false,
                        "没找到应用「$name」。已检查可启动应用和常见简称；确认已安装，或说应用完整名称")
                }
            }
        }
        val app = hit.first; val label = hit.second
        // 应用接入：未接入不操作，接入了按授权等级打开/小窗
        val conn = Store(ctx).connectedApp(app.packageName)
            ?: return ToolResult(false,
                "「$label」还没接入，先去设置→应用接入打开它，Aperio 不操作未接入应用")
        if (conn.level == "window" || conn.level == "operate") {
            val (windowed, msg) = ChannelPolicy.openAppWindowed(ctx, app.packageName, label)
            val requested = windowed || msg.contains("已普通打开") ||
                msg.contains("已打开")
            return if (requested) openedResult(label, app.packageName, msg)
            else ToolResult(false, msg)
        }
        val intent = pm.getLaunchIntentForPackage(app.packageName)
            ?: return ToolResult(false, "应用「$label」打不开")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            // 不抛异常≠真打开：验前台包名，验不到明说没确认
            openedResult(label, app.packageName, "已打开 $label")
        } catch (_: Exception) {
            ToolResult(false, "打开「$label」失败，这个应用可能被停用了")
        }
    }
}

/**
 * 操作接入应用的自然说法解析（2026-12-23 真机「上滑抖音」
 * 只认「在X里上滑」落模型空参报还差内容）：动作+应用、
 * 应用+动作、在应用里动作、刷应用都认，规范成
 * （应用， 动作）。整句锚定+否定/疑问/叙述守卫，
 * 日常话（我想刷抖音/刷抖音真费时间/抖音上滑没反应）
 * 不误触发。返回 null=不是操作指令。
 */
private val APP_OPERATE_ACTIONS = listOf(
    "刷下一个" to "刷下一个", "刷上一个" to "刷上一个",
    "点一下中间" to "点中间", "点击中间" to "点中间",
    "点中间" to "点中间", "返回上一页" to "返回",
    "向上滑" to "上滑", "往上滑" to "上滑",
    "向下滑" to "下滑", "往下滑" to "下滑",
    "向左滑" to "左滑", "往左滑" to "左滑",
    "向右滑" to "右滑", "往右滑" to "右滑",
    "上划" to "上滑", "下划" to "下滑",
    "左划" to "左滑", "右划" to "右滑",
    "上滑" to "上滑", "下滑" to "下滑",
    "左滑" to "左滑", "右滑" to "右滑",
    "下一个" to "刷下一个", "上一个" to "刷上一个",
    "返回" to "返回", "刷一刷" to "刷下一个",
    "刷一下" to "刷下一个", "刷刷" to "刷下一个",
    "刷" to "刷下一个")

/** 模型给的动作词（中文/英文）归一成规范动作。 */
internal fun canonicalAppOperateAction(raw: String): String? {
    val t = raw.trim().lowercase()
        .removeSuffix("一下").trim()
    if (t.isEmpty()) return null
    APP_OPERATE_ACTIONS.firstOrNull { it.first == t }
        ?.let { return it.second }
    return when (t) {
        "swipe_up", "swipe up", "up", "next" -> "上滑"
        "swipe_down", "swipe down", "down", "previous",
        "prev" -> "下滑"
        "swipe_left", "swipe left", "left" -> "左滑"
        "swipe_right", "swipe right", "right" -> "右滑"
        "tap_center", "tap center", "center", "tap" -> "点中间"
        "back" -> "返回"
        else -> null
    }
}

/** 解析出的应用名像不像真应用名（防日常句误触发）。 */
internal fun validAppOperateApp(app: String): Boolean {
    val a = app.trim()
    if (a.length !in 1..16) return false
    if (a.any { it in "，。；：、？?！! \t\n「」《》" })
        return false
    if (a in listOf("手机", "屏幕", "页面", "这里", "那里",
            "上面", "下面", "这个", "那个", "一下", "视频",
            "新闻", "朋友圈", "内容", "消息", "通知", "桌面",
            "主页", "首页", "我", "你", "他", "她", "它",
            "我们", "你们", "他们", "自己", "刚才", "现在",
            "今天", "明天", "时候", "东西", "中间", "一下子",
            "虚拟屏", "预览屏"))
        return false
    if (listOf("视频", "页面", "屏幕", "一下", "的时候",
            "没反应", "不了").any { a.endsWith(it) })
        return false
    if (listOf("打开", "关闭", "启动", "在", "把")
            .any { a.startsWith(it) }) return false
    // 句中带叙述/疑问/动作词的不是应用名
    if (listOf("怎么", "为什么", "吗", "的时候", "没反应",
            "不了", "真费", "无聊", "好看", "好玩", "上滑",
            "下滑", "左滑", "右滑", "刷下一个", "刷上一个")
            .any { it in a }) return false
    return true
}

internal fun parseAppOperateText(raw: String):
        Pair<String, String>? {
    var s = raw.trim().trim('。', '！', '!', '～', '~', ' ')
    if (s.isEmpty() || s.length > 40) return null
    // 否定/疑问/叙述不是下令：别上滑抖音/上滑抖音吗/
    // 怎么上滑抖音/抖音上滑没反应，一律不直达
    if (listOf("吗", "？", "?", "怎么", "为什么", "如何",
            "能不能", "不要", "别", "不用", "没反应",
            "不了", "的时候").any { it in s }) return null
    // 礼貌前缀可叠加（帮我/麻烦你/请），我想/我要不剥——
    // 那是日常愿望不是下令（我想刷抖音不误触发）
    var changed = true
    while (changed) {
        changed = false
        for (p in listOf("请帮我", "麻烦你", "帮我", "请你",
                "麻烦", "请", "给我", "替我", "现在", "马上")) {
            if (s.startsWith(p)) {
                s = s.removePrefix(p).trim()
                    .trimStart('，', ',', '、', ' ')
                changed = true
            }
        }
    }
    // 继续/再/接着前缀不改操作意图：继续上滑抖音/
    // 再上滑抖音/再刷一个抖音
    for (pre in listOf("继续", "接着", "再")) {
        if (s.startsWith(pre) && s.length > pre.length + 2) {
            val rest = s.removePrefix(pre)
            if (listOf("上滑", "下滑", "左滑", "右滑", "刷",
                    "点", "打开", "搜索").any {
                    rest.startsWith(it) }) {
                s = rest; break
            }
        }
    }
    if (s.endsWith("视频") && s.length > 4 &&
        listOf("上滑", "下滑", "刷").any { it in s })
        s = s.removeSuffix("视频")
    // 看看尾巴/前缀不改操作意图：上滑抖音看看、
    // 帮我看看抖音上滑仍是操作（边操作边问分开判）
    for (tail in listOf("看看这个页面", "看看", "看一下")) {
        if (s.length > tail.length && s.endsWith(tail)) {
            s = s.removeSuffix(tail).trim(); break
        }
    }
    for (head in listOf("帮我看看", "帮我看一下", "看看",
            "看一下")) {
        if (s.length > head.length && s.startsWith(head)) {
            s = s.removePrefix(head).trim(); break
        }
    }
    // 尾巴语气/量词：上滑抖音一下/刷抖音吧/抖音刷下一个视频
    s = s.removeSuffix("谢谢")
    for (tail in listOf("刷下一个视频", "刷上一个视频",
            "下一个视频", "上一个视频")) {
        if (s.endsWith(tail)) {
            s = s.removeSuffix("视频"); break
        }
    }
    var tailChanged = true
    while (tailChanged) {
        tailChanged = false
        for (tail in listOf("一下吧", "一下", "一次", "吧",
                "呀", "啊")) {
            // 抖音刷一下的「一下」是动作的一部分，
            // 剥掉剩抖音刷照样认；应用名以吧/啊结尾极少
            if (s.length > tail.length + 2 &&
                s.endsWith(tail)) {
                s = s.removeSuffix(tail); tailChanged = true
            }
        }
    }
    if (s.length < 3) return null
    fun actionPrefix(t: String): Pair<String, String>? {
        for ((word, canon) in APP_OPERATE_ACTIONS) {
            if (!t.startsWith(word)) continue
            var rest = t.removePrefix(word)
            if (rest.startsWith("一下"))
                rest = rest.removePrefix("一下")
            return canon to rest.trim()
        }
        return null
    }
    fun actionSuffix(t: String): Pair<String, String>? {
        for ((word, canon) in APP_OPERATE_ACTIONS) {
            if (t.length > word.length && t.endsWith(word))
                return t.removeSuffix(word).trim() to canon
        }
        return null
    }
    fun finish(app: String, canon: String):
            Pair<String, String>? {
        var a = app.trim()
        // 抖音里上滑/在抖音里上滑：里/中是方位不是名的一部分；
        // 在抖音上上滑同理剥上（掌上生活这类名靠里结尾区分）
        if (a.length > 2 && (a.endsWith("里") ||
                a.endsWith("中") || a.endsWith("上")))
            a = a.dropLast(1).trim()
        return if (validAppOperateApp(a)) a to canon
        else null
    }
    // 点抖音中间/点一下抖音的中间
    if ((s.startsWith("点一下") || s.startsWith("点")) &&
        s.endsWith("中间") && s.length > 4) {
        val app = s.removePrefix("点一下").removePrefix("点")
            .removeSuffix("中间").removeSuffix("的").trim()
        finish(app, "点中间")?.let { return it }
    }
    // 在抖音里上滑/在抖音上滑/把抖音刷一下/打开抖音上滑：
    // 动作在尾，前面是应用（打开后操作，run 会带到前台）
    for (head in listOf("在", "把", "打开", "开启", "启动")) {
        if (s.startsWith(head)) {
            val rest = s.removePrefix(head).trim()
            actionSuffix(rest)?.let {
                return finish(it.first, it.second) }
            return null
        }
    }
    // 动作+应用：上滑抖音/下滑抖音/刷抖音/左滑微信。
    // 返回抖音是切回应用、点中间抖音说不通、下一个抖音
    // 指代不明，这三类不走动作打头形
    actionPrefix(s)?.let { (canon, app) ->
        val word = APP_OPERATE_ACTIONS
            .first { s.startsWith(it.first) }.first
        if (word !in listOf("返回", "返回上一页", "点中间",
                "点一下中间", "点击中间", "下一个", "上一个"))
            finish(app, canon)?.let { return it }
    }
    // 应用+动作：抖音上滑/抖音刷下一个/抖音返回/微信左滑
    actionSuffix(s)?.let { return finish(it.first, it.second) }
    return null
}

/** 接入应用操作：只操作用户授权 operate 的应用，通道择优根→Shizuku→无障碍真滑动/点击/返回。 */
class AppOperateTool : Tool {
    override val name = "操作接入应用"
    override val nameEn = "app_operate"
    override val risk = Risk.CONFIRM
    override val description =
        "在用户已接入并授权操作的应用里上滑/下滑/左滑/右滑/点中间/返回，如上滑抖音、刷抖音、抖音刷下一个"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"如：上滑抖音、在抖音里上滑、刷抖音"}},"required":["text"]}"""

    private fun parse(t: String): Pair<String, String>? =
        parseAppOperateText(t)

    override fun match(t: String): Boolean =
        t.trim().length <= 40 &&
            !com.xlm.aperiolite.core.DirectRouter
                .isConceptQuestion(t, CONCEPT_EXTRA_WORDS) &&
            parse(t) != null

    override fun describe(t: String): String {
        val p = parse(t)
        return if (p == null) "操作接入应用" else "在「${p.first}」里${p.second}"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        // 虚拟屏小窗开着时先藏：注入滑动不打在小窗
        // 自己身上，操作完恢复并刷新画面边看边问
        val virtualHidden = com.xlm.aperiolite.ui
            .VirtualScreenService.hideForExternal()
        // 等小窗真藏好再注入滑动，不打在小窗自己身上
        if (virtualHidden) Thread.sleep(180)
        try {
            return runInternal(ctx, t)
        } finally {
            if (virtualHidden) com.xlm.aperiolite.ui
                .VirtualScreenService.showAfterExternal()
        }
    }

    private fun runInternal(ctx: Context, t: String): ToolResult {
        val (appName, action) = parse(t)
            ?: return ToolResult(false,
                "没听清在哪个应用里做什么，说清应用和动作" +
                    "就行，比如上滑抖音")
        val store = Store(ctx)
        val conn = store.loadConnectedApps().firstOrNull {
            it.label == appName || (appName.length >= 2 && appName in it.label)
        } ?: return ToolResult(false,
            "「$appName」还没接入，我操作不了它。先去" +
                "设置→应用接入打开它并改成可操作，再说" +
                "一次就行，没办")
        if (conn.level != "operate") return ToolResult(false,
            "「${conn.label}」只授权了打开/小窗，没授权" +
                "操作。去设置→应用接入把它改成可操作，" +
                "再说一次就行，没办")
        // 通道按已授权择优：根 → Shizuku → 无障碍；一条都没有才后台验一次根
        if (ChannelPolicy.bestShellChannel() == null &&
            ApAccessibilityService.instance == null)
            ChannelPolicy.tryRestoreRoot(ctx)
        val shellChannel = ChannelPolicy.bestShellChannel()
        val a11y = ApAccessibilityService.instance
        if (shellChannel == null && a11y == null) return ToolResult(false,
            "操作应用需要一条已授权通道：根、Shizuku、无障碍任一" +
                "去设置→权限开启一条，没办成")
        // 先把应用带到前台（小窗优先），验到前台包名才操作——
        // 睡 900ms 就滑，前台是别的应用会滑错地方还报成功
        val (opened, openMsg) = ChannelPolicy.openAppWindowed(ctx, conn.pkg, conn.label)
        if (!opened && !openMsg.contains("已普通打开") && !openMsg.contains("已打开"))
            return ToolResult(false, "「${conn.label}」没打开，没办：$openMsg")
        var foregroundVerified = false
        when (waitForeground(conn.pkg, 3000)) {
            true -> foregroundVerified = true
            false -> return ToolResult(false,
                "「${conn.label}」没到前台" +
                    (foregroundPkg()?.let { "（现在是 $it）" } ?: "") +
                    "，没办，怕滑错应用")
            null -> {
                // 没无障碍：命令通道查前台，查到是别的应用同样不操作
                var shellPkg: String? = null
                repeat(3) {
                    if (shellPkg == null) {
                        shellPkg = shellForegroundPkg()
                        if (shellPkg == null) Thread.sleep(500)
                    }
                }
                if (shellPkg != null && shellPkg != conn.pkg)
                    return ToolResult(false,
                        "「${conn.label}」没到前台（现在是 $shellPkg），" +
                            "没办，怕滑错应用")
                foregroundVerified = shellPkg == conn.pkg
                if (!foregroundVerified) {
                    return ToolResult(false,
                        "读不到已接入应用「${conn.label}」的前台状态，无法确认操作目标；为防误操作其他应用，未发送手势。请开启无障碍后重试")
                }
            }
        }
        if (Stop.stopped) return ToolResult(false, "已停止，没办")
        val dm = ctx.resources.displayMetrics
        val cx = dm.widthPixels / 2; val cy = dm.heightPixels / 2
        val dx = (dm.widthPixels * 0.32f).toInt(); val dy = (dm.heightPixels * 0.30f).toInt()
        val cmd = when (action) {
            "上滑", "刷下一个" -> "input swipe $cx ${cy + dy} $cx ${cy - dy} 260"
            "下滑", "刷上一个" -> "input swipe $cx ${cy - dy} $cx ${cy + dy} 260"
            "左滑" -> "input swipe ${cx + dx} $cy ${cx - dx} $cy 260"
            "右滑" -> "input swipe ${cx - dx} $cy ${cx + dx} $cy 260"
            "点中间" -> "input tap $cx $cy"
            else -> "input keyevent 4"
        }
        if (shellChannel != null) {
            val (ok, out) = ChannelPolicy.runShell(cmd)
            return if (ok) ToolResult(true,
                if (foregroundVerified) "已在「${conn.label}」里$action"
                else "已发出${action}（没确认到「${conn.label}」在前台，" +
                    "不保证滑的是它）")
            else ToolResult(false, "在「${conn.label}」里${action}失败：$out")
        }
        val ok = when (action) {
            "上滑", "刷下一个" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe(cx.toFloat(), (cy + dy).toFloat(),
                cx.toFloat(), (cy - dy).toFloat())
            "下滑", "刷上一个" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe(cx.toFloat(), (cy - dy).toFloat(),
                cx.toFloat(), (cy + dy).toFloat())
            "左滑" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe((cx + dx).toFloat(), cy.toFloat(),
                (cx - dx).toFloat(), cy.toFloat())
            "右滑" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).swipe((cx - dx).toFloat(), cy.toFloat(),
                (cx + dx).toFloat(), cy.toFloat())
            "点中间" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).tap(cx.toFloat(), cy.toFloat())
            else -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，没办")).global(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
        // 无障碍手势已等完成回调，ok 是真做完不是只派发
        return if (ok) ToolResult(true,
            if (foregroundVerified) "已在「${conn.label}」里$action"
            else "已发出${action}（没确认到「${conn.label}」在前台）")
        else ToolResult(false, "在「${conn.label}」里${action}失败，无障碍手势没完成")
    }
}
