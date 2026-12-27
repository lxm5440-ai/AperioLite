package com.xlm.aperiolite.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.xlm.aperiolite.core.OneShotChat
import com.xlm.aperiolite.data.LogRedact

/** AP1 能力逐项补回 Aperio：以插件包形式接入，开关在设置→插件，用户自己管。 */

/** 正文可带否定词的内容型工具（记一下不要迟到这类不算否定指令）。 */
private val CONTENT_BODY_TOOLS = setOf(
    "quick_note", "translate_text", "clipboard_write", "share_text",
    "make_doc", "text_encrypt", "text_decrypt", "read_aloud",
    "local_summary", "ledger", "todo_list", "bookmarks",
    "quick_reply", "sms_compose", "web_search", "generate_image",
    "generate_video", "write_file", "word_count", "text_clean",
    "encode_decode", "habit_check")
/** 只认明确指令形状、不认子串的日常易误触发工具。 */
private val SHAPE_ONLY_TOOLS = setOf(
    "habit_check", "media_control", "open_camera", "flashlight",
    "screenshot_save")

/** 「翻译hello」「翻译一下 hello」「把hello翻译成中文」；翻译软件/功能不算。 */
internal fun isNaturalTranslate(head: String): Boolean {
    val s = head.trim()
    if (listOf("翻译软件", "翻译功能", "翻译工具", "翻译器",
            "翻译app", "翻译 App").any { s.startsWith(it) })
        return false
    if (cachedRegexBuiltinPlugins1.matches(s))
        return true
    if (!s.startsWith("翻译")) return false
    val rest = s.removePrefix("翻译")
        .removePrefix("成中文").removePrefix("成英文")
        .removePrefix("成日文").removePrefix("成韩文")
        .removePrefix("一下").removePrefix("这段")
        .trim().trim('：', ':', ' ')
    return rest.isNotEmpty() &&
        listOf("怎么", "为什么", "如何", "能不能", "教程")
            .none { it in s }
}

/**
 * 「翻译文本」工具纯逻辑：从结合上下文补全的完整指令拆出待译正文 + 目标语言。
 * 明说目标（翻译成中/英/日/韩文、「把…翻译成X」）优先；没明说
 * 按正文汉字占比猜：汉字过半译英文，否则译简体中文（日/韩文
 * 原文汉字占比低，自然落到译中文）。正文为空时目标照常返回，
 * 调用方先拦空正文、不发请求。
 */
internal fun translateToolParse(text: String): Pair<String, String> {
    val t = text.trim()
    val ba = cachedRegexBuiltinPlugins2
        .matchEntire(t)
    if (ba != null) {
        val body = ba.groupValues[1].trim().trim('：', ':', ' ')
        val target = when (ba.groupValues[2]) {
            "中文" -> "简体中文"
            "英文" -> "英文"
            "日文" -> "日文"
            else -> "韩文"
        }
        return body to target
    }
    val body = t
        .replace("翻译成中文", "").replace("翻译成英文", "")
        .replace("翻译成日文", "").replace("翻译成韩文", "")
        .replace("翻译一下", "").replace("翻译这段", "")
        .replace("翻译", "")
        .trim().trim('：', ':', ' ')
    val han = body.count { it in '一'..'鿿' }
    val target = when {
        "翻译成英文" in t -> "英文"
        "翻译成中文" in t -> "简体中文"
        "翻译成日文" in t -> "日文"
        "翻译成韩文" in t -> "韩文"
        han * 2 > body.length -> "英文"
        else -> "简体中文"
    }
    return body to target
}

/** 翻译成功文案：原文超 OneShotChat.translate 的 12000 字上限时明说只译了前段。 */
internal fun translateSuccessText(target: String, out: String,
                                  bodyLength: Int): String =
    "译文（" + target + "）：\n" + out.trim() +
        if (bodyLength > 12000)
            "\n（原文 " + bodyLength + " 字，只译了前12000字，后面没译）"
        else ""

