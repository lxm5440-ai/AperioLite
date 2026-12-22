package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.safe

/**
 * Top1 工具分层暴露（2026-12-22 Gemini+克劳德评审落地）。
 * 197 个工具全量喂模型是「笨」主因：选错、整屏清单、填参不稳。
 * 规矩：
 * - 能力清单工具对模型隐藏，只走本地直达精简摘要（≤10 行）；
 * - 只暴露已启用且当前可用的工具（调用方传入的即已启用集，
 *   这里再滤 available/BLOCK/隐藏）；
 * - 常驻核心小集合 + 上一轮成功插件锁定 + 关键词/口语别名
 *   加权 Top 12–20，绝不回全量；
 * - 模型说工具不够时单轮扩召回一次（expandOnce），不报没工具。
 * 筛选只决定「这轮给模型看哪几个」，直达路由仍看全量，
 * 能办的事不因筛选消失。
 */
object ToolExposure {
    /** 对模型隐藏的元工具：只许本地直达，不许模型自由调。 */
    val HIDDEN_FROM_MODEL = setOf("capability_list")

    /** 常驻核心小集合（真实 nameEn）：日常办事骨架始终可见。 */
    val CORE = listOf(
        "open_app", "app_operate", "screen", "web_search",
        "find_file", "read_file", "write_file", "system_status",
        "datetime", "translate_text")

    const val MIN_DYNAMIC = 12
    const val MAX_DYNAMIC = 20

