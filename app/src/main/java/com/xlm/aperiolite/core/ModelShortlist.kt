package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolCandidateSelector
import com.xlm.aperiolite.tools.safe

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexModelShortlist1 by lazy { Regex("[，,、；;。]|然后|接着|顺便|还有|另外|同时|" +
                "再(?=帮|把|查|记|清|打开|搜|删|写|读|发|设|调|连|去)") }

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
 * 短名单的构成，按顺序（总量受调用方预算封顶，见 pick；
 * 2026-12-24 用户定死工具/规则不许限制模型发挥，默认
 * 预算从 14 大幅提到 32、挑选封顶提到 64，零/低命中
 * 也补足多样候选，不再只给骨架+3 个让模型误报办不了；
 * 但 197 个全塞会让弱模型选错填参不稳，所以仍按原话
 * 相关性排序取预算内的一批，模型说不够用再 widenOnce
 * 放宽下一批——限制的是噪声量，不是模型能办的事）：
 * 1. 刚办成过的工具（JustUsedTools），多轮连续填下一条
 *    时不把正在用的插件筛掉；
 * 2. 多意图每段最对的那个 + 按原话打分的强命中，
 *    口语说法命中最重，明确说不要的降权；
 * 3. 常驻的日常骨架（ALWAYS_SHOWN）填剩余名额，
 *    强命中已经占满时骨架让位给更对口的工具。
 * 能力清单不进首轮名单：它不是办事工具，进名单只会
 * 让模型在任务句误调出整屏名字抢话（真机病灶）；用户
 * 问能力走本地精简总览（briefCatalog）、明说全部走
 * 全列，模型点名 capability_list 仍可执行（解析层
 * 别名认它），能力本身没有被拿走。
 */
object ModelShortlist {
    /**
     * 已启用工具 + 用户未手动关闭的默认休眠工具。
     * 休眠工具只进入模型候选，不在这里启用；只有模型真选中后
     * 才由 parseModelCall 按需激活。手动关闭的包不具备该资格。
     */
    internal fun includeDormantCandidates(
        active: List<Tool>, dormant: List<Tool>
    ): List<Tool> {
        val out = LinkedHashMap<String, Tool>()
        (active + dormant).forEach { raw ->
            val tool = runCatching { raw.safe() }.getOrNull() ?: return@forEach
            if (tool.nameEn.isBlank() || tool.risk == Risk.BLOCK ||
                !runCatching { tool.available() }.getOrDefault(false))
                return@forEach
            out.putIfAbsent(tool.nameEn, tool)
        }
        return out.values.toList()
    }

    private data class ResolvedCatalog(
        val eligible: List<Tool>,
        val preferredNames: Set<String>
    )

    /** 统一四层目录的第一层：合并已启用、合格休眠、能力中心免费提供方，
     *  并统一过滤 BLOCK / 不可用 / LOCAL_ONLY / 重名。pick 与 widenOnce 共用，
     *  避免放宽阶段只看到首轮剩余集合或两处过滤漂移。 */
    private fun resolveFullCatalog(
        activeTools: List<Tool>,
        userText: String
    ): ResolvedCatalog {
        val candidateCatalog = includeDormantCandidates(
            activeTools, PluginRegistry.dormantTools())
        val capabilityRouting = CapabilityHub.routeTools(
            candidateCatalog, userText)
        val eligible = capabilityRouting.tools.map { it.safe() }.filter {
            it.risk != Risk.BLOCK && it.available() &&
                it.nameEn !in LOCAL_ONLY_TOOLS &&
                it.nameEn.isNotBlank()
        }.distinctBy { it.nameEn }
        return ResolvedCatalog(eligible, capabilityRouting.preferredNames)
    }

    /** 只走本地直达、不给模型看的工具。 */
    val LOCAL_ONLY_TOOLS = setOf("capability_list")

    /** 常驻骨架（真实 nameEn）：打开应用、看屏幕、搜索、
     *  文件、状态、时间、翻译，日常办事的底座始终在。 */
    val ALWAYS_SHOWN = listOf(
        "open_app", "app_operate", "screen", "web_search",
        "find_file", "read_file", "write_file", "system_status",
        "datetime", "translate_text")