/** 「画猫」「画个猫」「画一只猫」；画画/画家/画展/画面等不算。
 *  口语说法也要直达（2026-12-17 真机：看图模型没带工具清单，
 *  用户说「来个蜡笔小新带墨镜啊」没命中触发词，模型把描述词
 *  当回复假装生成）：「生成一张猫的图片」「来一张壁纸 山水」
 *  「来个蜡笔小新带墨镜」都算；「来个笑话/来个电话」这类
 *  没视觉对象的日常话不算，免得误触发生图扣费确认。 */
internal fun isNaturalDraw(head: String): Boolean {
    if (com.xlm.aperiolite.core.DirectRouter
            .naturalMediaGenTool(head) == "generate_image")
        return true
    var s = head.trim()
    for (p in listOf("给我", "帮我", "请帮我", "麻烦你", "请")) {
        if (s.startsWith(p)) { s = s.removePrefix(p).trim(); break }
    }
    if (s.isEmpty() || s.length > 80) return false
    if (listOf("怎么", "为什么", "如何", "能不能", "教程", "吗",
            "区别", "原理").any { it in s }) return false
    if (s.startsWith("画")) {
        if (listOf("画画", "画家", "画展", "画面", "画笔", "画框",
                "画布", "画质", "画风", "画像", "画册", "画廊",
                "画重点", "画圈", "画线", "画叉", "画勾", "画饼",
                "画蛇", "画图软件", "画蛇添足")
                .any { s.startsWith(it) }) return false
        val rest = s.removePrefix("画").trim()
        return rest.isNotEmpty() && rest.length <= 60
    }
    // 生成/做/来/整 + 量词 + 视觉名词：「生成一张图」「来张壁纸」
    if (cachedRegexBuiltinPlugins3
            .containsMatchIn(s)) return true
    // 动词 + 主体 + 的图片/的图/壁纸：「生成一张猫的图片」
    if (cachedRegexBuiltinPlugins4
            .matches(s)) return true
    // 来个 + 主体 + 视觉修饰：「来个蜡笔小新带墨镜啊」
    // 只认带/戴/穿/拿着/站在/坐在等画面修饰，日常「来个笑话」不进
    if (cachedRegexBuiltinPlugins5
            .containsMatchIn(s)) return true
    return false
}

/** 「生成个视频海边日落」「来一段猫跳舞的视频」「拍个短视频…」；
 *  「视频会议/看视频」这类日常话不算。 */
internal fun isNaturalVideo(head: String): Boolean {
    if (com.xlm.aperiolite.core.DirectRouter
            .naturalMediaGenTool(head) in
            listOf("generate_video", "video_make"))
        return true
    var s = head.trim()
    for (p in listOf("给我", "帮我", "请帮我", "麻烦你", "请")) {
        if (s.startsWith(p)) { s = s.removePrefix(p).trim(); break }
    }
    if (s.isEmpty() || s.length > 80) return false
    if (listOf("怎么", "为什么", "如何", "能不能", "教程", "吗",
            "区别", "原理", "会议", "通话").any { it in s })
        return false
    if (cachedRegexBuiltinPlugins6
            .containsMatchIn(s)) return true
    if (cachedRegexBuiltinPlugins7.matches(s))
        return true
    return false
}

/**
 * 短信号码/正文分离：「发短信给138 0013 8000 晚上见」
 * 「发短信给138-0013-8000：晚上7点见」「给号码发短信10086 余额」。
 * 号码可带空格/横线分隔，正文是号码后面的话，不把正文数字
 * 并进号码、也不把整句当正文。返回 (号码, 正文)，认不出 null。
 */
