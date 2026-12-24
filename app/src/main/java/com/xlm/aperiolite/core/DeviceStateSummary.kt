package com.xlm.aperiolite.core

/**
 * 轻量设备状态摘要（去规则化瘦身之三）：短句（「上」「关闭」
 * 「换个办法」）靠模型结合最近对话 + 这份状态理解指代，
 * 不靠正则猜。只记进程内最近一次工具动作，不落盘、不记
 * 参数原文：arg 只在 open_app 成功时提取短应用名，提取
 * 不准就不编；其余工具只留中文标签与成败。
 *
 * 注入形状至多 2 行：
 * [状态] 刚打开应用: 抖音(17秒前) | 前台: com.xxx |
 * 上次动作: 打开应用(成功,17秒前)
 * 短句结合最近对话理解指代；没有合适工具直接自然回答，
 * 不要报工具名或说没有工具。
 *
 * 过期不注入旧状态：刚打开 5 分钟、上次动作 10 分钟；
 * 都过期（或没记录）只剩原则行，不拿旧状态误导模型。
 */
object DeviceStateSummary {

    /** 刚打开应用的有效期：超过就不说「刚」。 */
    const val OPEN_APP_TTL_MS = 5 * 60_000L

    /** 上次动作的有效期：超过当没发生过。 */
    const val LAST_ACTION_TTL_MS = 10 * 60_000L

    /** 状态行限长：字段再长也不撑爆上下文。 */
    const val MAX_STATE_LINE = 160

    /** 第二行原则：短句指代靠上下文，不报工具名。 */
    const val PRINCIPLE =
        "短句结合最近对话理解指代；没有合适工具直接自然回答，" +
            "不要报工具名或说没有工具。"

    /**
     * 最近一次动作。[appName] 只在 open_app 成功且能从
     * arg 可靠提取时非空；不存 arg 原文，敏感参数不进摘要。
     */
    data class LastAction(
        val toolNameEn: String,
        val label: String,
        val appName: String?,
        val ok: Boolean,
        val atMs: Long
    )

    @Volatile
    private var last: LastAction? = null

    /**
     * 记录一次真执行完的工具动作。暂停等确认、还没执行
     * 的不要记（调用方只在拿到结果后记）；失败也记，
     * 模型才知道上次没办成、不假报成功。
     */
    @Synchronized
    fun record(toolNameEn: String, label: String, arg: String,
               ok: Boolean, atMs: Long =
                   System.currentTimeMillis()) {
        val nameEn = toolNameEn.trim()
        last = LastAction(
            toolNameEn = nameEn,
            label = sanitizeLabel(nameEn, label, arg),
            appName = if (ok && nameEn == "open_app")
                extractAppName(arg) else null,
            ok = ok,
            atMs = atMs
        )
    }

    fun snapshot(): LastAction? = last

    /** 单测隔离用：清掉进程内记录。 */
    internal fun clear() {
        synchronized(this) { last = null }
    }

    /**
     * 当前摘要（读进程内记录）。[includeForeground] 给
     * 环境段去重用：环境段已带前台包名时传 false，
     * 摘要里不再重复堆一遍；底部窗没带时传 true。
     */
    fun current(
        nowMs: Long = System.currentTimeMillis(),
        foregroundPackage: String? = null,
        includeForeground: Boolean = true,
        includePrinciple: Boolean = true
    ): String = format(last, nowMs, foregroundPackage,
        includeForeground, includePrinciple)

