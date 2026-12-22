package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolCandidateSelector
import com.xlm.aperiolite.tools.safe

/**
 * 这轮给模型看哪几个工具（AP 自己的短名单）。
 *
 * 为什么要有它：AP 的工具近两百个，全量塞给模型，模型就
 * 选错、填参不稳，还会把整屏清单念出来。直达路由
 * （DirectRouter）看的是全量、本地关键词命中就办，不受
 * 这里影响；这里只管「发给模型的那份清单」长什么样，
 * 能办的事不会因为没进短名单就消失——用户原话直达、
 * 模型说不够用时单轮放宽（widenOnce）都还在。
 *
 * 短名单的构成，按顺序：
 * 1. 常驻的日常骨架（ALWAYS_SHOWN，存在才带）；
 * 2. 刚办成过的工具（JustUsedTools），多轮连续填下一条
 *    时不把正在用的插件筛掉；
 * 3. 按用户原话打分挑的 12–20 个，口语说法命中最重。
 * 能力清单不在名单里：那是给用户看的总览，走本地精简
 * 摘要（briefCatalog），不许模型自由调出整屏名字。
 */
object ModelShortlist {
    /** 只走本地直达、不给模型看的工具。 */
    val LOCAL_ONLY_TOOLS = setOf("capability_list")

    /** 常驻骨架（真实 nameEn）：打开应用、看屏幕、搜索、
     *  文件、状态、时间、翻译，日常办事的底座始终在。 */
    val ALWAYS_SHOWN = listOf(
        "open_app", "app_operate", "screen", "web_search",
        "find_file", "read_file", "write_file", "system_status",
        "datetime", "translate_text")

    /** 按原话挑的那部分，正常夹在这个区间里。 */
    const val MIN_PICKED = 12
    const val MAX_PICKED = 20

    /**
     * 用户口头怎么说（键是真实 nameEn）。模型认的是工具
     * 说明，用户说的是「去水印」「连耳机」这种口语；
     * 口语整词命中权重最高，用户怎么说就怎么认。
     * 表里没有的外装插件（script_ 开头）按工具中文名抽
     * 简称兜底，见 spokenNames，保证每个插件都有口语面。
     */
    private val SPOKEN_NAMES: Map<String, List<String>> = mapOf(
        "open_app" to listOf("打开", "启动", "开一下", "进一下"),
        "app_operate" to listOf("点一下", "帮我点", "操作", "填一下"),
        "screen" to listOf("看屏幕", "现在屏幕", "截屏看看", "屏幕上"),
        "web_search" to listOf("搜一下", "查一下", "联网查", "搜搜"),
        "find_file" to listOf("找文件", "文件在哪", "搜文件"),
        "read_file" to listOf("打开文件看", "读一下文件", "看文件内容"),
        "write_file" to listOf("保存为", "存成文件", "写到文件"),
        "delete_files" to listOf("删掉", "删除", "清掉"),
        "storage_advice" to listOf("清除手机垃圾", "清理垃圾",
            "扫描手机文件", "清理缓存", "存储概览", "大文件"),
        "system_status" to listOf("电量", "还剩多少电", "手机状态"),
        "datetime" to listOf("现在几点", "今天几号", "星期几"),
        "translate_text" to listOf("翻译", "译一下", "翻成中文", "翻成英文"),
        "set_reminder" to listOf("提醒我", "到点叫我", "记个提醒"),
        "flashlight" to listOf("手电筒", "照一下", "开灯"),
        "volume" to listOf("音量", "声音大点", "声音小点", "静音"),
        "remove_watermark" to listOf("去水印", "去掉水印", "消水印"),
        "image_crop" to listOf("裁剪", "裁边", "去贴纸", "去除多余", "裁掉"),
        "image_rotate" to listOf("旋转", "转正", "翻转"),
        "image_filter" to listOf("滤镜", "美颜", "调亮", "修图"),
        "image_text" to listOf("加文字", "加水印", "写字上去"),
        "remove_video_watermark" to listOf("视频去水印", "去视频水印"),
        "generate_image" to listOf("画一张", "生成图片", "做张图"),
        "generate_video" to listOf("生成视频", "做个视频"),
        "bluetooth_manage" to listOf("蓝牙", "连耳机", "配对"),
        "nearby_poi" to listOf("附近", "周边", "哪有"),
        "train_12306" to listOf("火车票", "高铁", "查车次"),
        "ledger" to listOf("记账", "花了多少钱", "记一笔"),
        "todo_list" to listOf("待办", "记个事", "别忘了做"),
        "quick_note" to listOf("随手记", "记下来", "备忘"),
        "read_aloud" to listOf("念出来", "读给我听", "朗读"),
        "clipboard_read" to listOf("剪贴板", "刚复制的"),
        "check_app" to listOf("装没装", "有没有装", "查应用"))