internal fun parseSmsCompose(t: String): Pair<String, String>? {
    val s = t.trim()
    val start = s.indexOfFirst { it.isDigit() || it == '+' }
    if (start < 0) return null
    var i = start
    val num = StringBuilder()
    if (s[i] == '+') { num.append('+'); i++ }
    var digits = 0
    var firstGroup = true
    while (i < s.length) {
        val groupStart = i
        while (i < s.length && s[i].isDigit()) i++
        val group = s.substring(groupStart, i)
        if (group.isEmpty()) break
        // 第一组已经够长（完整号码）就停，后面空格后的是正文；
        // 分组号码（138 0013 8000）逐组并到 11 位左右停
        if (!firstGroup && digits >= 11) { i = groupStart; break }
        if (!firstGroup && digits + group.length > 15) {
            i = groupStart; break
        }
        num.append(group); digits += group.length
        firstGroup = false
        if (group.length >= 5) break
        // 分隔符后还是数字才继续并组，否则号码到此为止
        if (i < s.length && (s[i] == ' ' || s[i] == '-') &&
            i + 1 < s.length && s[i + 1].isDigit()) {
            i++
        } else break
    }
    if (digits !in 3..15) return null
    var body = s.substring(i).trim()
        .trim('：', ':', '，', ',', ' ', '。')
    // 正文前的「说/内容是」口头词剥掉
    for (w in listOf("内容是", "内容", "说")) {
        if (body.startsWith(w)) {
            body = body.removePrefix(w).trim()
                .trim('：', ':', '，', ',', ' ')
            break
        }
    }
    return num.toString() to body
}

/**
 * 清单条目唯一挑选：编号直达；名字精确优先；多个精确/多个
 * 包含都返回 -2 表示分不清（调用方列出来，未改动），
 * 不删/不完成第一条。-1 = 没找到。
 */
internal fun pickUniqueIndex(labels: List<String>, arg: String): Int {
    val a = arg.trim()
    if (a.isEmpty()) return -1
    val n = a.toIntOrNull()
    if (n != null) return if (n in 1..labels.size) n - 1 else -1
    val exact = labels.indices.filter { labels[it] == a }
    if (exact.size == 1) return exact[0]
    if (exact.size > 1) return -2
    val partial = labels.indices.filter { a in labels[it] }
    return when (partial.size) {
        0 -> -1
        1 -> partial[0]
        else -> -2
    }
}

