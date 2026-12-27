package com.xlm.aperiolite.core

import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexArgGapFill1 by lazy { Regex("[\\[【]\\s*已确认付款\\s*[\\]】]") }
private val cachedRegexArgGapFill2 by lazy { Regex("\\s+") }
private val cachedRegexArgGapFill3 by lazy { Regex("【上一轮摘要】[^\\n]*\\n?") }
private val cachedRegexArgGapFill4 by lazy { Regex("【本轮追问】[^\\n]*\\n?") }
private val cachedRegexArgGapFill5 by lazy { Regex("\\n{3,}") }
private val cachedRegexArgGapFill6 by lazy { Regex("(?:错误数?|报错数?|失败数?)\\s*[:：=]?\\s*0(?!\\d)") }
private val cachedRegexArgGapFill7 by lazy { Regex("(?:错误|报错|失败)\\s*0\\s*[个次条]") }
private val cachedRegexArgGapFill8 by lazy { Regex("(?:0|零)\\s*个?(?:错误|报错|失败)") }
private val cachedRegexArgGapFill9 by lazy { Regex("errors?(?:_?code)?\\s*[:=]\\s*0(?!\\d)",
            RegexOption.IGNORE_CASE) }
private val cachedRegexArgGapFill10 by lazy { Regex("failures?\\s*[:=]\\s*0(?!\\d)",
            RegexOption.IGNORE_CASE) }
private val cachedRegexArgGapFill11 by lazy { Regex("no\\s+(?:errors?|failures?)",
            RegexOption.IGNORE_CASE) }

/**
 * 模型填参数时，代码能确定性补上的不让模型猜。
 *
 * AP 的真实形状先说清：工具执行吃的是文本
 * （Tool.run(ctx, text)），模型给的结构化参数在
 * toolFromModelCall 里归一成文本；附图走
 * AttachedImageHolder（本条消息附的图，5 分钟新鲜期，
 * 改图工具自己取），空参内容型工具拿用户原话兜底。
 * 本文件管的是结构化参数这一层里三件确定的事：
 * 1. 模型自带的「已确认付款」类字段一律剥掉——真确认
 *    只由界面点击注入，模型说了不算（生产已在用）；
 * 2. 参数缺图片/文件/视频路径时，用本条附带的、没有
 *    就用最近一份补，并回显来源，不让模型编路径；
 * 3. 补完还缺，只精准重试 1 次、再缺只问用户 1 个点，
 *    不整篇重发、不教用户换说法。
 * 接线（2026-12-22 全接）：toolFromModelCall 每件模型
 * 调用先 fill（素材来自 TurnMaterialStore）再
 * ArgNormalize 归一，硬问题走 RetryOnce 精准重试一次
 * （主聊天/自动路由真重问模型一轮，见 MainActivity），
 * 执行层 runToolSafely 走 Idempotency 进行中拦截+
 * ReceiptCheck 回执核实+ErrorAsData 错误当数据，
 * 队列闸门走 ModelFirstGate 三例外。
 */
data class TurnMaterial(
    val attachedImagePath: String? = null,
    val lastImagePath: String? = null,
    val attachedFilePath: String? = null,
    val lastFilePath: String? = null,
    val attachedVideoPath: String? = null,
    val lastVideoPath: String? = null,
    val lastOutputPath: String? = null,
    val lastOutputText: String? = null)

/**
 * 本轮素材的进程内登记处（ArgGapFill.fill 的上游真来源）：
 * 界面附了视频/文件时登记 attached（5 分钟新鲜期，与附图
 * Holder 同口径，过期不冒充本条附带）；工具真执行成功后
 * 执行层登记 lastOutput（结果文字+结果里真出现的第一个
 * 文件路径），下一件缺路径/缺上一轮结果时代码补上并回显
 * 来源，不让模型编路径。附图本体是 dataUri 不是路径、
 * 由改图工具自己取，这里不登记假路径。
 */
object TurnMaterialStore {
    const val ATTACHED_FRESH_MS = 5 * 60_000L
    // 「最近一份」素材的新鲜期（2026-12-23 收口）：以前
    // last* 永不过期，隔天/切对话后还会被当「上一份」
    // 补进参数串话。2 小时够盖住一轮长任务的追问，
    // 过期就不再自动补（模型缺参走精准纠错/问一点，
    // 不拿陈旧素材凑）。切会话另有 SessionScope 清场。
    // 本状态不落盘：结果文本/路径落盘会让陈旧素材在
    // 重启后复活，且扩大隐私面，进程内+过期更稳。
    const val LAST_FRESH_MS = 2 * 60 * 60_000L
    private val lock = Any()
    private var attachedVideo: Pair<String, Long>? = null
    private var attachedFile: Pair<String, Long>? = null
    private var lastOutputPath: Pair<String, Long>? = null
    private var lastOutputText: Pair<String, Long>? = null
    private var lastImagePath: Pair<String, Long>? = null
    private var lastFilePath: Pair<String, Long>? = null
    private var lastVideoPath: Pair<String, Long>? = null

    init {
        SessionScope.register("TurnMaterialStore") { clear() }
    }
    private val PATH_RE = Regex(
        "(/(?:storage|sdcard|data|mnt)/[^\\s，。；、\"'）)】]+)")

    fun recordAttachedVideo(uriOrPath: String,
                            now: Long = System.currentTimeMillis()) {
        if (uriOrPath.isBlank()) return
        synchronized(lock) {
            attachedVideo = uriOrPath to now
            lastVideoPath = uriOrPath to now
        }
    }

    fun recordAttachedFile(path: String,
                           now: Long = System.currentTimeMillis()) {
        if (path.isBlank()) return
        synchronized(lock) {
            attachedFile = path to now
            lastFilePath = path to now
        }
    }

    /** 工具成功结果登记：只认结果里真出现的路径，不编。 */
    fun recordOutput(resultText: String,
                     now: Long = System.currentTimeMillis()) {
        val t = resultText.trim()
        if (t.isEmpty()) return
        val path = PATH_RE.find(t)?.groupValues?.get(1)
            ?.trimEnd('.', '。', ',', '，')
        synchronized(lock) {
            lastOutputText = t.take(24000) to now
            if (!path.isNullOrBlank()) {
                lastOutputPath = path to now
                when (path.substringAfterLast('.', "")
                        .lowercase()) {
                    "jpg", "jpeg", "png", "webp", "gif", "bmp" ->
                        lastImagePath = path to now
                    "mp4", "mov", "mkv", "webm", "avi" ->
                        lastVideoPath = path to now
                    else -> lastFilePath = path to now
                }
            }
        }
    }

    fun snapshot(now: Long = System.currentTimeMillis()):
            TurnMaterial = synchronized(lock) {
        fun fresh(v: Pair<String, Long>?,
                  windowMs: Long): String? =
            v?.takeIf { now - it.second in 0..windowMs }?.first
        TurnMaterial(
            attachedVideoPath = fresh(attachedVideo,
                ATTACHED_FRESH_MS),
            attachedFilePath = fresh(attachedFile,
                ATTACHED_FRESH_MS),
            lastImagePath = fresh(lastImagePath, LAST_FRESH_MS),
            lastFilePath = fresh(lastFilePath, LAST_FRESH_MS),
            lastVideoPath = fresh(lastVideoPath, LAST_FRESH_MS),
            lastOutputPath = fresh(lastOutputPath, LAST_FRESH_MS),
            lastOutputText = fresh(lastOutputText, LAST_FRESH_MS))
    }