    /** 一个工具的口语说法：内置表优先；外装插件用中文名
     *  抽简称（去掉「工具/插件/应用」后缀，登记/记录这类
     *  核心词单独成说法），如「口腔就诊登记」认「登记」。 */
    fun spokenNames(tool: Tool): List<String> {
        val t = tool.safe()
        SPOKEN_NAMES[t.nameEn]?.let { return it }
        val core = t.name.trim()
            .removeSuffix("工具").removeSuffix("插件")
            .removeSuffix("应用").trim()
        val out = LinkedHashSet<String>()
        if (core.length >= 2) out += core
        for (w in listOf("登记", "录入", "记录", "台账", "档案",
            "账本", "库存", "考勤", "会员", "客户", "订单"))
            if (w in core) out += w
        if (core.length >= 4) out += core.takeLast(4)
        return out.toList()
    }

    /**
     * 原话和工具对不对得上：口语说法整词命中最重，其次
     * 工具中文名整词，再次名字/英文名/说明的词面重合。
     * 词面切分复用 ToolCandidateSelector.grams（AP 候选
     * 筛选早就定好的中文二字组+英文词口径），不在这里
     * 再抄一份，免得两处口径漂移。
     */
    internal fun matchScore(userText: String,
                            userPieces: Set<String>,
                            tool: Tool): Int {
        val t = tool.safe()
        var s = 0
        for (spoken in spokenNames(t))
            if (spoken.length >= 2 && spoken in userText) s += 12
        if (t.name.length >= 2 && t.name in userText) s += 10
        s += userPieces.intersect(
            ToolCandidateSelector.grams(t.name)).size * 3
        s += userPieces.intersect(
            ToolCandidateSelector.grams(
                t.description.take(200))).size
        val enParts = t.nameEn.lowercase().split("_")
            .filter { it.length >= 3 }.toSet()
        s += userPieces.intersect(enParts).size * 2
        return s
    }

    /** 挑好的短名单。[pickedCount] 是按原话挑进来的个数
     *  （不含常驻和刚用过的），[bestScore] 是最高匹配分，
     *  都给日志/排查用，调用方只拿 tools 也行。 */
    data class Shortlist(
        val tools: List<Tool>,
        val pickedCount: Int,
        val bestScore: Int)

    /**
     * 挑这轮的短名单。入参 [tools] 是调用方已经按启用
     * 状态筛过的集合，这里再滤掉禁止级、当前不可用、
     * 只走本地的和重名的。
     * [pickLimit] 是按原话挑的个数上限：正常夹在 12–20；
     * 弱模型能力标签给得更小时尊重它（但不低于 3），
     * 传 0/负数按默认 14。没命中也只给常驻+刚用过的+
     * 少量补位，绝不回全量——模型真不够用走 widenOnce。
     */
    fun pick(userText: String, tools: List<Tool>,
             keepNames: Set<String> = emptySet(),
             pickLimit: Int = 14): Shortlist {
        val usable = tools.map { it.safe() }.filter {
            it.risk != Risk.BLOCK && it.available() &&
                it.nameEn !in LOCAL_ONLY_TOOLS &&
                it.nameEn.isNotBlank()
        }.distinctBy { it.nameEn }
        val byName = usable.associateBy { it.nameEn }
        val pinned = LinkedHashSet<Tool>()
        for (n in ALWAYS_SHOWN) byName[n]?.let { pinned += it }
        for (n in keepNames) byName[n]?.let { pinned += it }
        val cap = when {
            pickLimit <= 0 -> 14
            pickLimit < MIN_PICKED -> pickLimit.coerceAtLeast(3)
            else -> pickLimit.coerceAtMost(MAX_PICKED)
        }
        val rest = usable.filter { it !in pinned }
        val userPieces = ToolCandidateSelector.grams(userText)
        val scored = rest.map {
            it to matchScore(userText, userPieces, it)
        }.sortedByDescending { it.second }
        val best = scored.firstOrNull()?.second ?: 0
        val hits = scored.filter { it.second > 0 }
            .take(cap).map { it.first }
        // 命中太少时补几个常用位，模型至少有得选，不被迫
        // 误报办不了；补位仍封顶，不回全量
        val picked = if (hits.size >= minOf(3, cap)) hits else {
            val fill = rest.filter { it !in hits }
                .sortedBy { t ->
                    val i = ALWAYS_SHOWN.indexOf(t.nameEn)
                    if (i >= 0) i else ALWAYS_SHOWN.size
                }
            (hits + fill).take(minOf(3, cap))
        }
        return Shortlist((pinned + picked).toList(),
            picked.size, best)
    }