    /** 工具候选上限随模型实测能力动态放宽：默认 64，
     *  支持更多工具的模型可按实测扩到 256；弱模型仍按
     *  自身真实上限收敛，不用统一小数字限制所有模型。 */
    const val MIN_PICKED = 24
    const val MAX_PICKED = 256
    const val DEFAULT_PICK_LIMIT = 64

    /**
     * 用户口头怎么说（键是真实 nameEn）。模型认的是工具
     * 说明，用户说的是「去水印」「连耳机」这种口语；
     * 口语整词命中权重最高，用户怎么说就怎么认。
     * 表里没有的外装插件（script_ 开头）按工具中文名抽
     * 简称兜底，见 spokenNames，保证每个插件都有口语面。
     */
    private val SPOKEN_NAMES: Map<String, List<String>> = mapOf(
        "open_app" to listOf("打开", "启动", "开一下", "进一下"),
        "app_operate" to listOf("点一下", "帮我点", "操作", "填一下",
            "上滑", "下滑", "左滑", "右滑", "刷下一个",
            "刷上一个", "刷抖音"),
        "screen" to listOf("看屏幕", "现在屏幕", "截屏看看", "屏幕上",
            "看看屏幕", "屏幕里", "当前屏幕"),
        "web_search" to listOf("搜一下", "查一下", "联网查", "搜搜",
            "天气", "气温", "下雨", "新闻", "热搜", "股价",
            "股票", "汇率", "比分", "路况", "金价", "油价"),
        "find_file" to listOf("找文件", "文件在哪", "搜文件"),
        "read_file" to listOf("打开文件看", "读一下文件", "看文件内容"),
        "write_file" to listOf("保存为", "存成文件", "写到文件"),
        "delete_files" to listOf("删掉", "删除", "清掉", "删了",
            "删它", "也删", "删掉它", "清理掉"),
        "storage_advice" to listOf("清除手机垃圾", "清理垃圾",
            "扫描手机文件", "清理缓存", "存储概览", "大文件",
            "清缓存", "清垃圾", "扫描手机", "垃圾文件",
            "腾空间", "存储空间", "手机满了", "没空间了",
            "空间不够", "内存满了"),
        "system_status" to listOf("电量", "还剩多少电", "手机状态",
            "快没电了", "没电了", "手机发烫", "是不是很烫",
            "存储空间", "可用内存", "充电中"),
        "datetime" to listOf("现在几点", "今天几号", "星期几",
            "今天星期几", "现在时间"),
        "translate_text" to listOf("翻译", "译一下", "翻成中文", "翻成英文"),
        "set_reminder" to listOf("提醒我", "提醒一下", "到点叫我", "记个提醒",
            "到时候叫我", "别忘了提醒"),
        "flashlight" to listOf("手电筒", "手电", "闪光灯", "闪光",
            "照一下", "开灯", "太黑了照", "照个亮"),
        "wifi_switch" to listOf("WiFi", "wifi", "无线网", "无线"),
        "volume" to listOf("音量", "声音大点", "声音小点", "静音",
            "调高", "调低", "调大", "调小", "大声点", "小声点",
            "没声音", "听不见", "太吵了", "声音太小", "声音太大"),
        "screen_brightness" to listOf("亮度", "太暗了", "太亮了", "太暗", "太亮",
            "刺眼", "屏幕暗", "调亮屏幕", "调暗屏幕"),
        "screenshot_save" to listOf("截个图", "截图保存",
            "截屏保存", "保存截图"),
        "remove_watermark" to listOf("去水印", "去掉水印", "消水印"),
        "image_crop" to listOf("裁剪", "裁边", "去贴纸", "去除多余", "裁掉"),
        "image_rotate" to listOf("旋转", "转正", "翻转"),
        "image_filter" to listOf("滤镜", "美颜", "调亮", "修图"),
        "image_text" to listOf("加文字", "加水印", "写字上去"),
        "remove_video_watermark" to listOf("视频去水印", "去视频水印"),
        "generate_image" to listOf("画一张", "生成图片", "做张图"),
        "generate_video" to listOf("生成视频", "做个视频"),
        "bluetooth_manage" to listOf("蓝牙", "连耳机", "连上耳机", "配对",
            "耳机连不上", "耳机没声音", "耳机断了"),
        "nearby_poi" to listOf("附近", "周边", "哪有"),
        "train_12306" to listOf("火车票", "高铁", "查车次"),
        "ledger" to listOf("记账", "花了多少钱", "记一笔",
            "花了", "支出了", "收入了"),
        "todo_list" to listOf("待办", "记个事", "记一下", "别忘了做"),
        "quick_note" to listOf("随手记", "记下来", "记一下", "备忘"),
        "read_aloud" to listOf("念出来", "读给我听", "朗读",
            "念给我听"),
        "clipboard_read" to listOf("剪贴板", "刚复制的",
            "复制了什么"),
        "clipboard_write" to listOf("复制到剪贴板", "帮我复制"),
        "navigate" to listOf("导航到", "怎么走", "带我去"),
        "calculator" to listOf("算一下", "算算", "等于多少"),
        "media_control" to listOf("暂停音乐", "下一首",
            "继续播放", "放首歌", "放歌", "切歌", "暂停一下"),
        "wifi_info" to listOf("连的哪个wifi", "无线网信息",
            "wifi信号"),
        "check_app" to listOf("装没装", "有没有装", "查应用"),
        "code_preview" to listOf("虚拟屏跑", "跑个烟花", "烟花代码",
            "跑代码", "运行代码", "代码预览", "预览代码",
            "雪花动画", "星空动画", "爱心动画"),
        "github_list_contents" to listOf("仓库", "分支", "上传", "github",
            "GitHub", "仓库文件", "仓库目录", "文件树", "传上去没"),
        "github_list_actions" to listOf("actions", "Actions", "构建", "编译",
            "ci", "CI", "工作流", "workflow", "打包成功", "打包失败"),
        "github_repositories" to listOf("我的仓库", "仓库列表", "有哪些仓库"),
        "github_list_issues" to listOf("issue", "Issue", "仓库问题"),
        "github_list_pull_requests" to listOf("PR", "pr", "拉取请求", "合并请求"),
        "github_action_logs" to listOf("报错日志", "失败日志", "编译报错",
            "为什么失败", "看报错", "CI报错", "构建报错"),
        "device_location" to listOf("我在哪", "我的位置", "当前位置", "查位置",
            "定位", "在哪个城市", "所在城市", "本地天气", "这边天气", "这里天气"),
        "bluetooth_devices" to listOf("已配对蓝牙", "蓝牙列表", "连了哪些蓝牙"),
        "dial" to listOf("打电话", "拨号", "拨给", "呼叫"),
        "add_calendar" to listOf("加日程", "新建日程", "添加到日历", "记个日程"),
        "open_calendar" to listOf("打开日历", "看日历", "看日程"),
        "open_camera" to listOf("打开相机", "拍照", "开相机"),
        "open_gallery" to listOf("打开相册", "看照片", "看相册"),
        "open_downloads" to listOf("打开下载", "下载目录"),
        "open_settings" to listOf("打开设置", "系统设置"),
        "recent_notifications" to listOf("最近通知", "看通知", "有什么通知", "通知栏"),
        "file_info" to listOf("文件信息", "文件多大", "文件详情"),
        "copy_file" to listOf("复制文件", "拷贝文件"),
        "move_file" to listOf("移动文件", "挪文件"),
        "file_zip" to listOf("压缩文件", "打包zip", "打包成压缩包"),
        "file_unzip" to listOf("解压文件", "解压缩", "解压"),
        "image_compress" to listOf("压缩图片", "图片压缩", "压小图片"),
        "image_convert" to listOf("转换图片格式", "转成jpg", "转成png", "图片转格式"),
        "local_summary" to listOf("总结这段", "本地总结", "做个摘要"),
        "make_doc" to listOf("生成文档", "做个文档", "导出文档"),
        "github_trending" to listOf("GitHub热门", "GitHub趋势", "热门项目", "今日热门"),
        "github_query" to listOf("查GitHub", "搜仓库", "看GitHub"),
        "github_create_issue" to listOf("建issue", "提issue", "创建issue"),
        "gmail_list_messages" to listOf("查邮件", "看邮件", "Gmail邮件", "最近邮件"),
        "gmail_read_message" to listOf("读邮件", "看这封邮件"),
        "gmail_send_message" to listOf("发邮件", "回邮件", "Gmail发送"),
        "outlook_list_messages" to listOf("Outlook邮件", "查Outlook"),
        "outlook_read_message" to listOf("读Outlook邮件"),
        "outlook_send_message" to listOf("发Outlook邮件"))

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
    /** 一处说法命中值多少分：有正向出现给满分；只有被
     *  「不要/别/不用/不是」否掉的出现则倒扣——「不要删
     *  文件，帮我找文件」里删文件不该靠词面重合挤进
     *  短名单抢话。说法本身以「别」开头（如别忘了做）
     *  不是被否定，照常给分；同一说法一处被否、一处
     *  正向（不要打开微信，打开支付宝）按正向算。 */
    private val CLAUSE_BOUNDARY = charArrayOf(
        '，', ',', '、', '；', ';', '。', '！', '!', '？', '?'
    )
    private val CONTRAST_MARKERS = listOf(
        "但是", "但", "不过", "而是", "改为", "换成", "改成"
    )
    private val NEGATION_MARKERS = listOf(
        "不要", "不用", "不是", "不许", "别", "无需", "禁止", "不包括", "除了"
    )

