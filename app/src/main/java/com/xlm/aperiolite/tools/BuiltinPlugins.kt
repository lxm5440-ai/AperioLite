package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.ErrorText

import com.xlm.aperiolite.core.SharedHttp

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.MediaStore
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** AP1 能力逐项补回 Aperio：以插件包形式接入，开关在设置→插件，用户自己管。 */

/** 正文可带否定词的内容型工具（记一下不要迟到这类不算否定指令）。 */
private val CONTENT_BODY_TOOLS = setOf(
    "quick_note", "translate_text", "clipboard_write", "share_text",
    "make_doc", "text_encrypt", "text_decrypt", "read_aloud",
    "local_summary", "ledger", "todo_list", "bookmarks",
    "quick_reply", "sms_compose", "web_search", "generate_image",
    "generate_video", "write_file", "word_count", "text_clean",
    "encode_decode", "habit_check")
/** 疑问句不触发的动作类工具。 */
private val QUESTION_BLOCKED_TOOLS = setOf(
    "flashlight", "volume", "media_control", "open_camera",
    "open_gallery", "open_calendar", "open_downloads",
    "open_settings", "screenshot_save", "dial", "sms_compose",
    "navigate", "share_text", "delete_files", "move_file",
    "copy_file", "write_file", "make_directory", "habit_check",
    "generate_image", "generate_video", "terminal", "root_cmd",
    "shizuku_cmd", "dnd_bluetooth", "screen_brightness",
    "pomodoro_timer", "clipboard_write", "make_doc",
    "add_calendar", "make_qr", "random_password",
    "image_compress", "image_convert", "file_zip", "file_unzip",
    "translate_text")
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
    if (Regex("^把.+翻译成(中文|英文|日文|韩文)$").matches(s))
        return true
    if (!s.startsWith("翻译")) return false
    val rest = s.removePrefix("翻译")
        .removePrefix("成中文").removePrefix("成英文")
        .removePrefix("一下").removePrefix("这段")
        .trim().trim('：', ':', ' ')
    return rest.isNotEmpty() &&
        listOf("怎么", "为什么", "如何", "能不能", "教程")
            .none { it in s }
}