    /**
     * 模型说工具不够用时，单轮放宽一次：按同一句原话再
     * 挑一批没给过的。只放宽一轮由调用方保证，这里不
     * 记状态；常驻骨架已经给过了，不重复带。
     */
    fun widenOnce(userText: String, tools: List<Tool>,
                  alreadyShown: Set<String>,
                  extraCount: Int = 8): List<Tool> {
        val rest = tools.filter {
            it.safe().nameEn !in alreadyShown
        }
        return pick(userText, rest, emptySet(),
            extraCount.coerceIn(3, MAX_PICKED)).tools
            .filter { it.nameEn !in ALWAYS_SHOWN }
            .take(extraCount.coerceIn(1, MAX_PICKED))
    }

    /**
     * 用户问「你能做什么」时的本地精简总览，≤10 行：
     * 按用途分类计数+几个代表名，不整屏罗列近两百个
     * 名字。用户明说全部/详细才走能力清单工具全列。
     */
    fun briefCatalog(tools: List<Tool>): String {
        val usable = tools.map { it.safe() }.filter {
            it.available() && it.nameEn !in LOCAL_ONLY_TOOLS
        }.distinctBy { it.nameEn }
        val buckets = linkedMapOf<String, MutableList<String>>()
        for (tool in usable) {
            val n = tool.name
            val cat = when {
                tool.nameEn.startsWith("script_") -> "外装插件"
                n.startsWith("电脑") -> "电脑互联"
                listOf("文件", "目录", "文档", "压缩")
                    .any { it in n } -> "文件文档"
                listOf("图片", "视频", "照片", "水印", "滤镜",
                    "音乐", "朗读", "语音").any { it in n } ->
                    "图片视频声音"
                listOf("搜索", "网页", "浏览器", "新闻", "地图",
                    "酒店", "导航").any { it in n } -> "搜索出行"
                listOf("提醒", "日程", "待办", "记账", "笔记",
                    "登记", "记录").any { it in n } -> "生活记录"
                listOf("电量", "系统", "蓝牙", "亮度", "音量",
                    "手电筒", "应用", "屏幕").any { it in n } ->
                    "手机系统"
                else -> "其他"
            }
            buckets.getOrPut(cat) { mutableListOf() }.add(n)
        }
        val lines = mutableListOf(
            "当前可用 " + usable.size + " 个工具，自然说就能用：")
        for ((cat, names) in buckets) {
            if (lines.size >= 9) break
            lines += cat + " " + names.size + " 个：" +
                names.take(4).joinToString("、") +
                if (names.size > 4) " 等" else ""
        }
        lines += "如「搜索新闻」「打开微信」；想看完整名单说「列出全部工具」。"
        return lines.take(10).joinToString("\n")
    }
}

/**
 * 刚办成过的工具，下一轮短名单里留着。
 * 为什么：连续填入/连续改图是多轮的，上一轮刚用的
 * 插件下一轮被筛掉，模型就接不上。只记最近两轮成功
 * 的（进程内），失败不记——失败的工具不值得占位。
 */
object JustUsedTools {
    private val lock = Any()
    private var lastRound: Set<String> = emptySet()
    private var prevRound: Set<String> = emptySet()

    fun rememberSuccess(toolNames: Collection<String>) {
        val names = toolNames.filter {
            it.isNotBlank() &&
                it !in ModelShortlist.LOCAL_ONLY_TOOLS
        }.toSet()
        if (names.isEmpty()) return
        synchronized(lock) {
            prevRound = lastRound
            lastRound = names
        }
    }

    /** 下一轮要留住的工具名（最近两轮成功的并集）。 */
    fun keepNames(): Set<String> = synchronized(lock) {
        lastRound + prevRound
    }

    fun clear() = synchronized(lock) {
        lastRound = emptySet(); prevRound = emptySet()
    }
}