    /** 在同一子句内判断 [needle] 是否被否定（修复「不要蓝牙耳机配对」
     *  中「配对」超出旧 4 字窗口导致误判为正向命中的通用问题）。 */
    private fun isNegatedInClause(userText: String, idx: Int,
                                  needle: String): Boolean {
        if (needle.startsWith("别")) return false
        var clauseStart = 0
        for (i in idx - 1 downTo 0) {
            if (userText[i] in CLAUSE_BOUNDARY) {
                clauseStart = i + 1
                break
            }
        }
        var prefix = userText.substring(clauseStart, idx)
        for (marker in CONTRAST_MARKERS) {
            val pos = prefix.lastIndexOf(marker)
            if (pos >= 0) {
                prefix = prefix.substring(pos + marker.length)
            }
        }
        return NEGATION_MARKERS.any { it in prefix }
    }

    /** 供能力域映射等复用：句子中是否存在至少一处未被否定的命中。 */
    internal fun hasPositiveOccurrence(userText: String,
                                       needle: String): Boolean {
        if (needle.length < 2) return false
        var idx = userText.indexOf(needle)
        while (idx >= 0) {
            if (!isNegatedInClause(userText, idx, needle)) return true
            idx = userText.indexOf(needle, idx + 1)
        }
        return false
    }

