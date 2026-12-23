package com.xlm.aperiolite.core

/**
 * 实时事实的唯一口径（2026-12-23 审计修复攒批，未构建）。
 *
 * 病灶：①「电量多少？」这类只读疑问被 RoutePriority 的
 * 疑问句规则杀掉直达，落模型凭记忆编数；②天气是已删
 * 功能、没有单独工具，但 web_search 的触发面/口语表/
 * 说明都没带天气/股价等实时词，用户问天气时既不直达
 * 搜索、短名单也未必保底，模型就编温度。
 *
 * 这里只做纯判定，不新建天气功能：外部实时（天气/新闻/
 * 股价/汇率/比分/路况…）走现有 web_search 真查，本机
 * 实时（电量/时间/存储）走 system_status/datetime 或
 * 环境注入。直达、短名单保底、系统提示、假报守卫共用
 * 这一份词表，免得各处口径漂移。
 */
object RealtimeFacts {
    // 外部实时主题：答案随时间变、训练记忆里没有的。
    private val EXTERNAL_TOPICS = listOf(
        "天气", "气温", "温度多少", "下雨", "下雪", "台风",
        "空气质量", "雾霾", "新闻", "热点", "热搜", "头条",
        "股价", "股票", "大盘", "上证", "深证", "纳指",
        "道指", "基金净值", "比特币", "金价", "油价",
        "汇率", "比分", "赛果", "比赛结果", "路况", "堵车",
        "限行", "开奖", "彩票", "快递到哪", "物流到哪",
        "停电", "停水")
    // 本机实时主题：答案在本机状态里，不上网。
    private val LOCAL_TOPICS = listOf(
        "电量", "还剩多少电", "还有多少电", "充电中",
        "现在几点", "几点啦", "今天几号", "今天星期几",
        "星期几了", "存储空间", "可用内存", "剩余存储")
    // 问原理/概念/教程不是查实时：「股票是什么」
    // 「为什么会下雨」放行模型正常讲，不直达搜索、
    // 不被守卫拦。带今天/现在/查等真查标记时不豁免
    // （「今天为什么这么热」仍是查天气）。
    private val CONCEPT_WORDS = listOf(
        "是什么", "为什么", "为何", "原理", "教程", "区别",
        "什么意思", "怎么回事", "如何形成", "讲讲", "介绍一下")
    private val QUERY_MARKERS = listOf(
        "今天", "明天", "后天", "现在", "最新", "当前",
        "查", "搜", "看看", "看一下", "告诉我", "多少",
        "怎么样", "几度", "涨", "跌", "吗", "？", "?",
        "呢", "了没", "有没有")
    // 写作/翻译/打开应用等任务句里带实时词不是查实时
    private val TASK_HEADS = listOf(
        "写一", "写篇", "作文", "翻译", "打开", "关闭",
        "生成", "画一", "记一下", "提醒我", "设置")

    private fun isConcept(text: String): Boolean =
        CONCEPT_WORDS.any { it in text } &&
            listOf("今天", "明天", "现在", "最新", "查一下",
                "搜一下").none { it in text }