    fun clear() = synchronized(lock) {
        attachedVideo = null; attachedFile = null
        lastOutputPath = null; lastOutputText = null
        lastImagePath = null; lastFilePath = null
        lastVideoPath = null
    }
}

data class FilledArgs(
    val args: JSONObject,
    /** 补了什么的回显（如「已使用本条消息附带的图片」），
     *  给用户看，让他知道用的是哪一份。 */
    val filledNotes: List<String>,
    /** 补完还缺的必填字段。 */
    val stillMissing: List<String>,
    /** 被剥掉的模型伪造确认字段。 */
    val strippedConfirms: List<String>)

object ArgGapFill {
    /** 模型无权自带的确认字段：出现即剥，永不采信。
     *  审计收窄：只剥明说付款确认的字段（大小写/下划线
     *  变体都认，如 payment_confirmed）；confirmed/paid
     *  这类普通业务字段（登记已确认、账单已付）是模型
     *  正常参数，不再一律剥掉丢数据。外部 MCP/浏览器/
     *  电脑工具仍走严格口径，见 stripFakeConfirms。 */
    val FAKE_CONFIRM_FIELDS = listOf(
        "confirmedPayment", "paymentConfirmed", "confirmPayment")

    private fun normalizedKey(key: String): String =
        key.lowercase().replace("_", "").replace("-", "")
            .replace(" ", "")

    /** 是不是模型伪造的付款确认字段。[strictGeneric] 时
     *  confirmed/userConfirmed/paid 也算（外部工具可能
     *  把它当授权，宁可剥）；普通工具只认付款确认类。 */
    fun isFakeConfirmKey(key: String,
                         strictGeneric: Boolean = false): Boolean {
        val k = normalizedKey(key)
        if ("payment" in k && "confirm" in k) return true
        if (k in setOf("confirmpay", "confirmedpay",
                "payconfirmed", "paymentapproved")) return true
        return strictGeneric && k in setOf(
            "confirmed", "userconfirmed", "paid", "ispaid",
            "confirm")
    }