    private fun occurrenceScore(userText: String, needle: String,
                                weight: Int): Int {
        if (needle.length < 2) return 0
        var idx = userText.indexOf(needle)
        if (idx < 0) return 0
        var sawNegated = false
        while (idx >= 0) {
            if (!isNegatedInClause(userText, idx, needle)) return weight
            sawNegated = true
            idx = userText.indexOf(needle, idx + 1)
        }
        return if (sawNegated) -weight else 0
    }

    internal fun matchScore(userText: String,
                            userPieces: Set<String>,
                            tool: Tool): Int {
        val t = tool.safe()
        var s = 0
        for (spoken in spokenNames(t))
            s += occurrenceScore(userText, spoken, 12)
        // 点名必进：原话里明说工具中文名/英文名，权重压过
        // 一切词面噪声，预算再小也排最前（模型/用户点名
        // 哪个工具，短名单不许把它筛掉）；被否定点名
        // （不要用X）按否定语义倒扣，那是听懂叫停。
        s += occurrenceScore(userText, t.name, 40)
        if (t.nameEn.length >= 3)
            s += occurrenceScore(
                userText.lowercase(), t.nameEn.lowercase(), 40)
        s += userPieces.intersect(
            ToolCandidateSelector.grams(t.name)).size * 3
        // 说明词面重合封顶6、看前1200字：原封顶3+只看
        // 600字时，口语说法只在说明后半的工具召回不进
        // 名单；放宽后仍低于口语/名字命中，噪声排不赢
        // 真命中，只补漏捞。
        s += minOf(6, userPieces.intersect(
            ToolCandidateSelector.grams(
                t.description.take(1200))).size)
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

    /** 工具的大致用途分类（精简总览和零命中补位共用
     *  一套口径，不各写一份漂移）。 */
    internal fun categoryOf(tool: Tool): String {
        val n = tool.name
        return when {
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
    }

    /** 零/低命中补位：按分类轮流拿，不按注册顺序拿
     *  前几个同类工具——原话没对上时给模型几个不同
     *  方向的候选，比三个同类噪声更可能蒙对方向，
     *  也不会整屏都是同一类。 */
    /** 首轮随机补位不塞破坏性/特权工具：原话没对上时把
     *  删文件、终端摆到模型面前纯属诱导误选；真要删时
     *  它靠强命中/点名正常进来。模型明说工具不够用走
     *  widenOnce 时 includeExcluded=true 全给——那时是
     *  模型自己要更多选择，再藏着就是限制发挥。 */
    private val FILL_EXCLUDED = setOf("delete_files",
        "terminal", "root_cmd", "shizuku_cmd")

    private fun diverseFill(candidates: List<Tool>,
                            exclude: Set<String>,
                            includeExcluded: Boolean = false):
            List<Tool> {
        val byCat = candidates
            .filter { it.nameEn !in exclude &&
                (includeExcluded ||
                    it.nameEn !in FILL_EXCLUDED) }
            .groupBy { categoryOf(it) }.values
            .map { it.toMutableList() }
        val out = mutableListOf<Tool>()
        var added = true
        while (added) {
            added = false
            for (bucket in byCat) {
                if (bucket.isNotEmpty()) {
                    out += bucket.removeAt(0); added = true
                }
            }
        }
        return out
    }

    /**
     * 挑这轮的短名单。入参 [tools] 是调用方已经按启用
     * 状态筛过的集合，这里再滤掉禁止级、当前不可用、
     * 只走本地的和重名的。
     * [pickLimit] 是这轮给模型看的工具**总量**上限
     * （调用方传的 effectiveMaxTools 本来就是「一轮
     * 最多带几个」；以前常驻骨架叠加在挑选数之上，
     * 弱模型上限 6 实际带 16、正常 16 实际带 26，
     * 既超能力标签也超「工具<20 选得准」的经验线）。
     * 传 0/负数按默认 DEFAULT_PICK_LIMIT（32）；低于 3
     * 按 3（实测小上限尊重实测）；按原话挑的那部分封顶
     * MAX_PICKED（64）。组装顺序：点名 > 实时保底 >
     * 刚用过的 > 多意图每段最对的 > 强命中 > 常驻骨架
     * 填空 > 弱命中 > 分类多样补位补足。零/低命中补到
     * 12 个多样候选（原只补 3 个，关键词漏捞时模型手里
     * 没真工具只能误报办不了），有强命中也至少补到 6
     * 个防多意图后件漏捞；仍不回 197 全量塞爆弱模型，
     * 模型真不够用走 widenOnce 下一批。
     */
    fun pick(userText: String, tools: List<Tool>,
             keepNames: Set<String> = emptySet(),
             pickLimit: Int = DEFAULT_PICK_LIMIT): Shortlist {
        // 能力中心按当前请求域提升真实可用的免费工具；
        // 未知成本提供方不被能力中心自动提升，原工具路由与权限闸门不变。
        val catalog = resolveFullCatalog(tools, userText)
        val capabilityPreferred = catalog.preferredNames
        val usable = catalog.eligible
        val byName = usable.associateBy { it.nameEn }
        // 调用方传入的实测上限是硬上限，1/2 也必须尊重；
        // 只有未指定预算时才采用默认 32。
        val budget = if (pickLimit <= 0) DEFAULT_PICK_LIMIT
            else pickLimit.coerceIn(1, MAX_PICKED)
        val pickedCap = minOf(MAX_PICKED, budget)
        // 刚用过封顶6且按本句相关性排（原封顶3，多工具
        // 连续任务下一轮把正在用的工具筛掉）：预算变大
        // 后 6 个占不垮本轮真工具
        val keepAll = keepNames.mapNotNull { byName[it] }
        val keepPieces = ToolCandidateSelector.grams(userText)
        val keep = keepAll.sortedByDescending {
            matchScore(userText, keepPieces, it) }.take(6)
        val keepSet = keep.map { it.nameEn }.toSet()
        val skeleton = ALWAYS_SHOWN.mapNotNull { byName[it] }
        val skeletonSet = skeleton.map { it.nameEn }.toSet()
        val userPieces = ToolCandidateSelector.grams(userText)
        val scored = usable.map { tool ->
            val rawScore = matchScore(userText, userPieces, tool)
            val totalScore = rawScore +
                if (rawScore >= 0 && tool.nameEn in capabilityPreferred) 8 else 0
            tool to totalScore
        }.sortedByDescending { it.second }
        val best = scored.firstOrNull()?.second ?: 0
        // 多意图保名额：「查高铁，顺便记账，再清缓存」按整句
        // 打分后半件事的工具容易被第一件事的噪声挤出短名单，
        // 模型就只办一件。每段先保它最对的那个，再按整句补。
        // 无标点的「再记账」也切（只切再+办事动词，不切
        // 「再来一次」）；每段最对的 >=3 就保名额（原 >=6，
        // 口语说法只对上说明词面的那件会被整段漏掉），
        // 1-2 分纯噪声仍不占位。
        val clauses = userText
            .split(cachedRegexModelShortlist1)
            .map { it.trim() }.filter { it.length >= 2 }
        val clauseBest = if (clauses.size < 2) emptyList()
        else clauses.mapNotNull { clause ->
            val pieces = ToolCandidateSelector.grams(clause)
            usable.filter { it.nameEn !in keepSet }
                .map { it to matchScore(clause, pieces, it) }
                .filter { it.second >= 3 }
                .maxByOrNull { it.second }?.first
        }.distinct().take(budget)
        // 强命中（名字/口语级）先于骨架，弱命中（说明词面
        // 零星重合）排骨架之后：弱噪声不许把日常骨架挤掉，
        // 骨架也填不满时弱命中再补，召回不丢。
        val strongHits = scored.filter { it.second >= 6 }
            .map { it.first }
        val weakHits = scored.filter { it.second in 1..5 }
            .map { it.first }
        val selected = LinkedHashSet<Tool>()
        var pickedCount = 0
        fun offer(candidates: List<Tool>,
                  stopAtPicked: Int = pickedCap) {
            for (t in candidates) {
                if (selected.size >= budget) return
                if (t in selected) continue
                val isPicked = t.nameEn !in keepSet &&
                    t.nameEn !in skeletonSet
                if (isPicked && pickedCount >= stopAtPicked) continue
                selected += t
                if (isPicked) pickedCount++
            }
        }
        // 点名最优先：原话明说工具名/英文名的排最前，
        // 预算再小也不被骨架/噪声挤掉
        offer(scored.filter { it.second >= 40 }
            .map { it.first })
        // 实时保底（2026-12-23 审计）：天气/股价/电量
        // 这类句子，web_search/system_status/datetime
        // 必须在名单里，不被刚用过的/强命中噪声挤出
        // 小预算——挤出去模型没得查就编数。只保可用
        // 集合里真有的（包关着不在，不假装有）。
        offer(RealtimeFacts.shortlistFloorNames(userText)
            .mapNotNull { byName[it] })
        offer(keep)
        offer(clauseBest)
        offer(strongHits)
        // 整句最高分都只是弱命中时，弱命中就是这句最对口
        // 的候选，排骨架前面不被常驻挤掉；有强命中时
        // 弱噪声才排骨架之后
        if (best < 6) {
            offer(weakHits)
            offer(skeleton)
        } else {
            offer(skeleton)
            offer(weakHits)
        }
        // 补足多样候选：零/低命中（关键词漏捞、追问短句、
        // 寒暄）补到 12 个不同分类候选，模型自己决定用
        // 不用、选哪个，不被短名单逼着误报办不了；有强
        // 命中也至少补到 6 个，防多意图后件没对上词被漏。
        // 补位仍在总量预算内，不回 197 全量。原「纯寒暄
        // 不补位/不挂工具」已删：挂不挂、用不用由模型定，
        // 规则不替模型决定这句配不配用工具。
        val fillTarget = if (best < 6) minOf(24, pickedCap)
            else minOf(12, pickedCap)
        if (pickedCount < fillTarget) {
            val negatedNames = scored.filter { it.second < 0 }
                .map { it.first.nameEn }.toSet()
            offer(diverseFill(usable,
                selected.map { it.nameEn }.toSet() + negatedNames),
                stopAtPicked = fillTarget)
        }
        return Shortlist(selected.toList(), pickedCount, best)
    }

    /**
     * 这一轮要不要把工具清单发给模型：恒挂（2026-12-24
     * 用户定死工具/规则不许限制模型发挥）。原「纯寒暄/
     * 感谢不挂工具」是规则替模型决定这句不用工具，删掉：
     * 寒暄句模型自己决定纯聊天还是顺手办事，工具只是
     * 辅助、摆在手边，用不用模型说了算。代价是寒暄句
     * 请求体变大、首字稍慢——用户已明确选模型自由优先。
     * 签名保留兼容调用方（主聊天/唤醒窗/能力摘要）。
     */
    fun shouldExposeTools(userText: String,
                          hasAttachment: Boolean = false): Boolean =
        true

    /**
     * 模型说工具不够用时，单轮放宽一次：按同一句原话再
     * 挑一批没给过的（默认 16 个，原 8 个放宽了也常常
     * 还没真工具）。只放宽一轮由调用方保证，这里不
     * 记状态。直接按分取没给过的下一批（强命中优先、
     * 弱命中次之、还不够按分类多样补），不再走 pick
     * 的骨架填充再把骨架滤掉白占名额——骨架这轮若没
     * 给过且对口，放宽时照样能补进来，只认 alreadyShown。
     * 与首轮保持同一候选目录：已启用工具 + 用户未手动
     * 关闭的默认休眠工具；模型点选后才按需激活。
     */
    fun widenOnce(userText: String, tools: List<Tool>,
                  alreadyShown: Set<String>,
                  extraCount: Int = 32): List<Tool> {
        if (extraCount <= 0) return emptyList()
        val catalog = resolveFullCatalog(tools, userText)
        val capabilityPreferred = catalog.preferredNames
        val usable = catalog.eligible.filter { it.nameEn !in alreadyShown }
        val userPieces = ToolCandidateSelector.grams(userText)
        val scoredPairs = usable.map { tool ->
            val rawScore = matchScore(userText, userPieces, tool)
            val totalScore = rawScore +
                if (rawScore >= 0 && tool.nameEn in capabilityPreferred) 8 else 0
            Triple(tool, rawScore, totalScore)
        }.sortedByDescending { it.third }
        val ordered = LinkedHashSet<Tool>()
        // 放宽时实时保底排最前：上一轮没给搜索/状态，
        // 这轮先补它，不让多样补位占满名额
        val byName = usable.associateBy { it.nameEn }
        ordered += RealtimeFacts.shortlistFloorNames(userText)
            .mapNotNull { byName[it] }
        // 口语直达命中优先保留并按得分排序；必须满足整工具
        // rawScore > 0，避免被同子句否定的工具借另一词面误回填。
        val directSpokenHits = scoredPairs
            .filter { (tool, rawScore, _) ->
                rawScore > 0 && spokenNames(tool).any { phrase ->
                    occurrenceScore(userText, phrase, 12) > 0
                }
            }.map { it.first }
        ordered += directSpokenHits
        ordered += scoredPairs.filter { it.third > 0 }.map { it.first }
        // 放宽批全给：含删文件/终端等首轮随机补位藏起的
        // 工具，模型明说不够用时再藏就是限制发挥
        val negatedNames = scoredPairs.filter { it.second < 0 }
            .map { it.first.nameEn }.toSet()
        ordered += diverseFill(usable,
            ordered.map { it.nameEn }.toSet() + negatedNames,
            includeExcluded = true)
        return ordered.take(extraCount.coerceAtMost(MAX_PICKED))
    }

    /**
     * 用户问「你能做什么」时的本地精简总览，≤12 行：
     * 按用途分类计数+几个代表名，不整屏罗列近两百个
     * 名字。用户明说全部/详细才走能力清单工具全列。
     */
    fun briefCatalog(tools: List<Tool>): String {
        val usable = tools.map { it.safe() }.filter {
            it.available() && it.nameEn !in LOCAL_ONLY_TOOLS
        }.distinctBy { it.nameEn }
        val buckets = linkedMapOf<String, MutableList<String>>()
        for (tool in usable) {
            buckets.getOrPut(categoryOf(tool)) { mutableListOf() }
                .add(tool.name)
        }
        val lines = mutableListOf(
            "当前可用 " + usable.size + " 个工具，自然说就能用：")
        for ((cat, names) in buckets) {
            if (lines.size >= 11) break
            lines += cat + " " + names.size + " 个：" +
                names.take(6).joinToString("、") +
                if (names.size > 6) " 等" else ""
        }
        lines += "如「今天天气」「搜索新闻」「打开微信」；" +
            "上面只数已启用的，默认关/已关的包不在内、" +
            "这轮用不了。想看完整名单说「列出全部工具」。"
        return lines.take(12).joinToString("\n")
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
    private var restored = false

    init {
        // 切会话清场：上一对话刚用的工具不占下一对话
        // 的短名单名额（串话的一种，见 SessionScope）
        SessionScope.register("JustUsedTools") { clear() }
    }

    // 持久化（2026-12-23 收口）：只存工具英文名（低敏、
    // 无用户内容），带会话归属+时刻；进程被杀重启后
    // 同一会话 2 小时内恢复（与追问承接时效对齐），
    // 归属对不上/过期一律丢，
    // 不把别的对话的工具带进来。存 lite 偏好与其它
    // 本机状态同处，不新增文件。
    private const val PREFS = "lite"
    private const val KEY = "just_used_tools"
    const val PERSIST_FRESH_MS = 120 * 60_000L

    /** 编码：归属\t时刻\t工具名逗号串（纯函数可测）。 */
    internal fun encode(owner: String, at: Long,
                        names: Set<String>): String =
        owner.trim() + "\t" + at + "\t" +
            names.filter { it.isNotBlank() }.sorted()
                .joinToString(",")

    /** 解码+归属/新鲜度校验；不合格返回空集。 */
    internal fun decodeFresh(raw: String?,
                             now: Long = System
                                 .currentTimeMillis()):
            Set<String> {
        val parts = raw?.split("\t") ?: return emptySet()
        if (parts.size != 3) return emptySet()
        val at = parts[1].toLongOrNull() ?: return emptySet()
        if (!SessionScope.persistedFresh(parts[0], at,
                PERSIST_FRESH_MS, now)) return emptySet()
        return parts[2].split(",")
            .filter { it.isNotBlank() &&
                it !in ModelShortlist.LOCAL_ONLY_TOOLS }
            .toSet()
    }

    /** 成功后落盘（执行层调用，失败只记日志不挡任务）。 */
    fun persist(ctx: android.content.Context) {
        val names = keepNames()
        if (names.isEmpty()) return
        runCatching {
            ctx.applicationContext
                .getSharedPreferences(PREFS,
                    android.content.Context.MODE_PRIVATE)
                .edit().putString(KEY, encode(
                    SessionScope.currentOwner() ?: "",
                    System.currentTimeMillis(), names))
                .apply()
        }.onFailure { AppLog.swallowed("JustUsedTools", it) }
    }

    /**
     * 进程内为空时从落盘恢复一次（选工具前调用）。
     * 已有进程内记录就不覆盖——进程内更新鲜。
     */
    fun restoreIfNeeded(ctx: android.content.Context) {
        synchronized(lock) {
            if (restored || lastRound.isNotEmpty() ||
                prevRound.isNotEmpty()) return
            restored = true
        }
        val raw = runCatching {
            ctx.applicationContext
                .getSharedPreferences(PREFS,
                    android.content.Context.MODE_PRIVATE)
                .getString(KEY, null)
        }.onFailure { AppLog.swallowed("JustUsedTools", it) }
            .getOrNull()
        val names = decodeFresh(raw)
        if (names.isEmpty()) return
        synchronized(lock) {
            if (lastRound.isEmpty() && prevRound.isEmpty())
                lastRound = names
        }
    }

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

    /** 失败工具也留一轮：追问恰发生在失败后，原任务
     *  工具不在名单里模型只能复读卡点。 */
    fun rememberFailure(toolNames: Collection<String>) {
        val names = toolNames.filter {
            it.isNotBlank() &&
                it !in ModelShortlist.LOCAL_ONLY_TOOLS
        }.toSet()
        if (names.isEmpty()) return
        synchronized(lock) {
            lastRound = (lastRound + names).take(6).toSet()
        }
    }

    /** 下一轮要留住的工具名（最近两轮成功的并集）。 */
    fun keepNames(): Set<String> = synchronized(lock) {
        lastRound + prevRound
    }

    fun clear() = synchronized(lock) {
        lastRound = emptySet(); prevRound = emptySet()
        restored = false
    }
}