internal class SimpleTool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    override val risk: Risk = Risk.CONFIRM,
    private val describeFn: ((String) -> String)? = null,
    private val action: (Context, String) -> ToolResult
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"结合上下文补全的完整指令，如「记账 午饭35」「导航到火车站」；不要只填英文动作词"}},"required":["text"]}"""
    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return false
        // 否定句不直达：句首否定全拦；非内容型工具句中否定也拦
        // （「打开手电筒，不要关」这类落回模型）。内容型工具
        // （记一下不要迟到/翻译不要…）正文里的否定不算。
        var head = s
        var headChanged = true
        while (headChanged) {
            headChanged = false
            for (pre in listOf("请帮我", "麻烦你", "帮我",
                    "请你", "麻烦", "请", "给我", "替我",
                    "现在", "马上", "立刻")) {
                if (head.startsWith(pre)) {
                    head = head.removePrefix(pre).trim()
                        .trimStart('，', ',', '、', ' ')
                    headChanged = true
                }
            }
        }
        if (listOf("不要", "别", "不用", "无需", "禁止", "不许",
                "不想").any { head.startsWith(it) }) return false
        if (nameEn !in CONTENT_BODY_TOOLS &&
            com.xlm.aperiolite.core.DirectRouter.isNegated(s))
            return false
        // 疑问不硬拦（2026-12-24 定死）：「拍照吗」是问
        // 还是下令交模型/直达窄形状判断，这里不一票否决
        // 画面提示词直达生成视频：全文就是提示词，不要求
        // 原话含「生成视频」触发词（见 DirectRouter 注释）
        if (nameEn == "generate_video" &&
            com.xlm.aperiolite.core.DirectRouter
                .isVideoScenePrompt(s)) return true
        // 句首已明说生成图片/视频且正文够长：正文里的
        // 「怎么/如何」是画面内容，不是问原理，不拦
        if (nameEn in listOf("generate_image", "generate_video") &&
            keys.any { head.startsWith(it) } &&
            head.length >= 8) return true
        // 附近找地点走地图直达，不让网页搜索抢走（搜索拿不到本机位置）
        if (nameEn == "web_search" && isNearbyPlaceRequest(s)) return false
        val naturalDirect = when (nameEn) {
            "navigate" -> isNearbyPlaceRequest(s)
            "check_app" -> appPossessionName(s).isNotEmpty()
            // 自然说法漏直达补齐（都带形状约束防日常误触发）
            "datetime" -> cachedRegexBuiltinPlugins8.matches(head) ||
                head in listOf("今天星期几", "今天周几", "星期几了")
            "system_status" -> cachedRegexBuiltinPlugins9
                .matches(head)
            // 实时信息走现有联网搜索：天气/股价/汇率/
            // 比分/路况等查询形状直达真查（天气已删，
            // 不新建功能）；概念问句在 RealtimeFacts
            // 里已排除，不把「股票是什么」拿去搜索
            "web_search" -> cachedRegexBuiltinPlugins10
                .matches(head) || head in listOf(
                    "今天有什么新闻", "有什么新闻", "看看新闻") ||
                com.xlm.aperiolite.core.RealtimeFacts
                    .directSearchQuery(head) != null
            "flashlight" -> cachedRegexBuiltinPlugins11.matches(head)
            "volume" -> cachedRegexBuiltinPlugins12
                .matches(head) || head in listOf(
                    "音量调大", "音量调小", "声音大一点", "声音小一点")
            "wifi_switch" -> cachedRegexBuiltinPlugins13.matches(head) ||
                cachedRegexBuiltinPlugins14
                    .matches(head)
            "dnd_bluetooth" -> cachedRegexBuiltinPlugins15.matches(head) ||
                cachedRegexBuiltinPlugins16
                    .matches(head)
            "screen_brightness" -> cachedRegexBuiltinPlugins17.matches(head)
            "screenshot_save" -> cachedRegexBuiltinPlugins18
                .matches(head)
            "translate_text" -> isNaturalTranslate(head)
            "generate_image" -> isNaturalDraw(head)
            "generate_video" -> isNaturalVideo(head)
            // 日常误触发防护：打卡/下一首/拍照只认明确指令形状，
            // 「打卡上班了」「下一首歌叫什么」「拍照技巧」不触发
            "habit_check" -> head.startsWith("看打卡") ||
                (cachedRegexBuiltinPlugins19.containsMatchIn(head) &&
                    !head.endsWith("了") && !head.endsWith("吗") &&
                    listOf("打卡 上班", "打卡 下班", "打卡 考勤",
                        "打卡：上班", "打卡：下班")
                        .none { head.startsWith(it) })
            "media_control" -> cachedRegexBuiltinPlugins20.matches(head) ||
                cachedRegexBuiltinPlugins21.matches(head)
            "open_camera" -> cachedRegexBuiltinPlugins22.matches(head)
            // 「找出手机里的 apk 文件包」这类没说「找文件」也直达，不绕模型；
            // 带删除词的不抢，删文件有自己的直达（AP1 有 delete_file，AP2 以前缺）
            "find_file" -> storageIntent(s) == StorageIntent.NONE &&
                !isDeleteFileRequest(s) &&
                listOf("apk", "安装包").any { it in s.lowercase() } &&
                listOf("找", "列", "有哪些", "文件包", "看看").any { it in s }
            "delete_files" -> storageIntent(s) == StorageIntent.NONE &&
                isDeleteFileRequest(s)
            // 清理/扫描只认明确意图，其余交模型理解后调工具
            "storage_advice" -> storageIntent(s) != StorageIntent.NONE
            "move_file" -> ("移动到" in s || "移到" in s) &&
                ("/" in s || cachedRegexBuiltinPlugins23.containsMatchIn(s) ||
                    "文件" in s)
            "copy_file" -> ("复制到" in s || "拷贝到" in s) &&
                "剪贴板" !in s &&
                ("/" in s || cachedRegexBuiltinPlugins23.containsMatchIn(s) ||
                    "文件" in s)
            // 发 GitHub 链接来查（或光发链接）直达真查，不绕模型；
            // 说打开/读链接/下载/克隆的不抢，那些各有自己的路
            "github_query" -> githubLinkIn(s) &&
                listOf("读链接", "打开", "浏览器", "下载", "克隆", "clone")
                    .none { it in s.lowercase() } &&
                (s.length <= 160 || listOf("查", "看", "介绍", "是什么",
                    "怎么样", "这个仓库", "这个项目").any { it in s })
            else -> false
        }
        if (!naturalDirect && keys.none { it in s }) return false
        // 这几个工具只认上面的明确形状，子串命中不算
        // （防「我今天打卡上班了」「下一首歌叫什么」误触发）
        if (!naturalDirect && nameEn in SHAPE_ONLY_TOOLS)
            return false
        // 问原理/问方式不是办事指令，不直达误触发（同核心工具防误触发）；
        // 带 GitHub 链接问「这是什么」是真要查这个仓库，放行
        if (nameEn != "web_search" &&
            !(nameEn == "github_query" && githubLinkIn(s)) &&
            com.xlm.aperiolite.core.DirectRouter
                .isConceptQuestion(s)) return false
        return true
    }
    // describe 进确认卡/日志，原文先脱敏（可能带密钥令牌）
    override fun describe(text: String) =
        describeFn?.invoke(text) ?: ("执行「$name」：" +
            LogRedact.redact(text).take(200) +
            if (text.length > 200) "…（共 " + text.length + " 字）" else "")
    override fun run(ctx: Context, text: String) = action(ctx, text)
}

internal fun openUrl(ctx: Context, url: String, ok: String,
                    fail: String = "打不开，没办成"): ToolResult = try {
    val uri = Uri.parse(url)
    when (uri.scheme?.lowercase()) {
        // 网页链接必须交给 AP 自己的后台 WebView，绝不 ACTION_VIEW
        // 否则 Android 会把链接分发给手机默认浏览器。
        "http", "https" -> {
            val out = com.xlm.aperiolite.core.BrowserAutomation.execute(
                ctx, "open", url = url, timeoutMs = 30_000L)
            if (out.ok) ToolResult(true, ok)
            else ToolResult(false, out.text.ifBlank { fail })
        }
        // 仅电话/短信/邮件/地图保留系统应用跳转
        "tel", "smsto", "sms", "mailto", "geo" -> {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ToolResult(true, ok)
        }
        else -> ToolResult(false, fail)
    }
} catch (_: Exception) { ToolResult(false, fail) }

/** 附近找地点：如「查看下附近的酒店哪个性价比高」→ 地图搜「酒店」。 */
private val nearbyPlaceNouns = listOf(
    "酒店", "宾馆", "民宿", "旅馆", "餐厅", "饭店", "美食", "小吃",
    "咖啡馆", "咖啡店", "奶茶店", "药店", "医院", "诊所", "超市",
    "便利店", "商场", "停车场", "加油站", "充电站", "景点", "公园",
    "银行", "ATM", "火车站", "地铁站", "公交站", "学校", "健身房",
    "理发店", "电影院", "菜市场", "快递站"
)

internal fun nearbyPlaceQuery(text: String): String {
    val s = text.trim()
    if (s.length > 80) return ""
    if (!listOf("附近", "周边", "周围").any { it in s }) return ""
    return nearbyPlaceNouns.filter { it in s }
        .maxByOrNull { it.length }.orEmpty()
}

private fun isNearbyPlaceRequest(text: String): Boolean {
    val s = text.trim()
    if (nearbyPlaceQuery(s).isEmpty()) return false
    if (listOf("不要", "别找", "不用", "取消").any { it in s }) return false
    // 光说「附近的酒店」也算要找；带查看/找/推荐/哪家等意图更明确
    return s.length <= 16 || listOf(
        "查看", "看看", "看下", "找", "推荐", "搜", "查", "有什么",
        "哪家", "哪个", "哪里有", "带我去", "导航"
    ).any { it in s }
}

/** 「我不是有高德吗」这类问装没装：抽出应用名走查应用直达。 */
internal fun appPossessionName(text: String): String {
    val s = text.trim().trimEnd('？', '?', '。', '！', '!')
    val m = cachedRegexBuiltinPlugins24
        .matchEntire(s) ?: return ""
    val name = m.groupValues[1].trim()
    // 「我有问题吗」这类不是查应用
    if (listOf("问题", "时间", "空", "钱", "事", "话", "意见", "想法")
            .any { name == it }) return ""
    if (name.any { it in "，。；：、？?！! " }) return ""
    return name
}

/** 导航目的地：附近地点只留地点词，普通导航剥掉动词和地图应用名。 */
internal fun navigationDest(text: String): String {
    nearbyPlaceQuery(text).takeIf { it.isNotEmpty() }?.let { return it }
    var s = text.trim()
    listOf("用高德地图", "用高德", "高德地图", "用百度地图", "百度地图",
        "用腾讯地图", "腾讯地图", "打开地图", "导航到", "导航去",
        "带我去", "找一下", "找找", "查看下", "查看", "看看")
        .forEach { s = s.replace(it, "") }
    return s.trim().trim('：', ':', '，', ',', ' ')
        .trimEnd('。', '！', '？', '.', '!', '?')
}

/** 生成图片/视频的描述词：剥掉触发说法，剩下真描述。
 *  「帮我画只猫」「生成一张猫的图片」「拍个视频海边日落」都要剥得对，
 *  量词留给描述（画一只猫→一只猫），版式词（竖版壁纸）保留给参数解析。 */
internal fun mediaGenPrompt(text: String, video: Boolean): String {
    var s = text.trim()
    for (p in listOf("请帮我", "给我", "帮我", "麻烦你", "麻烦", "请")) {
        if (s.startsWith(p)) { s = s.removePrefix(p).trim(); break }
    }
    // 自然说法头剥掉：「把这段做成视频：…」「照这个画面
    // 来一段：…」剩下的才是真提示词
    s = s.replace(cachedRegexBuiltinPlugins25, "")
    s = s.replace(cachedRegexBuiltinPlugins26, "")
    val noun = if (video) "(?:短视频|视频|影片|片子)"
        else "(?:图片|图画|插画|照片|画|图)"
    val verb = if (video) "(?:生成|做|拍|来|整|出|生)"
        else "(?:生成|做|画|来|整|出|生)"
    // 动词 + 可选量词 + 可选名词：生成一张图片/画一张/做个视频/
    // 来个蜡笔小新（名词不在紧后面时只剥动词+量词，主体留下）
    val head = Regex("^" + verb +
        "(?:一[张幅个条段]|个|张|幅|条|段)?" + noun + "?")
    val m = head.find(s)
    if (m != null && m.value.isNotEmpty()) {
        val rest = s.removePrefix(m.value).trim()
        // 只剥触发词时剩下的就是描述；剥完为空说明用户没说画什么
        s = rest
    }
    // 「画面：…」/「生成视频\n画面：…」剥掉画面标签，
    // 剩下的才是真提示词（台词部分保留，生成时带上）
    s = s.trim().removePrefix("画面：").removePrefix("画面:")
        .trim()
    s = s.trim('：', ':', '，', ',', ' ')
        .trimEnd('。', '！', '？', '.', '!', '?', '啊', '吧', '呀')
    // 「猫的图片/海边日落的视频」尾巴名词不是描述的一部分
    for (tail in if (video) listOf("的短视频", "的视频", "的影片",
            "短视频", "视频", "影片", "片子")
        else listOf("的图片", "的图", "的壁纸", "的插画",
            "的海报", "的头像", "图片", "插画", "壁纸",
            "海报", "头像")) {
        if (s.endsWith(tail) && s.length > tail.length) {
            s = s.removeSuffix(tail).trim(); break
        }
    }
    // 「来个国风美女图」尾巴 bare 图剥掉；地图/截图/拼图不剥
    if (!video && s.endsWith("图") && s.length > 3 &&
        s[s.length - 2] !in listOf('地', '截', '拼', '动'))
        s = s.dropLast(1).trim()
    return s.take(1000)
}


/* ===== 文件管理（对照 AP1 文件系统工具补齐）=====
 * AP1 有 list_files/read_file/write_file/delete_file/make_directory/
 * move_file/copy_file/file_info/find_files 一整套；AP2 以前只有找文件，
 * 用户列完 apk 说「全部给我删除」，模型没删文件工具可用，只能把中文
 * 句子丢给终端，终端报「不认识命令」。这里把这一套补上，范围硬限定
 * 手机存储（外部存储）内，系统目录/应用私有目录不碰，删没删逐个核实。 */

internal val deleteVerbs = listOf(
    "删除", "删掉", "删了", "清理", "清除", "移除", "干掉")

/** 是不是删文件指令：删除词 + 文件对象。
 *  光说「全部给我删除」本身不算直达（没范围）；带上文时由
 *  contextualDeleteText 从上一条助手回复里取范围再直达，
 *  不再交给模型——模型曾仿冒直达标注假报已删（文件根本没删）。 */
private fun isDeleteFileRequest(text: String): Boolean {
    val s = text.trim()
    if (storageIntent(s) != StorageIntent.NONE) return false
    if (deleteVerbs.none { it in s }) return false
    if (listOf("待办", "笔记", "记录", "对话", "聊天", "提醒", "闹钟",
            "联系人", "短信", "插件", "模型", "记忆", "收藏", "模板")
            .any { it in s }) return false
    val lower = s.lowercase()
    return listOf("apk", "安装包", "文件", "压缩包", "zip", "pdf",
        "照片", "图片", "视频", "音频", "文档", "下载目录", "文件夹",
        "目录", "副本", "带序号", "重复").any { it in lower } ||
        cachedRegexBuiltinPlugins23.containsMatchIn(s) || "/" in s
}

/**
 * 短句确认删除带上文范围：「现在删」「全部删除」这类没范围的话，
 * 上一条助手回复里刚提过删什么（带序号副本/全部 apk/某文件），
 * 就合成一条范围明确的删文件指令走真直达；取不出明确范围返回
 * null，不猜着删。上一条已是直达真结果（已删完）不重复删。
 * 返回的是喂给 delete_files 的规范说法，不是结合上下文补全的完整指令。
 */
fun contextualDeleteText(userText: String, lastAssistant: String?): String? {
    val clean = userText.trim()
        .replace(cachedRegexBuiltinPlugins27, "")
    if (clean !in setOf(
            "现在删", "现在就删", "删吧", "删除吧", "删掉吧", "好删吧",
            "全部删除", "全部给我删除", "全部删掉", "全删", "都删",
            "删这些", "就删这些", "确认删除", "删", "删除", "删掉",
            "继续扫"))
        return null
    val prev = lastAssistant?.trim().orEmpty()
    if (prev.isEmpty()) return null
    // 上一条已经是真直达结果：删过了，不拿短句再删一遍别的
    if (prev.startsWith("【直达执行")) return null
    // 自己刚发的失败提示里举例的说法不是范围，不拿它合成
    if (prev.startsWith("没删：还差要删什么") ||
        prev.startsWith("失败：还差要删什么")) return null
    // 「继续扫」只在上一批删除没扫完时才是继续删；
    // 普通扫描语境不拿它当删除指令
    if (clean == "继续扫" && !("没扫完" in prev &&
            listOf("删", "清理", "清除").any { it in prev }))
        return null
    val lower = prev.lowercase()
    val mentionsDelete = listOf("删除", "删掉", "清理", "清除",
        "清空", "清掉", "删了", "已删除", "已删", "继续删",
        "继续扫", "没扫完").any { it in prev }
    // 纯文件清单也是范围（2026-12-24 真机：上一条只列旧包
    // 文件名+「还有84项没列」、没带删除词，用户说「清除」
    // 就指这份清单，不能因为没删除词判取不出范围）
    val listedNames = cachedRegexBuiltinPlugins31
        .findAll(prev).map { it.value.lowercase() }.toList()
    val isListing = listedNames.size >= 3 ||
        (listedNames.isNotEmpty() &&
            listOf("项没列", "项未列", "还有", "共", "清单")
                .any { it in prev })
    if (!mentionsDelete && !isListing) return null
    val inDownload = "下载" in prev || "download" in lower
    // 清单默认是下载目录的安装包（没写目录也按下载目录收窄，
    // 不扩大到整个手机存储）
    val scope = if (inDownload || isListing) "下载目录里" else ""
    // 旧包清单只删旧的、留最新：上文定了「只留最新/旧包」
    // 时，哪怕用户说「删除全部」也只删清单那批旧包，
    // 不能合成「全部apk」把最新版一起删掉
    val oldOnly = listOf("只留最新", "保留最新", "留最新版",
        "旧apk", "旧安装包", "旧包", "旧版安装包", "过期安装包",
        "清理旧", "删旧").any { it in lower || it in prev }
    if (oldOnly && ("apk" in lower || "安装包" in prev ||
            listedNames.any { it.endsWith(".zip") }))
        return "删除" + scope.ifEmpty { "下载目录里" } +
            "旧安装包只留最新版"
    // 范围按上文里最后提到的那个选，不是谁出现过谁优先：
    // 上文先列 apk 清单、提一句「删副本那步没动它们」，最后才
    // 问「要一起删就说删除下载目录里全部这11个apk」，用户回
    // 「删除」指的是最后这个全部 apk，不是回头再删副本。
    val copyPos = maxOf(
        listOf("副本", "带序号", "(*)").maxOf { prev.lastIndexOf(it) },
        cachedRegexBuiltinPlugins28.findAll(prev)
            .maxOfOrNull { it.range.first } ?: -1)
    val allApkPos = cachedRegexBuiltinPlugins29
        .findAll(prev).maxOfOrNull { it.range.first } ?: -1
    if (allApkPos > copyPos && allApkPos >= 0)
        return "删除" + scope + "全部apk"
    // 带序号副本：如 AP2.apk (12) 这类重名下载副本，扩展名不在末尾，
    // 按 apk 类型删会删错（删到正常 .apk、漏掉副本），必须单独认。
    // 前缀只认和副本绑在一起的名字（X.apk (12) / X.apk 带序号 /
    // X.apk 开头…），清单里排第一的普通 apk 不能拿来当副本前缀；
    // 绑了多个不同前缀就不带前缀，按范围删全部带序号副本。
    if (copyPos >= 0) {
        val prefixes = cachedRegexBuiltinPlugins30
            .findAll(prev).map { it.groupValues[1] }
            .distinctBy { it.lowercase() }.toList()
        val prefix = prefixes.singleOrNull()
        return "删除" + scope +
            (if (prefix != null) prefix + " " else "") +
            "带序号的副本"
    }
    if ("apk" in lower || "安装包" in prev) {
        // 清单里 apk 和 zip 混着列（如旧版 complete.zip）：
        // 「清除/删除全部」指整份清单，两类一起删不漏 zip
        val zipListed = listedNames.any { it.endsWith(".zip") }
        return "删除" + scope +
            if (zipListed && isListing) "全部apk和zip" else "全部apk"
    }
    if (listedNames.any { it.endsWith(".zip") } ||
        "压缩包" in prev)
        return "删除" + scope + "全部zip"
    val fileName = cachedRegexBuiltinPlugins31
        .find(prev)?.value
    if (fileName != null) return "删除文件 " + fileName
    return null
}