    /**
     * 纯格式化（可单测）：至多 2 行——状态行（有未过期
     * 状态才有）+ 原则行。字段全部限长去换行。
     */
    fun format(last: LastAction?, nowMs: Long,
               foregroundPackage: String? = null,
               includeForeground: Boolean = true,
               includePrinciple: Boolean = true): String {
        val parts = mutableListOf<String>()
        if (last != null) {
            val ageMs = nowMs - last.atMs
            val app = last.appName?.takeIf { it.isNotBlank() }
            if (last.ok && app != null &&
                ageMs in -60_000L..OPEN_APP_TTL_MS) {
                parts += "刚打开应用: " + app.take(20) +
                    "(" + ageText(ageMs) + ")"
            }
        }
        if (includeForeground) {
            val fg = foregroundPackage?.trim().orEmpty()
            if (fg.length <= 80 && PACKAGE_RE.matches(fg))
                parts += "前台: $fg"
        }
        if (last != null) {
            val ageMs = nowMs - last.atMs
            if (ageMs in -60_000L..LAST_ACTION_TTL_MS) {
                parts += "上次动作: " +
                    sanitizeLabel(last.toolNameEn, last.label) +
                    "(" + (if (last.ok) "成功" else "失败") +
                    "," + ageText(ageMs) + ")"
            }
        }
        val stateLine = if (parts.isEmpty()) "" else
            ("[状态] " + parts.joinToString(" | "))
                .take(MAX_STATE_LINE)
        // 选工具模型只要状态行：原则行「不要报工具名」与
        // 它选工具的职责冲突，includePrinciple=false 时
        // 没状态就返回空、不白占路由上下文
        if (!includePrinciple) return stateLine
        return if (stateLine.isEmpty()) PRINCIPLE
        else stateLine + "\n" + PRINCIPLE
    }

    private fun ageText(ageMs: Long): String {
        val sec = (ageMs.coerceAtLeast(0L) / 1000L)
        return if (sec < 60L) "${sec}秒前"
        else "${sec / 60L}分钟前"
    }

    /**
     * 标签清洗：去换行/多余空白、限长；open_app 统一
     * 说「打开应用」；标签为空时用泛称，不把英文工具名
     * 塞给模型（原则行已要求不报工具名）。
     */
    private fun sanitizeLabel(toolNameEn: String,
                              label: String,
                              arg: String = ""): String {
        if (toolNameEn.trim() == "open_app") return "打开应用"
        // 手电记方向：只记「手电筒(成功)」模型不知道现在
        // 是开是关，短句「关闭/打开」无从承接。方向从
        // arg 判（直达说法/模型 JSON 的 on/off），判不出
        // 只留泛称不编；arg 原文不进摘要
        if (toolNameEn.trim() == "flashlight") {
            val a = arg.lowercase()
            return when {
                "关" in a || "\"off\"" in a ||
                    ":false" in a.replace(" ", "") ->
                    "关闭手电筒"
                "开" in a || "\"on\"" in a ||
                    ":true" in a.replace(" ", "") ->
                    "打开手电筒"
                // format 二次清洗时 arg 为空：保留记录时
                // 已判好的方向标签，不抹回泛称
                else -> label.takeIf {
                    it == "打开手电筒" ||
                        it == "关闭手电筒" } ?: "手电筒"
            }
        }
        val clean = label.replace(WHITESPACE_RE, " ").trim()
        return if (clean.isEmpty()) "工具动作"
        else clean.take(16)
    }