/** 「画猫」「画个猫」「画一只猫」；画画/画家/画展/画面等不算。 */
internal fun isNaturalDraw(head: String): Boolean {
    val s = head.trim()
    if (!s.startsWith("画")) return false
    if (listOf("画画", "画家", "画展", "画面", "画笔", "画框",
            "画布", "画质", "画风", "画像", "画册", "画廊", "画重点",
            "画圈", "画线", "画叉", "画勾", "画饼", "画蛇",
            "画图软件", "画蛇添足").any { s.startsWith(it) })
        return false
    val rest = s.removePrefix("画").trim()
    return rest.isNotEmpty() && rest.length <= 60 &&
        listOf("怎么", "为什么", "如何", "能不能", "教程", "吗")
            .none { it in s }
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

private class SimpleTool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    override val risk: Risk = Risk.CONFIRM,
    private val describeFn: ((String) -> String)? = null,
    private val action: (Context, String) -> ToolResult
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"用户原话，如「记账 午饭35」「导航到火车站」；不要只填英文动作词"}},"required":["text"]}"""
    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return false
        // 否定句不直达：句首否定全拦；非内容型工具句中否定也拦
        // （「打开手电筒，不要关」这类落回模型）。内容型工具
        // （记一下不要迟到/翻译不要…）正文里的否定不算。
        val head = s.removePrefix("请帮我").removePrefix("帮我")
            .removePrefix("麻烦你").removePrefix("请").trim()
        if (listOf("不要", "别", "不用", "无需", "禁止", "不许",
                "不想").any { head.startsWith(it) }) return false
        if (nameEn !in CONTENT_BODY_TOOLS &&
            com.xlm.aperiolite.core.DirectRouter.isNegated(s))
            return false
        // 疑问句不触发动作类：「拍照吗」「下一首吗」「开灯吗」
        // 是在问，不是在下令；只读 SAFE 查询照常
        if (nameEn in QUESTION_BLOCKED_TOOLS &&
            com.xlm.aperiolite.core.DirectRouter.isQuestionForm(s))
            return false
        // 附近找地点走地图直达，不让网页搜索抢走（搜索拿不到本机位置）
        if (nameEn == "web_search" && isNearbyPlaceRequest(s)) return false
        val naturalDirect = when (nameEn) {
            "navigate" -> isNearbyPlaceRequest(s)
            "check_app" -> appPossessionName(s).isNotEmpty()
            // 自然说法漏直达补齐（都带形状约束防日常误触发）
            "datetime" -> Regex(
                "^(现在|今天)?(几点了?|几点啦|什么时间|现在时间)" +
                    "[？?。！!]?$").matches(head) ||
                head in listOf("今天星期几", "今天周几", "星期几了")
            "system_status" -> Regex(
                "^(手机)?(还剩多少电|还有多少电|电量还剩多少|" +
                    "电量多少|剩余电量|电池电量|存储还剩多少|" +
                    "内存还剩多少)[？?。！!]?$").matches(head)
            "web_search" -> Regex(
                "^(查一下|查查|看看|看一下|搜一下|搜索)?" +
                    "(新闻|热点新闻|今日新闻|今天的新闻)[？?。！!]?$")
                .matches(head) || head in listOf(
                    "今天有什么新闻", "有什么新闻", "看看新闻")
            "flashlight" -> Regex(
                "^(开灯|关灯|打开灯|关掉灯|把灯打开|把灯关掉|" +
                    "打开手电筒|关闭手电筒|开手电筒|关手电筒)" +
                    "(吧|一下)?[。！!]?$").matches(head)
            "volume" -> Regex(
                "^(音量|声音)(调大|调小|大一点|小一点|大点|小点|" +
                    "调到\\d{1,3}|最大|最小)(吧|一下)?[。！!]?$")
                .matches(head) || head in listOf(
                    "音量调大", "音量调小", "声音大一点", "声音小一点")
            "screenshot_save" -> Regex(
                "^(截个屏|截一下屏|截屏|截图|截个图|截屏保存|" +
                    "截图保存|保存截屏)(吧|一下)?[。！!]?$")
                .matches(head)
            "translate_text" -> isNaturalTranslate(head)
            "generate_image" -> isNaturalDraw(head)
            // 日常误触发防护：打卡/下一首/拍照只认明确指令形状，
            // 「打卡上班了」「下一首歌叫什么」「拍照技巧」不触发
            "habit_check" -> head.startsWith("看打卡") ||
                (Regex("^打卡([\\s：:]\\S+|(?!上班|下班|考勤|成功|记录)\\S{1,12}$)").containsMatchIn(head) &&
                    !head.endsWith("了") && !head.endsWith("吗") &&
                    listOf("打卡 上班", "打卡 下班", "打卡 考勤",
                        "打卡：上班", "打卡：下班")
                        .none { head.startsWith(it) })
            "media_control" -> Regex(
                "^(播放|切到|换到|换)?(下一首|上一首)(歌|曲)?" +
                    "(吧|一下)?[。！!]?$").matches(head) ||
                Regex("^(暂停音乐|继续播放|播放音乐|暂停播放)" +
                    "(吧|一下)?[。！!]?$").matches(head)
            "open_camera" -> Regex(
                "^(打开相机|拍照|我想拍照|帮我拍照|打开照相机)" +
                    "(吧|一下)?[。！!]?$").matches(head)
            // 「找出手机里的 apk 文件包」这类没说「找文件」也直达，不绕模型；
            // 带删除词的不抢，删文件有自己的直达（AP1 有 delete_file，AP2 以前缺）
            "find_file" -> !isDeleteFileRequest(s) &&
                listOf("apk", "安装包").any { it in s.lowercase() } &&
                listOf("找", "列", "有哪些", "文件包", "看看").any { it in s }
            "delete_files" -> isDeleteFileRequest(s)
            "move_file" -> ("移动到" in s || "移到" in s) &&
                ("/" in s || Regex("\\.[a-zA-Z0-9]{2,5}\\b").containsMatchIn(s) ||
                    "文件" in s)
            "copy_file" -> ("复制到" in s || "拷贝到" in s) &&
                "剪贴板" !in s &&
                ("/" in s || Regex("\\.[a-zA-Z0-9]{2,5}\\b").containsMatchIn(s) ||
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
            !(nameEn == "github_query" && githubLinkIn(s)) && listOf(
                "怎么", "为什么", "如何", "能不能", "可不可以",
                "是什么", "教程", "区别", "原理"
            ).any { it in s }) return false
        return true
    }
    override fun describe(text: String) =
        describeFn?.invoke(text) ?: ("执行「$name」：" + text.take(200) +
            if (text.length > 200) "…（共 " + text.length + " 字）" else "")
    override fun run(ctx: Context, text: String) = action(ctx, text)
}

private fun openUrl(ctx: Context, url: String, ok: String,
                    fail: String = "打不开，未执行"): ToolResult = try {
    // 协议白名单：intent:/file:/content:/javascript: 等不许
    // 借 ACTION_VIEW 唤起任意组件或读本机文件
    val uri = Uri.parse(url)
    val scheme = uri.scheme?.lowercase()
    if (scheme !in setOf("http", "https", "tel", "smsto", "sms",
            "mailto", "geo"))
        ToolResult(false, fail)
    else {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ToolResult(true, ok)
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

private fun nearbyPlaceQuery(text: String): String {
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
private fun appPossessionName(text: String): String {
    val s = text.trim().trimEnd('？', '?', '。', '！', '!')
    val m = Regex("^(?:对了[，,]?\\s*)?我(?:不是)?有(.{2,16})吗$")
        .matchEntire(s) ?: return ""
    val name = m.groupValues[1].trim()
    // 「我有问题吗」这类不是查应用
    if (listOf("问题", "时间", "空", "钱", "事", "话", "意见", "想法")
            .any { name == it }) return ""
    if (name.any { it in "，。；：、？?！! " }) return ""
    return name
}

/** 导航目的地：附近地点只留地点词，普通导航剥掉动词和地图应用名。 */
private fun navigationDest(text: String): String {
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
private fun mediaGenPrompt(text: String, video: Boolean): String {
    var s = text.trim()
    for (p in listOf("请帮我", "帮我", "麻烦你", "麻烦", "请")) {
        if (s.startsWith(p)) { s = s.removePrefix(p).trim(); break }
    }
    val noun = if (video) "(?:短视频|视频|影片|片子)"
        else "(?:图片|图画|画|图)"
    val verb = if (video) "(?:生成|做|拍|来|生)"
        else "(?:生成|做|画|来|生)"
    // 动词 + 可选量词 + 可选名词：生成一张图片/画一张/做个视频/拍一段
    val head = Regex("^" + verb +
        "(?:一[张幅个条段]|个|张|幅|条|段)?" + noun + "?")
    val m = head.find(s)
    if (m != null && m.value.isNotEmpty()) {
        val rest = s.removePrefix(m.value).trim()
        // 只剥触发词时剩下的就是描述；剥完为空说明用户没说画什么
        s = rest
    }
    return s.trim('：', ':', '，', ',', ' ')
        .trimEnd('。', '！', '？', '.', '!', '?').take(1000)
}


/* ===== 文件管理（对照 AP1 文件系统工具补齐）=====
 * AP1 有 list_files/read_file/write_file/delete_file/make_directory/
 * move_file/copy_file/file_info/find_files 一整套；AP2 以前只有找文件，
 * 用户列完 apk 说「全部给我删除」，模型没删文件工具可用，只能把中文
 * 句子丢给终端，终端报「不认识命令」。这里把这一套补上，范围硬限定
 * 手机存储（外部存储）内，系统目录/应用私有目录不碰，删没删逐个核实。 */

private val deleteVerbs = listOf(
    "删除", "删掉", "删了", "清理", "清除", "移除", "干掉")

/** 是不是删文件指令：删除词 + 文件对象。
 *  光说「全部给我删除」本身不算直达（没范围）；带上文时由
 *  contextualDeleteText 从上一条助手回复里取范围再直达，
 *  不再交给模型——模型曾仿冒直达标注假报已删（文件根本没删）。 */
private fun isDeleteFileRequest(text: String): Boolean {
    val s = text.trim()
    if (deleteVerbs.none { it in s }) return false
    if (listOf("待办", "笔记", "记录", "对话", "聊天", "提醒", "闹钟",
            "联系人", "短信", "插件", "模型", "记忆", "收藏", "模板")
            .any { it in s }) return false
    val lower = s.lowercase()
    return listOf("apk", "安装包", "文件", "压缩包", "zip", "pdf",
        "照片", "图片", "视频", "音频", "文档", "下载目录", "文件夹",
        "目录", "副本", "带序号", "重复").any { it in lower } ||
        Regex("\\.[a-zA-Z0-9]{2,5}\\b").containsMatchIn(s) || "/" in s
}

/**
 * 短句确认删除带上文范围：「现在删」「全部删除」这类没范围的话，
 * 上一条助手回复里刚提过删什么（带序号副本/全部 apk/某文件），
 * 就合成一条范围明确的删文件指令走真直达；取不出明确范围返回
 * null，不猜着删。上一条已是直达真结果（已删完）不重复删。
 * 返回的是喂给 delete_files 的规范说法，不是用户原话。
 */
fun contextualDeleteText(userText: String, lastAssistant: String?): String? {
    val clean = userText.trim()
        .replace(Regex("[\\s，。！？、,.!?~～]"), "")
    if (clean !in setOf(
            "现在删", "现在就删", "删吧", "删除吧", "删掉吧", "好删吧",
            "全部删除", "全部给我删除", "全部删掉", "全删", "都删",
            "删这些", "就删这些", "确认删除", "删", "删除", "删掉"))
        return null
    val prev = lastAssistant?.trim().orEmpty()
    if (prev.isEmpty()) return null
    // 上一条已经是真直达结果：删过了，不拿短句再删一遍别的
    if (prev.startsWith("【直达执行")) return null
    val lower = prev.lowercase()
    val mentionsDelete = listOf("删除", "删掉", "清理", "清除")
        .any { it in prev }
    if (!mentionsDelete) return null
    val inDownload = "下载" in prev || "download" in lower
    val scope = if (inDownload) "下载目录里" else ""
    // 范围按上文里最后提到的那个选，不是谁出现过谁优先：
    // 上文先列 apk 清单、提一句「删副本那步没动它们」，最后才
    // 问「要一起删就说删除下载目录里全部这11个apk」，用户回
    // 「删除」指的是最后这个全部 apk，不是回头再删副本。
    val copyPos = maxOf(
        listOf("副本", "带序号", "(*)").maxOf { prev.lastIndexOf(it) },
        Regex("\\(\\d+\\)").findAll(prev)
            .maxOfOrNull { it.range.first } ?: -1)
    val allApkPos = Regex(
        "(全部|所有|全都|一起删)[^。！？\\n]{0,12}?(apk|安装包)" +
            "|这\\d+个\\s*apk", RegexOption.IGNORE_CASE)
        .findAll(prev).maxOfOrNull { it.range.first } ?: -1
    if (allApkPos > copyPos && allApkPos >= 0)
        return "删除" + scope + "全部apk"
    // 带序号副本：如 AP2.apk (12) 这类重名下载副本，扩展名不在末尾，
    // 按 apk 类型删会删错（删到正常 .apk、漏掉副本），必须单独认。
    // 前缀只认和副本绑在一起的名字（X.apk (12) / X.apk 带序号 /
    // X.apk 开头…），清单里排第一的普通 apk 不能拿来当副本前缀；
    // 绑了多个不同前缀就不带前缀，按范围删全部带序号副本。
    if (copyPos >= 0) {
        val prefixes = Regex(
            "([A-Za-z][A-Za-z0-9_\\-]*\\.apk)" +
                "(?:\\s*\\(\\d+\\)|\\s*\\(\\*\\)|\\s*带序号" +
                "|\\s*的?副本|\\s*开头)",
            RegexOption.IGNORE_CASE)
            .findAll(prev).map { it.groupValues[1] }
            .distinctBy { it.lowercase() }.toList()
        val prefix = prefixes.singleOrNull()
        return "删除" + scope +
            (if (prefix != null) prefix + " " else "") +
            "带序号的副本"
    }
    if ("apk" in lower || "安装包" in prev)
        return "删除" + scope + "全部apk"
    val fileName = Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{2,5}\\b")
        .find(prev)?.value
    if (fileName != null) return "删除文件 " + fileName
    return null
}

private fun storageRoot(): File? =
    Environment.getExternalStorageDirectory()

private fun downloadDir(): File? =
    Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS)

/** 文本里提到的类型 → 扩展名集合。 */
private fun extsForText(t: String): Set<String> {
    val lower = t.lowercase()
    val out = mutableSetOf<String>()
    if ("apk" in lower || "安装包" in t) out += "apk"
    if ("zip" in lower || "压缩包" in t) out += "zip"
    if ("pdf" in lower) out += "pdf"
    if ("照片" in t || "图片" in t) out += listOf("jpg", "jpeg", "png", "webp")
    if ("视频" in t) out += listOf("mp4", "mkv", "mov", "avi")
    if ("音频" in t || "音乐文件" in t) out += listOf("mp3", "flac", "wav", "m4a")
    if ("文档" in t) out += listOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt")
    // 「所有.apk文件」这类直接写扩展名的
    Regex("\\.([a-zA-Z0-9]{2,5})\\b").findAll(lower).forEach {
        out += it.groupValues[1]
    }
    return out
}

private data class ScanResult(
    val files: List<File>, val truncated: Boolean, val readable: Boolean)

/** 规范路径真在手机存储内（防符号链接指到存储外/Android 私有目录）。 */
private fun insideStorageCanon(f: File, rootCanon: File): Boolean {
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return false
    if (canon.path != rootCanon.path &&
        !canon.path.startsWith(rootCanon.path + "/")) return false
    val rel = canon.path.removePrefix(rootCanon.path)
    return !rel.startsWith("/Android/data") &&
        !rel.startsWith("/Android/obb")
}

/** 有限深度+限时遍历手机存储（找文件/删文件共用同一套边界）：
 *  跳过隐藏目录和 Android/data、Android/obb 应用私有目录。 */
private fun scanStorage(
    scope: File, exts: Set<String>, kw: String,
    maxHits: Int = 300, timeoutMs: Long = 8000
): ScanResult {
    if (!scope.canRead()) return ScanResult(emptyList(), false, false)
    val root = storageRoot() ?: return ScanResult(emptyList(), false, false)
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return ScanResult(emptyList(), false, false)
    if (!insideStorageCanon(scope, rootCanon))
        return ScanResult(emptyList(), false, false)
    val hits = mutableListOf<File>()
    val deadline = System.currentTimeMillis() + timeoutMs
    val stack = ArrayDeque<Pair<File, Int>>()
    stack.addLast(scope to 0)
    var scanned = 0
    var truncated = false
    var readable = true
    while (stack.isNotEmpty()) {
        if (System.currentTimeMillis() >= deadline || hits.size >= maxHits) {
            truncated = true; break
        }
        val (dir, depth) = stack.removeLast()
        val children = try { dir.listFiles() } catch (_: Exception) { null }
        if (children == null) {
            // 某个目录读不了就是没扫全，不能当空目录报「没有」
            truncated = true
            if (dir == scope) readable = false
            continue
        }
        for (f in children) {
            if (++scanned > 60000) {
                truncated = true; stack.clear(); break
            }
            if (f.isDirectory) {
                // 符号链接目录一律不进：指向存储内也会把目标
                // 文件当成本目录的扫出来删掉，防扫/删穿越；
                // 到深度上限没进去的目录算没扫完，要声明
                if (!f.name.startsWith(".") && !isSymlink(f) &&
                    insideStorageCanon(f, rootCanon)) {
                    if (depth < 6) stack.addLast(f to depth + 1)
                    else truncated = true
                }
            } else if (insideStorageCanon(f, rootCanon) && when {
                    exts.isNotEmpty() ->
                        f.name.substringAfterLast('.', "").lowercase() in exts
                    kw.isNotEmpty() -> kw.lowercase() in f.name.lowercase()
                    else -> true
                }) hits += f
        }
    }
    return ScanResult(hits, truncated, readable)
}

private fun fmtFileSize(bytes: Long): String {
    val mb = bytes / 1048576.0
    return if (mb >= 1) String.format(Locale.CHINA, "%.1fMB", mb)
    else (bytes / 1024).toString() + "KB"
}

private fun relPath(f: File): String {
    val root = storageRoot() ?: return f.absolutePath
    return f.absolutePath.removePrefix(root.absolutePath)
        .ifEmpty { "/" }
}

/** 把文本里的路径解析成手机存储内的文件；存储外/系统路径返回 null。
 *  认 /Download/a.apk、Download/a.apk、/storage/emulated/0/Download/a.apk、
 *  sdcard/Download/a.apk 几种写法。 */
private fun resolveStoragePath(raw: String): File? {
    val root = storageRoot() ?: return null
    var p = raw.trim().trim('「', '」', '"', '\'', '，', ',', '。', ' ')
    p = p.removePrefix("/storage/emulated/0").removePrefix("/sdcard")
    if (p.isEmpty() || p == "/") return null
    val f = if (p.startsWith("/")) File(root, p.removePrefix("/"))
        else File(root, p)
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return null
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return null
    if (canon.path == rootCanon.path) return null
    if (!canon.path.startsWith(rootCanon.path + "/")) return null
    // 应用私有目录不碰
    val rel = canon.path.removePrefix(rootCanon.path)
    if (rel.startsWith("/Android/data") || rel.startsWith("/Android/obb"))
        return null
    return canon
}

/**
 * 路径原文对应的文件（不 canonical 化最后一截）：
 * 删符号链接时要删链接本身，resolveStoragePath 返回的是
 * 目标文件，拿它删会删到目标。父目录仍验 canonical 在存储内。
 */
private fun rawStorageFile(raw: String): File? {
    val root = storageRoot() ?: return null
    var p = raw.trim().trim('「', '」', '"', '\'', '，', ',', '。', ' ')
    p = p.removePrefix("/storage/emulated/0").removePrefix("/sdcard")
    if (p.isEmpty() || p == "/") return null
    if (p.split('/').any { it == ".." }) return null
    val f = if (p.startsWith("/")) File(root, p.removePrefix("/"))
        else File(root, p)
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return null
    val parentCanon = f.parentFile?.let {
        runCatching { it.canonicalFile }.getOrNull() } ?: return null
    if (parentCanon.path != rootCanon.path &&
        !parentCanon.path.startsWith(rootCanon.path + "/")) return null
    val rel = parentCanon.path.removePrefix(rootCanon.path)
    if (rel.startsWith("/Android/data") ||
        rel.startsWith("/Android/obb")) return null
    return f
}

/** 从一句话里抽路径样子的片段。 */
private fun pathsInText(t: String): List<String> =
    Regex("(?:/storage/emulated/0|/sdcard)?/[\\w\\-./\\u4e00-\\u9fa5]+|" +
        "(?:Download|Documents|DCIM|Pictures|Movies|Music)/" +
        "[\\w\\-./\\u4e00-\\u9fa5]+")
        .findAll(t).map { it.value.trimEnd('.', '。') }
        .filter { it.length > 1 }.toList()

/** 按名字在存储里找文件（精确名优先，其次包含），找不到返回空。 */
private fun findByName(name: String, scope: File): ScanResult {
    val r = scanStorage(scope, emptySet(), name, maxHits = 200)
    val exact = r.files.filter { it.name.equals(name, ignoreCase = true) }
    // truncated/readable 一起带回：没扫完时「没找到」不能报成「没有」
    return ScanResult(if (exact.isNotEmpty()) exact else r.files,
        r.truncated, r.readable)
}

/** 是不是符号链接（链接本身和目标要分开对待，删链接不删目标）。 */
internal fun isSymlink(f: File): Boolean = try {
    java.nio.file.Files.isSymbolicLink(f.toPath())
} catch (_: Exception) {
    runCatching {
        f.canonicalPath != f.absoluteFile.normalize().path
    }.getOrDefault(false)
}

/**
 * 递归删目录：逐项查停止、逐项验 canonical 还在目标目录内；
 * 子项是符号链接只删链接本身，绝不钻进去删目标。
 * 返回 (全删完没, 删掉字节数)。
 */
private fun deleteTreeChecked(ctx: Context, dir: File):
    Pair<Boolean, Long> {
    val dirCanon = runCatching { dir.canonicalFile }.getOrNull()
        ?: return false to 0L
    var freed = 0L
    var allOk = true
    fun walk(f: File): Boolean {
        if (Stop.shouldAbort()) return false
        if (isSymlink(f)) {
            // 只删链接本身，不碰目标
            return runCatching { f.delete() }.getOrDefault(false) &&
                !f.exists()
        }
        val canon = runCatching { f.canonicalFile }.getOrNull()
            ?: return false
        if (canon.path != dirCanon.path &&
            !canon.path.startsWith(dirCanon.path + "/")) return false
        if (f.isDirectory) {
            val kids = f.listFiles() ?: return false
            var ok = true
            for (kid in kids) {
                if (Stop.shouldAbort()) { ok = false; break }
                if (!walk(kid)) ok = false
            }
            if (!ok) return false
            return runCatching { f.delete() }.getOrDefault(false) &&
                !f.exists()
        }
        val size = f.length()
        val ok = deleteOneFile(ctx, f)
        if (ok) freed += size
        return ok
    }
    allOk = walk(dir)
    return (allOk && !dir.exists()) to freed
}

/** 真删一个文件并核实；顺手清媒体库残留记录（清不掉不影响结果）。 */
private fun deleteOneFile(ctx: Context, f: File): Boolean {
    val path = f.absolutePath
    val ok = runCatching { f.delete() }.getOrDefault(false) && !f.exists()
    if (ok) runCatching {
        ctx.contentResolver.delete(
            MediaStore.Files.getContentUri("external"),
            MediaStore.MediaColumns.DATA + "=?", arrayOf(path))
    }
    return ok
}

private val protectedTopDirs = setOf(
    "Download", "DCIM", "Pictures", "Movies", "Music", "Documents",
    "Android", "Alarms", "Notifications", "Podcasts", "Ringtones")

/** 删文件主逻辑：路径 / 指定文件名 / 按类型批量 / 按名字关键词。 */
private fun runDeleteFiles(ctx: Context, t: String): ToolResult {
    val root = storageRoot()
    if (root == null || !root.canRead()) return ToolResult(false,
        "读不了手机存储：去设置→权限开「文件访问」再试，未删除")
    val scope = if ("下载" in t) (downloadDir() ?: root) else root
    val scopeLabel = if ("下载" in t) "下载目录" else "手机存储"

    // 0) 带序号的重复下载副本：「AP2.apk (12)」「报告 (1).pdf」。
    // 这类名字扩展名不在末尾（或序号在扩展名前），按类型删会删到
    // 正常文件、漏掉副本，所以单独认、单独删，逐个核实真删掉。
    if (listOf("副本", "带序号", "重复").any { it in t }) {
        val dupName = Regex("^.+ \\(\\d+\\)(\\.[A-Za-z0-9]{1,10})?$")
        // 说了 AP2.apk 这类前缀就只删这个前缀的副本，不扩大范围
        val prefix = Regex("([A-Za-z][A-Za-z0-9_\\-]*\\.apk)")
            .find(t)?.groupValues?.get(1)
        var scanTruncated = false
        val candidates = if ("下载" in t) {
            // 下载目录只删这一层，不钻子文件夹；读不了不当空目录
            val listed = scope.listFiles() ?: return ToolResult(false,
                "读不了下载目录：去设置→权限开「文件访问」再试，未删除，" +
                    "不能确定有没有副本")
            listed.filter { it.isFile }
        } else {
            val r = scanStorage(scope, emptySet(), "",
                maxHits = 2000, timeoutMs = 15000)
            if (!r.readable) return ToolResult(false,
                "读不了" + scopeLabel + "：去设置→权限开「文件访问」再试，未删除")
            scanTruncated = r.truncated
            r.files
        }
        val hits = candidates.filter { f ->
            dupName.matches(f.name) &&
                (prefix == null ||
                    f.name.startsWith(prefix, ignoreCase = true))
        }
        if (hits.isEmpty()) return if (scanTruncated) ToolResult(false,
            scopeLabel + "文件太多没扫完，不能确定有没有" +
                (if (prefix != null) "「" + prefix + "」开头的" else "") +
                "带序号副本，未删除。再说一次继续扫")
        else ToolResult(true,
            scopeLabel + "里没有" +
                (if (prefix != null) "「" + prefix + "」开头的" else "") +
                "带序号副本（隐藏目录和应用私有目录没扫），未删除任何文件")
        var done = 0; var freed = 0L; val failed = mutableListOf<String>()
        var stopped = false
        for (f in hits) {
            if (Stop.shouldAbort()) { stopped = true; break }
            val size = f.length()
            if (deleteOneFile(ctx, f)) { done++; freed += size }
            else failed += f.name
        }
        return ToolResult(failed.isEmpty() && !scanTruncated && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" + hits.size +
                    " 个带序号副本，腾出 " + fmtFileSize(freed) +
                    "，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" + hits.size +
                    " 个带序号副本，腾出 " + fmtFileSize(freed)
                scanTruncated -> "删了已扫到的 " + done +
                    " 个带序号副本，腾出 " + fmtFileSize(freed) +
                    "，但没扫完，可能还有漏的，再说一次继续删"
                else -> "已删除" + scopeLabel + "里 " + done +
                    " 个带序号副本，腾出 " + fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") +
                    (if (scanTruncated) "；另外没扫完，可能还有漏的" else "")
                else "")
    }

    // 1) 说了具体路径：逐个删。目录非空只认明确递归语义
    // （整个文件夹/连同里面/递归删除…），光说「删除文件夹 X」
    // 只是称呼类型，不算连里面一起删。符号链接只删链接本身。
    val paths = pathsInText(t)
    if (paths.isNotEmpty()) {
        var done = 0; var freed = 0L
        val failed = mutableListOf<String>()
        val recursive = listOf(
            "整个文件夹", "整个目录", "连同里面", "连里面一起",
            "包括里面", "递归删除", "全部内容", "连同内容")
            .any { it in t }
        for (p in paths) {
            if (Stop.shouldAbort()) {
                failed += p + "（已停止，未删）"; continue
            }
            val raw = rawStorageFile(p)
            if (raw == null) {
                failed += p + "（不在手机存储内，不碰）"; continue
            }
            if (isSymlink(raw)) {
                // 删链接本身，目标不动
                if (runCatching { raw.delete() }.getOrDefault(false) &&
                    !raw.exists()) done++
                else failed += p + "（链接删除失败，可能没权限）"
                continue
            }
            val f = resolveStoragePath(p)
            if (f == null) { failed += p + "（不在手机存储内，不碰）"; continue }
            if (!f.exists()) { failed += p + "（不存在）"; continue }
            if (f.isDirectory) {
                val rel = relPath(f).trim('/')
                if (rel in protectedTopDirs) {
                    failed += p + "（系统常用目录，不删）"; continue
                }
                val listedKids = f.listFiles()
                if (listedKids == null) {
                    failed += p + "（读不了里面有什么，没敢删）"; continue
                }
                val kids = listedKids.size
                if (kids > 0 && !recursive) {
                    failed += p + "（里面还有 " + kids +
                        " 项，说「删除整个文件夹 " + p + "」才连里面一起删）"
                    continue
                }
                val (ok, size) = deleteTreeChecked(ctx, f)
                if (ok) { done++; freed += size }
                else failed += p + if (Stop.shouldAbort())
                    "（已停止，没删干净）" else "（没删干净，可能没权限）"
            } else {
                val size = f.length()
                if (deleteOneFile(ctx, f)) { done++; freed += size }
                else failed += p + "（删除失败，可能没权限）"
            }
        }
        return ToolResult(failed.isEmpty(),
            (if (failed.isNotEmpty()) "只删了 " + done + "/" +
                paths.size + " 项，腾出 " + fmtFileSize(freed)
            else "已删除 " + done + " 项，腾出 " + fmtFileSize(freed)) +
                if (failed.isNotEmpty()) "；没删的：" +
                    failed.joinToString("；") else "")
    }

    // 2) 指定完整文件名：只删名字完全一致的，不拿包含匹配
    // 凑数（删「报告.pdf」不许删到「我的报告.pdf」）；
    // 多个同名没说全部就不猜，列路径让用户说清哪个。
    val quotedName = Regex("「([^」]{1,120})」").find(t)
        ?.groupValues?.get(1)?.trim()
        ?.takeIf { "." in it && "/" !in it }
    val fileName = quotedName ?: Regex(
        "[\\w\\-\\u4e00-\\u9fa5]+(?:\\.[a-zA-Z0-9]{1,10})+\\b")
        .findAll(t).map { it.value }
        .firstOrNull { !it.startsWith("全部") && !it.startsWith("所有") }
    val exts = extsForText(t)
    val explicitAll = listOf("全部", "所有", "都删", "全删")
        .any { it in t }
    if (fileName != null) {
        val found = findByName(fileName, scope)
        val exact = found.files.filter {
            it.name.equals(fileName, ignoreCase = true) }
        if (exact.isEmpty()) return ToolResult(false,
            if (!found.readable || found.truncated)
                "没扫完" + scopeLabel + "（读不了或文件太多），" +
                    "不能确定有没有「" + fileName + "」，未删除"
            else if (found.files.isNotEmpty())
                scopeLabel + "里没有名字完全叫「" + fileName +
                    "」的文件，只有名字带它的：" +
                    found.files.take(5).joinToString("、") { it.name } +
                    "，没敢删；说完整名字或路径再删，未删除"
            else scopeLabel + "里没找到「" + fileName +
                "」（隐藏目录和应用私有目录没扫），未删除")
        if (exact.size > 1 && !explicitAll) return ToolResult(false,
            "有 " + exact.size + " 个同名文件「" + fileName + "」：" +
                exact.take(5).joinToString("、") { relPath(it) } +
                (if (exact.size > 5) " 等" else "") +
                "，分不清删哪个，未删除；说路径删一个，" +
                "或说「删除全部" + fileName + "」全删")
        val hits = exact
        var done = 0; var freed = 0L; val failed = mutableListOf<String>()
        var stopped = false
        for (f in hits) {
            if (Stop.shouldAbort()) { stopped = true; break }
            val size = f.length()
            if (deleteOneFile(ctx, f)) { done++; freed += size }
            else failed += relPath(f)
        }
        return ToolResult(
            failed.isEmpty() && !found.truncated && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" + hits.size +
                    " 个「" + fileName + "」，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" + hits.size +
                    " 个「" + fileName + "」，腾出 " + fmtFileSize(freed)
                found.truncated -> "删了已扫到的 " + done + " 个「" +
                    fileName + "」，腾出 " + fmtFileSize(freed) +
                    "，但没扫完，可能还有同名的漏了"
                else -> "已删除 " + done + " 个「" + fileName +
                    "」，腾出 " + fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.joinToString("、") +
                    (if (found.truncated) "；另外没扫完，可能还有漏的" else "")
                else "")
    }

    // 3) 按类型批量：「删除下载目录里全部apk安装包」走这里
    if (exts.isNotEmpty()) {
        val r = scanStorage(scope, exts, "", maxHits = 2000,
            timeoutMs = 15000)
        if (!r.readable) return ToolResult(false,
            "读不了" + scopeLabel + "：去设置→权限开「文件访问」再试，未删除")
        if (r.files.isEmpty()) return if (r.truncated) ToolResult(false,
            scopeLabel + "文件太多没扫完，不能确定有没有 " +
                exts.joinToString("/") + " 文件，未删除。再说一次继续扫")
        else ToolResult(true,
            scopeLabel + "里没有 " + exts.joinToString("/") +
                " 文件（隐藏目录和应用私有目录没扫），没什么可删的")
        var done = 0; var freed = 0L; val failed = mutableListOf<String>()
        var stopped = false
        for (f in r.files) {
            if (Stop.shouldAbort()) { stopped = true; break }
            val size = f.length()
            if (deleteOneFile(ctx, f)) { done++; freed += size }
            else failed += f.name
        }
        return ToolResult(failed.isEmpty() && !r.truncated && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" +
                    r.files.size + " 个 " + exts.joinToString("/") +
                    " 文件，腾出 " + fmtFileSize(freed) + "，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" +
                    r.files.size + " 个 " + exts.joinToString("/") +
                    " 文件，腾出 " + fmtFileSize(freed)
                r.truncated -> "删了已扫到的 " + done + " 个 " +
                    exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(freed) +
                    "，但文件太多没扫完，可能还有漏的，再说一次继续删"
                else -> "已删除" + scopeLabel + "里 " + done + " 个 " +
                    exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") +
                    (if (r.truncated) "；另外没扫完，可能还有漏的" else "")
                else "")
    }

    // 4) 按名字关键词：「删除文件 报告」
    var kw = t
    for (w in deleteVerbs + listOf("文件", "全部", "所有", "给我", "把",
        "掉", "了", "的", "下载目录", "手机里", "里面"))
        kw = kw.replace(w, "")
    kw = kw.trim().trim('：', ':', '，', ',', ' ', '「', '」')
    if (kw.length >= 2) {
        val found = findByName(kw, scope)
        val hits = found.files
        if (hits.isEmpty()) return ToolResult(false,
            if (!found.readable || found.truncated)
                "没扫完" + scopeLabel + "（读不了或文件太多），" +
                    "不能确定有没有带「" + kw + "」的文件，未删除"
            else scopeLabel + "里没找到带「" + kw +
                "」的文件（隐藏目录和应用私有目录没扫），未删除")
        // 多命中不猜：没说全部就列出来，未删除
        if (hits.size > 1 && listOf("全部", "所有").none { it in t })
            return ToolResult(false,
                "带「" + kw + "」的文件" +
                    (if (found.truncated) "至少" else "有") + " " +
                    hits.size + " 个：" +
                    hits.take(5).joinToString("、") { relPath(it) } +
                    (if (hits.size > 5) " 等" else "") +
                    "，分不清删哪个，未删除；说完整名字/路径删一个，" +
                    "或说「全部删除带" + kw + "的文件」全删")
        var done = 0; var freed = 0L; val failed = mutableListOf<String>()
        var stopped = false
        for (f in hits) {
            if (Stop.shouldAbort()) { stopped = true; break }
            val size = f.length()
            if (deleteOneFile(ctx, f)) { done++; freed += size }
            else failed += f.name
        }
        return ToolResult(
            failed.isEmpty() && !found.truncated && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" + hits.size +
                    " 个带「" + kw + "」的文件，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" + hits.size +
                    " 个带「" + kw + "」的文件，腾出 " + fmtFileSize(freed)
                found.truncated -> "删了已扫到的 " + done + " 个带「" +
                    kw + "」的文件，腾出 " + fmtFileSize(freed) +
                    "，但没扫完，可能还有漏的"
                else -> "已删除 " + done + " 个带「" + kw +
                    "」的文件，腾出 " + fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.take(5).joinToString("、") +
                    (if (found.truncated) "；另外没扫完，可能还有漏的" else "")
                else "")
    }

    return ToolResult(false,
        "没说清删什么，未删除。说清范围，如「删除下载目录里全部apk」" +
            "「删除文件 报告.pdf」")
}

/** 目标目录词 → 目录；没提返回 null。 */
private fun dirWordInText(t: String): File? {
    val root = storageRoot() ?: return null
    val dir = when {
        "下载" in t -> downloadDir()
        "文档" in t -> File(root, "Documents")
        "相册" in t || "图片目录" in t -> File(root, "Pictures")
        "视频目录" in t -> File(root, "Movies")
        "音乐目录" in t -> File(root, "Music")
        else -> null
    } ?: return null
    // 常用目录被换成指向存储外的符号链接时不跟
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return null
    return if (insideStorageCanon(dir, rootCanon)) dir else null
}

/** 从一句话定位一个已有文件：先路径，后文件名搜索。 */
private fun locateFileScan(t: String): ScanResult {
    for (p in pathsInText(t)) {
        val f = resolveStoragePath(p)
        if (f != null && f.exists())
            return ScanResult(listOf(f), false, true)
    }
    val name = Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{2,5}\\b")
        .find(t)?.value ?: return ScanResult(emptyList(), false, true)
    val root = storageRoot()
        ?: return ScanResult(emptyList(), false, false)
    val found = findByName(name, root)
    // 多同名全带回，调用方明说分不清，不猜第一个
    return ScanResult(found.files, found.truncated, found.readable)
}

/** 多同名定位：列路径明说分不清，调用方不猜第一个。 */
private fun ambiguousLocateText(scan: ScanResult): String? =
    if (scan.files.size <= 1) null
    else "有 " + scan.files.size + " 个同名/相近文件：" +
        scan.files.take(5).joinToString("、") { relPath(it) } +
        (if (scan.files.size > 5) " 等" else "") +
        "，分不清是哪个，未执行；说完整路径再试"

/** 没定位到时的话：没扫完就不能说「没找到」，只能说不能确定。 */
private fun locateMissText(scan: ScanResult, what: String): String =
    if (!scan.readable || scan.truncated)
        "没扫完手机存储（读不了或文件太多），不能确定" + what +
            "在不在，未执行；说清完整路径再试"
    else "没找到" + what + "，说清名字或路径"

private fun uniqueDest(dir: File, name: String): File {
    var dest = File(dir, name)
    if (!dest.exists()) return dest
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var i = 1
    while (dest.exists()) {
        dest = File(dir, base + "(" + i + ")" +
            if (ext.isNotEmpty()) "." + ext else "")
        i++
    }
    return dest
}


/* ===== 真成功核实小工具：复制/落盘/剪贴板都回读核对，
 * 核对不过就报失败并清理残缺，不拿「已发送/已写入」冒充完成 ===== */

private fun sha256Hex(f: File): String? = runCatching {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    md.digest().joinToString("") { String.format(Locale.CHINA, "%02x", it) }
}.getOrNull()

/**
 * 复制并核长度+哈希。目标本来就存在时直接失败、绝不删它
 * （以前 copyTo 抛异常后 catch 删目标，既有文件会被误删）；
 * 只有这次新建的残缺目标才清理，源文件不动。
 */
private fun copyVerified(src: File, dest: File): Boolean {
    if (!src.isFile) return false
    if (dest.exists()) return false
    if (runCatching { src.canonicalPath == dest.canonicalPath }
            .getOrDefault(false)) return false
    // 先复制到同目录临时文件核对，再改名到目标：
    // 失败只删临时文件，既有目标和源文件都不动
    val parent = dest.parentFile ?: return false
    val temp = File(parent, "." + dest.name + ".copy-" +
        System.nanoTime())
    return try {
        val srcLen = src.length()
        src.copyTo(temp, overwrite = false)
        val srcHash = sha256Hex(src)
        val ok = temp.isFile && temp.length() == srcLen &&
            srcHash != null && srcHash == sha256Hex(temp)
        if (!ok) {
            runCatching { temp.delete() }
            false
        } else if (dest.exists()) {
            runCatching { temp.delete() }
            false
        } else {
            val moved = runCatching { temp.renameTo(dest) }
                .getOrDefault(false)
            if (!moved) runCatching { temp.delete() }
            moved && dest.isFile && dest.length() == srcLen
        }
    } catch (_: Exception) {
        runCatching { temp.delete() }
        false
    }
}

/** 临时文件换到目标：目标已有先挪作备份，换失败把备份挪回，
 *  不先截断旧文件再写新内容（写一半失败旧文件还在）。 */
private fun replaceWithTemp(temp: File, dest: File): Boolean {
    val parent = dest.parentFile ?: return false
    if (!dest.exists()) return runCatching { temp.renameTo(dest) }
        .getOrDefault(false) && dest.exists()
    val backup = File(parent, "." + dest.name + ".bak-" +
        System.nanoTime())
    if (!runCatching { dest.renameTo(backup) }.getOrDefault(false))
        return false
    val moved = runCatching { temp.renameTo(dest) }.getOrDefault(false) &&
        dest.exists()
    if (moved) {
        runCatching { backup.delete() }
        return true
    }
    runCatching { backup.renameTo(dest) }
    return false
}

/** 原子写字节：先写同目录临时文件并核长度，再换名顶替旧文件。 */
private fun atomicWriteBytes(f: File, bytes: ByteArray): Boolean {
    val parent = f.parentFile ?: return false
    if (!parent.exists() && !parent.mkdirs()) return false
    if (!parent.isDirectory) return false
    val temp = File(parent, "." + f.name + ".tmp-" + System.nanoTime())
    return try {
        java.io.FileOutputStream(temp).use { it.write(bytes); it.flush() }
        if (temp.length() != bytes.size.toLong()) {
            runCatching { temp.delete() }; return false
        }
        val ok = replaceWithTemp(temp, f)
        if (!ok) runCatching { temp.delete() }
        ok && f.isFile && f.length() == bytes.size.toLong()
    } catch (_: Exception) {
        runCatching { temp.delete() }
        false
    }
}

private fun atomicWriteText(f: File, text: String): Boolean {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (!atomicWriteBytes(f, bytes)) return false
    return runCatching { f.readBytes().contentEquals(bytes) }
        .getOrDefault(false)
}

/** 追加并回读尾部核对；写一半失败把文件截回原长度，不留半行。 */
private fun appendTextVerified(f: File, text: String): Boolean {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val before = if (f.exists()) f.length() else 0L
    return try {
        java.io.FileOutputStream(f, true).use { it.write(bytes); it.flush() }
        if (f.length() != before + bytes.size) throw IllegalStateException()
        if (bytes.isNotEmpty()) {
            val tail = ByteArray(bytes.size)
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(before); raf.readFully(tail)
            }
            if (!tail.contentEquals(bytes)) throw IllegalStateException()
        }
        true
    } catch (_: Exception) {
        runCatching {
            java.io.RandomAccessFile(f, "rw").use { it.setLength(before) }
        }
        false
    }
}

/** 文件不存在返回空；存在但读不了返回 null（别当空清单再覆盖写没）。 */
private fun readLinesOrNull(f: File): List<String>? =
    if (!f.exists()) emptyList()
    else runCatching { f.readLines() }.getOrNull()

/** 写剪贴板后回读比对；回读不到/不一致就不报成功。 */
private fun clipboardWriteVerified(ctx: Context, text: String): Boolean =
    try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData
            .newPlainText("Aperio", text))
        val back = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(ctx)?.toString()
        back == text
    } catch (_: Exception) { false }

private data class SavedMedia(val name: String, val size: Long)

/** 存到公共目录并核实：MediaStore 走 IS_PENDING，写完查 update
 *  结果再回读实际文件名/大小；核对不过删掉这条记录并抛错，
 *  调用方报失败，不拿预定文件名冒充真存上了。 */
private fun saveBytesPublic(
    ctx: Context, collection: Uri, publicDir: String, subDir: String,
    name: String, mime: String, bytes: ByteArray
): SavedMedia {
    if (bytes.isEmpty()) throw IllegalStateException("empty")
    if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                if (subDir.isEmpty()) publicDir else publicDir + "/" + subDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values)
            ?: throw IllegalStateException("insert")
        try {
            ctx.contentResolver.openOutputStream(uri, "w")?.use {
                it.write(bytes); it.flush()
            } ?: throw IllegalStateException("write")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (ctx.contentResolver.update(uri, values, null, null) != 1)
                throw IllegalStateException("pending")
            var actualName = ""; var actualSize = -1L
            ctx.contentResolver.query(uri, arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    actualName = c.getString(0).orEmpty()
                    if (!c.isNull(1)) actualSize = c.getLong(1)
                }
            }
            if (actualName.isEmpty() || actualSize != bytes.size.toLong())
                throw IllegalStateException("verify")
            return SavedMedia(actualName, actualSize)
        } catch (e: Exception) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            throw e
        }
    }
    val base = Environment.getExternalStoragePublicDirectory(publicDir)
    val dir = if (subDir.isEmpty()) base else File(base, subDir)
    if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("mkdir")
    val dest = uniqueDest(dir, name)
    if (!atomicWriteBytes(dest, bytes)) throw IllegalStateException("write")
    return SavedMedia(dest.name, dest.length())
}

// 全插件共用一个 OkHttp：连接池复用，搜索/读链接/GitHub 不再每次新建连接
private val sharedHttp: OkHttpClient by lazy {
    SharedHttp.base.newBuilder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).build()
}
private var searchCache: Pair<String, Pair<Long, String>>? = null
// 朗读工具的 TTS 引擎引用：不留住会被回收，念一半就没声；念完自关
private var readAloudTts: android.speech.tts.TextToSpeech? = null
private var appLabelCache: Pair<Long, List<String>>? = null

/**
 * GitHub 查询目标归一。以前只认 owner / owner/repo，用户发完整链接
 * （github.com/owner/repo、带 tree/blob/issues 路径和锚点、
 * api.github.com、raw 直链）时整串被拼进 API 路径，必然 404，
 * 还假报「没查到」。这里先把各种形态认成 API 路径或 raw 地址。
 * apiPath/rawUrl 都空 = 认出了但查不了，note 明说原因。
 */
private data class GithubTarget(
    val apiPath: String, val rawUrl: String = "",
    val label: String, val note: String = ""
)

private val githubLinkRegex = Regex(
    "(?i)(?:https?://)?(?:www\\.)?(?:api\\.github\\.com|" +
        "raw\\.githubusercontent\\.com|gist\\.github\\.com|github\\.com)" +
        "/[^\\s，。；、）)】》\"'<>]+")

private fun githubLinkIn(text: String): Boolean =
    githubLinkRegex.containsMatchIn(text)

private fun githubSeg(s: String): String = URLEncoder.encode(s, "UTF-8")
    .replace("+", "%20")

private fun githubRepoTarget(owner: String, repo: String,
                             note: String = ""): GithubTarget {
    val r = repo.removeSuffix(".git")
    return GithubTarget("repos/" + githubSeg(owner) + "/" + githubSeg(r),
        label = owner + "/" + r, note = note)
}

private fun githubTargetFromUrl(url: String): GithubTarget? {
    val noScheme = url.replace(Regex("(?i)^https?://"), "")
        .replace(Regex("(?i)^www\\."), "")
    val host = noScheme.substringBefore('/').lowercase()
    val path = noScheme.substringAfter('/', "")
        .substringBefore('#').substringBefore('?')
    val seg = path.split('/').filter { it.isNotEmpty() }.map {
        runCatching { Uri.decode(it) }.getOrDefault(it)
    }
    if (seg.isEmpty()) return GithubTarget("", label = host,
        note = "这只是 GitHub 首页链接，没有具体用户或仓库，未查询。" +
            "发仓库链接、owner/repo 或用户名就能查")
    return when (host) {
        // api.github.com 的路径原样查（repos/users/issues 等都行）
        "api.github.com" -> GithubTarget(
            seg.joinToString("/") { githubSeg(it) },
            label = "api.github.com/" + seg.joinToString("/"))
        // raw 直链：owner/repo/分支/文件路径，读文件正文摘录
        "raw.githubusercontent.com" -> if (seg.size >= 4) GithubTarget("",
            rawUrl = "https://raw.githubusercontent.com/" +
                seg.joinToString("/") { githubSeg(it) },
            label = seg[0] + "/" + seg[1] + " 文件 " +
                seg.drop(3).joinToString("/"))
        else if (seg.size >= 2) githubRepoTarget(seg[0], seg[1],
            "链接没指到具体文件，下面是仓库概况")
        else GithubTarget("users/" + githubSeg(seg[0]), label = seg[0])
        "gist.github.com" -> {
            val last = seg.last()
            if (seg.size >= 2 || Regex("[0-9a-fA-F]{16,}").matches(last))
                GithubTarget("gists/" + githubSeg(last),
                    label = "Gist " + last.take(12))
            else GithubTarget("users/" + githubSeg(seg[0]) + "/gists",
                label = seg[0] + " 的 Gist 列表")
        }
        else -> { // github.com
            // orgs/<名>、users/<名> 是组织/用户页，不是 owner/repo
            if ((seg[0] == "orgs" || seg[0] == "users") && seg.size >= 2) {
                val kind = if (seg[0] == "orgs") "orgs/" else "users/"
                return GithubTarget(kind + githubSeg(seg[1]),
                    label = seg[1])
            }
            // 站内功能页不是用户名/仓库，别拿去查假报没查到
            val reserved = setOf("settings", "login", "logout",
                "explore", "search", "notifications", "marketplace",
                "topics", "trending", "features", "pricing", "about",
                "join", "new", "codespaces", "sponsors", "collections",
                "events", "issues", "pulls", "dashboard")
            if (seg[0].lowercase() in reserved) return GithubTarget("",
                label = "github.com/" + seg.joinToString("/"),
                note = "这是 GitHub 站内页面（" + seg[0] +
                    "），不是用户或仓库，未查询。" +
                    "发仓库链接、owner/repo 或用户名就能查")
            if (seg.size == 1) {
                return GithubTarget("users/" + githubSeg(seg[0]),
                    label = seg[0])
            }
            val owner = seg[0]; val repo = seg[1].removeSuffix(".git")
            val rest = seg.drop(2)
            val base = "repos/" + githubSeg(owner) + "/" + githubSeg(repo)
            val label = owner + "/" + repo
            when (rest.firstOrNull()) {
                null -> githubRepoTarget(owner, repo)
                "issues" -> if (rest.size >= 2 &&
                    rest[1].all { it.isDigit() })
                    GithubTarget(base + "/issues/" + rest[1],
                        label = label + " 问题 #" + rest[1])
                else GithubTarget(base + "/issues?state=open&per_page=5",
                    label = label + " 未关闭问题")
                "pull" -> if (rest.size >= 2 &&
                    rest[1].all { it.isDigit() })
                    GithubTarget(base + "/pulls/" + rest[1],
                        label = label + " 合并请求 #" + rest[1])
                else githubRepoTarget(owner, repo,
                    "链接没指到具体合并请求，下面是仓库概况")
                "pulls" -> GithubTarget(
                    base + "/pulls?state=open&per_page=5",
                    label = label + " 未合并的合并请求")
                "releases" -> if (rest.size >= 3 && rest[1] == "tag")
                    GithubTarget(base + "/releases/tags/" +
                        rest.drop(2).joinToString("/") { githubSeg(it) },
                        label = label + " 发布 " +
                            rest.drop(2).joinToString("/"))
                else GithubTarget(base + "/releases?per_page=5",
                    label = label + " 最近发布")
                "commit", "commits" -> if (rest.size >= 2)
                    GithubTarget(base + "/commits/" + githubSeg(rest[1]),
                        label = label + " 提交 " + rest[1].take(12))
                else githubRepoTarget(owner, repo)
                // blob/raw 指向具体文件：转 raw 直链读正文
                "blob", "raw" -> if (rest.size >= 3) GithubTarget("",
                    rawUrl = "https://raw.githubusercontent.com/" +
                        githubSeg(owner) + "/" + githubSeg(repo) + "/" +
                        rest.drop(1).joinToString("/") { githubSeg(it) },
                    label = label + " 文件 " +
                        rest.drop(2).joinToString("/"))
                else githubRepoTarget(owner, repo,
                    "链接没指到具体文件，下面是仓库概况")
                "tree" -> githubRepoTarget(owner, repo,
                    if (rest.size >= 2) "链接指向分支/目录「" +
                        rest.drop(1).joinToString("/") +
                        "」，下面是仓库概况" else "")
                // actions/wiki/stargazers 等子页：查仓库概况并明说
                else -> githubRepoTarget(owner, repo,
                    "链接指向仓库子页「" + rest[0] +
                        "」，下面是仓库概况")
            }
        }
    }
}

private fun githubTarget(rawText: String): GithubTarget? {
    var t = rawText.trim()
    // 模型参数没走 text/query 字段时可能是 JSON 原文：抽里面字段
    if (t.startsWith("{")) {
        fun field(k: String) = Regex(
            "\"" + k + "\"\\s*:\\s*\"([^\"]*)\"")
            .find(t)?.groupValues?.get(1)?.trim().orEmpty()
        val owner = field("owner")
        val repo = field("repo").ifEmpty { field("repository") }
        val user = field("username").ifEmpty { field("user") }
        t = listOf(field("url"), field("query"), field("text"),
            field("input")).firstOrNull { it.isNotEmpty() }
            ?: when {
                owner.isNotEmpty() && repo.isNotEmpty() ->
                    owner + "/" + repo
                user.isNotEmpty() -> user
                owner.isNotEmpty() -> owner
                else -> t
            }
    }
    // 一句话里带链接就抽链接（带不带 https:// 都认），
    // 句尾标点不算链接的一部分
    val url = githubLinkRegex.find(t)?.value
        ?.trimEnd('.', ',', ';', '。', '，', '；', '、', ')', '）')
    if (url != null) return githubTargetFromUrl(url)
    // 不是链接：剥触发词后认 owner、owner/repo、@owner
    var q = t
    listOf("GitHub查询", "github查询", "GitHub查", "github查",
        "查询", "查一下", "查查", "看一下", "看看")
        .forEach { q = q.replace(it, " ", ignoreCase = true) }
    q = q.trim().trim('：', ':', '，', ',', ' ', '。')
    val whole = Regex(
        "^@?([A-Za-z0-9][A-Za-z0-9-]{0,38})" +
            "(?:/([A-Za-z0-9_.\\-]{1,100}))?/?$")
        .matchEntire(q)
    val m = whole ?: Regex(
        "@?([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9_.\\-]{1,100})")
        .find(q) ?: return null
    val owner = m.groupValues[1]
    val repo = m.groupValues.getOrElse(2) { "" }
    return if (repo.isNotEmpty()) githubRepoTarget(owner, repo)
    else GithubTarget("users/" + githubSeg(owner), label = owner)
}

/** GitHub 返回 JSON 摘成一句人话；认不出的形状给字段摘录，不编。 */
private fun githubSummarize(label: String, body: String): String {
    val trimmed = body.trim()
    if (trimmed.startsWith("[")) {
        val arr = runCatching { JSONArray(trimmed) }.getOrNull()
            ?: return label + "：返回看不懂，未汇总"
        if (arr.length() == 0) return label + "：暂无（列表是空的）"
        val lines = (0 until minOf(arr.length(), 5)).map { i ->
            val o = arr.optJSONObject(i)
            if (o == null) arr.optString(i).take(120)
            else listOf(o.optString("full_name"), o.optString("title"),
                o.optString("tag_name"), o.optString("name"),
                o.optString("login")).firstOrNull { it.isNotEmpty() }
                .orEmpty().ifEmpty { "（无标题）" } +
                o.optString("state").let {
                    if (it.isEmpty()) "" else "（" + it + "）" } +
                o.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        return label + "（本页 " + arr.length() + " 条）：\n" +
            lines.joinToString("\n").take(2000)
    }
    val j = runCatching { JSONObject(trimmed) }.getOrNull()
        ?: return label + "：\n" + trimmed.take(1500)
    val out = when {
        // 仓库
        j.has("stargazers_count") && j.optString("full_name")
            .isNotEmpty() -> j.optString("full_name") + "：" +
            j.optString("description").ifEmpty { "无简介" } +
            "，星 " + j.optInt("stargazers_count") +
            "，复刻 " + j.optInt("forks_count") +
            "，语言 " + j.optString("language").ifEmpty { "未标" } +
            "，未关闭问题 " + j.optInt("open_issues_count") +
            (if (j.optBoolean("archived")) "，已归档" else "") +
            (if (j.optBoolean("private")) "，私有仓库" else "") +
            j.optString("updated_at").let {
                if (it.isEmpty()) "" else "，最近更新 " +
                    it.substringBefore('T') } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 用户/组织
        j.optString("login").isNotEmpty() &&
            (j.has("public_repos") || j.has("followers")) ->
            j.optString("login") +
                j.optString("name").let {
                    if (it.isEmpty()) "" else "（" + it + "）" } + "：" +
                j.optString("bio").let {
                    if (it.isEmpty()) "" else it.take(200) + "，" } +
                "公开仓库 " + j.optInt("public_repos") +
                " 个，关注者 " + j.optInt("followers") + " 人" +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        // 发布
        j.optString("tag_name").isNotEmpty() -> label + "：" +
            j.optString("name").ifEmpty { j.optString("tag_name") } +
            j.optString("published_at").let {
                if (it.isEmpty()) "" else "，发布于 " +
                    it.substringBefore('T') } +
            j.optString("body").let {
                if (it.isBlank()) "" else "\n" + it.trim().take(600) } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 问题/合并请求
        j.optString("title").isNotEmpty() &&
            j.optString("state").isNotEmpty() -> label + "：" +
            j.optString("title") + "（" + j.optString("state") +
            (if (j.optString("merged_at").isNotEmpty()) "，已合并"
            else "") + "，评论 " + j.optInt("comments") + " 条）" +
            j.optString("body").let {
                if (it.isBlank()) "" else "\n" + it.trim().take(600) } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 提交
        j.optString("sha").isNotEmpty() &&
            j.optJSONObject("commit") != null -> {
            val c = j.optJSONObject("commit")
            label + "：" + c?.optString("message").orEmpty()
                .lineSequence().firstOrNull().orEmpty().take(200) +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        // Gist
        j.optJSONObject("files") != null -> {
            val files = j.optJSONObject("files")
            val names = mutableListOf<String>()
            val keys = files?.keys()
            if (keys != null) while (keys.hasNext()) names += keys.next()
            label + "：" + j.optString("description")
                .ifEmpty { "无简介" } + "，文件 " +
                names.take(10).joinToString("、") +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        else -> label + "：" + listOf("full_name", "name", "title",
            "login", "description", "message")
            .map { j.optString(it) }.filter { it.isNotEmpty() }
            .distinct().joinToString("，").take(800)
            .ifEmpty { trimmed.take(800) }
    }
    return out.take(4000)
}

private fun githubQuery(ctx: Context, text: String): ToolResult {
    val target = githubTarget(text) ?: return ToolResult(false,
        "没认出查谁：发 GitHub 链接、owner/repo 或用户名，" +
            "如「GitHub查 https://github.com/lxm5440-ai/AperioLite」")
    if (target.apiPath.isEmpty() && target.rawUrl.isEmpty())
        return ToolResult(false, target.note.ifEmpty {
            "这个链接查不了，未查询" })
    val token = Store(ctx).accountSecret("github")
    val url = target.rawUrl.ifEmpty {
        "https://api.github.com/" + target.apiPath }
    return try {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Aperio")
            .header("Accept", "application/vnd.github+json")
        // 令牌只发给 GitHub 自己的 https 接口/raw 域名
        // （host 精确匹配），不外泄到仿冒域名
        if (token.isNotEmpty() &&
            HostGuard.requireHttpsForKey(url, token) &&
            HostGuard.hostMatches(url, "api.github.com",
                "raw.githubusercontent.com"))
            req.header("Authorization", "Bearer " + token)
        val (code, body, rateLeft) = sharedHttp.newCall(req.build())
            .execute().use { r ->
                Triple(r.code,
                    SharedHttp.limitedTruncate(r, 512 * 1024),
                    r.header("X-RateLimit-Remaining").orEmpty())
            }
        if (code !in 200..299) {
            val apiMsg = runCatching {
                JSONObject(body).optString("message")
            }.getOrDefault("").take(160)
            val reason = when {
                code == 404 -> "GitHub 上没找到「" + target.label +
                    "」（404）：不存在，或是私有仓库且当前令牌没权限"
                code == 401 -> "GitHub 令牌无效或已过期（401），" +
                    "去账号里重新填令牌；没填令牌查公开仓库不用令牌"
                code == 403 && rateLeft == "0" ->
                    "GitHub 接口限流了（403，额度用完），过一会儿再查" +
                        if (token.isEmpty())
                            "；填上 GitHub 令牌额度更高" else ""
                code == 403 -> "GitHub 拒绝访问（403）" +
                    if (apiMsg.isEmpty()) "" else "：" + apiMsg
                code == 429 -> "GitHub 请求太频繁（429），稍后再查"
                code in 500..599 -> "GitHub 服务端出错（" + code +
                    "），稍后再查，不是查的对象不存在"
                else -> "GitHub 查询失败（" + code + "）" +
                    if (apiMsg.isEmpty()) "" else "：" + apiMsg
            }
            ToolResult(false, reason)
        } else if (target.rawUrl.isNotEmpty()) {
            // raw 文件：二进制不硬读成乱码
            val ctrl = body.count { it.code < 9 || it.code in 14..31 }
            if (body.isNotEmpty() && ctrl > body.length / 20)
                ToolResult(false, target.label +
                    " 不是文本文件，没读正文（文件存在，链接能打开）")
            else ToolResult(true, target.label + " 正文摘录：\n" +
                body.take(3500) +
                if (body.length > 3500) "\n…（只摘前 3500 字）" else "")
        } else {
            val summary = githubSummarize(target.label, body)
            ToolResult(true,
                if (target.note.isEmpty()) summary
                else target.note + "\n" + summary)
        }
    } catch (e: Exception) {
        // 网络失败明说类别，不假报「没查到」
        val reason = when (e) {
            is java.net.UnknownHostException ->
                "域名解析不了，多半没网或 DNS（域名解析）被拦"
            is java.net.SocketTimeoutException ->
                "连接超时，网络太慢或 GitHub 连不上"
            is java.net.ConnectException -> "连不上 GitHub"
            is javax.net.ssl.SSLException ->
                "加密连接失败，检查网络/代理设置"
            else -> ErrorText.of(e, "未知错误")
        }
        ToolResult(false, "GitHub 查询失败：" + reason +
            "。没查到结果，不代表「" + target.label + "」不存在")
    }
}

object BuiltinPlugins {
    private fun pack(
        id: String, name: String, tools: List<Tool>,
        essential: Boolean = false, description: String = ""
    ): Pair<PluginManifest, Plugin> = PluginManifest(id, name, "1.0.0", 1, 1,
            essential = essential, description = description) to object : Plugin {
            override val name = name; override fun tools() = tools
        }

    /** 用户代码插件：真 JS 代码，注册成工具走同一确认闸门。 */
    fun codePack(plugin: CodePlugin): Pair<PluginManifest, Plugin> =
        PluginManifest(plugin.id, plugin.name, plugin.version, 1, 1,
            permissions = listOf("代码执行"),
            essential = false,
            description = plugin.description.ifEmpty { "代码插件" },
            source = plugin.source) to object : Plugin {
            override val name = plugin.name
            override fun tools() = listOf(CodePluginTool(plugin))
        }

    fun codePlugins(store: Store): List<CodePlugin> =
        CodePluginStore.parse(store.codePluginsJson())

    fun saveCodePlugins(store: Store, list: List<CodePlugin>) {
        store.saveCodePluginsJson(CodePluginStore.toJson(list))
    }

    fun registerAll(ctx: Context, hostVersionCode: Int) {
        // 宿主版本号以已装包为准，调用方传的旧数字不算数；
        // 读不到/读出 0 时退回调用方数字，绝不拿 0 去卡全部插件
        // （曾出现整页包都没了、提示「需要更新的 Aperio」）
        val actualCode = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                .longVersionCode.toInt()
        }.getOrDefault(0)
        val hostCode = maxOf(actualCode, hostVersionCode).takeIf { it > 0 } ?: 1
        val failures = mutableListOf<String>()
        val store = Store(ctx)
        val packs = PcControlTools.packs() + listOf(
            pack("daily", "日常生活", listOf(
                SimpleTool("时间日期", "datetime",
                    "查当前时间和日期", listOf("现在几点", "今天几号", "星期几"),
                    Risk.SAFE) { _, _ ->
                    ToolResult(true,
                        SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", Locale.CHINA)
                            .format(Date()))
                })),
            pack("web", "网页搜索", listOf(SimpleTool("网页搜索", "web_search",
                "联网搜索并返回结果摘要",
                listOf("搜索", "搜一下", "网上查", "联网查", "帮我搜"),
                Risk.SAFE) { _, t ->
                var q = t.trim()
                listOf("帮我搜索", "帮我搜一下", "帮我搜", "联网搜索",
                    "网上搜索", "联网查一下", "网上查一下", "联网查",
                    "网上查", "搜一下", "搜索", "查一下", "查查",
                    "看看", "看一下", "今天有什么", "有什么")
                    .forEach { q = q.replace(it, "") }
                q = q.trim().trim('：', ':', ' ')
                val cached = searchCache?.takeIf { it.first == q &&
                    System.currentTimeMillis() - it.second.first < 60_000 }
                    ?.second?.second
                if (q.isEmpty()) ToolResult(false, "说清搜什么，如「搜索新闻」")
                else if (cached != null) ToolResult(true, cached)
                else try {
                    val client = sharedHttp
                    val req = Request.Builder()
                        .url("https://www.bing.com/search?format=rss&q=" +
                            URLEncoder.encode(q, "UTF-8"))
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    var httpCode = 0
                    val body = client.newCall(req).execute().use {
                        httpCode = it.code
                        if (!it.isSuccessful) "" else SharedHttp.limitedTruncate(it, 512 * 1024) }
                    if (httpCode !in 200..299) ToolResult(false,
                        "搜索服务返回错误（HTTP " + httpCode +
                            "），这次没搜成，不代表没有结果，稍后再试")
                    else {
                    fun clean(x: String) = x.replace(Regex("<[^>]+>"), "")
                        .replace("&amp;", "&").replace("&lt;", "<")
                        .replace("&gt;", ">").replace("&quot;", "\"")
                        .replace("&#39;", "'").trim()
                    val items = Regex(
                        "<item>.*?<title>(.*?)</title>.*?<link>(.*?)</link>" +
                            "(?:.*?<description>(.*?)</description>)?",
                        setOf(RegexOption.DOT_MATCHES_ALL))
                        .findAll(body).take(6).map { m ->
                            val desc = clean(m.groupValues[3])
                            clean(m.groupValues[1]) + "\n" +
                                desc.take(160) +
                                (if (desc.length > 160) "…" else "") + "\n" +
                                clean(m.groupValues[2])
                        }.toList()
                    if (items.isEmpty())
                        ToolResult(false, "没搜到「$q」，换个说法再试")
                    else {
                        val out = "搜索「$q」：\n" +
                            items.take(5).joinToString("\n\n") +
                            if (items.size > 5) "\n\n（只列前5条，还有更多）"
                            else ""
                        searchCache = q to (System.currentTimeMillis() to out)
                        ToolResult(true, out)
                    }
                    }
                } catch (_: Exception) {
                    ToolResult(false, "搜索失败，检查网络")
                } })),
            pack("system", "系统工具", listOf(SimpleTool("系统状态", "system_status",
                "电量、充电、存储、内存和网络", listOf("电量", "存储空间", "系统状态"),
                Risk.SAFE) { ctx, _ ->
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val charging = bm.isCharging
                val stat = StatFs(Environment.getDataDirectory().path)
                val freeGb = stat.availableBytes / 1024 / 1024 / 1024
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val freeMem = mi.availMem / 1024 / 1024
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager
                val caps = runCatching {
                    cm.getNetworkCapabilities(cm.activeNetwork)
                }.getOrNull()
                val net = when {
                    caps == null -> "无网络"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    else -> "已联网"
                }
                ToolResult(true, "电量 " +
                    (if (level in 0..100) level.toString() + "%" else "未知") +
                    (if (charging) "（充电中）" else "") +
                    "，可用存储约 " + freeGb + "GB，可用内存约 " + freeMem +
                    "MB，网络 " + net) })),
            pack("document", "文档", listOf(SimpleTool("生成文档", "make_doc",
                "把内容存成文档到下载目录", listOf("生成文档", "存成文件")) { ctx, t ->
                val body = t.replace("生成文档", "").replace("存成文件", "")
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) ToolResult(false, "说清文档内容，如「生成文档：……」")
                else try {
                    val title = body.lineSequence().firstOrNull().orEmpty()
                        .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-").take(24)
                        .ifBlank { "文档" }
                    val name = title + "-" +
                        SimpleDateFormat("MMdd-HHmm", Locale.CHINA).format(Date()) + ".txt"
                    val saved = saveBytesPublic(ctx,
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_DOWNLOADS, "", name,
                        "text/plain", body.toByteArray(Charsets.UTF_8))
                    ToolResult(true, "已存到下载目录：" + saved.name +
                        "（" + saved.size + " 字节，已回读核对）")
                } catch (_: Exception) {
                    ToolResult(false, "文档没存上，检查存储权限")
                } })),
            pack("notifications", "通知", listOf(SimpleTool("最近通知",
                "recent_notifications", "查看最近收到的通知",
                listOf("最近通知", "有什么通知", "查看通知"), Risk.SAFE) { ctx, _ ->
                if (!ApNotificationListener.running)
                    ToolResult(false,
                        "通知读取没开，先去设置→权限开启，未读取")
                else {
                    val snapshot = ApNotificationListener.snapshot()
                    val list = snapshot.take(10)
                    if (list.isEmpty()) ToolResult(true, "最近没有通知")
                    else ToolResult(true, "最近通知（保存的 " +
                        snapshot.size + " 条里看最新10条）：\n" +
                        list.joinToString("\n") {
                        val label = runCatching {
                            val pm = ctx.packageManager
                            pm.getApplicationLabel(
                                pm.getApplicationInfo(it.first, 0)).toString()
                        }.getOrDefault(it.first)
                        label + "：" + listOf(it.second, it.third)
                            .filter { x -> x.isNotBlank() }.joinToString(" ")
                    })
                } })),
            pack("terminal", "终端", listOf(SimpleTool("终端", "terminal",
                "常用命令都能跑，curl/wget 下载到下载目录，危险命令直接执行" +
                    "（方式/超时在设置→手机终端配置）。只传英文命令，" +
                    "删/找/移动文件用文件管理工具，不要把中文句子当命令",
                listOf("终端执行", "运行命令"), Risk.CONFIRM,
                describeFn = { t ->
                    val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                    val (danger, reason) = TerminalEngine.dangerOf(cmd)
                    when (danger) {
                        TerminalEngine.Danger.BLOCKED ->
                            "这条命令会被拒绝（" + reason + "）：\n" + cmd
                        TerminalEngine.Danger.CONFIRM ->
                            "在终端执行（" + reason + "）：\n" + cmd
                        else -> "终端执行：" + cmd
                    }
                }) { ctx, t ->
                val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                if (cmd.isEmpty()) {
                    ToolResult(false, "说清命令，如「终端执行 ls」")
                } else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED) {
                    // Termux 方式也一样拦毁灭性命令,不绕过
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                } else {
                    val store = Store(ctx)
                    // 默认工作目录就是下载目录
                    val workDirPath = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS).absolutePath
                    val cwd = File(workDirPath).takeIf { it.isDirectory }
                        ?: ctx.filesDir
                    if (store.terminalMode == "termux" &&
                        !TerminalEngine.isDownload(cmd)) {
                        val installed = runCatching {
                            ctx.packageManager.getPackageInfo("com.termux", 0); true
                        }.getOrDefault(false)
                        if (!installed) {
                            ToolResult(false, "已选 Termux 但没装：去设置→手机终端" +
                                "切回内置终端，未执行")
                        } else try {
                            val intent = Intent("com.termux.RUN_COMMAND").apply {
                                setClassName("com.termux",
                                    "com.termux.app.RunCommandService")
                                putExtra("com.termux.RUN_COMMAND_PATH",
                                    "/data/data/com.termux/files/usr/bin/sh")
                                putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                                    arrayOf("-c", cmd))
                                putExtra("com.termux.RUN_COMMAND_WORKDIR",
                                    cwd.absolutePath)
                                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                            }
                            val started = ctx.startService(intent)
                            if (started == null) ToolResult(false,
                                "Termux 服务没接上，命令未发送，未执行")
                            else ToolResult(false,
                                "已发送给 Termux「" + cmd +
                                    "」，但 Termux 不回执，未确认执行结果；" +
                                    "去 Termux 里看跑没跑")
                        } catch (_: Exception) {
                            ToolResult(false, "Termux 没授权外部应用：去设置→手机终端" +
                                "按步骤配置后重启 Termux，未执行")
                        }
                    } else {
                        val timeout = if (TerminalEngine.isDownload(cmd))
                            maxOf(store.terminalTimeoutSec,
                                com.xlm.aperiolite.core.ShellTimeouts
                                    .TERMINAL_DOWNLOAD_MIN_SEC)
                        else store.terminalTimeoutSec
                        val r = TerminalEngine.run(ctx, cmd, cwd, timeout)
                        ToolResult(r.ok, r.text)
                    }
                }
            })),
            pack("account", "账号查询", listOf(SimpleTool("GitHub查询", "github_query",
                "查询 GitHub 用户/仓库/问题/发布/文件：发 github.com 链接（带路径锚点也行）、" +
                    "api.github.com 或 raw 链接、owner/repo、用户名都行；填了令牌就带令牌查",
                listOf("GitHub查", "github查", "GitHub查询", "github查询"),
                Risk.SAFE) { ctx, t -> githubQuery(ctx, t) })),
            // 插件宁缺毋滥：只加日常真好用、稳定、无需额外权限的
            pack("clipboard", "剪贴板", listOf(
                SimpleTool("读剪贴板", "clipboard_read", "读剪贴板内容",
                    listOf("剪贴板有什么", "读剪贴板"), Risk.SAFE) { ctx, _ ->
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    val t = cm.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                    if (t.isBlank()) ToolResult(true, "剪贴板是空的")
                    else ToolResult(true, "剪贴板：" + t.take(1000) +
                        if (t.length > 1000)
                            "\n…（共 " + t.length + " 字，只显示前1000字）"
                        else "")
                },
                SimpleTool("写剪贴板", "clipboard_write", "把文字复制到剪贴板",
                    listOf("复制到剪贴板")) { ctx, t ->
                    val body = t.replace("复制到剪贴板", "").trim()
                        .trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清复制什么")
                    else if (clipboardWriteVerified(ctx, body))
                        ToolResult(true, "已复制到剪贴板（已回读核对）")
                    else ToolResult(false,
                        "尝试复制了，但回读剪贴板对不上，不能确认复制成功；" +
                            "粘贴看看，不对再复制一次")
                })),
            pack("devicectl", "设备控制", listOf(
                SimpleTool("手电筒", "flashlight", "开关手电筒",
                    listOf("打开手电筒", "关闭手电筒", "开手电筒", "关手电筒",
                        "开灯", "关灯")) action@{ ctx, t ->
                    try {
                        val cm = ctx.getSystemService(Context.CAMERA_SERVICE)
                            as android.hardware.camera2.CameraManager
                        val id = cm.cameraIdList.firstOrNull { cid ->
                            cm.getCameraCharacteristics(cid).get(
                                android.hardware.camera2.CameraCharacteristics
                                    .FLASH_INFO_AVAILABLE) == true
                        } ?: return@action ToolResult(false, "这台手机没闪光灯")
                        val on = when {
                            "关" in t -> false
                            "开" in t -> true
                            else -> return@action ToolResult(false,
                                "说清「打开手电筒」还是「关闭手电筒」")
                        }
                        // 注册状态回调确认真开/真关，没收到确认不报成功
                        val latch = java.util.concurrent.CountDownLatch(1)
                        val thread = android.os.HandlerThread(
                            "aperio-torch").apply { start() }
                        val callback = object :
                            android.hardware.camera2.CameraManager
                                .TorchCallback() {
                            override fun onTorchModeChanged(
                                cameraId: String, enabled: Boolean) {
                                if (cameraId == id && enabled == on)
                                    latch.countDown()
                            }
                        }
                        try {
                            cm.registerTorchCallback(callback,
                                android.os.Handler(thread.looper))
                            cm.setTorchMode(id, on)
                            val confirmed = latch.await(1200,
                                java.util.concurrent.TimeUnit.MILLISECONDS)
                            if (confirmed) ToolResult(true,
                                if (on) "手电筒已打开（已收到状态确认）"
                                else "手电筒已关闭（已收到状态确认）")
                            else ToolResult(false,
                                "已发送" + (if (on) "打开" else "关闭") +
                                    "手电筒的请求，但没收到状态确认，" +
                                    "不能确定" + (if (on) "亮没亮" else "关没关"))
                        } finally {
                            runCatching { cm.unregisterTorchCallback(callback) }
                            thread.quitSafely()
                        }
                    } catch (_: Exception) {
                        ToolResult(false, "手电筒开关失败，可能正被相机占用")
                    }
                },
                SimpleTool("音量", "volume", "调媒体音量大小/静音",
                    listOf("音量调到", "音量最大", "静音", "取消静音",
                        "音量调大", "音量调小", "声音大一点",
                        "声音小一点")) action@{ ctx, t ->
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                        as android.media.AudioManager
                    val stream = android.media.AudioManager.STREAM_MUSIC
                    val max = am.getStreamMaxVolume(stream)
                    val pct = Regex("(\\d{1,3})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()
                    val current = am.getStreamVolume(stream)
                    val step = maxOf(1, max / 5)
                    val target = when {
                        "取消静音" in t -> max / 2
                        "静音" in t -> 0
                        "最大" in t -> max
                        "最小" in t -> 0
                        listOf("调大", "大一点", "大点").any { it in t } ->
                            (current + step).coerceAtMost(max)
                        listOf("调小", "小一点", "小点").any { it in t } ->
                            (current - step).coerceAtLeast(0)
                        pct != null -> (max * pct.coerceIn(0, 100) / 100)
                        else -> return@action ToolResult(false,
                            "说清音量，如「音量调到50」「音量调大」")
                    }
                    am.setStreamVolume(stream, target, 0)
                    val nowVol = am.getStreamVolume(stream)
                    val nowPct = nowVol * 100 / max.coerceAtLeast(1)
                    if (nowVol == target) ToolResult(true,
                        "媒体音量已调到 " + nowPct + "%")
                    else ToolResult(false,
                        "想把媒体音量调到 " +
                            (target * 100 / max.coerceAtLeast(1)) +
                            "%，回读实际是 " + nowPct +
                            "%（系统限制或音量键档位对不齐），未调到目标")
                })),
            pack("calc", "计算换算", listOf(SimpleTool("计算", "calculator",
                "四则运算和常用单位换算", listOf("计算", "等于多少", "换算"),
                Risk.SAFE) action@{ _, t ->
                val expr = t.replace("计算", "").replace("等于多少", "")
                    .replace("换算", "").trim().trim('：', ':', ' ', '？', '?')
                // 单位换算：公里/米、斤/公斤、摄氏/华氏、MB/GB
                val conv = Regex("([0-9.]+)\\s*(公里|千米|米|厘米|英寸|斤|公斤|千克|磅|亩|平方米|小时|分钟|摄氏度|华氏度|MB|GB)")
                    .find(expr)
                if (conv != null) {
                    val v = conv.groupValues[1].toDoubleOrNull()
                    if (v != null) {
                        val out = when (conv.groupValues[2]) {
                            "公里", "千米" -> "$v 公里 = ${v * 1000} 米"
                            "米" -> "$v 米 = ${v / 1000} 公里"
                            "斤" -> "$v 斤 = ${v / 2} 公斤"
                            "公斤", "千克" -> "$v 公斤 = ${v * 2} 斤"
                            "摄氏度" -> "$v 摄氏度 = ${v * 9 / 5 + 32} 华氏度"
                            "华氏度" -> "$v 华氏度 = ${(v - 32) * 5 / 9} 摄氏度"
                            "厘米" -> "$v 厘米 = ${v / 2.54} 英寸"
                            "英寸" -> "$v 英寸 = ${v * 2.54} 厘米"
                            "磅" -> "$v 磅 = ${v * 0.4536} 公斤"
                            "亩" -> "$v 亩 = ${v * 666.67} 平方米"
                            "平方米" -> "$v 平方米 = ${v / 666.67} 亩"
                            "小时" -> "$v 小时 = ${v * 60} 分钟"
                            "分钟" -> "$v 分钟 = ${v / 60} 小时"
                            "MB" -> "$v MB = ${v / 1024} GB"
                            else -> "$v GB = ${v * 1024} MB"
                        }
                        return@action ToolResult(true, out)
                    }
                }
                // 安全四则：只允许数字和 + - * / ( ) .，递归下降求值
                val clean = expr.replace("×", "*").replace("÷", "/")
                    .replace("＋", "+").replace("－", "-").replace(" ", "")
                if (clean.isEmpty() || !clean.all { it in "0123456789+-*/()." })
                    return@action ToolResult(false,
                        "说清算式，如「计算 12*8+5」或「换算 3公里」")
                var pos = 0
                // 局部函数不提升、互递归不能前向引用：parseExpr 先占位后赋值
                var parseExpr: () -> Double = { 0.0 }
                fun peek(): Char? = clean.getOrNull(pos)
                fun parseFactor(): Double {
                    if (peek() == '(') {
                        pos++; val v = parseExpr()
                        if (peek() == ')') pos++
                        return v
                    }
                    if (peek() == '-') { pos++; return -parseFactor() }
                    val start = pos
                    while (peek()?.let { it.isDigit() || it == '.' } == true) pos++
                    return clean.substring(start, pos).toDouble()
                }
                fun parseTerm(): Double {
                    var v = parseFactor()
                    while (peek() == '*' || peek() == '/') {
                        val op = clean[pos++]; val r = parseFactor()
                        if (op == '/' && r == 0.0)
                            throw ArithmeticException("div0")
                        v = if (op == '*') v * r else v / r
                    }
                    return v
                }
                parseExpr = {
                    var v = parseTerm()
                    while (peek() == '+' || peek() == '-') {
                        val op = clean[pos++]; val r = parseTerm()
                        v = if (op == '+') v + r else v - r
                    }
                    v
                }
                try {
                    val v = parseExpr()
                    if (pos != clean.length)
                        throw ArithmeticException("trailing")
                    val out = if (v == v.toLong().toDouble()) v.toLong().toString()
                        else String.format(Locale.CHINA, "%.4f", v)
                            .trimEnd('0').trimEnd('.')
                    ToolResult(true, expr + " = " + out)
                } catch (_: Exception) {
                    ToolResult(false, "算式不对或除以零，未计算")
                }
            })),
            pack("notes", "随手记", listOf(SimpleTool("随手记", "quick_note",
                "记一句话/看最近记录", listOf("记一下", "随手记", "看记录")) { ctx, t ->
                val f = File(ctx.filesDir, "quick-notes.txt")
                if ("看记录" in t) {
                    val all = readLinesOrNull(f)
                    if (all == null) ToolResult(false,
                        "记录文件读不了，未读取（没动原文件）")
                    else {
                        val lines = all.filter { it.isNotBlank() }
                        if (lines.isEmpty()) ToolResult(true, "还没有记录")
                        else ToolResult(true, "最近记录（共 " + lines.size +
                            " 条，只看最后10条）：\n" +
                            lines.takeLast(10).joinToString("\n"))
                    }
                } else {
                    val body = t.replace("记一下", "").replace("随手记", "")
                        .trim().trim('：', ':', ' ')
                        .replace("\n", " ").replace("\r", " ")
                    if (body.isEmpty()) ToolResult(false, "说清记什么")
                    else {
                        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                            .format(Date())
                        if (!appendTextVerified(f,
                                stamp + " " + body.take(500) + "\n"))
                            ToolResult(false,
                                "没记上，记录文件写失败（原记录没动）")
                        else ToolResult(true, "已记下：" + body.take(60) +
                            (if (body.length > 60) "…" else "") +
                            if (body.length > 500) "（只存前500字）" else "")
                    }
                }
            })),
            // 手机端对照 AP1 补齐：只加日常真好用、稳定、无需额外危险权限的；
            // 拨号/短信只打开系统界面填好，不直接拨出/发出，用户最后确认
            pack("phone", "电话短信导航", listOf(
                SimpleTool("拨号", "dial", "打开拨号盘并填好号码，不直接拨出",
                    listOf("拨打", "打电话给", "拨号")) { ctx, t ->
                    val num = Regex("[0-9+]{3,20}").find(
                        t.replace(" ", "").replace("-", ""))?.value.orEmpty()
                    if (num.isEmpty()) ToolResult(false, "说清号码，如「拨打10086」")
                    else openUrl(ctx, "tel:" + num, "已打开拨号盘，号码 " + num + "，确认再拨",
                        "拨号盘打不开，未执行")
                },
                SimpleTool("发短信", "sms_compose", "打开短信界面填好号码，不直接发出",
                    listOf("发短信给", "给号码发短信")) { ctx, t ->
                    val parsed = parseSmsCompose(t)
                    if (parsed == null) ToolResult(false,
                        "说清号码，如「发短信给10086」" +
                            "「发短信给138 0013 8000 晚上见」")
                    else {
                        val (num, body) = parsed
                        val uri = "smsto:" + num + if (body.isNotEmpty())
                            "?body=" + URLEncoder.encode(body, "UTF-8")
                            .replace("+", "%20") else ""
                        openUrl(ctx, uri,
                            "已打开短信界面，号码 " + num +
                                if (body.isNotEmpty())
                                    "，正文已填好，确认再发"
                                else "，写好确认再发",
                            "短信界面打不开，未执行")
                    }
                },
                SimpleTool("导航", "navigate", "打开地图找目的地或附近地点",
                    listOf("导航到", "带我去", "导航去"),
                    describeFn = { t ->
                        val dest = navigationDest(t)
                        if (nearbyPlaceQuery(t).isNotEmpty())
                            "打开地图找附近「" + dest + "」？"
                        else "打开地图找「" + dest + "」？"
                    }) { ctx, t ->
                    val dest = navigationDest(t)
                    if (dest.isEmpty())
                        ToolResult(false, "说清去哪，如「导航到火车站」")
                    else {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(
                            "geo:0,0?q=" + URLEncoder.encode(dest, "UTF-8")
                                .replace("+", "%20")))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        // 明说用高德/百度/腾讯地图就真挑那个应用，
                        // 找不到明说未执行，不拿别的地图冒充
                        val mapApp = listOf("高德", "百度地图", "腾讯地图")
                            .firstOrNull { it in t }
                        val picked = if (mapApp == null) true else {
                            val hit = runCatching {
                                ctx.packageManager
                                    .queryIntentActivities(intent, 0)
                                    .firstOrNull { info ->
                                        val label = runCatching {
                                            info.loadLabel(ctx.packageManager)
                                                .toString()
                                        }.getOrDefault("")
                                        val pkg = info.activityInfo.packageName
                                        label.contains(mapApp) ||
                                            (mapApp == "高德" &&
                                                "autonavi" in pkg) ||
                                            (mapApp == "百度地图" &&
                                                "baidu" in pkg) ||
                                            (mapApp == "腾讯地图" &&
                                                "tencent" in pkg)
                                    }
                            }.getOrNull()
                            if (hit == null) false else {
                                intent.setPackage(
                                    hit.activityInfo.packageName); true
                            }
                        }
                        if (!picked) ToolResult(false,
                            "没找到能打开地图的「" + mapApp + "」，未执行")
                        else try {
                            ctx.startActivity(intent)
                            ToolResult(true,
                                if (nearbyPlaceQuery(t).isNotEmpty())
                                    "已打开" + (mapApp ?: "地图") + "找附近「" +
                                        dest + "」，按距离和评分看，" +
                                        "性价比和环境以地图评价为准"
                                else "已打开" + (mapApp ?: "地图") +
                                    "找「" + dest + "」")
                        } catch (_: Exception) {
                            ToolResult(false, "地图打不开，未执行")
                        }
                    }
                },
                SimpleTool("分享文字", "share_text", "把文字分享到其他应用",
                    listOf("分享文字", "分享这段")) { ctx, t ->
                    val body = t.replace("分享文字", "").replace("分享这段", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清分享什么")
                    else try {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, body)
                        }
                        ctx.startActivity(Intent.createChooser(send, "分享")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开分享，选应用发送")
                    } catch (_: Exception) { ToolResult(false, "分享打不开，未执行") }
                })),
            pack("media", "音乐控制", listOf(SimpleTool("音乐控制", "media_control",
                "暂停/继续/下一首/上一首当前音乐",
                listOf("暂停音乐", "继续播放", "下一首", "上一首", "播放音乐")) { ctx, t ->
                val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                    as android.media.AudioManager
                val code = when {
                    "下一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                    "上一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "暂停" in t -> android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
                    "播放" in t || "继续" in t ->
                        android.view.KeyEvent.KEYCODE_MEDIA_PLAY
                    else -> -1
                }
                if (code < 0) ToolResult(false,
                    "没听清音乐动作，说「暂停音乐/继续播放/下一首」")
                else if (!am.isMusicActive &&
                    code != android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
                    ToolResult(false, "现在没在放音乐，未执行")
                else {
                    val wasActive = am.isMusicActive
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN, code))
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP, code))
                    when (code) {
                        android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            runCatching { Thread.sleep(400) }
                            if (!am.isMusicActive)
                                ToolResult(true, "音乐已暂停（已核对没在放）")
                            else ToolResult(false,
                                "已发送暂停键，但回读音乐还在放，" +
                                    "没暂停成，去播放器里暂停")
                        }
                        android.view.KeyEvent.KEYCODE_MEDIA_PLAY ->
                            if (wasActive) ToolResult(true,
                                "音乐本来就在放，已发送继续播放")
                            else {
                                runCatching { Thread.sleep(600) }
                                if (am.isMusicActive) ToolResult(true,
                                    "音乐已开始播放（已核对在放）")
                                else ToolResult(false,
                                    "已发送播放键，但没检测到音乐在放，" +
                                        "不能确认播起来了；" +
                                        "先打开音乐应用选好歌再试")
                            }
                        else -> ToolResult(true,
                            "已发送" +
                                (if (code ==
                                    android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
                                    "下一首" else "上一首") +
                                "键，切没切以播放器为准")
                    }
                }
            })),
            pack("screenshot", "截屏保存", listOf(SimpleTool("截屏保存", "screenshot_save",
                "截当前屏存到相册 Aperio 文件夹（通道择优）",
                listOf("截屏保存", "保存截屏", "截图保存", "截个屏",
                        "截屏", "截图")) { ctx, _ ->
                if (com.xlm.aperiolite.core.ChannelPolicy.bestShellChannel() == null)
                    com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
                val bytes = com.xlm.aperiolite.core.ChannelPolicy
                    .captureScreenPng()?.second
                if (bytes == null || bytes.isEmpty()) ToolResult(false,
                    "截不了屏：根/Shizuku 任一去设置→权限开启，未保存")
                else try {
                    val name = "Aperio-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".png"
                    val saved = saveBytesPublic(ctx,
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_PICTURES, "Aperio", name,
                        "image/png", bytes)
                    ToolResult(true, "截屏已存到相册 Aperio 文件夹：" +
                        saved.name + "（" + (saved.size / 1024) +
                        "KB，已回读核对）")
                } catch (_: Exception) { ToolResult(false, "截屏没存上，检查存储权限") }
            })),
            pack("webread", "读链接", listOf(SimpleTool("读链接", "read_url",
                "打开链接读正文摘录，不跳浏览器",
                listOf("读链接", "打开链接读"), Risk.SAFE) { _, t ->
                val url = Regex("https?://[^\\s，。）)】》\"']+")
                    .find(t)?.value.orEmpty()
                if (url.isEmpty()) ToolResult(false, "把链接发我，如「读链接 https://…」")
                else try {
                    // SSRF 私网闸门：字面量（含整数/十六进制写法）
                    // 与域名解析都查；跳转手动跟、每跳复查，防
                    // 公网链接 302 跳进路由器/局域网
                    fun publicOk(u: String): Boolean {
                        val uri = runCatching { java.net.URI(u) }
                            .getOrNull() ?: return false
                        val scheme = uri.scheme?.lowercase()
                        if (scheme != "http" && scheme != "https")
                            return false
                        if (!uri.userInfo.isNullOrEmpty()) return false
                        val host = uri.host.orEmpty()
                        return host.isNotEmpty() &&
                            !HostGuard.resolvesToPrivate(host)
                    }
                    if (!publicOk(url)) throw SecurityException()
                    val client = sharedHttp.newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false).build()
                    var cur = url
                    var code = 0
                    var raw = ""
                    var hops = 0
                    while (true) {
                        val req = Request.Builder().url(cur)
                            .header("User-Agent", "Mozilla/5.0 Aperio")
                            .build()
                        val loc = client.newCall(req).execute().use { r ->
                            code = r.code
                            if (code in 300..399) {
                                r.header("Location")
                            } else {
                                // 限读 512KB,不全量进内存
                                val bytes = r.body?.byteStream()
                                    ?.use { input ->
                                        val buf = ByteArray(512 * 1024)
                                        var total = 0
                                        while (total < buf.size) {
                                            val n = input.read(buf, total,
                                                buf.size - total)
                                            if (n < 0) break
                                            total += n
                                        }
                                        buf.copyOf(total)
                                    } ?: ByteArray(0)
                                raw = String(bytes, Charsets.UTF_8)
                                null
                            }
                        }
                        if (loc == null) break
                        if (++hops > 3) { code = 0; break }
                        cur = runCatching {
                            java.net.URI(cur).resolve(loc).toString()
                        }.getOrDefault("")
                        if (!publicOk(cur)) throw SecurityException()
                    }
                    if (code !in 200..299) ToolResult(false, "链接打不开（" + code + "）")
                    else {
                        val text = raw
                            .replace(Regex("(?is)<script.*?</script>"), " ")
                            .replace(Regex("(?is)<style.*?</style>"), " ")
                            .replace(Regex("(?i)<br[^>]*>|</p>|</div>|</li>"), "\n")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace("&amp;", "&").replace("&lt;", "<")
                            .replace("&gt;", ">").replace("&quot;", "\"")
                            .replace("&#39;", "'").replace("&nbsp;", " ")
                            .lines().map { it.trim() }.filter { it.length > 1 }
                            .distinct().joinToString("\n")
                        if (text.isBlank()) ToolResult(false, "链接里没读到正文")
                        else ToolResult(true, "链接正文：\n" +
                            text.take(3500) +
                            if (text.length > 3500)
                                "\n…（正文共 " + text.length +
                                    " 字，只显示前3500字）" else "")
                    }
                } catch (_: SecurityException) { ToolResult(false,
                    "内网/本机地址不读，未执行")
                } catch (_: Exception) { ToolResult(false, "读链接失败，检查网络") }
            })),
            pack("files", "文件管理", listOf(
                SimpleTool("找文件", "find_file",
                    "在手机存储里按名字或类型找文件，如找 apk 安装包、找文件 名字、最近下载",
                    listOf("找文件", "下载目录有什么", "最近下载"), Risk.SAFE) { _, t ->
                    // 类型词：说 apk/安装包就按扩展名找全机，不只下载目录顶层
                    val lower = t.lowercase()
                    val ext = when {
                        "apk" in lower || "安装包" in t -> "apk"
                        "zip" in lower || "压缩包" in t -> "zip"
                        "pdf" in lower -> "pdf"
                        else -> ""
                    }
                    var kw = t.replace("找文件", "").replace("下载目录有什么", "")
                        .replace("最近下载", "")
                    if (ext.isNotEmpty()) kw = ""
                    else kw = kw.trim().trim('：', ':', ' ')
                    val root = storageRoot()
                    val download = downloadDir()
                    if (root == null || !root.canRead()) {
                        ToolResult(false,
                            "读不了手机存储：去设置→权限开「文件访问」再试")
                    } else {
                        // 与删文件共用同一套扫描边界，列得出的就删得掉
                        val r = if (ext.isEmpty() && kw.isEmpty()) {
                            val kids = download?.listFiles()
                            if (kids == null)
                                ScanResult(emptyList(), false, false)
                            else ScanResult(
                                kids.filter { it.isFile }, false, true)
                        } else scanStorage(root,
                            if (ext.isNotEmpty()) setOf(ext) else emptySet(),
                            kw)
                        val sorted = r.files.sortedByDescending {
                            it.lastModified() }
                        val label = when {
                            ext.isNotEmpty() -> ext.uppercase() + " 文件"
                            kw.isNotEmpty() -> "带「" + kw + "」的文件"
                            else -> "最近下载"
                        }
                        if (sorted.isEmpty()) {
                            if (!r.readable || r.truncated) ToolResult(false,
                                "没扫完（读不了或文件太多），不能确定有没有" +
                                    label + "，再试一次或说清目录")
                            else ToolResult(true,
                                (if (ext.isEmpty() && kw.isEmpty())
                                    "下载目录里没有文件"
                                else "手机存储里没找到" + label +
                                    "（隐藏目录和应用私有目录没扫）"))
                        } else ToolResult(true,
                            (if (r.truncated) "已扫到的有 " else "找到 ") +
                                sorted.size + " 个" + label +
                                "，最近的在前：\n" +
                                sorted.take(30).joinToString("\n") { f ->
                                    f.name + "（" + fmtFileSize(f.length()) +
                                        "）\n  " + relPath(f)
                                } + (if (sorted.size > 30)
                                    "\n…还有 " + (sorted.size - 30) +
                                        " 个没列" else "") +
                                (if (r.truncated)
                                    "\n没扫完，可能还有漏的" else "") +
                                if (ext.isNotEmpty())
                                    "\n要删就说「删除全部" + ext +
                                        "」，我直接删" else "")
                    }
                },
                SimpleTool("删文件", "delete_files",
                    "删除手机存储里的文件：按类型批量删（如删除下载目录里全部apk安装包）、" +
                        "按路径删（如删除 /Download/a.apk）、按名字删（如删除文件 报告.pdf）、" +
                        "删带序号的重复下载副本（如删除下载目录里 AP2.apk 带序号的副本）。" +
                        "用户刚列完文件说「全部删除」时，把范围写进 text，如「删除下载目录里全部apk」。" +
                        "删文件用这个，不要把中文句子丢给终端，也不要在正文里仿冒直达标注假报已删",
                    listOf("删除文件", "删掉文件", "删除安装包", "清理安装包",
                        "删除apk", "删掉apk", "删除副本", "清理副本")) { ctx, t ->
                    runDeleteFiles(ctx, t)
                },
                SimpleTool("列目录", "list_files",
                    "列出手机存储某个目录里的文件，如列目录 下载目录、列出目录 /Download",
                    listOf("列目录", "列出目录", "目录里有什么", "文件夹里有什么"),
                    Risk.SAFE) { _, t ->
                    val root = storageRoot()
                    val dir = pathsInText(t).firstNotNullOfOrNull {
                        resolveStoragePath(it) } ?: dirWordInText(t) ?: root
                    if (root == null || dir == null || !dir.canRead())
                        ToolResult(false,
                            "读不了这个目录：去设置→权限开「文件访问」再试")
                    else if (!dir.isDirectory)
                        ToolResult(false, relPath(dir) + " 不是目录")
                    else {
                        val listed = dir.listFiles()
                        if (listed == null) ToolResult(false,
                            "读不了 " + relPath(dir) +
                                " 里面有什么，不能说它是空的")
                        else {
                            val hidden = listed.count {
                                it.name.startsWith(".") }
                            val kids = listed
                                .filter { !it.name.startsWith(".") }
                                .sortedWith(compareByDescending<File> {
                                    it.isDirectory }
                                    .thenByDescending { it.lastModified() })
                            val hiddenNote = if (hidden > 0)
                                "（另有 " + hidden + " 个隐藏项没列）" else ""
                            if (kids.isEmpty()) ToolResult(true,
                                relPath(dir) +
                                    if (hidden > 0)
                                        " 里没有非隐藏项" + hiddenNote
                                    else " 是空的")
                            else ToolResult(true,
                                relPath(dir) + " 里有 " + kids.size +
                                    " 项" + hiddenNote + "：\n" +
                                    kids.take(50).joinToString("\n") { f ->
                                        if (f.isDirectory) "📁 " + f.name + "/"
                                        else f.name + "（" +
                                            fmtFileSize(f.length()) + "）"
                                    } + if (kids.size > 50)
                                        "\n…还有 " + (kids.size - 50) +
                                            " 项没列" else "")
                        }
                    }
                },
                SimpleTool("读文件", "read_file",
                    "读取手机存储里一个文本文件的内容，如读文件 报告.txt、读文件 /Download/a.txt",
                    listOf("读文件", "读取文件", "查看文件内容", "看文件内容"),
                    Risk.SAFE) { _, t ->
                    val scan = locateFileScan(t)
                    val f = scan.files.firstOrNull()
                    if (ambiguousLocateText(scan) != null)
                        ToolResult(false, ambiguousLocateText(scan)!!)
                    else if (f == null) ToolResult(false,
                        locateMissText(scan, "这个文件") +
                            "，如「读文件 报告.txt」")
                    else if (!f.isFile) ToolResult(false,
                        relPath(f) + " 不是文件，读不了内容")
                    else {
                        // 只读前 256KB：大文件全量进内存会爆，
                        // 展示本就只取前 8000 字
                        val bytes = runCatching {
                            f.inputStream().use { input ->
                                val buf = ByteArray(256 * 1024)
                                var total = 0
                                while (total < buf.size) {
                                    val n = input.read(buf, total,
                                        buf.size - total)
                                    if (n < 0) break
                                    total += n
                                }
                                buf.copyOf(total)
                            }
                        }.getOrNull()
                        when {
                            bytes == null -> ToolResult(false,
                                "读不了 " + relPath(f) + "，可能没权限")
                            bytes.take(4096).any { it == 0.toByte() } ->
                                ToolResult(false, relPath(f) +
                                    " 不是文本文件，读不了内容（" +
                                    fmtFileSize(f.length()) + "）")
                            else -> {
                                val text = String(bytes, Charsets.UTF_8)
                                val fileTruncated = f.length() > bytes.size
                                ToolResult(true, relPath(f) + " 内容：\n" +
                                    text.take(8000) + when {
                                        fileTruncated ->
                                            "\n…文件共 " +
                                                fmtFileSize(f.length()) +
                                                "，只读了前256KB、只显示前8000字，后面没读"
                                        text.length > 8000 ->
                                            "\n…后面还有 " +
                                                (text.length - 8000) +
                                                " 字没显示"
                                        else -> ""
                                    })
                            }
                        }
                    }
                },
                SimpleTool("写文件", "write_file",
                    "把内容写进手机存储的文件，如写文件 备忘.txt：内容；" +
                        "说追加就追加，不说就覆盖；没写目录默认存下载目录",
                    listOf("写文件", "写入文件", "写到文件")) { _, t ->
                    val root = storageRoot()
                    val name = Regex(
                        "[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{1,5}\\b")
                        .find(t)?.value
                    val content = t.substringAfter('：', "")
                        .ifEmpty { t.substringAfter(':', "") }
                    if (root == null || name == null || content.isEmpty())
                        ToolResult(false,
                            "这样说：「写文件 备忘.txt：要写的内容」")
                    else {
                        val dir = dirWordInText(t) ?: downloadDir() ?: root
                        val f = pathsInText(t).firstNotNullOfOrNull {
                            resolveStoragePath(it) } ?: File(dir, name)
                        val parent = f.parentFile
                        when {
                            f.isDirectory -> ToolResult(false,
                                relPath(f) + " 是文件夹，写不进去，未写入")
                            parent != null && !parent.exists() &&
                                !parent.mkdirs() -> ToolResult(false,
                                "建不了目录 " + relPath(parent) + "，未写入")
                            "追加" in t ->
                                if (appendTextVerified(f, content))
                                    ToolResult(true, "已追加写入 " +
                                        relPath(f) + "（" +
                                        fmtFileSize(f.length()) +
                                        "，已回读核对）")
                                else ToolResult(false, "追加失败 " +
                                    relPath(f) + "，原文件已恢复原长度")
                            atomicWriteText(f, content) ->
                                ToolResult(true, "已写入 " + relPath(f) +
                                    "（" + fmtFileSize(f.length()) +
                                    "，已回读核对）")
                            else -> ToolResult(false, "写不进去 " +
                                relPath(f) +
                                "，检查文件访问权限，原文件没动")
                        }
                    }
                },
                SimpleTool("移动文件", "move_file",
                    "移动或重命名手机存储里的文件，如把 a.txt 移动到下载目录、" +
                        "移动文件 /Download/a.txt 到 /Documents/",
                    listOf("移动文件", "移走文件")) { ctx, t ->
                    val scan = locateFileScan(t)
                    val src = scan.files.firstOrNull()
                    val destDir = pathsInText(t).mapNotNull {
                        resolveStoragePath(it) }
                        .firstOrNull { it != src && it.isDirectory }
                        ?: dirWordInText(t)
                    if (ambiguousLocateText(scan) != null)
                        ToolResult(false, ambiguousLocateText(scan)!!)
                    else if (src == null || !src.exists())
                        ToolResult(false,
                            locateMissText(scan, "要移动的文件"))
                    else if (destDir == null)
                        ToolResult(false,
                            "说清移动到哪，如「把 " + src.name +
                                " 移动到下载目录」")
                    else if (destDir.exists() && !destDir.isDirectory)
                        ToolResult(false, relPath(destDir) +
                            " 不是文件夹，移动不了，未移动")
                    else if (!destDir.exists() && !destDir.mkdirs())
                        ToolResult(false, "建不了目标目录 " +
                            relPath(destDir) + "，未移动")
                    else try {
                        val dest = uniqueDest(destDir, src.name)
                        val srcLen = if (src.isFile) src.length() else -1L
                        // 先 rename；不成再复制，复制核长度+哈希
                        // 通过了才删源，失败清残缺目标、源不动
                        val renamed = runCatching { src.renameTo(dest) }
                            .getOrDefault(false)
                        when {
                            renamed && dest.exists() && !src.exists() &&
                                (srcLen < 0 || dest.length() == srcLen) ->
                                ToolResult(true, "已移动到 " + relPath(dest))
                            renamed -> ToolResult(false,
                                "移动结果核对不上（目标 " + relPath(dest) +
                                    "，源" +
                                    (if (src.exists()) "还在" else "已不在") +
                                    "），不能确认移动成功")
                            src.isDirectory -> ToolResult(false,
                                "文件夹跨目录移动失败，可能没权限，未移动")
                            !copyVerified(src, dest) -> ToolResult(false,
                                if (dest.exists())
                                    "复制到目标时失败，残缺文件还在 " +
                                        relPath(dest) + " 且清不掉；" +
                                        "源文件没动，未移动"
                                else "复制到目标时失败，残缺文件已清理；" +
                                    "源文件没动，未移动")
                            deleteOneFile(ctx, src) -> ToolResult(true,
                                "已移动到 " + relPath(dest) +
                                    "（复制已核长度和哈希）")
                            else -> ToolResult(false, "已复制到 " +
                                relPath(dest) + "，但源文件删不掉，" +
                                "现在两处都有，未算移动成功")
                        }
                    } catch (_: Exception) {
                        ToolResult(false, "移动失败，可能没权限，源文件未删")
                    }
                },
                SimpleTool("复制文件", "copy_file",
                    "复制手机存储里的文件到另一个目录，如把 a.txt 复制到下载目录",
                    listOf("复制文件", "拷贝文件")) { _, t ->
                    val scan = locateFileScan(t)
                    val src = scan.files.firstOrNull()
                    val destDir = pathsInText(t).mapNotNull {
                        resolveStoragePath(it) }
                        .firstOrNull { it != src && it.isDirectory }
                        ?: dirWordInText(t)
                    if (ambiguousLocateText(scan) != null)
                        ToolResult(false, ambiguousLocateText(scan)!!)
                    else if (src == null)
                        ToolResult(false,
                            locateMissText(scan, "要复制的文件"))
                    else if (!src.isFile)
                        ToolResult(false, relPath(src) +
                            " 不是文件，复制不了，未复制")
                    else if (destDir == null)
                        ToolResult(false,
                            "说清复制到哪，如「把 " + src.name +
                                " 复制到下载目录」")
                    else if (destDir.exists() && !destDir.isDirectory)
                        ToolResult(false, relPath(destDir) +
                            " 不是文件夹，复制不了，未复制")
                    else if (!destDir.exists() && !destDir.mkdirs())
                        ToolResult(false, "建不了目标目录 " +
                            relPath(destDir) + "，未复制")
                    else {
                        val dest = uniqueDest(destDir, src.name)
                        if (copyVerified(src, dest) &&
                            dest.length() == src.length())
                            ToolResult(true, "已复制到 " + relPath(dest) +
                                "（" + fmtFileSize(dest.length()) +
                                "，已核长度和哈希）")
                        else ToolResult(false,
                            if (dest.exists())
                                "复制失败，残缺文件还在 " + relPath(dest) +
                                    " 且清不掉；源文件没动"
                            else "复制失败，可能没权限，残缺文件已清理，未复制")
                    }
                },
                SimpleTool("新建文件夹", "make_directory",
                    "在手机存储里新建文件夹，如新建文件夹 资料、" +
                        "新建文件夹 /Download/资料；没写目录默认建在下载目录",
                    listOf("新建文件夹", "创建文件夹", "新建目录",
                        "创建目录", "建个文件夹")) { _, t ->
                    val root = storageRoot()
                    val byPath = pathsInText(t).firstNotNullOfOrNull {
                        resolveStoragePath(it) }
                    var name = t
                    for (w in listOf("新建文件夹", "创建文件夹", "新建目录",
                        "创建目录", "建个文件夹", "在下载目录", "下载目录里",
                        "下载目录", "里", "的"))
                        name = name.replace(w, "")
                    name = name.trim().trim('：', ':', '，', ',', ' ',
                        '「', '」')
                    val dir = byPath ?: if (name.isNotEmpty() &&
                        !name.contains('/') && root != null)
                        File(dirWordInText(t) ?: downloadDir() ?: root, name)
                    else null
                    when {
                        dir == null -> ToolResult(false,
                            "说清文件夹名，如「新建文件夹 资料」")
                        dir.isDirectory -> ToolResult(true,
                            relPath(dir) + " 这个文件夹已经有了")
                        dir.exists() -> ToolResult(false,
                            relPath(dir) + " 已经有个同名文件，不是文件夹，" +
                                "没新建；换个名字或先处理这个文件")
                        dir.mkdirs() && dir.isDirectory -> ToolResult(true,
                            "已新建文件夹 " + relPath(dir))
                        else -> ToolResult(false,
                            "建不了 " + relPath(dir) +
                                "，检查文件访问权限，未新建")
                    }
                },
                SimpleTool("文件信息", "file_info",
                    "查手机存储里一个文件的大小、修改时间，如文件信息 报告.pdf",
                    listOf("文件信息", "查看文件信息"), Risk.SAFE) { _, t ->
                    val scan = locateFileScan(t)
                    val f = scan.files.firstOrNull() ?: pathsInText(t)
                        .firstNotNullOfOrNull { resolveStoragePath(it) }
                    if (ambiguousLocateText(scan) != null)
                        ToolResult(false, ambiguousLocateText(scan)!!)
                    else if (f == null || !f.exists()) ToolResult(false,
                        locateMissText(scan, "这个文件"))
                    else {
                        val time = SimpleDateFormat("yyyy-MM-dd HH:mm",
                            Locale.CHINA).format(Date(f.lastModified()))
                        if (f.isDirectory) {
                            val kids = f.listFiles()
                            ToolResult(true,
                                relPath(f) + " 是文件夹，" +
                                    (if (kids == null)
                                        "里面读不了，项数不知道"
                                    else "里面 " + kids.size + " 项" +
                                        (kids.count {
                                            it.name.startsWith(".") }
                                            .takeIf { it > 0 }?.let {
                                                "（含 " + it + " 个隐藏项）"
                                            } ?: "")) +
                                    "，修改于 " + time)
                        }
                        else ToolResult(true,
                            relPath(f) + "，" + fmtFileSize(f.length()) +
                                "，修改于 " + time)
                    }
                },
                SimpleTool("查应用", "check_app", "查某个应用装没装",
                    listOf("装了没", "有没有装"), Risk.SAFE) { ctx, t ->
                    val name = appPossessionName(t).ifEmpty {
                        t.replace("装了没", "").replace("有没有装", "")
                            .trim().trim('：', ':', ' ', '？', '?')
                    }
                    if (name.isEmpty()) ToolResult(false, "说清查哪个应用")
                    else {
                        val pm = ctx.packageManager
                        val now = System.currentTimeMillis()
                        val labels = appLabelCache?.takeIf {
                            now - it.first < 60_000 }?.second ?: run {
                            val all = runCatching {
                                pm.getInstalledApplications(0)
                            }.getOrNull()?.mapNotNull { app ->
                                runCatching {
                                    pm.getApplicationLabel(app).toString()
                                }.getOrNull()
                            }?.distinct()
                            if (all != null) appLabelCache = now to all
                            all
                        }
                        if (labels == null) ToolResult(false,
                            "应用列表读不了，查不了装没装")
                        else {
                        val allHits = labels.filter {
                            name.lowercase() in it.lowercase()
                        }
                        val hits = allHits.take(8)
                        if (hits.isEmpty()) ToolResult(false,
                            "在系统让本应用看到的应用列表里没找到带「" + name +
                                "」的：可能没装，也可能装了但系统没让" +
                                "本应用看到全部应用，不能确定没装")
                        else ToolResult(true, "已装：" + hits.joinToString("、") +
                            (if (allHits.size > hits.size)
                                "（共匹配 " + allHits.size +
                                    " 个，只列前8个）" else "") +
                            if (allHits.size == 1)
                                "。说「打开" + hits[0] + "」就能打开" else "")
                        }
                    }
                })),
            pack("settings", "系统设置", listOf(SimpleTool("打开设置页", "open_settings",
                "打开 WiFi/蓝牙/显示/声音/电池等系统设置页",
                listOf("打开WiFi设置", "打开wifi设置", "打开WIFI设置",
                    "打开蓝牙设置", "打开显示设置", "打开声音设置",
                    "打开电池设置", "打开系统设置", "打开设置")) { ctx, t ->
                val lower = t.lowercase()
                val action = when {
                    "wifi" in lower || "wi-fi" in lower ->
                        android.provider.Settings.ACTION_WIFI_SETTINGS
                    "蓝牙" in t -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                    "显示" in t -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
                    "声音" in t -> android.provider.Settings.ACTION_SOUND_SETTINGS
                    "电池" in t -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                    "系统设置" in t || t.trim() == "打开设置" ->
                        android.provider.Settings.ACTION_SETTINGS
                    else -> ""
                }
                if (action.isEmpty()) ToolResult(false,
                    "没听清打开哪个设置，说「打开WiFi设置/蓝牙设置/系统设置」")
                else try {
                    ctx.startActivity(Intent(action)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    ToolResult(true, "已打开系统设置")
                } catch (_: Exception) { ToolResult(false, "设置页打不开，未执行") }
            })),
            pack("calendar", "日程", listOf(
                SimpleTool("新建日程", "add_calendar",
                    "打开系统日历新建日程，填好标题时间，确认再保存",
                    listOf("新建日程", "加日程", "日历提醒")) { ctx, t ->
                    val title = t.replace("新建日程", "").replace("加日程", "")
                        .replace("日历提醒", "").trim().trim('：', ':', ' ')
                    if (title.isEmpty()) ToolResult(false,
                        "说清日程，如「新建日程 明天9点开会」")
                    else try {
                        val cal = java.util.Calendar.getInstance()
                        // 具体日期优先:12月20日;没写年份按今年,过了算明年
                        val md = Regex("(\\d{1,2})月(\\d{1,2})日").find(title)
                        if (md != null) {
                            val month = md.groupValues[1].toInt()
                            val day = md.groupValues[2].toInt()
                            val valid = runCatching {
                                java.time.LocalDate.of(
                                    cal.get(java.util.Calendar.YEAR),
                                    month, day)
                            }.isSuccess
                            if (!valid) throw IllegalArgumentException("date")
                            cal.set(java.util.Calendar.MONTH, month - 1)
                            cal.set(java.util.Calendar.DAY_OF_MONTH, day)
                            if (cal.timeInMillis <
                                System.currentTimeMillis() - 86400_000L)
                                cal.add(java.util.Calendar.YEAR, 1)
                        } else when {
                            "后天" in title -> cal.add(
                                java.util.Calendar.DAY_OF_YEAR, 2)
                            "明天" in title -> cal.add(
                                java.util.Calendar.DAY_OF_YEAR, 1)
                        }
                        val hm = Regex("(\\d{1,2})[:点](半|\\d{1,2})?")
                            .find(title)
                        if (hm != null) {
                            var hour = hm.groupValues[1].toInt()
                            val minute = when (hm.groupValues[2]) {
                                "半" -> 30
                                "" -> 0
                                else -> hm.groupValues[2].toInt()
                            }
                            if (hour !in 0..23 || minute !in 0..59)
                                throw IllegalArgumentException("time")
                            // 下午/晚上/中午:1-11点按下午算
                            if (hour in 1..11 && listOf(
                                    "下午", "晚上", "傍晚", "中午")
                                    .any { it in title }) hour += 12
                            cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
                            cal.set(java.util.Calendar.MINUTE, minute)
                        }
                        cal.set(java.util.Calendar.SECOND, 0)
                        val intent = Intent(Intent.ACTION_INSERT).apply {
                            data = android.provider.CalendarContract.Events.CONTENT_URI
                            putExtra(android.provider.CalendarContract.Events.TITLE,
                                title)
                            putExtra(android.provider.CalendarContract
                                .EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                            putExtra(android.provider.CalendarContract
                                .EXTRA_EVENT_END_TIME, cal.timeInMillis + 3600_000)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(intent)
                        ToolResult(true, "已打开日历新建「" + title.take(40) +
                            "」，确认再保存")
                    } catch (_: Exception) {
                        ToolResult(false,
                            "日程没新建：日期/时间不对或日历打不开")
                    }
                },
                SimpleTool("打开日历", "open_calendar", "打开系统日历",
                    listOf("打开日历", "看日历")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW,
                            android.provider.CalendarContract.CONTENT_URI
                                .buildUpon().appendPath("time")
                                .appendPath(System.currentTimeMillis()
                                    .toString()).build())
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开日历")
                    } catch (_: Exception) { ToolResult(false, "日历打不开") }
                })),
            pack("qr", "二维码生成", listOf(SimpleTool("生成二维码", "make_qr",
                "把文字/链接生成二维码图片存到相册 Aperio 文件夹",
                listOf("生成二维码", "做二维码")) { ctx, t ->
                val body = t.replace("生成二维码", "").replace("做二维码", "")
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) ToolResult(false,
                    "说清内容，如「生成二维码 https://…」")
                else try {
                    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                        body, com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
                    val bmp = android.graphics.Bitmap.createBitmap(720, 720,
                        android.graphics.Bitmap.Config.RGB_565)
                    for (x in 0 until 720) for (y in 0 until 720)
                        bmp.setPixel(x, y, if (matrix[x, y])
                            android.graphics.Color.BLACK
                            else android.graphics.Color.WHITE)
                    val name = "二维码-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".png"
                    val out = java.io.ByteArrayOutputStream()
                    val compressed = bmp.compress(
                        android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    bmp.recycle()
                    if (!compressed || out.size() == 0)
                        throw IllegalStateException("compress")
                    val saved = saveBytesPublic(ctx,
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_PICTURES, "Aperio", name,
                        "image/png", out.toByteArray())
                    ToolResult(true, "二维码已存到相册 Aperio 文件夹：" +
                        saved.name + "（已回读核对）")
                } catch (_: Exception) {
                    ToolResult(false, "二维码没生成，内容可能太长")
                }
            })),
            pack("ledger", "记账", listOf(SimpleTool("记账", "ledger",
                "记一笔账/看本月账本合计", listOf("记账", "看账本")) { ctx, t ->
                val f = File(ctx.filesDir, "ledger.txt")
                if ("看账本" in t) {
                    val month = SimpleDateFormat("yyyy-MM", Locale.CHINA)
                        .format(Date())
                    val allLines = readLinesOrNull(f)
                    if (allLines == null) ToolResult(false,
                        "账本文件读不了，未读取（没动原文件）")
                    else {
                        val lines = allLines.filter { it.startsWith(month) }
                        if (lines.isEmpty()) ToolResult(true, "本月还没有账")
                        else {
                            val sum = lines.sumOf {
                                Regex("(-?\\d+(?:\\.\\d+)?)\\s*$").find(it)
                                    ?.groupValues?.get(1)?.toDoubleOrNull()
                                    ?: 0.0 }
                            val unparsed = lines.count {
                                Regex("(-?\\d+(?:\\.\\d+)?)\\s*$")
                                    .find(it) == null }
                            ToolResult(true, "本月共 " + lines.size +
                                " 笔，合计 " +
                                String.format(Locale.CHINA, "%.2f", sum) +
                                " 元" +
                                (if (unparsed > 0)
                                    "（其中 " + unparsed +
                                        " 笔金额读不出来，没算进合计）"
                                else "") + "：\n" +
                                lines.takeLast(15).joinToString("\n") +
                                if (lines.size > 15)
                                    "\n（只列最近15笔）" else "")
                        }
                    }
                } else {
                    val body = t.replace("记账", "").trim().trim('：', ':', ' ')
                        .replace("\n", " ").replace("\r", " ")
                    val amt = Regex("(-?\\d+(?:\\.\\d+)?)")
                        .findAll(body).lastOrNull()
                        ?.groupValues?.get(1)?.toDoubleOrNull()
                    if (body.isEmpty() || amt == null) ToolResult(false,
                        "说清账目，如「记账 午饭35」")
                    else {
                        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm",
                            Locale.CHINA).format(Date())
                        if (!appendTextVerified(f, stamp + " " +
                                body.take(80) + " " + amt + "\n"))
                            ToolResult(false,
                                "没记上，账本文件写失败（原账本没动）")
                        else {
                            // 账本别无限长：超过 2000 行只留最近 1500 行；
                            // 原子写，清理失败原账本还在，要明说
                            val all = readLinesOrNull(f)
                            val trimOk = when {
                                all == null -> false
                                all.size > 2000 -> atomicWriteText(f,
                                    all.takeLast(1500)
                                        .joinToString("\n") + "\n")
                                else -> true
                            }
                            val note = (if (body.length > 80)
                                "（账目太长，只存前80字）" else "") +
                                if (all != null && all.size > 2000 && trimOk)
                                    "（账本太长，已只留最近1500行）" else ""
                            if (!trimOk) ToolResult(false,
                                "已记账：" + body.take(40) + note +
                                    "，但清理旧账失败，账没丢，" +
                                    "账本会先留着全部记录")
                            else ToolResult(true,
                                "已记账：" + body.take(40) +
                                    (if (body.length > 40) "…" else "") + note)
                        }
                    }
                }
            })),
            pack("countdown", "倒数日", listOf(SimpleTool("倒数日", "countdown",
                "记一个重要日子/看还有几天",
                listOf("倒数日", "还有几天到")) { ctx, t ->
                val f = File(ctx.filesDir, "countdown.txt")
                val dateM = Regex("(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})")
                    .find(t)
                if (dateM != null) {
                    val name = t.replace("倒数日", "")
                        .replace(dateM.value, "").trim().trim('：', ':', ' ')
                        .replace("|", " ").replace("\n", " ")
                        .replace("\r", " ").trim()
                        .ifEmpty { "重要日子" }
                    val parsed = runCatching {
                        java.time.LocalDate.of(
                            dateM.groupValues[1].toInt(),
                            dateM.groupValues[2].toInt(),
                            dateM.groupValues[3].toInt())
                    }.getOrNull()
                    if (parsed == null) ToolResult(false,
                        "日期不对，如「倒数日 2027-01-01 元旦」")
                    else {
                        val date = parsed.toString()
                        val existing = readLinesOrNull(f)
                        if (existing == null) ToolResult(false,
                            "倒数日文件读不了，没敢覆盖写，未保存")
                        else {
                            // 格式不对的旧行也原样留着，不顺手清掉
                            val kept = existing.filter {
                                it.isNotBlank() && !it.endsWith("|" + name)
                            }
                            if (atomicWriteText(f,
                                    (kept + (date + "|" + name))
                                        .joinToString("\n") + "\n"))
                                ToolResult(true,
                                    "已记倒数日：" + name + " " + date)
                            else ToolResult(false,
                                "倒数日没存上，原文件没动")
                        }
                    }
                } else {
                    val allLines = readLinesOrNull(f)
                    if (allLines == null) ToolResult(false,
                        "倒数日文件读不了，未读取")
                    else {
                    val lines = allLines.filter { "|" in it }
                    val malformed = allLines.count {
                        it.isNotBlank() && "|" !in it }
                    if (lines.isEmpty()) ToolResult(true,
                        "还没有倒数日，如「倒数日 2027-01-01 元旦」" +
                            if (malformed > 0)
                                "（另有 " + malformed +
                                    " 行格式不对的旧记录没显示，也没删）"
                            else "")
                    else {
                        val today = java.time.LocalDate.now()
                        val shown = lines.mapNotNull { line ->
                            val parts = line.split("|", limit = 2)
                            runCatching {
                                val d = java.time.LocalDate.parse(parts[0])
                                val days = java.time.temporal.ChronoUnit
                                    .DAYS.between(today, d)
                                parts[1] + "（" + parts[0] + "）" + when {
                                    days > 0 -> "还有 " + days + " 天"
                                    days == 0L -> "就是今天"
                                    else -> "已过 " + (-days) + " 天"
                                }
                            }.getOrNull()
                        }
                        if (shown.isEmpty()) ToolResult(false,
                            "倒数日记录格式不对，读不出来（原文件没动）")
                        else ToolResult(true, shown.joinToString("\n") +
                            (if (shown.size < lines.size)
                                "\n（有 " + (lines.size - shown.size) +
                                    " 条日期格式不对没显示，也没删）"
                            else "") +
                            if (malformed > 0)
                                "\n（另有 " + malformed +
                                    " 行格式不对的旧记录没显示，也没删）"
                            else "")
                    }
                    }
                }
            })),
            pack("texttools", "文本工具", listOf(
                SimpleTool("字数统计", "word_count", "统计字数/行数",
                    listOf("字数统计", "数一下字数"), Risk.SAFE) { _, t ->
                    val body = t.replace("字数统计", "").replace("数一下字数", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "把文字发我")
                    else ToolResult(true, "共 " + body.length + " 字，" +
                        body.lines().size + " 行，不含空格 " +
                        body.count { !it.isWhitespace() } + " 字")
                },
                SimpleTool("随机密码", "random_password",
                    "生成随机密码并复制到剪贴板（不在聊天里显示明文）",
                    listOf("随机密码", "生成密码")) { ctx, t ->
                    val len = Regex("(\\d{1,2})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()?.coerceIn(8, 32) ?: 16
                    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz" +
                        "23456789!@#%*+-"
                    val rnd = java.security.SecureRandom()
                    val pwd = buildString {
                        repeat(len) { append(chars[rnd.nextInt(chars.length)]) }
                    }
                    // 明文不进聊天历史/备份,只进剪贴板，并回读核对
                    if (clipboardWriteVerified(ctx, pwd))
                        ToolResult(true, "随机密码已生成并复制到剪贴板（" +
                            len + " 位，已回读核对，粘贴使用；" +
                            "不在聊天里显示）")
                    else ToolResult(false,
                        "随机密码已生成并尝试复制，但回读剪贴板对不上，" +
                            "不能确认剪贴板里就是它；先粘贴看看，" +
                            "不对就重新生成（明文不在聊天里显示）")
                },
                SimpleTool("随机数", "random_number", "抽一个随机数/掷骰子",
                    listOf("随机数", "掷骰子", "抽个号"), Risk.SAFE) { _, t ->
                    val max = Regex("(\\d{1,6})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()?.coerceIn(2, 100000) ?: 6
                    val v = java.security.SecureRandom().nextInt(max) + 1
                    ToolResult(true, "1 到 " + max + " 抽中：" + v)
                })),
            pack("quickopen", "快捷打开", listOf(
                SimpleTool("打开相机", "open_camera", "打开相机拍照",
                    listOf("打开相机", "拍照")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(
                            android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开相机")
                    } catch (_: Exception) { ToolResult(false, "相机打不开") }
                },
                SimpleTool("打开相册", "open_gallery", "打开相册看照片",
                    listOf("打开相册", "看相册")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW,
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开相册")
                    } catch (_: Exception) { ToolResult(false, "相册打不开") }
                },
                SimpleTool("打开下载目录", "open_downloads",
                    "打开系统文件管理器的下载目录",
                    listOf("打开下载目录", "打开文件管理器")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(
                            android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开下载目录")
                    } catch (_: Exception) {
                        ToolResult(false, "文件管理器打不开")
                    }
                })),
            pack("netspeed", "网速测试", listOf(SimpleTool("网速测试", "net_speed",
                "测当前下载速度", listOf("网速测试", "测网速"), Risk.SAFE) { _, _ ->
                try {
                    val req = Request.Builder()
                        .url("https://www.bing.com/favicon.ico")
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val t0 = System.nanoTime()
                    var bytes = 0L
                    // 连下 3 次小文件取总耗时，估个量级，不假装精确实测
                    repeat(3) {
                        sharedHttp.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful)
                                bytes += resp.body?.bytes()?.size ?: 0
                        }
                    }
                    val sec = (System.nanoTime() - t0) / 1e9
                    if (bytes == 0L || sec <= 0) ToolResult(false,
                        "网速没测出来，检查网络")
                    else ToolResult(true, "网络响应约 " +
                        String.format(Locale.CHINA, "%.0f", sec * 1000 / 3) +
                        " 毫秒/次，下载约 " +
                        String.format(Locale.CHINA, "%.1f",
                            bytes * 8 / sec / 1000) + " Kbps（小文件估算）")
                } catch (_: Exception) {
                    ToolResult(false, "网速测试失败，检查网络")
                }
            })),
            pack("deviceinfo", "设备信息", listOf(SimpleTool("设备信息",
                "device_info", "型号、系统版本、屏幕和网络地址",
                listOf("设备信息", "手机型号", "安卓版本"), Risk.SAFE) { ctx, _ ->
                val dm = ctx.resources.displayMetrics
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager
                val ip = runCatching {
                    val props = cm.getLinkProperties(cm.activeNetwork)
                    props?.linkAddresses?.firstOrNull {
                        it.address is java.net.Inet4Address
                    }?.address?.hostAddress
                }.getOrNull().orEmpty()
                ToolResult(true, Build.MANUFACTURER + " " + Build.MODEL +
                    "，Android " + Build.VERSION.RELEASE + "（API " +
                    Build.VERSION.SDK_INT + "），屏幕 " + dm.widthPixels +
                    "×" + dm.heightPixels +
                    (if (ip.isNotEmpty()) "，IP " + ip else ""))
            })),
            // 生态补齐批次：日常真好用、真实现、失败明说，不新增权限/依赖；
            // 存储沿用随手记/记账的文件方式（filesDir 文本），不改 Store 结构
            pack("todo", "待办清单", listOf(SimpleTool("待办清单", "todo_list",
                "加待办/看清单/完成/删除待办",
                listOf("加待办", "待办清单", "看待办", "完成待办", "删除待办")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "todo.txt")
                val rawLines = readLinesOrNull(f)
                    ?: return@action ToolResult(false,
                        "待办文件读不了，未改动（没动原文件）")
                val malformed = rawLines.count {
                    it.isNotBlank() && "|" !in it }
                fun save(list: List<Pair<String, String>>): Boolean {
                    // 格式不对的旧行原样保留在文件尾，不顺手清掉
                    val kept = rawLines.filter {
                        it.isNotBlank() && "|" !in it }
                    return atomicWriteText(f,
                        (list.map { it.first + "|" + it.second } + kept)
                            .joinToString("\n") +
                            if (list.isEmpty() && kept.isEmpty()) ""
                            else "\n")
                }
                val items = rawLines.filter { "|" in it }.map {
                    it.substringBefore("|") to it.substringAfter("|")
                }.toMutableList()
                fun pick(arg: String): Int =
                    pickUniqueIndex(items.map { it.second }, arg)
                when {
                    "完成待办" in t || "删除待办" in t -> {
                        val arg = t.replace("完成待办", "").replace("删除待办", "")
                            .trim().trim('：', ':', ' ', '第', '条')
                        if (arg.isEmpty()) return@action ToolResult(false,
                            "说清哪一条，如「完成待办1」或「删除待办 买菜」")
                        val i = pick(arg)
                        if (i == -2) return@action ToolResult(false,
                            "有几条待办都对上「" + arg + "」：" +
                                items.mapIndexed { idx, it ->
                                    (idx + 1).toString() + "." + it.second
                                }.filter { arg in it }
                                    .joinToString("、") +
                                "，分不清哪条，未改动；说编号，如「删除待办1」")
                        if (i < 0) return@action ToolResult(false,
                            "没找到这条待办，未改动")
                        if ("删除" in t) {
                            val gone = items.removeAt(i).second
                            if (save(items))
                                ToolResult(true, "已删除待办：" + gone)
                            else ToolResult(false,
                                "删除待办没存上，原清单没动")
                        } else {
                            items[i] = "1" to items[i].second
                            if (save(items))
                                ToolResult(true, "已完成：" + items[i].second)
                            else ToolResult(false,
                                "完成待办没存上，原清单没动")
                        }
                    }
                    "加待办" in t -> {
                        val rawBody = t.replace("加待办", "").trim()
                            .trim('：', ':', ' ').replace("|", " ")
                        val body = rawBody.take(120)
                        if (body.isEmpty()) ToolResult(false,
                            "说清待办，如「加待办 明天交电费」")
                        else {
                            items += "0" to body
                            if (save(items))
                                ToolResult(true, "已加待办（第" + items.size +
                                    "条）：" + body +
                                    if (rawBody.length > 120)
                                        "（太长，只存前120字）" else "")
                            else ToolResult(false,
                                "待办没存上，原清单没动")
                        }
                    }
                    else -> if (items.isEmpty()) ToolResult(true,
                        "待办清单是空的，如「加待办 明天交电费」" +
                            if (malformed > 0)
                                "（另有 " + malformed +
                                    " 行格式不对的旧记录没显示，也没删）"
                            else "")
                    else ToolResult(true, "待办清单：\n" + items.mapIndexed { i, it ->
                        (i + 1).toString() + ". " +
                            (if (it.first == "1") "☑ " else "☐ ") + it.second
                    }.joinToString("\n") +
                        if (malformed > 0)
                            "\n（另有 " + malformed +
                                " 行格式不对的旧记录没显示，也没删）"
                        else "")
                }
            })),
            pack("habit", "习惯打卡", listOf(SimpleTool("习惯打卡", "habit_check",
                "给习惯打卡/看连续天数", listOf("打卡", "看打卡记录")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "habit.txt")
                val rawLines = readLinesOrNull(f)
                    ?: return@action ToolResult(false,
                        "打卡文件读不了，未改动（没动原文件）")
                val malformed = rawLines.count {
                    it.isNotBlank() && "|" !in it }
                val map = LinkedHashMap<String, MutableSet<String>>()
                rawLines.filter { "|" in it }.forEach {
                    map[it.substringBefore("|")] = it.substringAfter("|")
                        .split(",").filter { d -> d.isNotBlank() }.toMutableSet()
                }
                fun save(): Boolean {
                    val kept = rawLines.filter {
                        it.isNotBlank() && "|" !in it }
                    return atomicWriteText(f,
                        (map.entries.map {
                            it.key + "|" + it.value.sorted().joinToString(",")
                        } + kept).joinToString("\n") +
                            if (map.isEmpty() && kept.isEmpty()) "" else "\n")
                }
                val today = java.time.LocalDate.now()
                fun streak(days: Set<String>): Int {
                    var d = if (today.toString() in days) today
                        else today.minusDays(1)
                    var n = 0
                    while (d.toString() in days) { n++; d = d.minusDays(1) }
                    return n
                }
                if ("看打卡" in t) {
                    if (map.isEmpty()) ToolResult(true,
                        "还没打过卡，如「打卡 跑步」" +
                            if (malformed > 0)
                                "（另有 " + malformed +
                                    " 行格式不对的旧记录没显示，也没删）"
                            else "")
                    else ToolResult(true, map.entries.joinToString("\n") {
                        it.key + "：共打卡 " + it.value.size + " 天，连续 " +
                            streak(it.value) + " 天" +
                            if (today.toString() in it.value) "，今天已打"
                            else "，今天还没打"
                    } + if (malformed > 0)
                        "\n（另有 " + malformed +
                            " 行格式不对的旧记录没显示，也没删）" else "")
                } else {
                    val rawName = t.replace("打卡", "").trim()
                        .trim('：', ':', ' ').replace("|", " ")
                    val name = rawName.take(30)
                    if (name.isEmpty()) ToolResult(false,
                        "说清打什么卡，如「打卡 跑步」")
                    else {
                        val days = map.getOrPut(name) { mutableSetOf() }
                        if (today.toString() in days) ToolResult(true,
                            name + "今天已经打过卡了，连续 " + streak(days) + " 天")
                        else {
                            days += today.toString()
                            if (save()) ToolResult(true,
                                name + "打卡成功，连续 " + streak(days) +
                                    " 天，共 " + days.size + " 天" +
                                    if (rawName.length > 30)
                                        "（名字太长，只存前30字）" else "")
                            else ToolResult(false,
                                "打卡没存上，原记录没动")
                        }
                    }
                }
            })),
            pack("translate", "翻译文本", listOf(SimpleTool("翻译文本",
                "translate_text", "把文字译成中文/英文（用已配智谱免费模型）",
                listOf("翻译成中文", "翻译成英文", "翻译一下", "翻译这段"))
            action@{ ctx, t ->
                val ba = Regex("^把(.+)翻译成(中文|英文|日文|韩文)$")
                    .matchEntire(t.trim())
                val body = (ba?.groupValues?.get(1) ?: t
                    .replace("翻译成中文", "").replace("翻译成英文", "")
                    .replace("翻译一下", "").replace("翻译这段", "")
                    .replace("翻译", ""))
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) return@action ToolResult(false,
                    "把要翻译的文字发我，如「翻译一下 hello」")
                val han = body.count { it in '\u4e00'..'\u9fff' }
                val target = when {
                    "翻译成英文" in t -> "英文"
                    "翻译成中文" in t -> "简体中文"
                    "翻译成日文" in t -> "日文"
                    "翻译成韩文" in t -> "韩文"
                    han * 2 > body.length -> "英文"
                    else -> "简体中文"
                }
                // 复用圈选翻译的取配置方式：优先已配智谱档案，不外泄密钥
                val store = Store(ctx)
                val zhipu = store.profiles().firstOrNull {
                    HostGuard.isZhipu(it.baseUrl) &&
                        store.profileApiKey(it.id).isNotBlank()
                }
                val base: String; val key: String
                if (zhipu != null) {
                    base = zhipu.baseUrl; key = store.profileApiKey(zhipu.id)
                } else if (HostGuard.isZhipu(store.baseUrl) &&
                    store.apiKey.isNotBlank()) {
                    base = store.baseUrl; key = store.apiKey
                } else return@action ToolResult(false,
                    "还没配智谱密钥：去模型配置填智谱免费密钥后再翻译，未发送")
                if (!HostGuard.requireHttpsForKey(
                        com.xlm.aperiolite.data.chatCompletionsUrl(base),
                        key)) {
                    return@action ToolResult(false,
                        HostGuard.KEY_NOT_SENT_TEXT + "，未翻译")
                }
                try {
                    val payload = JSONObject().put("model", "glm-4-flash")
                        .put("temperature", 0.2).put("max_tokens", 2048)
                        .put("messages", JSONArray()
                            .put(JSONObject().put("role", "system").put("content",
                                "你是翻译。把用户文字译成" + target +
                                    "，只输出译文，不要解释、不要加引号。"))
                            .put(JSONObject().put("role", "user")
                                .put("content", body.take(6000))))
                    val req = Request.Builder()
                        .url(com.xlm.aperiolite.data.chatCompletionsUrl(base))
                        .header("Authorization", "Bearer " + key.trim())
                        .post(payload.toString().toRequestBody(
                            "application/json".toMediaType())).build()
                    val (code, resp) = sharedHttp.newCall(req).execute().use {
                        it.code to SharedHttp.limitedTruncate(it, 512 * 1024) }
                    if (code !in 200..299) ToolResult(false, "翻译失败（" + code +
                        "）：" + when (code) {
                            401, 403 -> "智谱密钥不对或没权限，去模型配置检查"
                            429 -> "免费额度太频繁，稍后再试"
                            else -> "智谱服务暂时出问题，稍后再试" })
                    else {
                        val choice = JSONObject(resp)
                            .optJSONArray("choices")?.optJSONObject(0)
                        val out = choice?.optJSONObject("message")
                            ?.optString("content").orEmpty().trim()
                        val inputNote = if (body.length > 6000)
                            "\n（原文 " + body.length +
                                " 字，只译了前6000字，后面没译）" else ""
                        if (out.isEmpty()) ToolResult(false, "翻译失败：模型没返回译文")
                        else if (choice?.optString("finish_reason") ==
                            "length") ToolResult(false,
                            "译文被长度上限截断了，下面只是前半段" +
                                "（" + target + "）：\n" + out + inputNote)
                        else ToolResult(true,
                            "译文（" + target + "）：\n" + out + inputNote)
                    }
                } catch (_: Exception) {
                    ToolResult(false, "翻译失败，检查网络")
                }
            })),
            pack("mediagen", "生成图片视频", listOf(
                SimpleTool("生成图片", "generate_image",
                    "按已配模型能力生成图片，显示在对话里并存相册（确认后，可能扣额度）",
                    listOf("生成图片", "生成一张图", "生成图", "画一张", "画一幅",
                        "画一个", "画一只", "画只", "画个", "帮我画", "生图",
                        "做一张图", "做张图", "来一张图", "生成壁纸", "画壁纸"),
                    describeFn = { t ->
                        val prompt = mediaGenPrompt(t, false)
                        val route = com.xlm.aperiolite.core.MediaGen
                            .pickRoute(store, false)
                        when {
                            prompt.isEmpty() ->
                                "还没说清画什么，未生成。说「生成图片 一只猫在窗边」" +
                                    "（可带竖版/横版/壁纸）"
                            route == null ->
                                com.xlm.aperiolite.core.MediaGen.noRouteText(false)
                            else -> com.xlm.aperiolite.core.MediaGen
                                .describe(route, false, prompt)
                        }
                    }) { ctx, t ->
                    val prompt = mediaGenPrompt(t, false)
                    if (prompt.isEmpty()) ToolResult(false,
                        "说清画什么，如「生成图片 一只猫在窗边」")
                    else com.xlm.aperiolite.core.MediaGen
                        .generate(ctx, false, prompt)
                        .let { ToolResult(it.ok, it.text) }
                },
                SimpleTool("生成视频", "generate_video",
                    "按已配模型能力生成视频存相册（确认后，可能扣额度；可停可续）",
                    listOf("生成视频", "生成一段视频", "生成短视频", "做个视频",
                        "做一段视频", "做条视频", "拍个视频", "拍一段视频",
                        "生视频"),
                    describeFn = { t ->
                        val prompt = mediaGenPrompt(t, true)
                        val pending = com.xlm.aperiolite.core.MediaGen
                            .pendingText(store.appContext())
                        val route = com.xlm.aperiolite.core.MediaGen
                            .pickRoute(store, true)
                        when {
                            pending.isNotEmpty() -> pending +
                                "\n确认后接着等这条，不新建、不重复扣费。"
                            prompt.isEmpty() ->
                                "还没说清拍什么，未生成。说「生成视频 海边日落」" +
                                    "（可带竖版/横版/几秒）"
                            route == null ->
                                com.xlm.aperiolite.core.MediaGen.noRouteText(true)
                            else -> com.xlm.aperiolite.core.MediaGen
                                .describe(route, true, prompt)
                        }
                    }) { ctx, t ->
                    val prompt = mediaGenPrompt(t, true)
                    if (prompt.isEmpty() &&
                        com.xlm.aperiolite.core.MediaGen
                            .pendingText(ctx).isEmpty())
                        ToolResult(false,
                            "说清拍什么，如「生成视频 海边日落，海浪拍岸」")
                    else com.xlm.aperiolite.core.MediaGen
                        .generate(ctx, true, prompt)
                        .let { ToolResult(it.ok, it.text) }
                },
                SimpleTool("继续生成视频", "resume_video",
                    "接着等上次没等完的视频任务，不重复提交扣费",
                    listOf("继续生成视频", "查看生成视频", "视频生成好了吗",
                        "视频好了吗", "接着生成视频"),
                    Risk.SAFE,
                    describeFn = {
                        com.xlm.aperiolite.core.MediaGen
                            .pendingText(store.appContext())
                            .ifEmpty { "没有正在生成的视频" }
                    }) { ctx, _ ->
                    com.xlm.aperiolite.core.MediaGen.resumePending(ctx)
                        .let { ToolResult(it.ok, it.text) }
                })),
            pack("currency", "汇率换算", listOf(SimpleTool("汇率换算",
                "currency_convert", "实时汇率换算（公开免密钥接口）",
                listOf("汇率", "美元换", "人民币换", "日元换", "欧元换",
                    "港币换", "英镑换", "韩元换"), Risk.SAFE) action@{ _, t ->
                val names = listOf("人民币" to "CNY", "美元" to "USD",
                    "日元" to "JPY", "欧元" to "EUR", "港币" to "HKD",
                    "英镑" to "GBP", "韩元" to "KRW", "澳元" to "AUD",
                    "加元" to "CAD", "泰铢" to "THB", "新台币" to "TWD",
                    "卢布" to "RUB", "越南盾" to "VND")
                val found = names.filter { it.first in t }
                    .sortedBy { t.indexOf(it.first) }
                val amount = Regex("(\\d+(?:\\.\\d+)?)").find(t)
                    ?.groupValues?.get(1)?.toDoubleOrNull() ?: 1.0
                if (found.isEmpty()) return@action ToolResult(false,
                    "说清币种，如「100美元换人民币」或「美元汇率」")
                val from = found[0].second
                val to = when {
                    found.size > 1 -> found[1].second
                    from == "CNY" -> "USD"
                    else -> "CNY"
                }
                if (from == to) return@action ToolResult(false,
                    "两个币种一样，不用换算")
                fun fmt(v: Double) = if (v >= 100)
                    String.format(Locale.CHINA, "%.2f", v)
                else String.format(Locale.CHINA, "%.4f", v)
                    .trimEnd('0').trimEnd('.')
                // 主接口免密钥；挂了换备用接口，都挂明说，不拿旧价假装
                var rate: Double? = null; var dateNote = ""
                try {
                    val req = Request.Builder()
                        .url("https://open.er-api.com/v6/latest/" + from)
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val (ok, body) = sharedHttp.newCall(req).execute().use {
                        it.isSuccessful to SharedHttp.limitedTruncate(it, 256 * 1024) }
                    if (ok) {
                        val j = JSONObject(body)
                        rate = j.optJSONObject("rates")?.optDouble(to)
                            ?.takeIf { it > 0 }
                        dateNote = j.optString("time_last_update_utc")
                            .take(16)
                    }
                } catch (_: Exception) { }
                if (rate == null) try {
                    val req = Request.Builder()
                        .url("https://api.frankfurter.app/latest?from=" + from +
                            "&to=" + to)
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val (ok, body) = sharedHttp.newCall(req).execute().use {
                        it.isSuccessful to SharedHttp.limitedTruncate(it, 256 * 1024) }
                    if (ok) {
                        val j = JSONObject(body)
                        rate = j.optJSONObject("rates")?.optDouble(to)
                            ?.takeIf { it > 0 }
                        dateNote = j.optString("date")
                    }
                } catch (_: Exception) { }
                val r = rate ?: return@action ToolResult(false,
                    "汇率没查到（接口没响应或离线），未换算，联网后再试")
                ToolResult(true, fmt(amount) + " " + from + " ≈ " +
                    fmt(amount * r) + " " + to + "（1 " + from + " = " +
                    fmt(r) + " " + to +
                    (if (dateNote.isNotEmpty()) "，接口更新 " + dateNote else "") +
                    "；银行实际价以柜台为准）")
            })),
            pack("calendarinfo", "农历假期", listOf(
                SimpleTool("农历日期", "lunar_date", "查今天或某天的农历",
                    listOf("今天农历", "农历几号", "查农历", "农历日期"),
                    Risk.SAFE) { _, t ->
                    try {
                        val dm = Regex("(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})")
                            .find(t)
                        val date = if (dm != null) java.time.LocalDate.of(
                            dm.groupValues[1].toInt(), dm.groupValues[2].toInt(),
                            dm.groupValues[3].toInt())
                        else java.time.LocalDate.now()
                        val cc = android.icu.util.ChineseCalendar()
                        cc.timeInMillis = date.atStartOfDay(
                            java.time.ZoneId.systemDefault()).toInstant()
                            .toEpochMilli()
                        val month = cc.get(android.icu.util.ChineseCalendar.MONTH)
                        val day = cc.get(
                            android.icu.util.ChineseCalendar.DAY_OF_MONTH)
                        val leap = cc.get(
                            android.icu.util.ChineseCalendar.IS_LEAP_MONTH) == 1
                        val year = cc.get(
                            android.icu.util.ChineseCalendar.EXTENDED_YEAR) - 2637
                        val months = listOf("正", "二", "三", "四", "五", "六",
                            "七", "八", "九", "十", "冬", "腊")
                        val days = listOf("初一", "初二", "初三", "初四", "初五",
                            "初六", "初七", "初八", "初九", "初十", "十一", "十二",
                            "十三", "十四", "十五", "十六", "十七", "十八", "十九",
                            "二十", "廿一", "廿二", "廿三", "廿四", "廿五", "廿六",
                            "廿七", "廿八", "廿九", "三十")
                        val stems = "甲乙丙丁戊己庚辛壬癸"
                        val branches = "子丑寅卯辰巳午未申酉戌亥"
                        val zodiac = listOf("鼠", "牛", "虎", "兔", "龙", "蛇",
                            "马", "羊", "猴", "鸡", "狗", "猪")
                        val idx = ((year - 4) % 60 + 60) % 60
                        ToolResult(true, date.toString() + " 农历" +
                            stems[idx % 10] + branches[idx % 12] + "年（" +
                            zodiac[idx % 12] + "年）" +
                            (if (leap) "闰" else "") + months[month] + "月" +
                            days[(day - 1).coerceIn(0, 29)])
                    } catch (_: Exception) {
                        ToolResult(false, "农历没算出来，日期如「查农历 2026-12-16」")
                    }
                },
                SimpleTool("节假日倒数", "holiday_countdown",
                    "下一个法定假期还有几天（内置2026年官方安排）",
                    listOf("节假日", "下个假期", "法定假日", "假期还有几天"),
                    Risk.SAFE) { _, _ ->
                    // 2026 年为国务院办公厅公布安排；2027 只列固定日期，
                    // 调休未公布，明说以官方为准，不编造
                    val table = listOf(
                        Triple("元旦", "2026-01-01", "2026-01-03"),
                        Triple("春节", "2026-02-15", "2026-02-23"),
                        Triple("清明节", "2026-04-04", "2026-04-06"),
                        Triple("劳动节", "2026-05-01", "2026-05-05"),
                        Triple("端午节", "2026-06-19", "2026-06-21"),
                        Triple("中秋节", "2026-09-25", "2026-09-27"),
                        Triple("国庆节", "2026-10-01", "2026-10-07"),
                        Triple("元旦（2027，调休未公布）", "2027-01-01", "2027-01-01"),
                        Triple("劳动节（2027，调休未公布）", "2027-05-01", "2027-05-01"),
                        Triple("国庆节（2027，调休未公布）", "2027-10-01", "2027-10-01"))
                    val today = java.time.LocalDate.now()
                    val cur = table.firstOrNull {
                        !today.isBefore(java.time.LocalDate.parse(it.second)) &&
                            !today.isAfter(java.time.LocalDate.parse(it.third)) }
                    val next = table.firstOrNull {
                        java.time.LocalDate.parse(it.second).isAfter(today) }
                    when {
                        cur != null -> ToolResult(true, "正在放" + cur.first +
                            "假（" + cur.second + " 至 " + cur.third + "）" +
                            if (next != null) "；下个假期" + next.first + " " +
                                next.second + "，还有 " +
                                java.time.temporal.ChronoUnit.DAYS.between(
                                    today, java.time.LocalDate.parse(next.second)) +
                                " 天" else "")
                        next != null -> ToolResult(true, "下个假期是" + next.first +
                            "，" + next.second + " 开始，还有 " +
                            java.time.temporal.ChronoUnit.DAYS.between(
                                today, java.time.LocalDate.parse(next.second)) +
                            " 天（放假至 " + next.third + "）")
                        else -> ToolResult(false,
                            "内置假期表已过期（只到2027年固定日期），以官方公布为准")
                    }
                })),
            pack("imagezip", "图片压缩", listOf(SimpleTool("压缩图片",
                "image_compress", "把最近一张照片压缩成 JPG 存到相册 Aperio 文件夹",
                listOf("压缩图片", "图片压缩", "图片转jpg", "图片转JPG"))
            action@{ ctx, t ->
                val kw = t.replace("压缩图片", "").replace("图片压缩", "")
                    .replace("图片转jpg", "").replace("图片转JPG", "")
                    .trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                var unreadable = 0
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles()
                    if (kids == null) { unreadable++; return }
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp") &&
                            (kw.isEmpty() || kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2 &&
                            f.name != "Aperio") scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, when {
                        !readable ->
                            "读不了照片目录：去设置→权限开「文件访问」再试，未压缩"
                        unreadable > 0 ->
                            "有 " + unreadable + " 处照片目录读不了，没扫全，" +
                                "不能确定有没有图片，未压缩"
                        else -> "没找到图片" +
                            (if (kw.isNotEmpty()) "（带「" + kw + "」）" else "") +
                            "（只扫了相册/DCIM/下载目录前几层）"
                    })
                try {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                    if (bounds.outWidth <= 0) return@action ToolResult(false,
                        "这张图片读不出来：" + src.name)
                    var sample = 1
                    while (bounds.outWidth / sample > 1920 ||
                        bounds.outHeight / sample > 1920) sample *= 2
                    val opts = android.graphics.BitmapFactory.Options()
                        .apply { inSampleSize = sample }
                    var bmp = android.graphics.BitmapFactory
                        .decodeFile(src.path, opts)
                        ?: return@action ToolResult(false,
                            "这张图片解码失败：" + src.name)
                    val scale = 1920f / maxOf(bmp.width, bmp.height)
                    if (scale < 1f) {
                        val scaled = android.graphics.Bitmap
                            .createScaledBitmap(bmp,
                                (bmp.width * scale).toInt().coerceAtLeast(1),
                                (bmp.height * scale).toInt().coerceAtLeast(1),
                                true)
                        if (scaled !== bmp) { bmp.recycle(); bmp = scaled }
                    }
                    val out = java.io.ByteArrayOutputStream()
                    val compressed = bmp.compress(
                        android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                    val w = bmp.width; val h = bmp.height; bmp.recycle()
                    if (!compressed || out.size() == 0)
                        throw IllegalStateException("compress")
                    val name = "压缩-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".jpg"
                    val saved = saveBytesPublic(ctx,
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_PICTURES, "Aperio", name,
                        "image/jpeg", out.toByteArray())
                    ToolResult(true, "已压缩 " + src.name + "（" +
                        (src.length() / 1024) + "KB）→ " + saved.name + "（" +
                        (saved.size / 1024) + "KB，" + w + "×" + h +
                        "），在相册 Aperio 文件夹，已回读核对" +
                        if (unreadable > 0)
                            "（另有 " + unreadable +
                                " 处目录读不了，只在能读的目录里找的）"
                        else "")
                } catch (_: Exception) {
                    ToolResult(false, "图片压缩失败，未保存")
                }
            })),
            pack("usagestats", "应用时长", listOf(SimpleTool("应用使用时长",
                "app_usage", "今天各应用用了多久（需开使用情况访问）",
                listOf("应用使用时长", "屏幕使用时间", "今天玩手机多久",
                    "使用时长统计"), Risk.SAFE) { ctx, _ ->
                try {
                    val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE)
                        as android.app.usage.UsageStatsManager
                    val cal = java.util.Calendar.getInstance().apply {
                        set(java.util.Calendar.HOUR_OF_DAY, 0)
                        set(java.util.Calendar.MINUTE, 0)
                        set(java.util.Calendar.SECOND, 0)
                    }
                    val stats = usm.queryUsageStats(
                        android.app.usage.UsageStatsManager.INTERVAL_DAILY,
                        cal.timeInMillis, System.currentTimeMillis())
                    val byPkg = stats.filter {
                        it.totalTimeInForeground > 60_000 &&
                            it.packageName != ctx.packageName
                    }.groupBy { it.packageName }
                        .mapValues { e -> e.value.sumOf {
                            it.totalTimeInForeground } }
                        .entries.sortedByDescending { it.value }.take(8)
                    if (byPkg.isEmpty()) ToolResult(false,
                        "查不到使用时长：去系统设置→应用→特殊应用权限→" +
                            "使用情况访问，给 Aperio 打开再试")
                    else {
                        fun fmt(ms: Long): String {
                            val m = ms / 60000
                            return if (m >= 60) (m / 60).toString() + "小时" +
                                (m % 60) + "分钟" else m.toString() + "分钟"
                        }
                        val pm = ctx.packageManager
                        val total = byPkg.sumOf { it.value }
                        ToolResult(true, "今天屏幕使用约 " + fmt(total) +
                            "（前8个应用合计）：\n" + byPkg.joinToString("\n") {
                            val label = runCatching {
                                pm.getApplicationLabel(
                                    pm.getApplicationInfo(it.key, 0)).toString()
                            }.getOrDefault(it.key)
                            label + " " + fmt(it.value) })
                    }
                } catch (_: Exception) {
                    ToolResult(false, "使用时长查不了，检查使用情况访问权限")
                }
            })),
            pack("netinfo", "网络蓝牙信息", listOf(
                SimpleTool("WiFi信息", "wifi_info", "当前网络类型/IP/WiFi速率",
                    listOf("WiFi信息", "wifi信息", "连的什么网", "网络信息"),
                    Risk.SAFE) { ctx, _ ->
                    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                        as ConnectivityManager
                    val caps = runCatching {
                        cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
                    if (caps == null) ToolResult(true, "现在没联网")
                    else {
                        val type = when {
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                            else -> "已联网"
                        }
                        val ip = runCatching {
                            cm.getLinkProperties(cm.activeNetwork)
                                ?.linkAddresses?.firstOrNull {
                                    it.address is java.net.Inet4Address }
                                ?.address?.hostAddress }.getOrNull().orEmpty()
                        var extra = ""
                        if (type == "WiFi") {
                            val wm = ctx.applicationContext.getSystemService(
                                Context.WIFI_SERVICE)
                                as android.net.wifi.WifiManager
                            @Suppress("DEPRECATION")
                            val info = runCatching { wm.connectionInfo }
                                .getOrNull()
                            val ssid = info?.ssid?.trim('"').orEmpty()
                            extra = if (ssid.isNotEmpty() &&
                                ssid != "<unknown ssid>") "，名称 " + ssid
                            else "，名称系统不给（要定位权限，本应用没要）"
                            if (info != null && info.linkSpeed > 0)
                                extra += "，速率 " + info.linkSpeed + "Mbps"
                        }
                        ToolResult(true, "当前网络 " + type + extra +
                            if (ip.isNotEmpty()) "，IP " + ip else "")
                    }
                },
                SimpleTool("蓝牙设备", "bluetooth_devices",
                    "蓝牙开没开、已配对设备",
                    listOf("蓝牙设备", "蓝牙连了什么", "已配对蓝牙"),
                    Risk.SAFE) { ctx, _ ->
                    val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE)
                        as? android.bluetooth.BluetoothManager
                    val adapter = bm?.adapter
                    when {
                        adapter == null -> ToolResult(false, "这台手机没蓝牙")
                        !adapter.isEnabled -> ToolResult(true, "蓝牙现在关着")
                        else -> try {
                            val bonded = adapter.bondedDevices.orEmpty()
                            if (bonded.isEmpty()) ToolResult(true,
                                "蓝牙开着，没有已配对设备")
                            else ToolResult(true, "蓝牙开着，已配对 " +
                                bonded.size + " 个：\n" +
                                bonded.joinToString("\n") {
                                    runCatching { it.name }.getOrNull()
                                        .orEmpty().ifEmpty { it.address } })
                        } catch (_: SecurityException) {
                            ToolResult(false,
                                "系统不让读配对列表（蓝牙权限没给），只知道蓝牙开着")
                        }
                    }
                })),
            pack("bookmarks", "网址收藏", listOf(SimpleTool("网址收藏",
                "bookmarks", "收藏网址/看收藏/打开收藏",
                listOf("收藏网址", "我的网址收藏", "打开收藏网址",
                    "删网址收藏")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "bookmarks.txt")
                val rawLines = readLinesOrNull(f)
                    ?: return@action ToolResult(false,
                        "收藏文件读不了，未改动（没动原文件）")
                val malformed = rawLines.count {
                    it.isNotBlank() && "|" !in it }
                fun save(list: List<Pair<String, String>>): Boolean {
                    val kept = rawLines.filter {
                        it.isNotBlank() && "|" !in it }
                    return atomicWriteText(f,
                        (list.map { it.first + "|" + it.second } + kept)
                            .joinToString("\n") +
                            if (list.isEmpty() && kept.isEmpty()) ""
                            else "\n")
                }
                val items = rawLines.filter { "|" in it }.map {
                    it.substringBefore("|") to it.substringAfter("|")
                }.toMutableList()
                fun pick(arg: String): Int =
                    pickUniqueIndex(items.map { it.first }, arg)
                when {
                    "打开收藏网址" in t -> {
                        val arg = t.replace("打开收藏网址", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i == -2) ToolResult(false,
                            "有几个收藏都对上「" + arg +
                                "」，分不清打开哪个，未打开；" +
                                "先说「我的网址收藏」看编号")
                        else if (i < 0) ToolResult(false,
                            "没找到这个收藏，先说「我的网址收藏」看编号")
                        else openUrl(ctx, items[i].second,
                            "已打开收藏「" + items[i].first + "」",
                            "收藏链接打不开，未执行")
                    }
                    "删网址收藏" in t -> {
                        val arg = t.replace("删网址收藏", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i == -2) ToolResult(false,
                            "有几个收藏都对上「" + arg +
                                "」，分不清删哪个，未删；" +
                                "先说「我的网址收藏」看编号，说编号删")
                        else if (i < 0) ToolResult(false, "没找到这个收藏，未删")
                        else {
                            val gone = items.removeAt(i).first
                            if (save(items))
                                ToolResult(true, "已删收藏：" + gone)
                            else ToolResult(false,
                                "删收藏没存上，原收藏没动")
                        }
                    }
                    "收藏网址" in t && "我的" !in t -> {
                        val rest = t.replace("收藏网址", "").trim()
                            .trim('：', ':', ' ')
                        val url = Regex("https?://[^\\s，。）)】》\"']+")
                            .find(rest)?.value.orEmpty()
                        if (url.isEmpty()) ToolResult(false,
                            "把链接发我，如「收藏网址 官网 https://…」")
                        else {
                            val name = rest.replace(url, "").trim()
                                .replace("|", " ").take(30)
                                .ifEmpty { runCatching {
                                    java.net.URI(url).host.orEmpty() }
                                    .getOrDefault("网址") }
                            items.removeAll { it.second == url }
                            items += name to url
                            if (save(items))
                                ToolResult(true, "已收藏「" + name + "」" + url)
                            else ToolResult(false,
                                "收藏没存上，原收藏没动")
                        }
                    }
                    else -> if (items.isEmpty()) ToolResult(true,
                        "还没收藏网址，如「收藏网址 官网 https://…」" +
                            if (malformed > 0)
                                "（另有 " + malformed +
                                    " 行格式不对的旧记录没显示，也没删）"
                            else "")
                    else ToolResult(true, "网址收藏：\n" +
                        items.mapIndexed { i, it ->
                            (i + 1).toString() + ". " + it.first + " " + it.second
                        }.joinToString("\n") +
                        if (malformed > 0)
                            "\n（另有 " + malformed +
                                " 行格式不对的旧记录没显示，也没删）"
                        else "")
                }
            })),
            pack("quickreply", "快捷回复", listOf(SimpleTool("快捷回复",
                "quick_reply", "存常用回复模板，一句话复制到剪贴板",
                listOf("存回复模板", "我的回复模板", "快捷回复",
                    "删回复模板")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "quick-reply.txt")
                val rawLines = readLinesOrNull(f)
                    ?: return@action ToolResult(false,
                        "回复模板文件读不了，未改动（没动原文件）")
                val malformed = rawLines.count {
                    it.isNotBlank() && "|" !in it }
                fun save(list: List<Pair<String, String>>): Boolean {
                    val kept = rawLines.filter {
                        it.isNotBlank() && "|" !in it }
                    return atomicWriteText(f,
                        (list.map { it.first + "|" + it.second } + kept)
                            .joinToString("\n") +
                            if (list.isEmpty() && kept.isEmpty()) ""
                            else "\n")
                }
                val items = rawLines.filter { "|" in it }.map {
                    it.substringBefore("|") to it.substringAfter("|")
                }.toMutableList()
                fun pick(arg: String): Int =
                    pickUniqueIndex(items.map { it.first }, arg)
                when {
                    "存回复模板" in t -> {
                        val rest = t.replace("存回复模板", "").trim()
                            .trim('：', ':', ' ')
                        val sep = rest.indexOfFirst { it in "：: " }
                        if (sep <= 0) ToolResult(false,
                            "这样存：「存回复模板 地址：我家在…」")
                        else {
                            val name = rest.substring(0, sep).trim()
                                .replace("|", " ").take(20)
                            val body = rest.substring(sep + 1).trim()
                                .replace("|", " ").replace("\n", " ")
                                .take(500)
                            if (body.isEmpty()) ToolResult(false,
                                "模板内容是空的，未存")
                            else {
                                items.removeAll { it.first == name }
                                items += name to body
                                if (save(items)) ToolResult(true,
                                    "已存回复模板「" + name + "」")
                                else ToolResult(false,
                                    "模板没存上，原模板没动")
                            }
                        }
                    }
                    "删回复模板" in t -> {
                        val arg = t.replace("删回复模板", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i == -2) ToolResult(false,
                            "有几个模板都对上「" + arg +
                                "」，分不清删哪个，未删；" +
                                "先说「我的回复模板」看编号，说编号删")
                        else if (i < 0) ToolResult(false, "没找到这个模板，未删")
                        else {
                            val gone = items.removeAt(i).first
                            if (save(items))
                                ToolResult(true, "已删模板：" + gone)
                            else ToolResult(false,
                                "删模板没存上，原模板没动")
                        }
                    }
                    "我的回复模板" in t -> if (items.isEmpty())
                        ToolResult(true, "还没存模板，如「存回复模板 地址：…」" +
                            if (malformed > 0)
                                "（另有 " + malformed +
                                    " 行格式不对的旧记录没显示，也没删）"
                            else "")
                    else ToolResult(true, "回复模板：\n" +
                        items.mapIndexed { i, it ->
                            (i + 1).toString() + ". " + it.first + "：" +
                                it.second.take(40) +
                                if (it.second.length > 40) "…" else ""
                        }.joinToString("\n") +
                        if (malformed > 0)
                            "\n（另有 " + malformed +
                                " 行格式不对的旧记录没显示，也没删）"
                        else "")
                    else -> {
                        val arg = t.replace("快捷回复", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i == -2) ToolResult(false,
                            "有几个模板都对上「" + arg +
                                "」，分不清用哪个，未复制；" +
                                "先说「我的回复模板」看编号")
                        else if (i < 0) ToolResult(false,
                            "没找到这个模板，先说「我的回复模板」看编号")
                        else if (clipboardWriteVerified(ctx, items[i].second))
                            ToolResult(true, "模板「" + items[i].first +
                                "」已复制到剪贴板（已回读核对），" +
                                "去聊天里粘贴发送")
                        else ToolResult(false,
                            "尝试复制模板「" + items[i].first +
                                "」，但回读剪贴板对不上，" +
                                "不能确认复制成功；粘贴看看，不对再试")
                    }
                }
            })),
            pack("textcrypto", "文本加密", listOf(
                SimpleTool("加密文字", "text_encrypt",
                    "用口令加密一段文字（本机 AES，口令丢了找不回）",
                    listOf("加密文字", "加密这段")) { _, t ->
                    val m = Regex("口令[:：]\\s*(\\S+)\\s+内容[:：]\\s*(.+)",
                        RegexOption.DOT_MATCHES_ALL).find(t)
                    if (m == null) ToolResult(false,
                        "这样说：「加密文字 口令：abc 内容：要加密的话」")
                    else try {
                        val salt = ByteArray(16).also {
                            java.security.SecureRandom().nextBytes(it) }
                        val iv = ByteArray(12).also {
                            java.security.SecureRandom().nextBytes(it) }
                        val spec = javax.crypto.spec.PBEKeySpec(
                            m.groupValues[1].toCharArray(), salt, 100_000, 256)
                        val keyBytes = javax.crypto.SecretKeyFactory
                            .getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec).encoded
                        val cipher = javax.crypto.Cipher
                            .getInstance("AES/GCM/NoPadding")
                        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                            javax.crypto.spec.GCMParameterSpec(128, iv))
                        val ct = cipher.doFinal(
                            m.groupValues[2].trim().toByteArray(Charsets.UTF_8))
                        val packed = android.util.Base64.encodeToString(
                            salt + iv + ct, android.util.Base64.NO_WRAP)
                        ToolResult(true, "密文（口令丢了找不回，自己记好口令）：\n" +
                            "AP2ENC1:" + packed)
                    } catch (_: Exception) {
                        ToolResult(false, "加密失败，未生成密文")
                    }
                },
                SimpleTool("解密文字", "text_decrypt",
                    "用口令解密 AP2ENC1 密文",
                    listOf("解密文字", "解密这段")) { _, t ->
                    val m = Regex("口令[:：]\\s*(\\S+)\\s+密文[:：]\\s*(\\S+)")
                        .find(t)
                    if (m == null) ToolResult(false,
                        "这样说：「解密文字 口令：abc 密文：AP2ENC1:…」")
                    else try {
                        val raw = android.util.Base64.decode(
                            m.groupValues[2].removePrefix("AP2ENC1:"),
                            android.util.Base64.NO_WRAP)
                        if (raw.size <= 28) throw IllegalArgumentException("short")
                        val salt = raw.copyOfRange(0, 16)
                        val iv = raw.copyOfRange(16, 28)
                        val ct = raw.copyOfRange(28, raw.size)
                        val spec = javax.crypto.spec.PBEKeySpec(
                            m.groupValues[1].toCharArray(), salt, 100_000, 256)
                        val keyBytes = javax.crypto.SecretKeyFactory
                            .getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec).encoded
                        val cipher = javax.crypto.Cipher
                            .getInstance("AES/GCM/NoPadding")
                        cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                            javax.crypto.spec.GCMParameterSpec(128, iv))
                        ToolResult(true, "原文：\n" + String(
                            cipher.doFinal(ct), Charsets.UTF_8))
                    } catch (_: Exception) {
                        ToolResult(false, "解密失败：口令不对或密文不完整")
                    }
                })),
            pack("filezip", "文件压缩", listOf(
                // 解压放前面：「解压缩文件」含「压缩文件」，先匹配解压
                SimpleTool("解压文件", "file_unzip",
                    "把下载目录里的 zip 解压到同名文件夹",
                    listOf("解压文件", "解压缩文件")) action@{ ctx, t ->
                    val kw = t.replace("解压缩文件", "").replace("解压文件", "")
                        .trim().trim('：', ':', ' ')
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                    val listed = dir.listFiles()
                        ?: return@action ToolResult(false,
                            "读不了下载目录：去设置→权限开「文件访问」再试")
                    val src = listed.filter {
                        it.isFile && it.extension.lowercase() == "zip" &&
                            (kw.isEmpty() || kw.lowercase() in it.name.lowercase())
                    }.maxByOrNull { it.lastModified() }
                        ?: return@action ToolResult(false,
                            "下载目录没找到 zip 文件" +
                                if (kw.isNotEmpty()) "（带「" + kw + "」）" else "")
                    val outDir = File(dir, src.nameWithoutExtension)
                    if (outDir.exists() && !outDir.isDirectory)
                        return@action ToolResult(false,
                            "下载目录里已有同名文件「" + outDir.name +
                                "」，不是文件夹，未解压；先改名或移走它")
                    // 先解到临时文件夹核完，再移入目标：中途失败
                    // 删临时残缺，原有同名文件一个不动
                    val tempDir = File(dir, "." + outDir.name +
                        ".tmp-" + System.nanoTime())
                    try {
                        if (!tempDir.mkdirs())
                            throw IllegalStateException("mkdir")
                        val base = tempDir.canonicalPath
                        var count = 0; var total = 0L
                        java.util.zip.ZipInputStream(
                            java.io.FileInputStream(src)).use { zip ->
                            var e = zip.nextEntry
                            while (e != null) {
                                if (++count > 500)
                                    throw IllegalStateException("too many")
                                val target = File(tempDir, e.name)
                                // 防压缩包路径穿越，不写到文件夹外
                                if (!target.canonicalPath.startsWith(
                                        base + File.separator) &&
                                    target.canonicalPath != base)
                                    throw IllegalStateException("path")
                                if (e.isDirectory) {
                                    if (!target.exists() &&
                                        !target.mkdirs())
                                        throw IllegalStateException("mkdir")
                                } else {
                                    target.parentFile?.mkdirs()
                                    var written = 0L
                                    java.io.FileOutputStream(target).use { out ->
                                        val buf = ByteArray(8192)
                                        while (true) {
                                            val n = zip.read(buf)
                                            if (n < 0) break
                                            total += n; written += n
                                            if (total > 200L * 1024 * 1024)
                                                throw IllegalStateException("big")
                                            out.write(buf, 0, n)
                                        }
                                    }
                                    if (e.size >= 0 && written != e.size)
                                        throw IllegalStateException("size")
                                }
                                zip.closeEntry(); e = zip.nextEntry
                            }
                        }
                        if (count == 0) {
                            tempDir.delete()
                            ToolResult(false,
                                "这个 zip 是空的或已损坏：" + src.name +
                                    "，未解压")
                        } else if (!outDir.exists()) {
                            if (tempDir.renameTo(outDir) &&
                                outDir.isDirectory)
                                ToolResult(true, "已解压 " + src.name +
                                    "（" + count + " 项）到下载目录/" +
                                    outDir.name)
                            else {
                                tempDir.walkBottomUp()
                                    .forEach { runCatching { it.delete() } }
                                ToolResult(false,
                                    "解压内容移入目标文件夹失败，" +
                                        "残缺文件已清理，未解压")
                            }
                        } else {
                            // 目标已存在：逐个移入，同名覆盖要计数明说
                            var moved = 0; var overwritten = 0
                            val failed = mutableListOf<String>()
                            val tempFiles = tempDir.walkTopDown()
                                .filter { it.isFile }.toList()
                            for (tf in tempFiles) {
                                val rel = tf.relativeTo(tempDir).path
                                val target = File(outDir, rel)
                                target.parentFile?.mkdirs()
                                val tfLen = tf.length()
                                val existed = target.exists()
                                val okMove = if (!existed)
                                    runCatching { tf.renameTo(target) }
                                        .getOrDefault(false) &&
                                        target.exists()
                                else {
                                    // 覆盖也走临时+备份换名，失败旧文件还在
                                    val staging = File(
                                        target.parentFile,
                                        "." + target.name + ".tmp-" +
                                            System.nanoTime())
                                    copyVerified(tf, staging) &&
                                        replaceWithTemp(staging, target)
                                            .also {
                                                if (!it) runCatching {
                                                    staging.delete() }
                                            }
                                }
                                if (okMove && target.length() == tfLen) {
                                    moved++
                                    if (existed) overwritten++
                                    runCatching { tf.delete() }
                                } else failed += rel
                            }
                            // 清临时目录（失败的残留留在临时目录里明说）
                            tempDir.walkBottomUp().forEach {
                                if (it.isDirectory) runCatching { it.delete() }
                            }
                            when {
                                failed.isNotEmpty() -> ToolResult(false,
                                    "只解压移入 " + moved + "/" +
                                        tempFiles.size + " 个文件到下载目录/" +
                                        outDir.name +
                                        (if (overwritten > 0)
                                            "，其中覆盖了 " + overwritten +
                                                " 个同名旧文件" else "") +
                                        "；失败：" +
                                        failed.take(5).joinToString("、") +
                                        (if (tempDir.exists())
                                            "；没移入的还在临时文件夹 " +
                                                tempDir.name + " 里"
                                        else ""))
                                else -> ToolResult(true,
                                    "已解压 " + src.name + "（" + count +
                                        " 项）到下载目录/" + outDir.name +
                                        if (overwritten > 0)
                                            "，其中覆盖了 " + overwritten +
                                                " 个同名旧文件"
                                        else "")
                            }
                        }
                    } catch (_: Exception) {
                        tempDir.walkBottomUp()
                            .forEach { runCatching { it.delete() } }
                        ToolResult(false,
                            "解压失败，压缩包可能损坏或过大；" +
                                if (tempDir.exists())
                                    "残缺文件还在临时文件夹 " + tempDir.name +
                                        " 里清不掉，原有文件没动"
                                else "残缺文件已清理，原有文件没动")
                    }
                },
                SimpleTool("压缩文件", "file_zip",
                    "把下载目录里的文件打包成 zip",
                    listOf("压缩文件", "打包文件")) action@{ ctx, t ->
                    if (t.trim().startsWith("解"))
                        return@action ToolResult(false,
                            "这是解压，说「解压文件 名字」")
                    val kw = t.replace("压缩文件", "").replace("打包文件", "")
                        .trim().trim('：', ':', ' ')
                    if (kw.isEmpty()) return@action ToolResult(false,
                        "说清压哪个，如「压缩文件 报告」")
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                    val listed = dir.listFiles()
                        ?: return@action ToolResult(false,
                            "读不了下载目录：去设置→权限开「文件访问」再试")
                    val src = listed.filter {
                        it.isFile && it.extension.lowercase() != "zip" &&
                            kw.lowercase() in it.name.lowercase()
                    }.maxByOrNull { it.lastModified() }
                        ?: return@action ToolResult(false,
                            "下载目录没找到带「" + kw + "」的文件")
                    val outFile = File(dir, src.nameWithoutExtension + ".zip")
                    val hadOld = outFile.exists()
                    // 先写临时 zip 并回读校验，再顶替旧 zip：
                    // 失败时旧 zip 不被截断、残缺临时文件清掉
                    val temp = File(dir, "." + outFile.name + ".tmp-" +
                        System.nanoTime())
                    try {
                        val srcLen = src.length()
                        java.util.zip.ZipOutputStream(
                            java.io.FileOutputStream(temp)).use { zip ->
                            zip.putNextEntry(
                                java.util.zip.ZipEntry(src.name))
                            java.io.FileInputStream(src).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                        // 回读校验：条目在、大小对、内容能完整读出（CRC）
                        var verified = false
                        java.util.zip.ZipFile(temp).use { zf ->
                            val entry = zf.getEntry(src.name)
                            if (entry != null && entry.size == srcLen) {
                                var read = 0L
                                zf.getInputStream(entry).use { input ->
                                    val buf = ByteArray(65536)
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        read += n
                                    }
                                }
                                verified = read == srcLen &&
                                    src.length() == srcLen
                            }
                        }
                        if (!verified) throw IllegalStateException("verify")
                        if (!replaceWithTemp(temp, outFile))
                            throw IllegalStateException("replace")
                        ToolResult(true, "已打包 " + src.name + " → " +
                            outFile.name + "（" + (outFile.length() / 1024) +
                            "KB，已回读校验），在下载目录" +
                            if (hadOld) "，覆盖了原来的同名 zip" else "")
                    } catch (_: Exception) {
                        runCatching { temp.delete() }
                        ToolResult(false, "打包失败，未生成新 zip" +
                            if (hadOld) "，原来的同名 zip 还在，没被动过"
                            else "")
                    }
                })),
            pack("displayctl", "亮度勿扰", listOf(
                SimpleTool("屏幕亮度", "screen_brightness", "调屏幕亮度百分比",
                    listOf("屏幕亮度", "亮度调到")) action@{ ctx, t ->
                    val pct = Regex("(\\d{1,3})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()
                        ?: return@action ToolResult(false,
                            "说清亮度，如「亮度调到50」")
                    if (!android.provider.Settings.System.canWrite(ctx)) {
                        try {
                            ctx.startActivity(Intent(
                                android.provider.Settings
                                    .ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse("package:" + ctx.packageName))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            ToolResult(false, "还没给「修改系统设置」权限：" +
                                "已打开授权页，打开后回来再说一次，未调亮度")
                        } catch (_: Exception) {
                            ToolResult(false, "授权页打不开，未调亮度")
                        }
                    } else try {
                        val cr = ctx.contentResolver
                        val targetPct = pct.coerceIn(1, 100)
                        val targetVal = (targetPct * 255 / 100)
                            .coerceAtLeast(1)
                        val modeOk = android.provider.Settings.System
                            .putInt(cr,
                                android.provider.Settings.System
                                    .SCREEN_BRIGHTNESS_MODE,
                                android.provider.Settings.System
                                    .SCREEN_BRIGHTNESS_MODE_MANUAL)
                        val valueOk = android.provider.Settings.System
                            .putInt(cr,
                                android.provider.Settings.System
                                    .SCREEN_BRIGHTNESS, targetVal)
                        if (!modeOk || !valueOk) ToolResult(false,
                            "系统拒绝写入亮度设置，未调亮度")
                        else {
                            // 回读核对：写成功不等于真生效
                            val actualMode = android.provider.Settings
                                .System.getInt(cr,
                                    android.provider.Settings.System
                                        .SCREEN_BRIGHTNESS_MODE, -1)
                            val actualVal = android.provider.Settings
                                .System.getInt(cr,
                                    android.provider.Settings.System
                                        .SCREEN_BRIGHTNESS, -1)
                            val actualPct = actualVal * 100 / 255
                            if (actualMode == android.provider.Settings
                                    .System.SCREEN_BRIGHTNESS_MODE_MANUAL &&
                                actualVal == targetVal)
                                ToolResult(true, "亮度已调到 " + targetPct +
                                    "%（手动亮度，自动亮度已关，已回读核对）")
                            else ToolResult(false,
                                "想把亮度调到 " + targetPct +
                                    "%，回读实际是 " +
                                    (if (actualVal >= 0)
                                        actualPct.toString() + "%"
                                    else "读不到") +
                                    (if (actualMode != android.provider
                                            .Settings.System
                                            .SCREEN_BRIGHTNESS_MODE_MANUAL)
                                        "，且还是自动亮度" else "") +
                                    "，未调到目标")
                        }
                    } catch (_: Exception) {
                        ToolResult(false, "亮度没调上，未执行")
                    }
                },
                SimpleTool("勿扰蓝牙开关", "dnd_bluetooth",
                    "开关勿扰模式/蓝牙（蓝牙关闭走系统设置）",
                    listOf("打开勿扰", "关闭勿扰", "打开蓝牙", "关闭蓝牙"))
                action@{ ctx, t ->
                    when {
                        "勿扰" in t -> {
                            val nm = ctx.getSystemService(
                                Context.NOTIFICATION_SERVICE)
                                as android.app.NotificationManager
                            if (!nm.isNotificationPolicyAccessGranted) {
                                try {
                                    ctx.startActivity(Intent(
                                        android.provider.Settings
                                            .ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    ToolResult(false, "还没给勿扰权限：" +
                                        "已打开授权页，允许 Aperio 后再说一次，未开关")
                                } catch (_: Exception) {
                                    ToolResult(false, "授权页打不开，未执行")
                                }
                            } else try {
                                val on = "打开" in t
                                nm.setInterruptionFilter(if (on)
                                    android.app.NotificationManager
                                        .INTERRUPTION_FILTER_PRIORITY
                                else android.app.NotificationManager
                                    .INTERRUPTION_FILTER_ALL)
                                // 回读当前过滤状态核对真开关了
                                Thread.sleep(200)
                                val now = nm.currentInterruptionFilter
                                val isOn = now != android.app
                                    .NotificationManager
                                    .INTERRUPTION_FILTER_ALL &&
                                    now != android.app.NotificationManager
                                        .INTERRUPTION_FILTER_UNKNOWN
                                if (isOn == on) ToolResult(true,
                                    (if (on) "勿扰已打开" else "勿扰已关闭") +
                                        "（已回读核对）")
                                else ToolResult(false,
                                    "已请求" + (if (on) "打开" else "关闭") +
                                        "勿扰，但回读状态还是" +
                                        (if (isOn) "开着" else "关着") +
                                        "，未开关成功")
                            } catch (_: Exception) {
                                ToolResult(false, "勿扰没开关成功，未执行")
                            }
                        }
                        "打开蓝牙" in t && "设置" !in t -> try {
                            val adapter = (ctx.getSystemService(
                                Context.BLUETOOTH_SERVICE)
                                as? android.bluetooth.BluetoothManager)?.adapter
                            if (adapter == null)
                                ToolResult(false, "这台手机没蓝牙")
                            else if (adapter.isEnabled)
                                ToolResult(true, "蓝牙本来就开着")
                            else {
                                ctx.startActivity(Intent(
                                    android.bluetooth.BluetoothAdapter
                                        .ACTION_REQUEST_ENABLE)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                ToolResult(false,
                                    "蓝牙还没开：已弹出系统开启确认，" +
                                        "点允许后才算开，未完成")
                            }
                        } catch (_: Exception) {
                            ToolResult(false, "蓝牙开启弹窗打不开，未执行")
                        }
                        else -> try {
                            // 新系统不许应用直接关蓝牙，诚实跳设置手动关
                            ctx.startActivity(Intent(
                                android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            ToolResult(false,
                                "蓝牙还没关：新系统不让应用直接关，" +
                                    "已打开蓝牙设置，手动关一下，未完成")
                        } catch (_: Exception) {
                            ToolResult(false, "蓝牙设置打不开，未执行")
                        }
                    }
                })),
            pack("pomodoro", "番茄计时", listOf(SimpleTool("番茄计时",
                "pomodoro_timer", "计时/番茄钟，到点通知提醒（不是闹钟）",
                listOf("番茄钟", "开始计时", "计时提醒我")) action@{ ctx, t ->
                if ("闹钟" in t) return@action ToolResult(false,
                    "闹钟功能已去掉，未设置。计时请说「番茄钟25分钟」")
                val mins = Regex("(\\d{1,3})\\s*分钟").find(t)
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: if ("番茄钟" in t) 25 else null
                if (mins == null || mins !in 1..180)
                    return@action ToolResult(false,
                        "说清分钟数，如「番茄钟25分钟」或「开始计时10分钟」（1-180分钟）")
                val am = ctx.getSystemService(Context.ALARM_SERVICE)
                    as? android.app.AlarmManager
                    ?: return@action ToolResult(false, "系统定时服务不可用，未计时")
                if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
                    return@action ToolResult(false,
                        "准时提醒权限没开，计时没设上。请在系统设置→应用→" +
                            "Aperio→闹钟和提醒里打开")
                // 复用提醒的到点通知通路（同一接收器/清单），不另造一套。
                // 先存清单并回读核对，再设定时；任一步失败都回滚，
                // 不出现「闹钟设了但清单没存」还报没设上/已设上的错位
                val at = System.currentTimeMillis() + mins * 60_000L
                val code = ReminderStore.uniqueCode(ctx)
                var saved = false
                var fire: android.app.PendingIntent? = null
                var alarmSet = false
                try {
                    saved = ReminderStore.add(ctx, at, "计时结束",
                        mins.toString() + " 分钟到了", code)
                    if (!saved) throw IllegalStateException("save")
                    fire = android.app.PendingIntent.getBroadcast(
                        ctx, code,
                        Intent(ctx, AlarmReceiver::class.java)
                            .putExtra("title", "计时结束")
                            .putExtra("at", at)
                            .putExtra("code", code)
                            .putExtra("label", mins.toString() + " 分钟到了"),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                            android.app.PendingIntent.FLAG_IMMUTABLE)
                    am.setExactAndAllowWhileIdle(
                        android.app.AlarmManager.RTC_WAKEUP, at, fire)
                    alarmSet = true
                    val warn = if (Build.VERSION.SDK_INT >= 33 &&
                        ctx.checkSelfPermission(
                            android.Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED)
                        "。但通知权限还没给，到点可能不弹" else ""
                    ToolResult(true, "开始计时 " + mins + " 分钟，" +
                        SimpleDateFormat("HH:mm", Locale.CHINA)
                            .format(Date(at)) + " 到点提醒" + warn)
                } catch (_: Exception) {
                    val pending = fire
                    if (alarmSet && pending != null) runCatching {
                        am.cancel(pending); pending.cancel()
                    }
                    if (saved) runCatching { ReminderStore.remove(ctx, at, code) }
                    ToolResult(false,
                        "计时没设上（已回滚，不会到点乱响），检查提醒权限")
                }
            })),
            pack("lifecalc", "生活计算", listOf(SimpleTool("生活计算",
                "life_calc", "BMI/油耗/房贷月供",
                listOf("算BMI", "算bmi", "算油耗", "房贷月供"),
                Risk.SAFE) action@{ _, t ->
                fun num(p: String) = Regex(p).find(t)?.groupValues?.get(1)
                    ?.toDoubleOrNull()
                fun fmt(v: Double, d: Int = 1) =
                    String.format(Locale.CHINA, "%." + d + "f", v)
                when {
                    "油耗" in t -> {
                        val km = num("(\\d+(?:\\.\\d+)?)\\s*公里")
                        val liter = num("(\\d+(?:\\.\\d+)?)\\s*升")
                        if (km == null || liter == null || km <= 0)
                            ToolResult(false,
                                "这样说：「算油耗 500公里用了35升」")
                        else ToolResult(true, "百公里油耗约 " +
                            fmt(liter / km * 100) + " 升")
                    }
                    "房贷" in t -> {
                        val wan = num("(\\d+(?:\\.\\d+)?)\\s*万")
                        val yuan = num("(\\d+(?:\\.\\d+)?)\\s*元")
                        val years = num("(\\d+)\\s*年")?.toInt()
                        val rate = num("(\\d+(?:\\.\\d+)?)\\s*%")
                        val principal = wan?.times(10000) ?: yuan
                        if (principal == null || years == null ||
                            rate == null || years !in 1..50)
                            ToolResult(false, "这样说：「房贷月供 100万30年利率3.1%」")
                        else {
                            val r = rate / 100 / 12
                            val n = years * 12
                            val monthly = if (r == 0.0) principal / n
                            else principal * r * Math.pow(1 + r, n.toDouble()) /
                                (Math.pow(1 + r, n.toDouble()) - 1)
                            ToolResult(true, "等额本息月供约 " +
                                fmt(monthly, 0) + " 元（本金 " +
                                fmt(principal / 10000, 0) + " 万，" + years +
                                " 年，年利率 " + rate + "%；总利息约 " +
                                fmt((monthly * n - principal) / 10000) +
                                " 万，银行实际以合同为准）")
                        }
                    }
                    else -> {
                        val hRaw = num("身高\\s*(\\d+(?:\\.\\d+)?)")
                        val w = num("体重\\s*(\\d+(?:\\.\\d+)?)")
                        if (hRaw == null || w == null || hRaw <= 0)
                            ToolResult(false, "这样说：「算BMI 身高170体重65」")
                        else {
                            val h = if (hRaw > 3) hRaw / 100 else hRaw
                            val bmi = w / (h * h)
                            val level = when {
                                bmi < 18.5 -> "偏瘦"
                                bmi < 24 -> "正常"
                                bmi < 28 -> "超重"
                                else -> "肥胖"
                            }
                            ToolResult(true, "BMI " + fmt(bmi) + "（" + level +
                                "，中国成人标准仅供参考）")
                        }
                    }
                }
            })),
            // 生态再补一批：只读分析/本地处理为主，不新增权限/依赖，
            // 写操作（朗读出声）走确认；失败明说，不拿空结果冒充
            pack("notifdigest", "通知摘要", listOf(SimpleTool("通知摘要",
                "notification_digest", "按应用汇总最近通知条数和最新一条",
                listOf("通知摘要", "通知汇总", "谁发了通知"),
                Risk.SAFE) { ctx, t ->
                if (!ApNotificationListener.running)
                    ToolResult(false,
                        "通知读取没开，先去设置→权限开启，未读取")
                else {
                    var kw = t
                    listOf("通知摘要", "通知汇总", "谁发了通知")
                        .forEach { kw = kw.replace(it, "") }
                    kw = kw.trim().trim('：', ':', ' ')
                    if (kw in listOf("一下", "看看", "看一下")) kw = ""
                    val pm = ctx.packageManager
                    fun label(pkg: String) = runCatching {
                        pm.getApplicationLabel(
                            pm.getApplicationInfo(pkg, 0)).toString()
                    }.getOrDefault(pkg)
                    val all = ApNotificationListener.snapshot()
                    val groups = all.groupBy { it.first }
                        .map { (pkg, list) -> Triple(label(pkg), list.size,
                            list.first()) }
                        .filter { kw.isEmpty() || kw in it.first }
                        .sortedByDescending { it.second }
                    val shownCount = groups.sumOf { it.second }
                    val scopeNote = "（只统计本应用保存的最近通知，" +
                        "最多50条" +
                        (if (all.size >= 50) "，已满，更早的没算" else "") +
                        "）"
                    when {
                        all.isEmpty() -> ToolResult(true,
                            "最近没有通知，没什么可汇总的" + scopeNote)
                        groups.isEmpty() -> ToolResult(true,
                            "保存的最近 " + all.size + " 条通知里没有「" +
                                kw + "」的" + scopeNote)
                        else -> ToolResult(true, "通知摘要（" +
                            (if (kw.isEmpty())
                                "最近 " + all.size + " 条"
                            else "带「" + kw + "」的 " + shownCount +
                                " 条，保存的最近共 " + all.size + " 条") +
                            "，" + groups.size + " 个应用）" + scopeNote +
                            "：\n" +
                            groups.joinToString("\n") { g ->
                                val latest = listOf(
                                    g.third.second, g.third.third)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" ")
                                g.first + " " + g.second + " 条，最新：" +
                                    latest.take(80) +
                                    if (latest.length > 80) "…" else ""
                            } + "\n看原文说「最近通知」")
                    }
                }
            })),
            pack("storageadvice", "存储清理建议", listOf(SimpleTool(
                "存储清理建议", "storage_advice",
                "分析大文件/安装包/久未动文件占多少，只分析不删",
                listOf("存储清理建议", "清理建议", "哪些文件占空间",
                    "大文件排行"), Risk.SAFE) { _, _ ->
                val stat = StatFs(Environment.getDataDirectory().path)
                fun fmt(bytes: Long): String = when {
                    bytes >= 1024L * 1024 * 1024 -> String.format(
                        Locale.CHINA, "%.2fGB", bytes / 1073741824.0)
                    bytes >= 1024L * 1024 -> String.format(
                        Locale.CHINA, "%.0fMB", bytes / 1048576.0)
                    else -> (bytes / 1024).toString() + "KB"
                }
                val roots = listOf(
                    Environment.DIRECTORY_DOWNLOADS,
                    Environment.DIRECTORY_DCIM,
                    Environment.DIRECTORY_PICTURES,
                    Environment.DIRECTORY_MOVIES,
                    Environment.DIRECTORY_DOCUMENTS).map {
                    Environment.getExternalStoragePublicDirectory(it) }
                var readable = false
                var unreadable = 0
                var scanned = 0
                var capped = false
                val big = mutableListOf<File>()
                var archiveCount = 0; var archiveBytes = 0L
                var oldCount = 0; var oldBytes = 0L
                val oldBefore = System.currentTimeMillis() -
                    180L * 24 * 3600 * 1000
                fun scan(dir: File, depth: Int) {
                    if (capped) return
                    val kids = dir.listFiles()
                    if (kids == null) { unreadable++; return }
                    readable = true
                    for (f in kids) {
                        if (capped) return
                        if (f.isFile) {
                            if (++scanned > 4000) { capped = true; return }
                            val size = f.length()
                            if (size >= 10L * 1024 * 1024) {
                                big += f
                                if (f.lastModified() < oldBefore) {
                                    oldCount++; oldBytes += size
                                }
                            }
                            if (f.extension.lowercase() in listOf(
                                    "apk", "zip", "rar", "7z")) {
                                archiveCount++; archiveBytes += size
                            }
                        } else if (f.isDirectory && depth < 3 &&
                            !f.name.startsWith(".")) scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                if (!readable) ToolResult(false,
                    "读不了存储目录：去设置→权限开「文件访问」再试，未分析")
                else {
                    val top = big.sortedByDescending { it.length() }
                        .take(8)
                    ToolResult(true, "存储共 " + fmt(stat.totalBytes) +
                        "，可用 " + fmt(stat.availableBytes) + "。扫了 " +
                        minOf(scanned, 4000) + " 个文件" +
                        (if (capped) "（太多，只扫前4000个，没扫完）"
                        else "") +
                        "（只扫下载/DCIM/图片/视频/文档目录前3层，" +
                        "不含隐藏目录" +
                        (if (unreadable > 0)
                            "，另有 " + unreadable +
                                " 处读不了，统计可能漏" else "") +
                        "）：\n" +
                        (if (top.isEmpty()) "没找到 10MB 以上的大文件"
                        else "大文件排行：\n" + top.joinToString("\n") {
                            it.name + "（" + fmt(it.length()) + "，在 " +
                                (it.parentFile?.name ?: "?") + "）" }) +
                        "\n安装包/压缩包 " + archiveCount + " 个，占 " +
                        fmt(archiveBytes) + "；半年没动的大文件 " +
                        oldCount + " 个，占 " + fmt(oldBytes) +
                        "。\n建议先清用完的安装包和压缩包，" +
                        "大视频挪走或删。只分析，没删任何文件")
                }
            })),
            pack("qrdecode", "二维码识别", listOf(SimpleTool("识别二维码",
                "qr_decode", "识别最近一张图片（或带关键词）里的二维码/条形码",
                listOf("识别二维码", "图片里的二维码", "扫图片二维码",
                    "识别条形码"), Risk.SAFE) action@{ _, t ->
                var kw = t
                listOf("识别二维码", "图片里的二维码", "扫图片二维码",
                    "识别条形码").forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                var unreadable = 0
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles()
                    if (kids == null) { unreadable++; return }
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp", "bmp") &&
                            (kw.isEmpty() ||
                                kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2) scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, when {
                        !readable ->
                            "读不了图片目录：去设置→权限开「文件访问」再试"
                        unreadable > 0 ->
                            "有 " + unreadable + " 处图片目录读不了，没扫全，" +
                                "不能确定有没有图片"
                        else -> "没找到图片" +
                            (if (kw.isNotEmpty()) "（带「" + kw + "」）"
                            else "") + "（只扫了图片/DCIM/下载目录前几层）"
                    })
                var bmp: android.graphics.Bitmap? = null
                try {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                    if (bounds.outWidth <= 0) return@action ToolResult(false,
                        "这张图片读不出来：" + src.name)
                    var sample = 1
                    while (bounds.outWidth / sample > 1600 ||
                        bounds.outHeight / sample > 1600) sample *= 2
                    bmp = android.graphics.BitmapFactory.decodeFile(src.path,
                        android.graphics.BitmapFactory.Options()
                            .apply { inSampleSize = sample })
                        ?: return@action ToolResult(false,
                            "这张图片解码失败：" + src.name)
                    val bmpVal = bmp ?: return@action ToolResult(false,
                        "这张图片解码失败：" + src.name)
                    val pixels = IntArray(bmpVal.width * bmpVal.height)
                    bmpVal.getPixels(pixels, 0, bmpVal.width, 0, 0,
                        bmpVal.width, bmpVal.height)
                    val source = com.google.zxing.RGBLuminanceSource(
                        bmpVal.width, bmpVal.height, pixels)
                    val hints = mapOf(
                        com.google.zxing.DecodeHintType.TRY_HARDER to true,
                        com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to
                            listOf(com.google.zxing.BarcodeFormat.QR_CODE,
                                com.google.zxing.BarcodeFormat.DATA_MATRIX,
                                com.google.zxing.BarcodeFormat.AZTEC,
                                com.google.zxing.BarcodeFormat.CODE_128,
                                com.google.zxing.BarcodeFormat.EAN_13,
                                com.google.zxing.BarcodeFormat.EAN_8))
                    val reader = com.google.zxing.MultiFormatReader()
                    fun tryDecode(
                        s: com.google.zxing.LuminanceSource) = try {
                        reader.decode(com.google.zxing.BinaryBitmap(
                            com.google.zxing.common.HybridBinarizer(s)),
                            hints)
                    } catch (_: Exception) { null }
                    val result = tryDecode(source)
                        ?: tryDecode(source.invert())
                    if (result == null) ToolResult(false,
                        "「" + src.name + "」里没识别到二维码/条形码，" +
                            "换张清楚点的图或带关键词指定图片")
                    else ToolResult(true, "「" + src.name + "」识别到" +
                        result.barcodeFormat.name + "：\n" +
                        result.text.take(2000) +
                        (if (result.text.length > 2000)
                            "\n…（内容共 " + result.text.length +
                                " 字，只显示前2000字）" else "") +
                        (if (unreadable > 0)
                            "\n（另有 " + unreadable +
                                " 处目录读不了，只在能读的目录里找的）"
                        else "") +
                        (if (result.text.startsWith("http"))
                            "\n要打开就说「读链接 " + result.text.take(200) +
                                "」，没自动打开" else ""))
                } catch (_: Exception) {
                    ToolResult(false, "二维码识别失败：" + src.name)
                } finally {
                    bmp?.recycle()
                }
            })),
            pack("textdigest", "文本摘要朗读", listOf(
                SimpleTool("本地摘要", "local_summary",
                    "本地抽句摘要，不联网不走模型",
                    listOf("本地摘要", "摘要这段", "总结这段文字"),
                    Risk.SAFE) { _, t ->
                    var body = t
                    listOf("本地摘要", "摘要这段", "总结这段文字")
                        .forEach { body = body.replace(it, "") }
                    body = body.trim().trim('：', ':', ' ')
                    if (body.length < 120) ToolResult(false,
                        "文字太短不用摘要（" + body.length +
                            " 字），把长文发我，如「本地摘要：……」")
                    else {
                        val sentences = body.replace("\r", "")
                            .split(Regex("(?<=[。！？!?；;])|\\n+"))
                            .map { it.trim() }.filter { it.length >= 4 }
                        if (sentences.size <= 3) ToolResult(true,
                            "只有 " + sentences.size + " 句，不用摘要：\n" +
                                sentences.joinToString("\n"))
                        else {
                            // 抽句：双字词频越高的句子越像主题句
                            val freq = mutableMapOf<String, Int>()
                            sentences.forEach { s ->
                                s.filter { it.isLetterOrDigit() }
                                    .windowed(2).forEach { bg ->
                                        freq[bg] = (freq[bg] ?: 0) + 1 }
                            }
                            val scored = sentences.mapIndexed { i, s ->
                                val score = s.filter {
                                    it.isLetterOrDigit() }.windowed(2)
                                    .sumOf { (freq[it] ?: 1) - 1 } /
                                    Math.sqrt(s.length.toDouble())
                                i to score
                            }
                            val keep = minOf(6, maxOf(2,
                                sentences.size / 3))
                            val picked = scored
                                .sortedByDescending { it.second }
                                .take(keep).map { it.first }.sorted()
                            val out = picked.joinToString("\n") {
                                sentences[it] }
                            ToolResult(true, "本地抽句摘要（原文 " +
                                body.length + " 字→" + out.length +
                                " 字，不联网；是抽原句不是改写）：\n" + out)
                        }
                    }
                },
                SimpleTool("朗读文字", "read_aloud",
                    "用系统语音朗读一段文字（前600字）",
                    listOf("朗读这段", "念一下这段", "读出这段文字"))
                action@{ ctx, t ->
                    var body = t
                    listOf("朗读这段", "念一下这段", "读出这段文字")
                        .forEach { body = body.replace(it, "") }
                    body = body.trim().trim('：', ':', ' ')
                    if (body.isEmpty()) return@action ToolResult(false,
                        "把要朗读的文字发我，如「朗读这段：……」")
                    val speakText = body.take(600)
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val okRef = java.util.concurrent.atomic.AtomicBoolean(false)
                    val errRef = java.util.concurrent.atomic
                        .AtomicReference("")
                    try {
                        readAloudTts?.shutdown()
                        var engine: android.speech.tts.TextToSpeech? = null
                        engine = android.speech.tts.TextToSpeech(
                            ctx.applicationContext) { status ->
                            if (status !=
                                android.speech.tts.TextToSpeech.SUCCESS) {
                                errRef.set("系统语音引擎没起来")
                                latch.countDown()
                            } else {
                                val lang = runCatching {
                                    engine?.setLanguage(Locale.CHINA)
                                }.getOrNull()
                                if (lang == null || lang ==
                                    android.speech.tts.TextToSpeech
                                        .LANG_MISSING_DATA || lang ==
                                    android.speech.tts.TextToSpeech
                                        .LANG_NOT_SUPPORTED) {
                                    errRef.set("本机缺中文语音包，朗读不了")
                                    latch.countDown()
                                } else {
                                    engine?.setOnUtteranceProgressListener(
                                        object : android.speech.tts
                                            .UtteranceProgressListener() {
                                            override fun onStart(id: String?) {
                                                // 真开始出声才算朗读成功，
                                                // speak 入队成功不算
                                                okRef.set(true)
                                                latch.countDown()
                                            }
                                            override fun onDone(id: String?) {
                                                if (!okRef.get()) {
                                                    okRef.set(true)
                                                    latch.countDown()
                                                }
                                                engine?.shutdown()
                                                if (readAloudTts === engine)
                                                    readAloudTts = null
                                            }
                                            @Deprecated("旧回调")
                                            override fun onError(id: String?) {
                                                if (!okRef.get()) {
                                                    errRef.set("朗读出错")
                                                    latch.countDown()
                                                }
                                                engine?.shutdown()
                                                if (readAloudTts === engine)
                                                    readAloudTts = null
                                            }
                                        })
                                    val r = engine?.speak(speakText,
                                        android.speech.tts.TextToSpeech
                                            .QUEUE_FLUSH, null, "ap2-read")
                                    if (r != android.speech.tts.TextToSpeech
                                            .SUCCESS) {
                                        errRef.set("语音引擎拒绝朗读")
                                        latch.countDown()
                                    }
                                }
                            }
                        }
                        readAloudTts = engine
                    } catch (_: Exception) {
                        return@action ToolResult(false,
                            "朗读启动失败，未朗读")
                    }
                    val finished = latch.await(6,
                        java.util.concurrent.TimeUnit.SECONDS)
                    when {
                        !finished -> {
                            // 可能只是引擎迟迟没回调开始：不掐掉，
                            // 但也不能报已朗读
                            ToolResult(false,
                                "已交给语音引擎，但没确认开始出声，" +
                                    "不能确定朗读了；没声音就再试一次")
                        }
                        okRef.get() -> ToolResult(true, "已开始朗读（" +
                            speakText.length + " 字" +
                            (if (body.length > 600) "，只读前600字" else "") +
                            "，已收到开始出声的确认）")
                        else -> {
                            readAloudTts?.shutdown(); readAloudTts = null
                            ToolResult(false, errRef.get()
                                .ifEmpty { "朗读失败" } + "，未朗读")
                        }
                    }
                })),
            pack("dateinterval", "日期间隔", listOf(SimpleTool("日期间隔",
                "date_interval", "两个日期相隔几天/N天后或前是几号",
                listOf("日期间隔", "相隔几天", "相隔多少天", "天后是几号",
                    "天前是几号"), Risk.SAFE) { _, t ->
                val weekNames = listOf("一", "二", "三", "四", "五", "六", "日")
                fun show(d: java.time.LocalDate) = d.toString() + "（星期" +
                    weekNames[d.dayOfWeek.value - 1] + "）"
                try {
                    val dates = mutableListOf<java.time.LocalDate>()
                    var rest = t
                    Regex("(\\d{4})[-年/.](\\d{1,2})[-月/.](\\d{1,2})日?")
                        .findAll(t).forEach { m ->
                            dates += java.time.LocalDate.of(
                                m.groupValues[1].toInt(),
                                m.groupValues[2].toInt(),
                                m.groupValues[3].toInt())
                            rest = rest.replace(m.value, " ")
                        }
                    if (dates.size < 2) {
                        val year = java.time.LocalDate.now().year
                        Regex("(\\d{1,2})月(\\d{1,2})日").findAll(rest)
                            .forEach { m ->
                                dates += java.time.LocalDate.of(year,
                                    m.groupValues[1].toInt(),
                                    m.groupValues[2].toInt())
                            }
                    }
                    val offset = Regex("(\\d{1,4})\\s*天(后|前)").find(t)
                    when {
                        dates.size >= 2 -> {
                            val days = java.time.temporal.ChronoUnit.DAYS
                                .between(dates[0], dates[1])
                            ToolResult(true, show(dates[0]) + " 到 " +
                                show(dates[1]) + " 相隔 " +
                                Math.abs(days) + " 天（约 " +
                                (Math.abs(days) / 7) + " 周余 " +
                                (Math.abs(days) % 7) + " 天）")
                        }
                        offset != null -> {
                            val n = offset.groupValues[1].toLong()
                            val base = dates.firstOrNull()
                                ?: java.time.LocalDate.now()
                            val target = if (offset.groupValues[2] == "后")
                                base.plusDays(n) else base.minusDays(n)
                            ToolResult(true, show(base) + " " + n + " 天" +
                                offset.groupValues[2] + "是 " + show(target))
                        }
                        else -> ToolResult(false,
                            "这样说：「日期间隔 2026-01-01 到 2026-12-16」" +
                                "或「30天后是几号」")
                    }
                } catch (_: Exception) {
                    ToolResult(false, "日期不对，如「日期间隔 2026-01-01 到 2026-12-16」")
                }
            })),
            pack("randomdecide", "随机决定", listOf(SimpleTool("随机决定",
                "random_decide", "在几个选项里随机选一个/抛硬币",
                listOf("帮我选一个", "随机选一个", "替我决定", "抛硬币",
                    "扔硬币"), Risk.SAFE) { _, t ->
                if ("硬币" in t) {
                    val side = if (java.security.SecureRandom()
                            .nextBoolean()) "正面" else "反面"
                    ToolResult(true, "抛硬币结果：" + side)
                } else {
                    var rest = t
                    listOf("帮我选一个", "随机选一个", "替我决定")
                        .forEach { rest = rest.replace(it, "") }
                    rest = rest.trim().trim('：', ':', ' ')
                    if ("：" in rest || ":" in rest)
                        rest = rest.substringAfterLast("：")
                            .substringAfterLast(":")
                    val options = rest.split(Regex(
                        "还是|或者|或|、|，|,|/|；|;|\\s+"))
                        .map { it.trim().trim('。', '？', '?', '！', '!') }
                        .filter { it.isNotEmpty() }.distinct()
                    if (options.size < 2) ToolResult(false,
                        "给至少两个选项，如「帮我选一个：火锅还是烧烤」")
                    else {
                        val pick = options[java.security.SecureRandom()
                            .nextInt(options.size)]
                        ToolResult(true, "在「" +
                            options.joinToString(" / ") +
                            "」里随机选了：" + pick)
                    }
                }
            })),
            pack("filehash", "文件校验", listOf(SimpleTool("文件校验",
                "file_hash", "算下载目录里文件的 MD5/SHA-256，可比对校验值",
                listOf("文件哈希", "校验文件", "算文件指纹", "文件校验值"),
                Risk.SAFE) action@{ _, t ->
                val expected = Regex("\\b[0-9a-fA-F]{64}\\b|\\b[0-9a-fA-F]{32}\\b")
                    .find(t)?.value?.lowercase().orEmpty()
                var kw = t.replace(expected, "")
                listOf("文件哈希", "校验文件", "算文件指纹", "文件校验值",
                    "SHA-256", "sha-256", "SHA256", "sha256", "MD5", "md5")
                    .forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                if (kw.isEmpty()) return@action ToolResult(false,
                    "说清哪个文件，如「校验文件 报告.pdf」" +
                        "（可把官方校验值一起发我比对）")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS)
                val listed = dir.listFiles()
                    ?: return@action ToolResult(false,
                        "读不了下载目录：去设置→权限开「文件访问」再试")
                val matches = listed.filter {
                    it.isFile && kw.lowercase() in it.name.lowercase() }
                val src = matches.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false,
                        "下载目录没找到带「" + kw + "」的文件")
                try {
                    val md5 = java.security.MessageDigest.getInstance("MD5")
                    val sha = java.security.MessageDigest
                        .getInstance("SHA-256")
                    java.io.FileInputStream(src).use { input ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md5.update(buf, 0, n); sha.update(buf, 0, n)
                        }
                    }
                    fun hex(bytes: ByteArray) = bytes.joinToString("") {
                        String.format(Locale.CHINA, "%02x", it) }
                    val md5Hex = hex(md5.digest())
                    val shaHex = hex(sha.digest())
                    val verdict = when {
                        expected.isEmpty() -> ""
                        expected == md5Hex || expected == shaHex ->
                            "\n和你给的校验值一致，文件没损坏"
                        else -> "\n和你给的校验值不一致，文件可能损坏或不是同一个版本"
                    }
                    ToolResult(true, src.name + "（" +
                        (src.length() / 1024) + "KB" +
                        (if (matches.size > 1) "，同名匹配 " + matches.size +
                            " 个，算的最新一个" else "") +
                        "）\nMD5：" + md5Hex + "\nSHA-256：" + shaHex +
                        verdict)
                } catch (_: Exception) {
                    ToolResult(false, "文件校验没算完：" + src.name)
                }
            })),
            pack("imageinfo", "图片信息", listOf(SimpleTool("图片信息",
                "image_info", "最近一张图片（或带关键词）的尺寸/大小/拍摄信息",
                listOf("图片信息", "照片信息"), Risk.SAFE) action@{ _, t ->
                var kw = t
                listOf("图片信息", "照片信息")
                    .forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                var unreadable = 0
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles()
                    if (kids == null) { unreadable++; return }
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp", "bmp",
                                "gif") &&
                            (kw.isEmpty() ||
                                kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2 &&
                            f.name != "Aperio") scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, when {
                        !readable ->
                            "读不了图片目录：去设置→权限开「文件访问」再试"
                        unreadable > 0 ->
                            "有 " + unreadable + " 处图片目录读不了，没扫全，" +
                                "不能确定有没有图片"
                        else -> "没找到图片" +
                            (if (kw.isNotEmpty()) "（带「" + kw + "」）"
                            else "") + "（只扫了相册/DCIM/下载目录前几层）"
                    })
                val bounds = android.graphics.BitmapFactory.Options()
                    .apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                if (bounds.outWidth <= 0) return@action ToolResult(false,
                    "这张图片读不出来：" + src.name)
                var w = bounds.outWidth; var h = bounds.outHeight
                var exifText = ""
                if (src.extension.lowercase() in listOf("jpg", "jpeg")) {
                    runCatching {
                        val exif = android.media.ExifInterface(src.path)
                        val orient = exif.getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION, 1)
                        if (orient == 6 || orient == 8) {
                            val tmp = w; w = h; h = tmp
                        }
                        val shot = exif.getAttribute(
                            android.media.ExifInterface
                                .TAG_DATETIME_ORIGINAL).orEmpty()
                        val make = exif.getAttribute(
                            android.media.ExifInterface.TAG_MAKE).orEmpty()
                        val model = exif.getAttribute(
                            android.media.ExifInterface.TAG_MODEL).orEmpty()
                        if (shot.isNotEmpty())
                            exifText += "，拍摄于 " + shot
                        val device = listOf(make, model)
                            .filter { it.isNotBlank() }
                            .joinToString(" ").trim()
                        if (device.isNotEmpty())
                            exifText += "，设备 " + device
                    }
                }
                fun gcd(a: Int, b: Int): Int =
                    if (b == 0) a else gcd(b, a % b)
                val g = gcd(w, h).coerceAtLeast(1)
                val sizeText = if (src.length() >= 1024 * 1024)
                    String.format(Locale.CHINA, "%.2fMB",
                        src.length() / 1048576.0)
                else (src.length() / 1024).toString() + "KB"
                ToolResult(true, src.name + "：" + w + "×" + h + "（" +
                    String.format(Locale.CHINA, "%.1f",
                        w.toLong() * h / 1_000_000.0) + " 百万像素，比例 " +
                    (w / g) + ":" + (h / g) + "），" + sizeText + "，" +
                    (bounds.outMimeType ?: "格式未知") + "，修改于 " +
                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                        .format(Date(src.lastModified())) + exifText +
                    if (unreadable > 0)
                        "（另有 " + unreadable +
                            " 处目录读不了，只在能读的目录里找的）"
                    else "")
            })),
            // 生态再补一批（v0.53.83）：编码/时间/文本/颜色/图片格式/
            // 传感器/公网IP/域名解析，全部真实现，不新增权限/依赖；
            // 只读类 SAFE，写相册走默认闸门，失败明说不冒充
            pack("encode", "编码工具", listOf(SimpleTool("编码解码",
                "encode_decode", "Base64/URL 编解码、JSON 格式化校验",
                listOf("Base64编码", "Base64解码", "base64编码", "base64解码",
                    "URL编码", "URL解码", "url编码", "url解码",
                    "JSON格式化", "json格式化", "格式化JSON", "格式化json"),
                Risk.SAFE) action@{ _, t ->
                val lower = t.lowercase()
                var body = t
                listOf("Base64编码", "Base64解码", "base64编码", "base64解码",
                    "URL编码", "URL解码", "url编码", "url解码",
                    "JSON格式化", "json格式化", "格式化JSON", "格式化json")
                    .forEach { body = body.replace(it, "") }
                body = body.trim().trim('：', ':', ' ')
                if (body.isEmpty()) return@action ToolResult(false,
                    "这样说：「Base64编码 你好」「JSON格式化 {\"a\":1}」")
                try {
                    when {
                        "json" in lower -> {
                            val out = if (body.startsWith("["))
                                JSONArray(body).toString(2)
                            else JSONObject(body).toString(2)
                            ToolResult(true, "JSON 校验通过，格式化后：\n" +
                                out.take(4000) +
                                if (out.length > 4000) "\n…（太长只显示前4000字）" else "")
                        }
                        "base64" in lower && "解码" in t -> {
                            val decoded = String(
                                java.util.Base64.getMimeDecoder()
                                    .decode(body.replace(Regex("\\s"), "")),
                                Charsets.UTF_8)
                            ToolResult(true, "Base64 解码结果：\n" +
                                decoded.take(4000) +
                                if (decoded.length > 4000)
                                    "\n…（共 " + decoded.length +
                                        " 字，只显示前4000字）" else "")
                        }
                        "base64" in lower -> ToolResult(true,
                            "Base64 编码结果：\n" + java.util.Base64.getEncoder()
                                .encodeToString(body.toByteArray(Charsets.UTF_8)))
                        "url" in lower && "解码" in t -> ToolResult(true,
                            "URL 解码结果：\n" +
                                java.net.URLDecoder.decode(body, "UTF-8"))
                        else -> ToolResult(true, "URL 编码结果：\n" +
                            URLEncoder.encode(body, "UTF-8"))
                    }
                } catch (_: Exception) {
                    ToolResult(false, "没处理成：内容格式不对，未输出")
                }
            })),
            pack("timestamp", "时间戳时区", listOf(SimpleTool("时间戳时区",
                "timestamp_tz", "时间戳与日期互转、世界主要城市时间",
                listOf("时间戳转换", "转换时间戳", "现在时间戳",
                    "世界时间", "时区时间"), Risk.SAFE) action@{ _, t ->
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                when {
                    "世界时间" in t || "时区时间" in t -> {
                        val cities = listOf(
                            "北京" to "Asia/Shanghai", "东京" to "Asia/Tokyo",
                            "新加坡" to "Asia/Singapore", "伦敦" to "Europe/London",
                            "巴黎" to "Europe/Paris", "纽约" to "America/New_York",
                            "洛杉矶" to "America/Los_Angeles",
                            "悉尼" to "Australia/Sydney")
                        val now = Date()
                        ToolResult(true, "现在各地时间：\n" + cities.joinToString("\n") {
                            val f = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                            f.timeZone = java.util.TimeZone.getTimeZone(it.second)
                            it.first + " " + f.format(now)
                        })
                    }
                    "现在时间戳" in t -> {
                        val ms = System.currentTimeMillis()
                        ToolResult(true, "现在时间戳：秒 " + (ms / 1000) +
                            "，毫秒 " + ms + "（" + fmt.format(Date(ms)) + "）")
                    }
                    else -> {
                        val num = Regex("\\d{10,13}").find(t)?.value
                        val dateText = Regex(
                            "\\d{4}-\\d{1,2}-\\d{1,2}(?:\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)?")
                            .find(t)?.value
                        when {
                            num != null -> {
                                val ms = if (num.length == 10)
                                    num.toLong() * 1000 else num.toLong()
                                val utc = SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                                utc.timeZone =
                                    java.util.TimeZone.getTimeZone("UTC")
                                ToolResult(true, "时间戳 " + num + " = 本地 " +
                                    fmt.format(Date(ms)) + "，UTC " +
                                    utc.format(Date(ms)))
                            }
                            dateText != null -> {
                                val pattern = when {
                                    dateText.count { it == ':' } == 2 ->
                                        "yyyy-MM-dd HH:mm:ss"
                                    ':' in dateText -> "yyyy-MM-dd HH:mm"
                                    else -> "yyyy-MM-dd"
                                }
                                val d = runCatching {
                                    SimpleDateFormat(pattern, Locale.CHINA)
                                        .apply { isLenient = false }
                                        .parse(dateText)
                                }.getOrNull()
                                if (d == null) ToolResult(false,
                                    "日期不对，如「时间戳转换 2026-12-16 20:00」")
                                else ToolResult(true, dateText +
                                    " 的时间戳：秒 " + (d.time / 1000) +
                                    "，毫秒 " + d.time)
                            }
                            else -> ToolResult(false,
                                "这样说：「时间戳转换 1730000000」" +
                                    "「时间戳转换 2026-12-16 20:00」" +
                                    "「世界时间」")
                        }
                    }
                }
            })),
            pack("textclean", "文本整理", listOf(SimpleTool("文本整理",
                "text_clean", "行去重/排序/清理空行、提取链接邮箱手机号",
                listOf("文本去重", "行去重", "文本排序", "提取链接",
                    "提取邮箱", "提取手机号", "清理文本"),
                Risk.SAFE) action@{ _, t ->
                var body = t
                listOf("文本去重", "行去重", "文本排序", "提取链接",
                    "提取邮箱", "提取手机号", "清理文本")
                    .forEach { body = body.replace(it, "") }
                body = body.trim().trim('：', ':', ' ')
                if (body.isEmpty()) return@action ToolResult(false,
                    "把文字发我，如「文本去重：第一行\\n第二行」")
                when {
                    "提取链接" in t -> {
                        val hits = Regex("https?://[^\\s，。；、）)]+")
                            .findAll(body).map { it.value }.distinct().toList()
                        if (hits.isEmpty()) ToolResult(false, "没找到链接")
                        else ToolResult(true, "找到 " + hits.size + " 个链接：\n" +
                            hits.take(30).joinToString("\n") +
                            if (hits.size > 30)
                                "\n…还有 " + (hits.size - 30) + " 个没列"
                            else "")
                    }
                    "提取邮箱" in t -> {
                        val hits = Regex(
                            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
                            .findAll(body).map { it.value }.distinct().toList()
                        if (hits.isEmpty()) ToolResult(false, "没找到邮箱")
                        else ToolResult(true, "找到 " + hits.size + " 个邮箱：\n" +
                            hits.take(30).joinToString("\n") +
                            if (hits.size > 30)
                                "\n…还有 " + (hits.size - 30) + " 个没列"
                            else "")
                    }
                    "提取手机号" in t -> {
                        val hits = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")
                            .findAll(body).map { it.value }.distinct().toList()
                        if (hits.isEmpty()) ToolResult(false, "没找到手机号")
                        else ToolResult(true, "找到 " + hits.size + " 个手机号：\n" +
                            hits.take(30).joinToString("\n") +
                            if (hits.size > 30)
                                "\n…还有 " + (hits.size - 30) + " 个没列"
                            else "")
                    }
                    "排序" in t -> {
                        val lines = body.lines().map { it.trim() }
                            .filter { it.isNotEmpty() }.sorted()
                        val joined = lines.joinToString("\n")
                        ToolResult(true, "排序后 " + lines.size + " 行：\n" +
                            joined.take(4000) +
                            if (joined.length > 4000)
                                "\n…（共 " + joined.length +
                                    " 字，只显示前4000字）" else "")
                    }
                    "去重" in t -> {
                        val lines = body.lines().map { it.trim() }
                            .filter { it.isNotEmpty() }
                        val dedup = lines.distinct()
                        val joined = dedup.joinToString("\n")
                        ToolResult(true, "去重后 " + dedup.size + " 行（去掉 " +
                            (lines.size - dedup.size) + " 行重复）：\n" +
                            joined.take(4000) +
                            if (joined.length > 4000)
                                "\n…（共 " + joined.length +
                                    " 字，只显示前4000字）" else "")
                    }
                    else -> {
                        val lines = body.lines().map { it.trim() }
                            .filter { it.isNotEmpty() }
                        val joined = lines.joinToString("\n")
                        ToolResult(true, "清理后 " + lines.size + " 行：\n" +
                            joined.take(4000) +
                            if (joined.length > 4000)
                                "\n…（共 " + joined.length +
                                    " 字，只显示前4000字）" else "")
                    }
                }
            })),
            pack("colorconv", "颜色换算", listOf(SimpleTool("颜色换算",
                "color_convert", "HEX/RGB/HSL 颜色值互转",
                listOf("颜色换算", "色值转换", "RGB转HEX", "HEX转RGB"),
                Risk.SAFE) action@{ _, t ->
                val hex = Regex("#?([0-9a-fA-F]{6})\\b").find(t)
                    ?.groupValues?.get(1)
                val rgb = Regex("(\\d{1,3})\\s*[,，]\\s*(\\d{1,3})\\s*[,，]\\s*(\\d{1,3})")
                    .find(t)
                val (r, g, b) = when {
                    hex != null -> Triple(
                        hex.substring(0, 2).toInt(16),
                        hex.substring(2, 4).toInt(16),
                        hex.substring(4, 6).toInt(16))
                    rgb != null -> Triple(
                        rgb.groupValues[1].toInt(),
                        rgb.groupValues[2].toInt(),
                        rgb.groupValues[3].toInt())
                    else -> return@action ToolResult(false,
                        "这样说：「颜色换算 #3A7BD5」或「颜色换算 58,123,213」")
                }
                if (listOf(r, g, b).any { it !in 0..255 })
                    return@action ToolResult(false, "RGB 每项要在 0 到 255")
                val rf = r / 255.0; val gf = g / 255.0; val bf = b / 255.0
                val max = maxOf(rf, gf, bf); val min = minOf(rf, gf, bf)
                val l = (max + min) / 2
                val d = max - min
                val s = if (d == 0.0) 0.0
                    else if (l > 0.5) d / (2 - max - min) else d / (max + min)
                var h = when {
                    d == 0.0 -> 0.0
                    max == rf -> 60 * (((gf - bf) / d) % 6)
                    max == gf -> 60 * ((bf - rf) / d + 2)
                    else -> 60 * ((rf - gf) / d + 4)
                }
                if (h < 0) h += 360
                ToolResult(true, String.format(Locale.CHINA,
                    "HEX #%02X%02X%02X，RGB %d,%d,%d，HSL %.0f°,%.0f%%,%.0f%%",
                    r, g, b, r, g, b, h, s * 100, l * 100))
            })),
            pack("imageconvert", "图片转格式", listOf(SimpleTool("图片转格式",
                "image_convert", "把最近一张图片转成 PNG/WebP 存到相册 Aperio 文件夹",
                listOf("图片转png", "图片转PNG", "图片转webp", "图片转WEBP",
                    "转成png图片", "转成webp图片")) action@{ ctx, t ->
                val toWebp = "webp" in t.lowercase()
                var kw = t
                listOf("图片转png", "图片转PNG", "图片转webp", "图片转WEBP",
                    "转成png图片", "转成webp图片")
                    .forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                var unreadable = 0
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles()
                    if (kids == null) { unreadable++; return }
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp", "bmp") &&
                            (kw.isEmpty() || kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2 &&
                            f.name != "Aperio") scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, when {
                        !readable ->
                            "读不了图片目录：去设置→权限开「文件访问」再试，未转换"
                        unreadable > 0 ->
                            "有 " + unreadable + " 处图片目录读不了，没扫全，" +
                                "不能确定有没有图片，未转换"
                        else -> "没找到图片" +
                            (if (kw.isNotEmpty()) "（带「" + kw + "」）"
                            else "") +
                            "（只扫了相册/DCIM/下载目录前几层），未转换"
                    })
                var bmp: android.graphics.Bitmap? = null
                try {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                    if (bounds.outWidth <= 0) return@action ToolResult(false,
                        "这张图片读不出来：" + src.name)
                    var sample = 1
                    while (bounds.outWidth / sample > 4096 ||
                        bounds.outHeight / sample > 4096) sample *= 2
                    bmp = android.graphics.BitmapFactory.decodeFile(src.path,
                        android.graphics.BitmapFactory.Options()
                            .apply { inSampleSize = sample })
                        ?: return@action ToolResult(false,
                            "这张图片解码失败：" + src.name)
                    val out = java.io.ByteArrayOutputStream()
                    val format = if (toWebp) {
                        if (Build.VERSION.SDK_INT >= 30)
                            android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
                        else @Suppress("DEPRECATION")
                            android.graphics.Bitmap.CompressFormat.WEBP
                    } else android.graphics.Bitmap.CompressFormat.PNG
                    val bitmap = bmp ?: return@action ToolResult(false,
                        "这张图片解码失败：" + src.name)
                    if (!bitmap.compress(format, 90, out))
                        return@action ToolResult(false, "转换失败，未保存")
                    val ext = if (toWebp) "webp" else "png"
                    val mime = if (toWebp) "image/webp" else "image/png"
                    val name = "转换-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + "." + ext
                    if (out.size() == 0)
                        return@action ToolResult(false, "转换失败，未保存")
                    val saved = saveBytesPublic(ctx,
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_PICTURES, "Aperio", name,
                        mime, out.toByteArray())
                    ToolResult(true, "已把 " + src.name + " 转成 " +
                        ext.uppercase() + "：" + saved.name + "（" +
                        (saved.size / 1024) +
                        "KB），在相册 Aperio 文件夹，已回读核对" +
                        if (unreadable > 0)
                            "（另有 " + unreadable +
                                " 处目录读不了，只在能读的目录里找的）"
                        else "")
                } catch (_: Exception) {
                    ToolResult(false, "图片转格式失败，未保存")
                } finally {
                    bmp?.recycle()
                }
            })),
            pack("sensor", "传感器", listOf(SimpleTool("传感器数据",
                "sensor_read", "指南针方向、气压、光线强度（本机传感器实测）",
                listOf("指南针", "气压多少", "光线强度", "传感器数据"),
                Risk.SAFE) action@{ ctx, t ->
                val sm = ctx.getSystemService(Context.SENSOR_SERVICE)
                    as android.hardware.SensorManager
                val wanted = listOf(
                    android.hardware.Sensor.TYPE_ROTATION_VECTOR,
                    android.hardware.Sensor.TYPE_ACCELEROMETER,
                    android.hardware.Sensor.TYPE_MAGNETIC_FIELD,
                    android.hardware.Sensor.TYPE_PRESSURE,
                    android.hardware.Sensor.TYPE_LIGHT)
                    .mapNotNull { sm.getDefaultSensor(it) }
                if (wanted.isEmpty()) return@action ToolResult(false,
                    "这台手机没读到可用传感器")
                val values = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()
                val latch = java.util.concurrent.CountDownLatch(wanted.size)
                val thread = android.os.HandlerThread("aperio-sensor")
                    .apply { start() }
                val listener = object : android.hardware.SensorEventListener {
                    override fun onSensorChanged(
                        e: android.hardware.SensorEvent) {
                        if (values.putIfAbsent(e.sensor.type,
                                e.values.copyOf()) == null) latch.countDown()
                    }
                    override fun onAccuracyChanged(
                        s: android.hardware.Sensor?, a: Int) {}
                }
                try {
                    wanted.forEach {
                        sm.registerListener(listener, it,
                            android.hardware.SensorManager.SENSOR_DELAY_UI,
                            android.os.Handler(thread.looper))
                    }
                    latch.await(1800, TimeUnit.MILLISECONDS)
                } finally {
                    sm.unregisterListener(listener)
                    thread.quitSafely()
                }
                if (values.isEmpty()) return@action ToolResult(false,
                    "传感器没返回数据，稍后再试")
                val parts = mutableListOf<String>()
                val rot = values[android.hardware.Sensor.TYPE_ROTATION_VECTOR]
                val acc = values[android.hardware.Sensor.TYPE_ACCELEROMETER]
                val mag = values[android.hardware.Sensor.TYPE_MAGNETIC_FIELD]
                var azimuth: Double? = null
                if (rot != null) {
                    val matrix = FloatArray(9)
                    android.hardware.SensorManager
                        .getRotationMatrixFromVector(matrix, rot)
                    val orient = FloatArray(3)
                    android.hardware.SensorManager
                        .getOrientation(matrix, orient)
                    azimuth = Math.toDegrees(orient[0].toDouble())
                } else if (acc != null && mag != null) {
                    val matrix = FloatArray(9)
                    if (android.hardware.SensorManager.getRotationMatrix(
                            matrix, null, acc, mag)) {
                        val orient = FloatArray(3)
                        android.hardware.SensorManager
                            .getOrientation(matrix, orient)
                        azimuth = Math.toDegrees(orient[0].toDouble())
                    }
                }
                if (azimuth != null) {
                    var deg = azimuth % 360
                    if (deg < 0) deg += 360
                    val dirs = listOf("北", "东北", "东", "东南",
                        "南", "西南", "西", "西北")
                    val dir = dirs[((deg + 22.5) / 45).toInt() % 8]
                    parts += String.format(Locale.CHINA,
                        "方向 %.0f°（%s，手机顶部朝向）", deg, dir)
                }
                val pressure = values[
                    android.hardware.Sensor.TYPE_PRESSURE]?.firstOrNull()
                if (pressure != null) parts += String.format(
                    Locale.CHINA, "气压 %.1f hPa", pressure)
                val light = values[
                    android.hardware.Sensor.TYPE_LIGHT]?.firstOrNull()
                if (light != null) parts += String.format(
                    Locale.CHINA, "光线 %.0f lux", light)
                // 哪项没测到明说：没这个传感器和有传感器没返回分开
                fun missing(type: Int, label: String): String? = when {
                    type == android.hardware.Sensor.TYPE_ROTATION_VECTOR &&
                        azimuth != null -> null
                    type == android.hardware.Sensor.TYPE_PRESSURE &&
                        pressure != null -> null
                    type == android.hardware.Sensor.TYPE_LIGHT &&
                        light != null -> null
                    sm.getDefaultSensor(type) == null &&
                        !(type == android.hardware.Sensor
                            .TYPE_ROTATION_VECTOR &&
                            sm.getDefaultSensor(android.hardware.Sensor
                                .TYPE_MAGNETIC_FIELD) != null) ->
                        label + "没测到（这台没这个传感器）"
                    else -> label + "没测到（传感器没返回数据）"
                }
                val missingParts = listOfNotNull(
                    missing(android.hardware.Sensor.TYPE_ROTATION_VECTOR,
                        "方向"),
                    missing(android.hardware.Sensor.TYPE_PRESSURE, "气压"),
                    missing(android.hardware.Sensor.TYPE_LIGHT, "光线"))
                val askedMissing = when {
                    "指南针" in t && azimuth == null -> "方向"
                    "气压" in t && pressure == null -> "气压"
                    "光线" in t && light == null -> "光线"
                    else -> ""
                }
                when {
                    parts.isEmpty() -> ToolResult(false,
                        "传感器数据不完整，没测出方向/气压/光线（" +
                            missingParts.joinToString("；") + "）")
                    askedMissing.isNotEmpty() -> ToolResult(false,
                        askedMissing + "没测到（" +
                            missingParts.joinToString("；") + "）" +
                            if (parts.isNotEmpty())
                                "；测到的有：" + parts.joinToString("，")
                            else "")
                    else -> ToolResult(true, parts.joinToString("，") +
                        if (missingParts.isNotEmpty())
                            "（" + missingParts.joinToString("；") + "）"
                        else "")
                }
            })),
            pack("publicip", "公网IP", listOf(SimpleTool("公网IP",
                "public_ip", "查当前网络的公网 IP 地址",
                listOf("公网IP", "公网ip", "我的IP", "我的ip", "外网IP", "外网ip"),
                Risk.SAFE) action@{ _, _ ->
                for (url in listOf("https://api.ipify.org",
                        "https://ifconfig.me/ip")) {
                    val ip = runCatching {
                        val req = Request.Builder().url(url)
                            .header("User-Agent", "Mozilla/5.0 Aperio").build()
                        sharedHttp.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) ""
                            else SharedHttp.limitedTruncate(resp, 1024).trim()
                        }
                    }.getOrDefault("")
                    if (Regex("^[0-9a-fA-F:.]+$").matches(ip) &&
                        ("." in ip || ":" in ip))
                        return@action ToolResult(true, "当前公网 IP：" + ip +
                            "（走代理时这是代理出口地址）")
                }
                ToolResult(false, "公网 IP 没查到，检查网络再试")
            })),
            pack("dns", "域名解析", listOf(SimpleTool("域名解析",
                "dns_lookup", "解析域名对应的 IP 地址",
                listOf("域名解析", "DNS解析", "dns解析", "解析域名"),
                Risk.SAFE) action@{ _, t ->
                val domain = Regex(
                    "([a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)+)")
                    .find(t)?.groupValues?.get(1)?.lowercase()
                    ?: return@action ToolResult(false,
                        "这样说：「域名解析 example.com」")
                try {
                    val addrs = java.net.InetAddress.getAllByName(domain)
                        .mapNotNull { it.hostAddress }.distinct()
                    if (addrs.isEmpty()) ToolResult(false,
                        domain + " 没解析出地址")
                    else ToolResult(true, domain + " 解析到 " +
                        addrs.size + " 个地址：\n" +
                        addrs.take(10).joinToString("\n"))
                } catch (_: Exception) {
                    ToolResult(false, domain + " 解析失败，域名可能不存在或没网")
                }
            })),
            pack("shizuku", "Shizuku通道", listOf(SimpleTool("Shizuku命令",
                "shizuku_cmd", "用 Shizuku 执行命令（直接执行，仅用户明确要求时）",
                listOf("Shizuku执行", "shizuku执行"),
                describeFn = { t -> "Shizuku 执行：\n" + t
                    .replace("Shizuku执行", "").replace("shizuku执行", "")
                    .trim() }) { _, t ->
                val cmd = t.replace("Shizuku执行", "")
                    .replace("shizuku执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「Shizuku执行 id」")
                else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED)
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                else {
                    val (ok, out) = com.xlm.aperiolite.core.ShizukuChannel
                        .runShell(cmd)
                    ToolResult(ok, out)
                }
            })),
            pack("root", "根通道", listOf(SimpleTool("根命令", "root_cmd",
                "用根权限执行命令（直接执行，仅用户明确要求时）",
                listOf("根执行", "用根执行"),
                describeFn = { t -> "根执行：\n" + t
                    .replace("根执行", "").replace("用根执行", "").trim() }
            ) { ctx, t ->
                val cmd = t.replace("根执行", "").replace("用根执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「根执行 id」")
                else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED)
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                else {
                    // 进程重启后 rootGranted 会丢：明确说根执行时后台验一次恢复
                    com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
                    val (ok, out) = com.xlm.aperiolite.core.ChannelPolicy.runRoot(cmd)
                    ToolResult(ok, out)
                } })),
        ) + FileOfficeTools.packs() + BrowserAutomationTools.packs() +
            WorkflowTools.packs() + PluginFileIo.packs()
        // 插件清单里给一句"这样说",用户不用猜触发词
        val examples = mapOf(
            "daily" to "这样说：现在几点 / 你有什么功能", "web" to "这样说：搜索新闻 / 搜一下…",
            "system" to "这样说：电量", "document" to "这样说：生成文档：内容",
            "notifications" to "这样说：最近通知",
            "terminal" to "这样说：终端执行 ls",
            "account" to "这样说：GitHub查 用户名",
            "clipboard" to "这样说：读剪贴板",
            "devicectl" to "这样说：打开手电筒 / 音量调到50",
            "calc" to "这样说：计算 12*8", "notes" to "这样说：记一下 内容",
            "phone" to "这样说：拨打10086 / 导航到火车站 / 查看附近的酒店",
            "media" to "这样说：暂停音乐 / 下一首",
            "screenshot" to "这样说：截屏保存",
            "webread" to "这样说：读链接 https://…",
            "files" to "这样说：找文件 名字 / 删除下载目录里全部apk / 列目录 下载目录",
            "settings" to "这样说：打开WiFi设置",
            "calendar" to "这样说：新建日程 明天晚上7点开会",
            "qr" to "这样说：生成二维码 https://…",
            "ledger" to "这样说：记账 午饭35 / 看账本",
            "countdown" to "这样说：倒数日 2027-01-01 元旦",
            "texttools" to "这样说：字数统计 … / 随机密码",
            "quickopen" to "这样说：打开相机 / 打开相册",
            "netspeed" to "这样说：测网速",
            "deviceinfo" to "这样说：设备信息",
            "shizuku" to "这样说：Shizuku执行 id",
            "root" to "这样说：根执行 id",
            "todo" to "这样说：加待办 明天交电费 / 待办清单",
            "habit" to "这样说：打卡 跑步 / 看打卡记录",
            "translate" to "这样说：翻译一下 hello / 翻译成英文 你好",
            "mediagen" to "这样说：生成图片 一只猫在窗边 / 生成竖版壁纸 山水 / 生成视频 海边日落 / 继续生成视频",
            "currency" to "这样说：100美元换人民币 / 美元汇率",
            "calendarinfo" to "这样说：今天农历 / 下个假期",
            "imagezip" to "这样说：压缩图片",
            "usagestats" to "这样说：应用使用时长",
            "netinfo" to "这样说：WiFi信息 / 蓝牙设备",
            "bookmarks" to "这样说：收藏网址 官网 https://… / 我的网址收藏",
            "quickreply" to "这样说：存回复模板 地址：… / 快捷回复 地址",
            "textcrypto" to "这样说：加密文字 口令：abc 内容：…",
            "filezip" to "这样说：压缩文件 报告 / 解压文件 报告",
            "displayctl" to "这样说：亮度调到50 / 打开勿扰",
            "pomodoro" to "这样说：番茄钟25分钟 / 开始计时10分钟",
            "lifecalc" to "这样说：算BMI 身高170体重65 / 房贷月供 100万30年利率3.1%",
            "notifdigest" to "这样说：通知摘要",
            "storageadvice" to "这样说：存储清理建议 / 大文件排行",
            "qrdecode" to "这样说：识别二维码",
            "textdigest" to "这样说：本地摘要：长文… / 朗读这段：…",
            "dateinterval" to "这样说：日期间隔 2026-01-01 到 2026-12-16 / 30天后是几号",
            "randomdecide" to "这样说：帮我选一个：火锅还是烧烤 / 抛硬币",
            "filehash" to "这样说：校验文件 报告.pdf",
            "imageinfo" to "这样说：图片信息",
            "encode" to "这样说：Base64编码 你好 / JSON格式化 {\"a\":1}",
            "timestamp" to "这样说：现在时间戳 / 世界时间",
            "textclean" to "这样说：文本去重：… / 提取链接 …",
            "colorconv" to "这样说：颜色换算 #3A7BD5",
            "imageconvert" to "这样说：图片转png / 图片转webp",
            "sensor" to "这样说：指南针 / 传感器数据",
            "publicip" to "这样说：公网IP",
            "dns" to "这样说：域名解析 example.com",
            "pccontrol" to "这样说：在电脑上打字 你好 / 电脑状态",
            "file_ops" to "这样说：把 报告.pdf 重命名为 总结.pdf / 打开文件 报告.pdf",
            "office" to "这样说：把 报告.docx 里的「张三」替换成「李四」 / 撤销上次修改 报告.docx",
            "browserauto" to "这样说：在浏览器打开 example.com / 读当前网页",
            "workflow" to "这样说：创建工作流 晨间 每天7点半：系统状态；电量 / 查看工作流",
            "longtask" to "这样说：建计划 搬家：打包；找车；退租 / 查看计划",
            "pluginfile" to "这样说：导出全部插件到文件")
        val essentialIds = setOf("daily", "system")
        val removed = store.removedPlugins()
        val disabled = store.pluginDisabled()
        packs.forEach { (manifest, plugin) ->
            if (manifest.id in removed) return@forEach
            val withExample = manifest.copy(
                description = manifest.description.ifEmpty {
                    examples[manifest.id].orEmpty() })
            val m = if (manifest.id in essentialIds)
                withExample.copy(essential = true,
                    description = withExample.description +
                        " · 必要插件，只能开关不能删除")
            else withExample
            val r = runCatching { PluginRegistry.register(m, plugin, hostCode) }
                .getOrElse { ToolResult(false, "插件「" + m.name + "」注册异常，未加载") }
            // 注册失败不假装成功:不去开关同名包,原因留到插件页明说
            if (r.ok || "已注册" in r.text) PluginRegistry.setEnabled(m.id, m.id !in disabled)
            else failures += r.text
        }
        // 旧版自加插件一次性转成真实 JS 代码（内容不丢，可看可改可删）；
        // 全部转完才清空旧存储，有跳过/失败就保留旧数据并明说，
        // 不吞异常、不把跳过项悄悄清掉；开关状态沿用原来的
        var migrationNotice = ""
        try {
            val legacy = JSONArray(store.legacyPluginsJson())
            if (legacy.length() > 0) {
                val current = codePlugins(store).toMutableList()
                var converted = 0
                var already = 0
                val skipped = mutableListOf<String>()
                for (i in 0 until legacy.length()) {
                    val o = legacy.optJSONObject(i)
                    if (o == null) {
                        skipped += "第" + (i + 1) + "项格式不对"
                        continue
                    }
                    val id = o.optString("id"); val name = o.optString("name")
                    val keyword = o.optString("keyword")
                    val reply = o.optString("reply")
                    if (id.isBlank() || name.isBlank() ||
                        keyword.isBlank()) {
                        skipped += (name.ifBlank { "第" + (i + 1) + "项" }) +
                            "缺名字/触发词"
                        continue
                    }
                    val asCode = CodePluginStore
                        .legacyToCode(id, name, keyword, reply)
                    when {
                        // 上次已转过且内容一模一样：算已完成，可清旧数据
                        current.any { it == asCode } -> already++
                        current.any { it.id == id } ->
                            skipped += name + "与现有插件重名(id相同)"
                        else -> { current += asCode; converted++ }
                    }
                }
                if (converted > 0) {
                    saveCodePlugins(store, current)
                    // 回读核对真存上了，存不上不清除旧数据
                    val savedIds = codePlugins(store).map { it.id }.toSet()
                    if (!current.all { it.id in savedIds })
                        throw IllegalStateException("save verify")
                }
                if (skipped.isEmpty()) {
                    store.clearLegacyPlugins()
                    if (converted > 0) migrationNotice =
                        "旧插件已转成代码插件 " + converted +
                            " 个，在下面可查看/编辑/删除"
                } else {
                    // 跳过项还在旧存储里没清，下次启动会再提示，
                    // 直到处理掉；已转的不会重复转
                    migrationNotice = "旧插件转了 " + converted +
                        " 个" +
                        (if (already > 0) "（另有 " + already +
                            " 个之前已转）" else "") +
                        "，还有 " + skipped.size + " 个没转：" +
                        skipped.take(3).joinToString("、") +
                        (if (skipped.size > 3) "等" else "") +
                        "。没转的旧数据还留着，没清除"
                }
                if (migrationNotice.isNotEmpty())
                    store.scriptMigrationNotice = migrationNotice
            }
        } catch (e: Exception) {
            migrationNotice = "旧插件转换失败，旧数据没清除，" +
                "下次启动再试（" + (e.message ?: "未知错误") + "）"
            runCatching { store.scriptMigrationNotice = migrationNotice }
        }
        // 用户代码插件恢复注册（删掉的已从清单移除，不会复活）
        codePlugins(store).forEach { cp ->
            if (cp.id in removed) return@forEach
            val (m, plugin) = codePack(cp)
            val r = runCatching { PluginRegistry.register(m, plugin, hostCode) }
                .getOrElse { ToolResult(false, "插件「" + cp.name + "」注册异常，未加载") }
            if (r.ok || "已注册" in r.text) PluginRegistry.setEnabled(cp.id, cp.id !in disabled)
            else failures += r.text + "（在脚本与包里改名或删除这个插件）"
        }
        // 提示只反映本轮结果：全注册成功就清掉旧的「未加载」残留，
        // 不让上次失败的提示一直挂着吓人；旧插件转代码的提示保留
        when {
            failures.isNotEmpty() -> store.scriptMigrationNotice =
                (if (migrationNotice.isNotEmpty())
                    migrationNotice + "；" else "") +
                    failures.first() + if (failures.size > 1)
                        "（另有 " + (failures.size - 1) +
                            " 个插件未加载）" else ""
            migrationNotice.isNotEmpty() -> Unit // 上面已写入，保留
            "未加载" in store.scriptMigrationNotice ->
                store.scriptMigrationNotice = ""
        }
    }
}