    /**
     * 口语别名（克劳德：每插件 3–5 个口语别名比调算法收益大）。
     * 键是真实 nameEn；外装插件（script_）按工具名抽简称兜底，
     * 见 aliasesFor。别名命中权重最高，用户怎么说就怎么认。
     */
    private val ALIASES: Map<String, List<String>> = mapOf(
        "open_app" to listOf("打开", "启动", "开一下", "进一下"),
        "app_operate" to listOf("点一下", "帮我点", "操作", "填一下"),
        "screen" to listOf("看屏幕", "现在屏幕", "截屏看看", "屏幕上"),
        "web_search" to listOf("搜一下", "查一下", "联网查", "搜搜"),
        "find_file" to listOf("找文件", "文件在哪", "搜文件"),
        "read_file" to listOf("打开文件看", "读一下文件", "看文件内容"),
        "write_file" to listOf("保存为", "存成文件", "写到文件"),
        "delete_files" to listOf("删掉", "删除", "清掉"),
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

    /** 工具的口语别名：内置表优先；外装插件用名字抽简称
     *  （去「工具/插件」后缀、取核心词），保证每个插件都有别名面。 */
    fun aliasesFor(tool: Tool): List<String> {
        val t = tool.safe()
        ALIASES[t.nameEn]?.let { return it }
        val core = t.name.trim()
            .removeSuffix("工具").removeSuffix("插件")
            .removeSuffix("应用").trim()
        val out = LinkedHashSet<String>()
        if (core.length >= 2) out += core
        // 名字里的登记/记录类核心词单独成别名（口头简称）
        for (w in listOf("登记", "录入", "记录", "台账", "档案",
            "账本", "库存", "考勤", "会员", "客户", "订单"))
            if (w in core) out += w
        if (core.length >= 4) out += core.takeLast(4)
        return out.toList()
    }

    private val SPLIT_RE =
        Regex("[\\s，。！？、；：,.!?;:'\"“”‘’~～…·\\-—_()（）\\[\\]/]+")
    private val NON_ALNUM_RE = Regex("[^a-z0-9]+")

    /** 中文二字组 + 英文词（与 ToolCandidateSelector 同口径）。 */
    internal fun grams(text: String): Set<String> {
        val out = HashSet<String>()
        for (part in text.lowercase().split(SPLIT_RE)) {
            if (part.isEmpty()) continue
            if (part.all { it.code < 0x2E80 }) {
                if (part.length >= 2) out += part
            } else {
                val cjk = part.filter { it.code >= 0x2E80 }
                if (cjk.length == 1) out += cjk
                for (i in 0 until cjk.length - 1)
                    out += cjk.substring(i, i + 2)
                part.split(NON_ALNUM_RE).forEach {
                    if (it.length >= 2) out += it
                }
            }
        }
        return out
    }

    /** 打分：别名整词命中 > 名字 > 英文名分词 > 说明。 */
    internal fun score(userText: String, userGrams: Set<String>,
                       tool: Tool): Int {
        val t = tool.safe()
        var s = 0
        for (alias in aliasesFor(t))
            if (alias.length >= 2 && alias in userText) s += 12
        if (t.name.length >= 2 && t.name in userText) s += 10
        s += userGrams.intersect(grams(t.name)).size * 3
        s += userGrams.intersect(grams(t.description.take(200))).size
        val enParts = t.nameEn.lowercase().split("_")
            .filter { it.length >= 3 }.toSet()
        s += userGrams.intersect(enParts).size * 2
        return s
    }

    data class Exposure(
        val tools: List<Tool>,
        /** 本轮动态召回数（不含核心/锁定）。 */
        val dynamicCount: Int,
        val topScore: Int)

    /**
     * 本轮给模型看的工具：核心（存在才带）+ 上一轮锁定 +
     * 关键词 Top [dynamicLimit]（夹在 12–20）。没命中也只给
     * 核心+锁定+常用补位，不回全量——模型真不够用走扩召回。
     * [dynamicLimit] 来自模型能力上限时可更小（弱模型少带），
     * 但不低于 3、不高于 20；传 0/负数按默认 14。
     */
    fun select(userText: String, tools: List<Tool>,
               lastUsedToolNames: Set<String> = emptySet(),
               dynamicLimit: Int = 14): Exposure {
        val usable = tools.map { it.safe() }.filter {
            it.risk != Risk.BLOCK && it.available() &&
                it.nameEn !in HIDDEN_FROM_MODEL &&
                it.nameEn.isNotBlank()
        }.distinctBy { it.nameEn }
        val byName = usable.associateBy { it.nameEn }
        val pinned = LinkedHashSet<Tool>()
        for (n in CORE) byName[n]?.let { pinned += it }
        for (n in lastUsedToolNames)
            byName[n]?.let { pinned += it }
        val cap = when {
            dynamicLimit <= 0 -> 14
            dynamicLimit < MIN_DYNAMIC -> dynamicLimit.coerceAtLeast(3)
            else -> dynamicLimit.coerceAtMost(MAX_DYNAMIC)
        }
        val rest = usable.filter { it !in pinned }
        val userGrams = grams(userText)
        val scored = rest.map {
            it to score(userText, userGrams, it)
        }.sortedByDescending { it.second }
        val top = scored.firstOrNull()?.second ?: 0
        val hits = scored.filter { it.second > 0 }
            .take(cap).map { it.first }
        // 命中太少补常用位（核心序外的高频），模型至少有得选，
        // 不被迫误报办不了；补位仍封顶 cap，不回全量
        val dynamic = if (hits.size >= minOf(3, cap)) hits else {
            val fill = rest.filter { it !in hits }
                .sortedBy { t ->
                    val i = CORE.indexOf(t.nameEn)
                    if (i >= 0) i else CORE.size
                }
            (hits + fill).take(minOf(3, cap))
        }
        return Exposure((pinned + dynamic).toList(),
            dynamic.size, top)
    }

    /** 单轮扩召回：模型说不够用时按新提示词再拉一批，
     *  与已选不重叠，最多一次由调用方保证。 */
    fun expandOnce(userText: String, tools: List<Tool>,
                   alreadySelected: Set<String>,
                   extraLimit: Int = 8): List<Tool> {
        val rest = tools.filter {
            it.safe().nameEn !in alreadySelected
        }
        return select(userText, rest, emptySet(),
            extraLimit.coerceIn(3, MAX_DYNAMIC)).tools
            .filter { it.nameEn !in CORE }
            .take(extraLimit.coerceIn(1, MAX_DYNAMIC))
    }

    /**
     * 能力总览本地精简摘要 ≤10 行：分类计数+代表名，
     * 不整屏罗列。用户明说全部/详细才走 CapabilityListTool 全列。
     */
    fun catalogSummary(tools: List<Tool>): String {
        val usable = tools.map { it.safe() }.filter {
            it.available() && it.nameEn !in HIDDEN_FROM_MODEL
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
 * 上一轮成功工具锁定：多轮连续操作不把刚用的插件筛掉。
 * 只记最近两轮成功工具名（进程内），失败不记。
 */
object RecentToolLock {
    private val lock = Any()
    private var lastRound: Set<String> = emptySet()
    private var prevRound: Set<String> = emptySet()

    fun recordSuccess(toolNames: Collection<String>) {
        val names = toolNames.filter {
            it.isNotBlank() &&
                it !in ToolExposure.HIDDEN_FROM_MODEL
        }.toSet()
        if (names.isEmpty()) return
        synchronized(lock) {
            prevRound = lastRound
            lastRound = names
        }
    }

    fun locked(): Set<String> = synchronized(lock) {
        lastRound + prevRound
    }

    fun clear() = synchronized(lock) {
        lastRound = emptySet(); prevRound = emptySet()
    }
}