    /**
     * 从 open_app 的 arg 提取应用名：模型 JSON
     * （{"app":"抖音"}）、直达说法（打开抖音/打开虚拟屏
     * 微信/把微信打开）、裸应用名都认。提取不准（指代词、
     * 整句、带后续动作、系统开关名）返回 null，不编。
     * 只取短词，arg 原文不进摘要。
     */
    internal fun extractAppName(arg: String): String? {
        var t = arg.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("{")) {
            val m = JSON_APP_RE.find(t) ?: return null
            t = m.groupValues[1].trim()
            if (t.isEmpty()) return null
        }
        // 礼貌/意愿前缀可叠加，循环剥到动词为止
        var changed = true
        while (changed) {
            changed = false
            for (p in POLITE_PREFIXES) {
                if (t.startsWith(p)) {
                    t = t.removePrefix(p).trim()
                    changed = true
                }
            }
        }
        // 把微信打开 / 把虚拟屏微信打开
        BA_OPEN_RE.matchEntire(t.trimEnd('。', '！', '!', '吧'))
            ?.let { t = it.groupValues[1].trim() }
        // 虚拟屏是打开方式不是应用名的一部分
        t = t.replace(VIRTUAL_PREFIX_RE, "").trim()
        for (verb in OPEN_VERBS) {
            if (t.startsWith(verb)) {
                t = t.removePrefix(verb).trim()
                break
            }
        }
        t = t.replace(VIRTUAL_PREFIX_RE, "").trim()
        t = t.removePrefix("一下").removePrefix("下").trim()
        t = t.trimEnd('。', '！', '？', '.', '!', '?', '，', ',',
            '、')
            .removeSuffix("谢谢").removeSuffix("看一下")
            .removeSuffix("看看").removeSuffix("一下")
            .removeSuffix("吧").removeSuffix("呢")
            .removeSuffix("啊").removeSuffix("吗").trim()
        return t.takeIf { isPlausibleAppName(it) }
    }

    /** 应用名可信度守卫：短、无分句标点、不是指代/整句。 */
    private fun isPlausibleAppName(s: String): Boolean {
        if (s.isEmpty() || s.length > 20) return false
        if (s.any { it in "，。；：、？?！!：/\\|<>\"'「」《》" +
                "()（）[]{}@#$%^&*=+~`" }) return false
        if (s.count { it == ' ' } > 2) return false
        // 长数字串多半是号码/验证码，不是应用名
        if (LONG_DIGITS_RE.containsMatchIn(s)) return false
        if (listOf("的", "打开", "开启", "启动", "密钥",
                "密码", "令牌").any { it in s }) return false
        // 后续动作尾巴：整句不是应用名
        if (TAIL_ACTIONS.any { it in s }) return false
        // 指代词/泛称提取不准，不编
        if (s in REFERENCE_WORDS) return false
        // 系统开关不是应用
        if (s.removeSuffix("开关").removeSuffix("功能")
                .lowercase() in SYSTEM_SWITCHES) return false
        return true
    }

    private val PACKAGE_RE =
        Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val WHITESPACE_RE = Regex("\\s+")
    private val JSON_APP_RE = Regex(
        "\"(?:app|app_name|name|application)\"\\s*:\\s*" +
            "\"([^\"]{1,30})\"")
    private val BA_OPEN_RE =
        Regex("^把(.+?)(?:打开|开启|启动)$")
    private val VIRTUAL_PREFIX_RE = Regex(
        "^(?:在|用)?(?:虚拟屏|预览屏)(?:里|中|上)?的?")
    private val LONG_DIGITS_RE = Regex("\\d{6,}")

    private val POLITE_PREFIXES = listOf(
        "请帮我", "麻烦你", "帮我", "请你", "麻烦", "请",
        "我想", "我要", "帮忙", "给我", "替我", "现在",
        "马上", "立刻")
    private val OPEN_VERBS = listOf("打开", "开启", "启动",
        "进入")
    private val TAIL_ACTIONS = listOf(
        "发消息", "发信息", "发短信", "打电话", "看消息",
        "查电量", "查一下", "搜索", "播放", "删除", "发送",
        "回复", "上滑", "下滑", "刷视频", "点一下", "截图",
        "保存", "转账", "付款", "扫码", "拍照", "发给")
    private val REFERENCE_WORDS = setOf(
        "应用", "这个", "那个", "它", "他", "刚才那个",
        "刚才的", "上一个", "上个", "前一个", "刚才",
        "虚拟屏", "预览屏")
    private val SYSTEM_SWITCHES = setOf(
        "手电筒", "手电", "闪光灯", "闪光", "灯", "wifi",
        "wi-fi", "无线网", "无线网络", "无线", "蓝牙",
        "勿扰", "勿扰模式", "亮度", "屏幕亮度", "音量",
        "声音", "静音", "飞行模式", "移动数据", "数据",
        "热点", "定位", "gps", "nfc", "自动旋转", "旋转",
        "省电模式", "护眼模式", "深色模式", "暗黑模式",
        "夜间模式")
}