    /** 外部实时查询（该走 web_search 真查的那类）。 */
    fun isExternalRealtimeQuery(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 120) return false
        if (isConcept(t)) return false
        if (TASK_HEADS.any { t.startsWith(it) }) return false
        // 陈述/喜好/叫停不是查询：「天气真好」
        // 「我喜欢看新闻」「不要查天气」「股票涨了」
        if (listOf("喜欢", "讨厌", "不想", "不要", "别查",
                "不用查", "取消").any { it in t }) return false
        if (listOf("涨了", "跌了", "下雨了", "真好", "不错")
                .any { t.endsWith(it) } &&
            listOf("吗", "？", "?", "查", "搜")
                .none { it in t }) return false
        if (EXTERNAL_TOPICS.none { it in t }) return false
        if (QUERY_MARKERS.any { it in t }) return true
        // 短句光说主题也算查：「天气」「北京天气」
        // 「股价」——以主题词结尾才算，陈述句不算
        val bare = t.trimEnd('。', '！', '!', ' ')
        return bare.length <= 12 &&
            EXTERNAL_TOPICS.any { bare.endsWith(it) }
    }

    /** 本机实时查询（电量/时间/存储，走本机只读工具）。 */
    fun isLocalStatusQuery(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 60) return false
        if (isConcept(t)) return false
        return LOCAL_TOPICS.any { it in t }
    }

    fun isRealtimeQuery(text: String): Boolean =
        isExternalRealtimeQuery(text) || isLocalStatusQuery(text)

    /**
     * 直达 web_search 的形状与搜索词：外部实时 + 查询
     * 形状才直达，返回清洗后的搜索词；概念/任务/长文
     * 返回 null 落模型。搜索词保留地点/时间/主题，
     * 只剥掉「帮我查一下…吗」这类口头壳。
     */
    fun directSearchQuery(text: String): String? {
        val t = text.trim()
        if (!isExternalRealtimeQuery(t)) return null
        if (t.length > 60) return null
        var q = t
        for (p in listOf("请帮我", "麻烦你", "帮我", "请你",
            "请问", "麻烦", "请", "告诉我", "我想知道",
            "我想查", "想查一下", "想看看"))
            if (q.startsWith(p)) {
                q = q.removePrefix(p).trim(); break
            }
        for (p in listOf("查一下", "查查", "搜一下", "搜索一下",
            "搜索", "联网查", "网上查", "看一下", "看看",
            "查", "搜"))
            if (q.startsWith(p)) {
                q = q.removePrefix(p).trim()
                    .trim('：', ':', ' '); break
            }
        q = q.trim().trimEnd('？', '?', '。', '！', '!',
            '吗', '呢', '啊', '吧', ' ')
        // 「怎么样」是问法不是搜索词，剥掉不丢主题
        q = q.removeSuffix("怎么样").removeSuffix("如何")
            .trim().trimEnd('？', '?', ' ')
        if (q.length < 2) return null
        if (EXTERNAL_TOPICS.none { it in q }) return null
        return q
    }

    /** 短名单保底工具：实时句这轮必须给模型看得见，
     *  不被强命中/刚用过的挤出预算。只保已启用的，
     *  调用方在可用集合里取（包关着就不在，不假装有）。 */
    fun shortlistFloorNames(text: String): List<String> {
        val out = mutableListOf<String>()
        if (isExternalRealtimeQuery(text)) out += "web_search"
        if (isLocalStatusQuery(text)) {
            if (listOf("几点", "几号", "星期").any { it in text })
                out += "datetime"
            if (listOf("电量", "多少电", "存储", "内存",
                    "充电").any { it in text })
                out += "system_status"
        }
        return out
    }

    /**
     * 系统提示实时规矩。删假保证：不许说「本地直达已
     * 先筛过/全能力」就当查到了——直达可能没命中、
     * 默认关的包不在本轮清单里、搜索也可能没结果，
     * 没拿到真结果就明说没查到，不编数。
     */
    fun promptRule(withTools: Boolean): String =
        "实时事实规矩：天气、新闻、股价、汇率、比分、路况、" +
            "热搜等随时间变的信息，和电量、当前时间、存储等" +
            "本机状态，只能依据本轮工具真返回的结果或系统" +
            "给的环境注入回答；" +
            (if (withTools)
                "问这类先真调用 web_search（天气没有单独工具，" +
                    "走联网搜索）或 system_status/datetime，" +
                    "拿到结果再答，结果里没有的不要补。"
            else
                "本次没有工具通道，这类问题不要凭记忆给" +
                    "温度、价格、比分、新闻等具体说法。") +
            "没真查到、工具不在本轮清单（有些插件包默认" +
                "关闭或被用户关着，不在清单就是这轮用不了）、" +
                "搜索没结果时，明说这次没查到/没核实，不编" +
                "数字、不编新闻、不拿旧记忆冒充最新；也不要" +
                "声称本地直达已经查过——直达没命中就是没查。"

    // 回复里出现具体实时说法：数字+单位、天气状况、
    // 涨跌、比分、时刻。只认具体断言，泛泛而谈不拦。
    private val CONCRETE = Regex(
        "\\d+(\\.\\d+)?\\s*(度|℃|°C|%|元|美元|港元|点|比\\s*\\d)" +
            "|\\d+\\s*[:：]\\s*\\d+|\\d+\\s*点\\s*\\d+\\s*分" +
            "|(晴天|多云|阴天|小雨|中雨|大雨|暴雨|小雪|中雪|" +
            "大雪|雷阵雨|雾霾)(转|，|。|、|$)") 
    private val HONEST = listOf(
        "没查到", "没查", "未查", "没搜到", "未核实",
        "没核实", "办不了", "不知道", "无法确认",
        "没拿到", "没有结果", "查不到", "搜不到",
        "工具不在", "包关着", "默认关", "没联网")

    /** 回复形状像不像具体实时断言（不看用户问句）。 */
    fun looksLikeConcreteRealtime(reply: String): Boolean =
        CONCRETE.containsMatchIn(reply)

    /**
     * 无真结果却给实时具体说法 = 编数。用户问实时、
     * 回复带具体数字/状况、又没老实说没查到时成立。
     * 新闻类没有数字也算：问新闻却直接报头条内容，
     * 同样是凭记忆编。调用方在真工具结果汇总时豁免
     * （allowClaim/summaryMode），这里不重复判来源。
     */
    fun isUnverifiedClaim(userText: String, reply: String):
        Boolean {
        val r = reply.trim()
        if (r.isEmpty() || !isRealtimeQuery(userText))
            return false
        if (HONEST.any { it in r }) return false
        if (looksLikeConcreteRealtime(r)) {
            // 数字全是用户自己给的（复述）不算编
            val nums = Regex("\\d+(\\.\\d+)?")
                .findAll(r).map { it.value }.toList()
            if (nums.isNotEmpty() &&
                nums.all { it in userText }) return false
            return true
        }
        // 问新闻/热搜却直接报内容（无数字也编）
        if (listOf("新闻", "热点", "热搜", "头条")
                .any { it in userText } && r.length >= 12 &&
            listOf("?", "？").none { r.endsWith(it) })
            return true
        return false
    }

    /** 守卫替换文案：明说没查到+包可能关着，不编数。 */
    const val UNVERIFIED_REPLACEMENT: String =
        "这次没真查到实时信息（工具可能不在本轮清单、" +
            "相关插件包默认关闭或被关着，或搜索没结果），" +
            "未核实，我不编数字。再说一次我真查，查到再答。"

    /**
     * 环境注入防截断：环境段（时间/电量/前台）短但
     * 关键，以前排在注入最后、被总长截断先砍掉，
     * 模型没拿到电量就编。拼装时先给环境段留位，
     * 其余段只用剩余额度，环境段保证完整进提示。
     */
    fun joinHintsPreservingEnv(parts: List<String>,
                               env: String,
                               limit: Int = 6000): String {
        val e = env.trim()
        if (e.isEmpty())
            return parts.filter { it.isNotBlank() }
                .joinToString(" ").take(limit)
        if (e.length >= limit) return e.take(limit)
        val rest = parts.filter { it.isNotBlank() }
            .joinToString(" ")
            .take(limit - e.length - 1).trim()
        return if (rest.isEmpty()) e else rest + " " + e
    }
}