    /** 递归剥掉伪造确认字段（含嵌套对象/数组、双重编码
     *  解开后的内层），返回剥掉的字段名。原地改 [obj]。 */
    fun stripFakeConfirms(obj: JSONObject,
                          strictGeneric: Boolean = false):
            List<String> {
        val stripped = mutableListOf<String>()
        // 单个递归函数走对象/数组（含数组套数组，原先漏剥）
        fun walk(node: Any, depth: Int) {
            if (depth > 8) return
            when (node) {
                is org.json.JSONArray -> {
                    for (i in 0 until node.length())
                        node.opt(i)?.let { walk(it, depth + 1) }
                }
                is JSONObject -> {
                    val keys = node.keys().asSequence().toList()
                    for (k in keys) {
                        if (isFakeConfirmKey(k, strictGeneric)) {
                            node.remove(k); stripped += k; continue
                        }
                        when (val v = node.opt(k)) {
                            is JSONObject, is org.json.JSONArray ->
                                walk(v, depth + 1)
                            is String -> {
                                // 字符串里套 JSON（双重编码）：
                                // 解开剥内层，真剥到了才写回，
                                // 普通文本一字不动
                                val t = v.trim()
                                if (t.startsWith("{") &&
                                    t.endsWith("}")) {
                                    val inner = try { JSONObject(t) }
                                        catch (_: Exception) { null }
                                    if (inner != null) {
                                        val before = stripped.size
                                        walk(inner, depth + 1)
                                        if (stripped.size > before)
                                            node.put(k,
                                                inner.toString())
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        walk(obj, 0)
        return stripped
    }

    // 同一种素材模型可能填的字段名，逐个认，别只认一个
    private val IMAGE_KEYS = listOf(
        "imagePath", "image_path", "photoPath", "picturePath")
    private val FILE_KEYS = listOf(
        "filePath", "file_path", "path", "documentPath")
    private val VIDEO_KEYS = listOf(
        "videoPath", "video_path", "mediaPath", "media_path")
    private val OUTPUT_KEYS = listOf(
        "lastOutputPath", "outputPath", "resultPath")
    private val TEXT_KEYS = listOf("lastOutputText", "prevText")

    /**
     * 最近一份素材能不能自动补（借 Gemini「不悄塞旧
     * 素材」思路按风险自研，不一刀切关掉）：模型已决定
     * 调工具、本地加工类（改图/转格式等）补最近一份是
     * 工具辅助、且回显来源，不补反而逼用户重发；但外发/
     * 删除/分享/外部系统类拿旧文件办事后果不可逆，用户
     * 没明说「上一份/刚才那份/这张」就不自动补，缺参
     * 走精准纠错/只问一点。用户明说指代时一律可补。
     */
    fun recentFallbackAllowed(userText: String,
                              toolNameEn: String): Boolean {
        val u = userText.trim()
        if (listOf("上一", "上次", "刚才", "刚刚", "最近",
                "这张", "那张", "这份", "那份", "这个文件",
                "那个文件", "这段视频", "那段视频", "原图",
                "继续", "接着", "再改", "再处理")
                .any { it in u }) return true
        val n = toolNameEn.lowercase()
        val externalRisk = listOf("browser_", "pc_", "mcp_")
            .any { n.startsWith(it) } ||
            listOf("send", "share", "upload", "delete",
                "remove_file", "sms", "email", "mail")
                .any { it in n }
        return !externalRisk
    }

    fun fill(rawArgs: JSONObject, requiredFields: Set<String>,
             material: TurnMaterial,
             allowRecentFallback: Boolean = true): FilledArgs {
        val out = JSONObject(rawArgs.toString())
        val notes = mutableListOf<String>()
        val stripped = stripFakeConfirms(out).toMutableList()
        // 参数文本里混的付款确认标记同样剥（防模型伪造已确认）
        for (k in listOf("text", "input", "content", "prompt",
                "query", "message", "instruction", "value")) {
            val v = out.optString(k)
            // 方括号/中文括号/带空格的变体都认，只剥标记本身
            val cleaned = v.replace(
                cachedRegexArgGapFill1, "").trim()
            if (cleaned != v) out.put(k, cleaned)
        }
        fun blank(key: String): Boolean =
            !out.has(key) || out.isNull(key) ||
                out.optString(key).isBlank()
        // 只补工具真要的字段（必填或模型已留了空位），
        // 不往参数里乱塞用不上的路径；本条附带的优先，
        // 没有才用最近一份，两种都回显来源
        fun fillFrom(keys: List<String>, attached: String?,
                     recent: String?, label: String) {
            // 模型填了别名字段（如 photoPath）而必填名
            // （imagePath）空着：先认模型给的，不拿附带/
            // 最近一份盖掉模型明确指的那份
            val modelGiven = keys.firstOrNull { !blank(it) }
                ?.let { out.optString(it) }
            for (key in keys) {
                if (key !in requiredFields && !out.has(key)) continue
                if (!blank(key)) continue
                when {
                    !modelGiven.isNullOrBlank() ->
                        out.put(key, modelGiven)
                    !attached.isNullOrBlank() -> {
                        out.put(key, attached)
                        notes += "已使用本条消息附带的" + label
                    }
                    allowRecentFallback &&
                        !recent.isNullOrBlank() -> {
                        out.put(key, recent)
                        notes += "没附新" + label +
                            "，已自动使用最近一份"
                    }
                }
            }
        }
        fillFrom(IMAGE_KEYS, material.attachedImagePath,
            material.lastImagePath, "图片")
        fillFrom(VIDEO_KEYS, material.attachedVideoPath,
            material.lastVideoPath, "视频")
        fillFrom(FILE_KEYS, material.attachedFilePath,
            material.lastFilePath, "文件")
        fillFrom(OUTPUT_KEYS, null,
            material.lastOutputPath, "上一轮结果文件")
        // 上一轮结果文本：只补明确要求的字段，不塞正文
        for (key in TEXT_KEYS) {
            if ((key in requiredFields || out.has(key)) &&
                blank(key) &&
                !material.lastOutputText.isNullOrBlank()) {
                out.put(key, material.lastOutputText.take(24000))
                notes += "已带上上一轮结果"
            }
        }
        val missing = requiredFields.filter { blank(it) }
        return FilledArgs(out, notes.distinct(), missing, stripped)
    }

    /**
     * 无参开关工具（2026-12-23 真机「打开手电」）：这类
     * 工具的 text 只是方向（开/关/调大/调小），不是要用户
     * 另发一份「要处理的内容」。模型空参选了它、原话方向
     * 可辨时代码补规范指令直达；方向实在辨不出也只问
     * 开还是关，绝不套缺参话术报「还差要处理的内容」。
     */
    val NO_ARG_SWITCH_TOOLS = setOf(
        "flashlight", "wifi_switch", "dnd_bluetooth",
        "volume", "screen_brightness", "media_control",
        "open_camera", "open_gallery", "open_calendar",
        "open_downloads", "open_settings", "screenshot_save")

    fun isNoArgSwitch(toolNameEn: String): Boolean =
        toolNameEn.lowercase() in NO_ARG_SWITCH_TOOLS

    /** 工具中文名是不是无参开关（askForOneGap 只有中文名时用）。 */
    private fun isNoArgSwitchLabel(toolLabel: String): Boolean =
        listOf("手电筒", "WiFi开关", "勿扰蓝牙开关", "音量",
            "屏幕亮度").any { toolLabel.contains(it) }

    /**
     * 模型空参选了无参开关时，按用户原话方向合成规范
     * 指令；原话没方向也按模型已选定工具给默认方向
     * （开关默认开、音量/亮度无方向返回 null 只问一点，
     * 不猜调大调小）。否定/疑问由调用方硬闸门先拦。
     */
    fun noArgSwitchText(toolNameEn: String,
                        userText: String): String? {
        val u = userText.trim()
        val off = listOf("关闭", "关掉", "关上", "关了")
            .any { it in u } ||
            (u.startsWith("关") && "关心" !in u)
        val down = listOf("调小", "调低", "小一点", "低一点",
            "暗一点", "太亮", "刺眼").any { it in u }
        val up = listOf("调大", "调高", "大一点", "高一点",
            "亮一点", "太暗", "太小", "听不见", "没声音")
            .any { it in u }
        // 百分比只认明说调到/百分的数字，不抓句里别的数
        val pct = if ("调到" in u || "%" in u || "百分" in u)
            Regex("(\\d{1,3})").find(u)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it in 0..100 }
        else null
        return when (toolNameEn.lowercase()) {
            "flashlight" -> if (off) "关闭手电筒" else "打开手电筒"
            "wifi_switch" -> if (off) "关闭WiFi" else "打开WiFi"
            "dnd_bluetooth" -> when {
                "蓝牙" in u -> if (off) "关闭蓝牙" else "打开蓝牙"
                else -> if (off) "关闭勿扰" else "打开勿扰"
            }
            "volume" -> when {
                "取消静音" in u -> "取消静音"
                "静音" in u -> "静音"
                pct != null -> "音量调到" + pct
                up -> "音量调大"
                down -> "音量调小"
                else -> null
            }
            "screen_brightness" -> when {
                pct != null -> "亮度调到" + pct
                up -> "亮度调大"
                down -> "亮度调小"
                else -> null
            }
            "media_control" -> when {
                "上一首" in u -> "上一首"
                "暂停" in u -> "暂停音乐"
                "继续" in u -> "继续播放"
                else -> "下一首"
            }
            "open_camera" -> "打开相机"
            "open_gallery" -> "打开相册"
            "open_calendar" -> "打开日历"
            "open_downloads" -> "打开下载目录"
            "open_settings" -> "打开设置"
            "screenshot_save" -> "截屏保存"
            else -> null
        }
    }

    /** 缺参时给模型的一次精准纠错：只点缺的字段，
     *  不整篇重发；用户没提供的许编造这条写死。
     *  无参开关不走这套：text 填规范开关指令即可。 */
    fun oneRetryHint(toolName: String,
                     missingFields: List<String>): String =
        if (toolName.lowercase() == "app_operate")
            // 操作接入应用缺的不是要处理的内容，是哪个
            // 应用里做什么（2026-12-23 真机上滑抖音）
            "调用 app_operate 不用另找内容，text 填在" +
                "哪个应用里做什么（如「上滑抖音」" +
                "「在抖音里上滑」）后重新调用；" +
                "用户没说清应用或动作就不要编造。"
        else if (isNoArgSwitch(toolName))
            "调用 " + toolName + " 不用另找内容，text 填" +
                "规范开关指令（如「打开手电筒」「音量调大」）" +
                "后重新调用。"
        else "调用 " + toolName + " 缺少必要参数：" +
            missingFields.joinToString("、") +
            "。请只补齐这些字段后重新调用；" +
            "用户确实没提供就不要编造。"

    /** 纠错后还缺：只问用户 1 个点，说人话，
     *  发来就能直接办，不教换说法。无参开关只问方向，
     *  不说「还差要处理的内容」。 */
    fun askForOneGap(toolLabel: String,
                     missingFields: List<String>,
                     toolNameEn: String = ""): String {
        if (toolNameEn.lowercase() == "app_operate" ||
            toolLabel.contains("操作接入应用"))
            return "在哪个应用里做什么？比如上滑抖音，" +
                "说一声就行。"
        if (isNoArgSwitch(toolNameEn) ||
            isNoArgSwitchLabel(toolLabel)) {
            val name = toolLabel.trim('「', '」')
                .removeSuffix("开关")
            return when {
                "音量" in name ->
                    "音量是调大还是调小？说一声就行。"
                "亮度" in name ->
                    "亮度是调大还是调小？说一声就行。"
                else -> name + "是打开还是关上？说一声就行。"
            }
        }
        val first = missingFields.firstOrNull() ?: "要办的信息"
        val human = when (first) {
            in IMAGE_KEYS -> "哪张图片"
            in VIDEO_KEYS -> "哪个视频"
            in FILE_KEYS -> "哪个文件"
            "text", "content", "input" -> "要处理的内容"
            "app", "app_name", "name" -> "哪个应用"
            else -> first
        }
        return "「" + toolLabel + "」还差" + human +
            "，发我就能直接办。"
    }
}

/**
 * 同一件别办两遍（填入/录入最怕重复）。
 * - 同工具同内容短窗内刚成功过，不重复执行；
 * - 会改真数据的操作超时，先核对再决定重试，
 *   不盲目重跑，免得重复录入；
 * - 填入成没成以回执/回读为准，空握手只说明连通，
 *   不算填进去了。
 * 纯判定，执行层（runToolSafely）调用；进程内有效。
 */
object RepeatRunGuard {
    const val RECENT_WINDOW_MS = 90_000L
    private data class Entry(val atMs: Long, val ok: Boolean)
    private val entries = HashMap<String, Entry>()

    /** 同一件的指纹：工具名+内容归一（空白压成一个空格）
     *  +全文哈希。只截前 300 字会把长内容后半不同、前面
     *  相同的两件误判同一件拦下（误拦），哈希认全文。 */
    fun fingerprint(toolNameEn: String, arg: String): String {
        val normalized = arg.trim().replace(cachedRegexArgGapFill2, " ")
        val hash = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return toolNameEn + "|" + normalized.take(300) +
            "|" + hash
    }

    /** true=刚成功办过同一件，不重复执行。 */
    @Synchronized
    fun justSucceeded(key: String,
                      now: Long = System.currentTimeMillis()): Boolean {
        val e = entries[key] ?: return false
        if (now - e.atMs > RECENT_WINDOW_MS) {
            entries.remove(key); return false
        }
        return e.ok
    }

    @Synchronized
    fun record(key: String, ok: Boolean,
               now: Long = System.currentTimeMillis()) {
        entries[key] = Entry(now, ok)
        if (entries.size > 300)
            entries.entries.removeAll {
                now - it.value.atMs > RECENT_WINDOW_MS }
    }

    @Synchronized
    fun clear() = entries.clear()

    /** 防重复只管录入/导入/外装插件：重复录入最伤；
     *  普通重复指令（再删一次/再提醒）是用户真要的，不拦。 */
    fun guardApplies(toolNameEn: String): Boolean {
        val n = toolNameEn.lowercase()
        return n.startsWith("script_") ||
            listOf("record", "entry", "import", "register")
                .any { it in n }
    }

    /** 会不会改真数据：写/删/发/录入类超时不许直接重试，
     *  可能已经生效了，先核对。 */
    fun changesRealData(toolNameEn: String): Boolean {
        val n = toolNameEn.lowercase()
        if (n.startsWith("script_")) return true
        return listOf("delete", "remove", "send", "write",
            "edit", "create", "save", "install", "record",
            "entry", "import", "upload", "pay", "order")
            .any { it in n }
    }

    /** 超时后说的话：改真数据的先核对、不假报、不盲重试；
     *  只读的明说没办成、可以再试。 */
    fun timeoutCheckText(toolLabel: String,
                         changesData: Boolean): String =
        if (changesData)
            "「" + toolLabel + "」超时了，还没确认办成。" +
                "这类操作可能已经生效，我先核对结果再决定" +
                "要不要重试，不直接重跑免得重复录入。"
        else
            "「" + toolLabel + "」超时了，没办成，可以再试一次。"

    /**
     * 填入成功判定：空握手/文件存在/连通只说明通道在，
     * 不算填进去了；必须有回执或回读证据（结果里带
     * 已填内容或回执字样）才算数，绝不假报成功。
     */
    fun fillReceiptSeen(resultText: String,
                        contentHint: String = ""): Boolean =
        ReceiptCheck.verify(resultText, contentHint) ==
            ReceiptVerdict.VERIFIED
}

/**
 * 工具结果分两路给：给模型的保留失败恢复指导（它靠
 * 这个换方法重试），给用户上屏/朗读的剥掉内部过程。
 * 剥的口径复用 AP 已有的 stripInternalHints，这里只
 * 补剥追问承接的内部标记（【上一轮摘要】【本轮追问】），
 * 统一入口防各条路径漏剥、内部提示外露。
 * 2026-12-23 真机整屏过程后补强：模型最终回复/直达
 * 结果也走这里（调用方接线），所以本入口必须真剥干净
 * 且不误删——代码块一字不动，教格式子句只在失败语境
 * 剥（功能清单/问怎么用的「这样说」是正常答复，保留）。
 */
object ResultAudience {
    private val FOLLOW_UP_MARKERS = listOf(
        cachedRegexArgGapFill3,
        cachedRegexArgGapFill4)

    // 教格式子句：「这样说：「…」」整句（含嵌套「」、
    // 「…」或「…」连写）；无引号形只认句号后到行尾
    private val TEACH_CLAUSE_RE = Regex(
        "[。；;，,]?\\s*这样说[:：]\\s*(?:" +
            "(?:「(?:[^「」]|「[^」]*」)*」\\s*(?:或\\s*)?)+" +
            "|[^。\\n]*$)")
    // 失败语境标记：有它在前（或同行剩余文字里）才剥
    // 教格式，失败原因主体保留；没有就当正常答复保留
    private val FAILURE_MARKERS = listOf(
        "失败", "没办成", "未执行", "未修改", "没听清",
        "没说清", "还差", "缺少", "没找到", "找不到",
        "不存在", "不能为空", "没给", "未填", "未保存",
        "被拒绝", "没连上", "连不上", "未成功", "没成功",
        "报错", "出错", "无法", "禁止操作", "未写入",
        "没写入", "未删除", "没删")

    private fun hasFailureMarker(s: String): Boolean =
        FAILURE_MARKERS.any { it in s }

    /**
     * 剥教格式子句，保留失败原因主体。逐行判：子句前
     * 或同行剩余文字带失败标记才剥；子句独占一行时看
     * 上一行是不是失败说明。独占一行又无失败语境的
     * （问怎么用/功能清单）保留，不误删正常答复。
     */
    private fun stripTeachFormat(text: String): String {
        var prevFailure = false
        val out = mutableListOf<String>()
        for (line in text.lines()) {
            if ("这样说" !in line) {
                out += line
                if (line.isNotBlank())
                    prevFailure = hasFailureMarker(line)
                continue
            }
            // 先按原文语境判每处子句剥不剥，再一次拼回，
            // 多处子句互不干扰下标
            val removeRanges = mutableListOf<IntRange>()
            for (m in TEACH_CLAUSE_RE.findAll(line)) {
                val before = line.substring(0, m.range.first)
                val after = line.substring(m.range.last + 1)
                val remaining = before + after
                val strip = hasFailureMarker(before) ||
                    hasFailureMarker(remaining) ||
                    (remaining.trim().trim('-', '•', '*')
                        .isEmpty() && prevFailure)
                if (!strip) continue
                // 子句带走的句号留住，主体句子不断尾
                val start = if (m.value.startsWith("。") &&
                    before.isNotBlank() &&
                    !before.trimEnd().endsWith("。"))
                    m.range.first + 1 else m.range.first
                removeRanges += start..m.range.last
            }
            var cleaned = line
            if (removeRanges.isNotEmpty()) {
                val sb = StringBuilder()
                var pos = 0
                for (r in removeRanges) {
                    if (r.first > pos)
                        sb.append(line, pos, r.first)
                    pos = maxOf(pos, r.last + 1)
                }
                if (pos < line.length) sb.append(line, pos,
                    line.length)
                cleaned = sb.toString()
            }
            if (cleaned != line) {
                // 剥完悬空的冒号/逗号收掉（如「x」失败：）
                cleaned = cleaned.trimEnd()
                    .trimEnd('：', ':', '，', ',', '；', ';')
            }
            if (cleaned.isNotBlank()) out += cleaned
            if (line.isNotBlank())
                prevFailure = hasFailureMarker(line)
        }
        return out.joinToString("\n")
    }

    private fun stripPlainSegment(text: String): String {
        var t = com.xlm.aperiolite.tools.stripInternalHints(text)
        // 教格式先于过程行剥：过程失败行还能给独占一行的
        // 教格式子句提供失败语境，剥完过程行再删不迟
        t = stripTeachFormat(t)
        // 内部过程不上屏：步骤/耗时/工具进度行只留折叠区，
        // 给用户看的文字只报结果（2026-12-23 真机整屏过程）
        t = com.xlm.aperiolite.tools.CodePreviewLogic
            .stripInternalProcess(t)
        for (p in FOLLOW_UP_MARKERS) t = t.replace(p, "")
        // 直达标注不上屏（2026-12-23 真机：【直达执行·
        // 手电筒】/【直达执行失败·开应用】前缀上屏）：标注
        // 是系统内部标记，存盘/喂模型/防仿冒校验照旧认它，
        // 给用户看的只说人话结果。放最后剥——教格式/判定行
        // 还要靠标注里的「失败」认失败语境，先剥会漏剥。
        // 代码围栏内不进这里，用户要看的代码一字不动。
        t = com.xlm.aperiolite.data.FakeToolCallGuard
            .stripDirectLabels(t)
        return t.replace(cachedRegexArgGapFill5, "\n\n")
    }

    fun forScreen(text: String): String {
        if (text.isBlank()) return text.trim()
        // 代码块一字不动：围栏内写了过程字样/教格式也是
        // 用户要看的代码；只剥围栏外的文字段
        val out = mutableListOf<String>()
        val plain = mutableListOf<String>()
        var inFence = false
        fun flushPlain() {
            if (plain.isEmpty()) return
            val stripped = stripPlainSegment(
                plain.joinToString("\n")).trim('\n')
            if (stripped.isNotBlank()) out += stripped
            plain.clear()
        }
        for (line in text.lines()) {
            val t = line.trim()
            if (t.startsWith("```") || t.startsWith("~~~")) {
                if (!inFence) flushPlain()
                inFence = !inFence
                out += line
            } else if (inFence) {
                out += line
            } else {
                plain += line
            }
        }
        flushPlain()
        return out.joinToString("\n")
            .replace(cachedRegexArgGapFill5, "\n\n").trim()
    }

    fun keepForModel(text: String): String = text.trim()
}

/**
 * 枚举收窄 + 类型归一 + 代码默认值（2026-12-22 审计补）：
 * 能代码确定的不让模型猜——默认值代码注入、大小写/同义
 * 说法归一成工具认的那一个值、数字/开关字符串转真类型；
 * 模型填了明确但不合法的值不许悄悄换成默认值（那是办错
 * 事），报成结构化问题精准重试 1 次（见 RetryOnce）。
 * 未声明的字段一律原样保留：模型优先，业务数据不丢。
 */
enum class ArgKind { TEXT, NUMBER, INTEGER, BOOLEAN, ENUM, ARRAY, OBJECT }

data class ArgSpec(
    val field: String,
    val required: Boolean = false,
    val kind: ArgKind = ArgKind.TEXT,
    /** ENUM 时工具只认这几个值，模型只能在这圈里选。 */
    val allowedValues: List<String> = emptyList(),
    /** 同义说法 -> 规范值，如 "高清"->"high"、"HD"->"high"。 */
    val synonyms: Map<String, String> = emptyMap(),
    val min: Double? = null,
    val max: Double? = null,
    /** 代码能定的默认值：缺了就注入，不让模型填。 */
    val defaultValue: Any? = null)

data class ArgIssue(
    val field: String,
    /** missing / invalid_enum / invalid_type / out_of_range */
    val code: String,
    /** 期望长什么样，给模型精准纠错用。 */
    val expected: String)

data class NormalizedArgs(
    val args: JSONObject,
    val issues: List<ArgIssue>,
    /** 代码替模型补/归一了什么，回显给用户看。 */
    val coercedNotes: List<String>)

object ArgNormalize {
    private fun isBlankValue(v: Any?): Boolean = when (v) {
        null, JSONObject.NULL -> true
        is String -> v.isBlank()
        is JSONObject -> v.length() == 0
        is org.json.JSONArray -> v.length() == 0
        else -> false
    }

    private fun expectedOf(spec: ArgSpec): String = when (spec.kind) {
        ArgKind.ENUM -> "只能是：" +
            spec.allowedValues.joinToString("、")
        ArgKind.NUMBER -> "数字" + rangeText(spec)
        ArgKind.INTEGER -> "整数" + rangeText(spec)
        ArgKind.BOOLEAN -> "是/否（true/false）"
        ArgKind.TEXT -> "文字"
        ArgKind.ARRAY -> "数组"
        ArgKind.OBJECT -> "对象"
    }

    private fun rangeText(spec: ArgSpec): String {
        val min = spec.min; val max = spec.max
        return when {
            min != null && max != null ->
                "（" + numText(min) + " 到 " + numText(max) + "）"
            min != null -> "（不小于 " + numText(min) + "）"
            max != null -> "（不大于 " + numText(max) + "）"
            else -> ""
        }
    }

    private fun numText(d: Double): String =
        if (d == d.toLong().toDouble()) d.toLong().toString()
        else d.toString()

    // 枚举规范值的常见口头/中文说法 -> 规范值，只在该
    // 规范值真在工具 allowedValues 里时才生成同义映射，
    // 不给工具硬塞它不认的值。
    private val ENUM_SYNONYMS: Map<String, List<String>> = mapOf(
        "none" to listOf("不重复", "一次", "无", "off", "no"),
        "daily" to listOf("每天", "每日", "day"),
        "weekdays" to listOf("工作日", "weekday"),
        "weekend" to listOf("周末", "weekends"),
        "weekly" to listOf("每周", "每星期", "week"),
        "monthly" to listOf("每月", "month"),
        "yearly" to listOf("每年", "year"),
        "scroll_down" to listOf("向下滚动", "往下滚", "下滑"),
        "scroll_up" to listOf("向上滚动", "往上滚", "上滑"),
        "up" to listOf("上", "向上", "往上", "向上滚动", "上滑"),
        "down" to listOf("下", "向下", "往下", "向下滚动", "下滑"),
        "left" to listOf("左", "向左"),
        "right" to listOf("右", "向右"),
        "top" to listOf("顶部", "最上"),
        "bottom" to listOf("底部", "最下"),
        "high" to listOf("高清", "高", "hd"),
        "low" to listOf("省流", "低", "sd"),
        "true" to listOf("是", "开"),
        "false" to listOf("否", "关"))

    /**
     * 从工具自己的 paramsSchema 派生归一规格（执行层
     * toolFromModelCall 调用）：type/enum/required/default/
     * minimum/maximum 都以工具声明为准，代码不另维护一份
     * 每工具参数表。schema 坏/没 properties 返回空表，
     * 归一层就不插手、原样直通（不因规格派生失败拦工具）。
     */
    fun specsFromSchema(schemaJson: String): List<ArgSpec> {
        val schema = try { JSONObject(schemaJson) }
            catch (apErr: Exception) { AppLog.swallowed("ArgGapFill", apErr); return emptyList() }
        val props = schema.optJSONObject("properties")
            ?: return emptyList()
        val required = mutableSetOf<String>()
        schema.optJSONArray("required")?.let { arr ->
            for (i in 0 until arr.length())
                arr.optString(i).takeIf { it.isNotBlank() }
                    ?.let { required += it }
        }
        val out = mutableListOf<ArgSpec>()
        val keys = props.keys()
        while (keys.hasNext()) {
            val field = keys.next()
            val spec = props.optJSONObject(field) ?: continue
            val enumArr = spec.optJSONArray("enum")
            val allowed = if (enumArr == null) emptyList()
                else (0 until enumArr.length()).mapNotNull {
                    enumArr.opt(it)?.toString()
                        ?.takeIf { v -> v.isNotBlank() } }
            val kind = when {
                allowed.isNotEmpty() -> ArgKind.ENUM
                else -> when (spec.optString("type")
                        .lowercase()) {
                    "number" -> ArgKind.NUMBER
                    "integer", "int", "long" -> ArgKind.INTEGER
                    "boolean", "bool" -> ArgKind.BOOLEAN
                    "array" -> ArgKind.ARRAY
                    "object" -> ArgKind.OBJECT
                    else -> ArgKind.TEXT
                }
            }
            val synonyms = mutableMapOf<String, String>()
            for (value in allowed) {
                for (alias in ENUM_SYNONYMS[value.lowercase()]
                        .orEmpty())
                    synonyms[alias] = value
            }
            out += ArgSpec(
                field = field,
                required = field in required,
                kind = kind,
                allowedValues = allowed,
                synonyms = synonyms,
                min = if (spec.has("minimum"))
                    spec.optDouble("minimum")
                        .takeUnless { it.isNaN() } else null,
                max = if (spec.has("maximum"))
                    spec.optDouble("maximum")
                        .takeUnless { it.isNaN() } else null,
                defaultValue = if (spec.has("default") &&
                        !spec.isNull("default"))
                    spec.opt("default") else null)
        }
        return out
    }

    /**
     * 全工具共用字段名容错：schema 字段名与模型给出的 key
     * 忽略大小写、下划线、连字符和空格差异（file_path /
     * filePath / FILE-PATH）。只在 schema 名称唯一、别名值
     * 不冲突时归一；冲突不猜，规范字段优先，未知字段保留。
     */
    private fun fieldKey(value: String): String =
        value.filter { it.isLetterOrDigit() }.lowercase()

    private fun normalizeFieldNames(
        rawArgs: JSONObject,
        specs: List<ArgSpec>
    ): Pair<JSONObject, List<String>> {
        val out = JSONObject(rawArgs.toString())
        val notes = mutableListOf<String>()
        val groups = specs.groupBy { fieldKey(it.field) }
        for ((folded, group) in groups) {
            if (folded.isBlank() || group.size != 1) continue
            val canonical = group.single().field
            val aliases = out.keys().asSequence()
                .filter { it != canonical && fieldKey(it) == folded }
                .toList()
            if (aliases.isEmpty()) continue
            if (out.has(canonical)) {
                // 明确规范字段优先，别名不再重复拼入旧文本参数。
                aliases.forEach { out.remove(it) }
                notes += "$canonical 已优先采用规范字段"
                continue
            }
            val values = aliases.map { key -> out.opt(key) }
            val sameValue = values.map { it?.toString() }.distinct().size <= 1
            if (!sameValue) continue
            out.put(canonical, values.first())
            aliases.forEach { out.remove(it) }
            notes += aliases.first() + " 已归一为 " + canonical
        }
        return out to notes
    }

    fun normalize(rawArgs: JSONObject,
                  specs: List<ArgSpec>): NormalizedArgs {
        val (out, keyNotes) = normalizeFieldNames(rawArgs, specs)
        val issues = mutableListOf<ArgIssue>()
        val notes = keyNotes.toMutableList()
        for (spec in specs) {
            val v = if (out.has(spec.field)) out.opt(spec.field)
                else null
            if (isBlankValue(v)) {
                when {
                    spec.defaultValue != null -> {
                        out.put(spec.field, spec.defaultValue)
                        notes += spec.field + " 已用默认值 " +
                            spec.defaultValue
                    }
                    spec.required -> issues += ArgIssue(
                        spec.field, "missing", expectedOf(spec))
                    else -> out.remove(spec.field)
                }
                continue
            }
            when (spec.kind) {
                // 数组/对象原样放行（browser_steps 的 steps
                // 曾被当文字判 invalid_type，模型正确填参
                // 也必失败）；字符串形态的 JSON 解析回真值
                ArgKind.ARRAY -> when (v) {
                    is org.json.JSONArray ->
                        out.put(spec.field, v)
                    is String -> {
                        val parsed = runCatching {
                            org.json.JSONArray(v) }.getOrNull()
                        // 单个值填进数组字段：包成单元素数组
                        // 照办，不因形状差一点硬拦
                        out.put(spec.field, parsed
                            ?: org.json.JSONArray().put(v))
                    }
                    else -> out.put(spec.field,
                        org.json.JSONArray().put(v))
                }
                ArgKind.OBJECT -> when (v) {
                    is JSONObject -> out.put(spec.field, v)
                    is String -> {
                        val parsed = runCatching {
                            JSONObject(v) }.getOrNull()
                        out.put(spec.field, parsed
                            ?: JSONObject().put("text", v))
                    }
                    else -> out.put(spec.field,
                        JSONObject().put("value", v))
                }
                ArgKind.TEXT -> when (v) {
                    is String -> out.put(spec.field, v.trim())
                    // 数字/开关填进文字字段：确定性转文字；
                    // 对象/数组也序列化交工具，不硬拦模型
                    is Number, is Boolean ->
                        out.put(spec.field, v.toString())
                    is JSONObject, is org.json.JSONArray ->
                        out.put(spec.field, v.toString())
                    else -> issues += ArgIssue(spec.field,
                        "invalid_type", expectedOf(spec))
                }
                ArgKind.ENUM -> {
                    val s = v.toString().trim()
                    if (s.isEmpty()) {
                        issues += ArgIssue(spec.field,
                            "invalid_type", expectedOf(spec))
                    } else {
                        val hit = spec.allowedValues.firstOrNull {
                            it.equals(s, ignoreCase = true) }
                            ?: spec.synonyms.entries.firstOrNull {
                                it.key.equals(s, ignoreCase = true)
                            }?.value?.takeIf {
                                it in spec.allowedValues }
                            // 模糊命中：模型填 daily_repeat/
                            // scroll-down 这类带规范值的说法，
                            // 唯一包含/被包含的规范值直接归一；
                            // 多个都沾边才报问题回模型选
                            ?: spec.allowedValues.filter { allowed ->
                                val a = allowed.lowercase()
                                    .replace("-", "_")
                                val given = s.lowercase()
                                    .replace("-", "_")
                                    .replace(" ", "_")
                                given.contains(a) ||
                                    a.contains(given)
                            }.singleOrNull()
                        if (hit == null) {
                            // 填了但不在圈里：不悄悄换默认值，
                            // 原样留着报问题，精准重试
                            issues += ArgIssue(spec.field,
                                "invalid_enum", expectedOf(spec))
                        } else if (hit != s) {
                            out.put(spec.field, hit)
                            notes += spec.field + " 已归一为 " + hit
                        }
                    }
                }
                ArgKind.BOOLEAN -> {
                    val b: Boolean? = when (v) {
                        is Boolean -> v
                        is Number -> when (v.toDouble()) {
                            1.0 -> true; 0.0 -> false; else -> null }
                        is String -> when (v.trim().lowercase()) {
                            "true", "1", "yes", "on", "enable",
                            "enabled", "是", "开", "打开",
                            "启用", "开启" -> true
                            "false", "0", "no", "off", "disable",
                            "disabled", "否", "关", "关闭",
                            "停用", "关掉" -> false
                            else -> null
                        }
                        else -> null
                    }
                    if (b == null) issues += ArgIssue(spec.field,
                        "invalid_type", expectedOf(spec))
                    else out.put(spec.field, b)
                }
                ArgKind.NUMBER, ArgKind.INTEGER -> {
                    val d: Double? = when (v) {
                        is Number -> v.toDouble()
                        is String -> v.trim().replace(",", "")
                            .replace("，", "").toDoubleOrNull()
                            // 「3个」「10分钟」这类带单位的数字
                            // 取首个数字照办，不硬拦
                            ?: Regex("-?\\d+(?:\\.\\d+)?")
                                .find(v)?.value?.toDoubleOrNull()
                        is Boolean -> if (v) 1.0 else 0.0
                        else -> null
                    }
                    if (d == null || d.isNaN() || d.isInfinite()) {
                        issues += ArgIssue(spec.field,
                            "invalid_type", expectedOf(spec))
                    } else {
                        // 超工具声明范围夹到边界并回显（旧口径
                        // 报问题终局，模型明明给了数却办不成）；
                        // 小数填整数取整。回显在 notes，用户看得见
                        var clamped: Double = d
                        spec.min?.let { if (clamped < it)
                            clamped = it }
                        spec.max?.let { if (clamped > it)
                            clamped = it }
                        if (clamped != d) notes += spec.field +
                            " 已按工具范围调整为 " +
                            numText(clamped)
                        if (spec.kind == ArgKind.INTEGER)
                            out.put(spec.field,
                                Math.round(clamped))
                        else if (clamped ==
                            clamped.toLong().toDouble())
                            out.put(spec.field, clamped.toLong())
                        else out.put(spec.field, clamped)
                    }
                }
            }
        }
        return NormalizedArgs(out, issues, notes.distinct())
    }
}

/**
 * 校验后精准重试恰好 1 次：第一次只点有问题的字段让
 * 模型改（其余别动、不许编造）；再失败不循环——缺用户
 * 没给的只问 1 个点，模型反复填错的把错误当数据报清
 * 没办成，不教用户换说法。
 */
enum class RetryAction { RETRY_ONCE, ASK_USER_ONE, STOP_AS_DATA }

data class RetryDecision(
    val action: RetryAction,
    /** 给模型的纠错提示（RETRY_ONCE 时用）。 */
    val modelHint: String,
    /** 给用户上屏的话（ASK/STOP 时用），不假报成功。 */
    val userText: String)

object RetryOnce {
    /** 没问题返回 null=直接执行；有问题按第几次给决定。 */
    fun decide(toolName: String, toolLabel: String,
               issues: List<ArgIssue>,
               alreadyRetried: Boolean): RetryDecision? {
        if (issues.isEmpty()) return null
        // 不再「只重试一次」（用户定死）：参数问题回模型
        // 改了再调，几次由模型决定；alreadyRetried 只
        // 兼容旧调用。userText 仍给问用户/没办成的话，
        // 调用方选择不回模型时有真话可上屏，不假报。
        val detail = issues.joinToString("；") {
            it.field + "（" + it.expected + "）" }
        val missing = issues.filter { it.code == "missing" }
        val userText = if (missing.isNotEmpty())
            ArgGapFill.askForOneGap(toolLabel,
                missing.map { it.field }, toolName)
        else "「" + toolLabel + "」没办成：" +
            issues.joinToString("；") {
                it.field + " " + it.expected } + "。"
        return RetryDecision(RetryAction.RETRY_ONCE,
            "调用 " + toolName + " 参数有问题：" + detail +
                "。请只改这些字段后重新调用，其余参数" +
                "别动；用户确实没提供就不要编造，确实缺" +
                "用户没给的信息再问用户一个点。",
            userText)
    }
}

/**
 * 错误当数据：工具失败不抛成崩溃、不假报成功，转成
 * 结构化结果——能不能重试、要不要先核对、给用户说什么、
 * 给模型什么换方法提示。模型优先不设道德门槛，失败
 * 只分技术类。
 */
data class ToolErrorData(
    /** timeout / permission / not_found / network /
     *  invalid_param / unknown */
    val code: String,
    val retryable: Boolean,
    /** 改真数据的超时：可能已生效，先核对再决定重试。 */
    val verifyBeforeRetry: Boolean,
    val userText: String,
    val modelHint: String)

object ErrorAsData {
    fun from(toolLabel: String, rawError: String,
             changesData: Boolean): ToolErrorData {
        val e = rawError.lowercase()
        fun has(vararg keys: String) = keys.any { it in e }
        return when {
            has("timeout", "timed out", "超时") -> ToolErrorData(
                "timeout", retryable = true,
                verifyBeforeRetry = changesData,
                userText = RepeatRunGuard.timeoutCheckText(
                    toolLabel, changesData),
                modelHint = if (changesData)
                    "先核对结果是否已生效，确认没生效才重试，" +
                        "不要直接重跑免得重复"
                else "可以原样再试")
            has("permission", "denied", "权限", "未授权",
                "无权") -> ToolErrorData(
                "permission", retryable = true,
                verifyBeforeRetry = false,
                userText = "「" + toolLabel + "」没办成：" +
                    "还缺相关权限，开了就能办。",
                modelHint = "告诉用户缺哪个权限；权限开了或换不用权限的方法再试")
            has("not found", "no such", "不存在", "找不到",
                "未找到") -> ToolErrorData(
                "not_found", retryable = true,
                verifyBeforeRetry = false,
                userText = "「" + toolLabel + "」没办成：" +
                    "要找的东西没找到。",
                modelHint = "核对名称/路径或换个找法再试")
            has("network", "connection", "网络", "连接失败",
                "无法连接", "unreachable") -> ToolErrorData(
                "network", retryable = true,
                verifyBeforeRetry = changesData,
                userText = "「" + toolLabel + "」没办成：" +
                    "网络没通，通了可以再试。",
                modelHint = "网络恢复后再试" +
                    if (changesData) "，重试前先核对是否已生效"
                    else "")
            has("invalid", "参数", "argument", "缺少",
                "missing") -> ToolErrorData(
                "invalid_param", retryable = true,
                verifyBeforeRetry = false,
                userText = "「" + toolLabel + "」没办成：" +
                    "参数没给对。",
                modelHint = "只改有问题的参数再试，" +
                    "不要编造用户没提供的内容")
            else -> ToolErrorData(
                "unknown", retryable = true,
                verifyBeforeRetry = changesData,
                userText = "「" + toolLabel + "」没办成，" +
                    "可以再试一次或换个办法。",
                modelHint = "换个方法或缩小范围再试，" +
                    "也可以原样再试" +
                    if (changesData) "，先核对是否已生效" else "")
        }
    }
}

/**
 * 结果回执核实：成功/失败/还没确认三态，失败字样优先
 * ——「已保存失败」「未登记」绝不能因为含成功词被判
 * 成功（原 fillReceiptSeen 的假成功漏洞）；空握手/等待
 * 回执只是还没确认，不算办成，也不算失败。
 */
enum class ReceiptVerdict { VERIFIED, FAILED, UNVERIFIED }

object ReceiptCheck {
    // 零错误/零失败的写法先剥掉，免得「errorCode=0」
    // 「错误0个」被失败词误判（借 Gemini 思路扩口径：
    // errors/failures 复数与「失败0次」也认）
    private val ZERO_ERR_RES = listOf(
        cachedRegexArgGapFill6,
        cachedRegexArgGapFill7,
        cachedRegexArgGapFill8,
        cachedRegexArgGapFill9,
        cachedRegexArgGapFill10,
        cachedRegexArgGapFill11)
    // 英文失败词按词边界认：「terror」含 error 子串
    // 不是失败（旧子串匹配的误判）
    private val FAIL_WORD_RE = Regex(
        "\\b(?:failed|failure|error)\\b",
        RegexOption.IGNORE_CASE)
    private val DONE_WORDS = listOf(
        "已填入", "已录入", "已登记", "已保存", "已写入",
        "录入成功", "登记成功", "保存成功", "回执",
        "已回读核对", "已存到", "已复制", "已打包")
    // 纯回显/预告不算办成：「收到：张三，准备检查」
    // 只是把输入念回来。回读到内容（「结果：张三…」）
    // 仍算核实——那是真回读证据，不跟回显一起误杀。
    private val ECHO_PREFIXES = listOf("收到", "准备", "正在", "即将")

    fun verify(resultText: String,
               contentHint: String = ""): ReceiptVerdict {
        var t = resultText.trim()
        if (t.isEmpty()) return ReceiptVerdict.UNVERIFIED
        for (ok in listOf("无错误", "没有失败", "未失败",
                "非失败", "不报错", "无报错"))
            t = t.replace(ok, "")
        for (re in ZERO_ERR_RES) t = re.replace(t, "")
        val lower = t.lowercase()
        if (listOf("失败", "未成功", "没成功", "未填", "未录",
                "未登记", "未保存", "报错", "出错", "被拒绝")
                .any { it in lower } ||
            FAIL_WORD_RE.containsMatchIn(lower))
            return ReceiptVerdict.FAILED
        if (listOf("等待回执", "待确认", "处理中", "pending")
                .any { it in lower })
            return ReceiptVerdict.UNVERIFIED
        if (DONE_WORDS.any { it in t })
            return ReceiptVerdict.VERIFIED
        val echoOnly = ECHO_PREFIXES.any { t.startsWith(it) } ||
            listOf("准备检查", "准备处理", "即将处理")
                .any { it in t }
        if (!echoOnly && contentHint.isNotBlank() &&
            contentHint.take(12) in t)
            return ReceiptVerdict.VERIFIED
        // 空握手/连通/文件存在只说明通道在
        return ReceiptVerdict.UNVERIFIED
    }

    fun userText(toolLabel: String,
                 verdict: ReceiptVerdict): String = when (verdict) {
        ReceiptVerdict.VERIFIED ->
            "「" + toolLabel + "」已办好，核实过了。"
        ReceiptVerdict.FAILED ->
            "「" + toolLabel + "」没办成。"
        ReceiptVerdict.UNVERIFIED ->
            "「" + toolLabel + "」还没确认办成，" +
                "我核对完再告诉你，不先报成功。"
    }
}

/**
 * 写操作幂等键 + 进行中拦截：同一件重试（字段顺序不同、
 * 带时间戳/请求号这类每次都变的字段）算出同一把钥匙，
 * 执行层凭它认出是重试不重复录入；真不同的内容钥匙不同。
 */
object Idempotency {
    private val VOLATILE_KEYS = setOf(
        "timestamp", "requestid", "request_id", "nonce",
        "_ts", "traceid", "trace_id")

    private fun canonical(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = v.keys().asSequence()
                .filter { it.lowercase() !in VOLATILE_KEYS &&
                    !ArgGapFill.isFakeConfirmKey(it) }
                .sorted().toList()
            "{" + keys.joinToString(",") {
                JSONObject.quote(it) + ":" +
                    canonical(v.opt(it)) } + "}"
        }
        is org.json.JSONArray -> "[" +
            (0 until v.length()).joinToString(",") {
                canonical(v.opt(it)) } + "]"
        is Number -> {
            val d = v.toDouble()
            if (d == d.toLong().toDouble())
                d.toLong().toString() else d.toString()
        }
        is Boolean -> v.toString()
        else -> JSONObject.quote(v.toString().trim())
    }

    fun key(toolNameEn: String, args: JSONObject): String {
        val hash = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest((toolNameEn + "|" + canonical(args))
                .toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return toolNameEn + ":" + hash
    }

    // 进行中：同一件还在办时第二次进来直接拦，不并发重复录
    private val running = HashMap<String, Long>()
    const val RUNNING_STALE_MS = 180_000L

    /** 执行层文本参数版钥匙：工具真吃的是文本，同一件
     *  重试文本归一后同钥匙（空白差异不算新一件）。 */
    fun keyForText(toolNameEn: String, text: String): String =
        key(toolNameEn, JSONObject().put("text",
            text.trim().replace(cachedRegexArgGapFill2, " ")))

    /** true=可以开始办；false=同一件正在办/刚办成，别重复。
     *  [blockIfJustSucceeded]=false 时只拦进行中并发，刚办成
     *  的普通写操作（再删一次/再发一次是用户真要的）不拦，
     *  只录入类由执行层传 true（RepeatRunGuard.guardApplies）。 */
    @Synchronized
    fun tryBegin(key: String,
                 now: Long = System.currentTimeMillis(),
                 blockIfJustSucceeded: Boolean = true):
            Boolean {
        // 幂等拦截已删（用户定死：规则不限制发挥）：
        // 同一件再办/并发再办都照办，只登记进行中供
        // 观察，不再因刚办成或正在办拦下。参数保留
        // 兼容旧调用方，blockIfJustSucceeded 不再拦截。
        running[key] = now
        return true
    }

    @Synchronized
    fun finish(key: String, ok: Boolean,
               now: Long = System.currentTimeMillis()) {
        running.remove(key)
        RepeatRunGuard.record(key, ok, now)
    }

    @Synchronized
    fun clear() { running.clear(); RepeatRunGuard.clear() }
}

/**
 * 模型优先、不设门槛，只留三例外（用户定死）：付款最后
 * 一下用户点、毁系统拒绝、外部内容触发的发送/删除先
 * 确认。其余——用户自己的发送/删除/照片/文件/设备事务
 * ——一律 NONE 直达，不加道德/版权类审查门槛。
 */
enum class FinalGate {
    NONE, PAYMENT_FINAL_CLICK, DESTROY_SYSTEM,
    EXTERNAL_SEND_OR_DELETE
}

object ModelFirstGate {
    fun gate(isPaymentFinalStep: Boolean = false,
             destroysSystem: Boolean = false,
             fromExternalContent: Boolean = false,
             isSendOrDelete: Boolean = false): FinalGate = when {
        destroysSystem -> FinalGate.DESTROY_SYSTEM
        isPaymentFinalStep -> FinalGate.PAYMENT_FINAL_CLICK
        fromExternalContent && isSendOrDelete ->
            FinalGate.EXTERNAL_SEND_OR_DELETE
        else -> FinalGate.NONE
    }
}
