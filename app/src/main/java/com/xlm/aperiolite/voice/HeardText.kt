package com.xlm.aperiolite.voice

/**
 * 听懂优化：系统语音识别常把常用词听成同音错字（威信/斗音/高得…），
 * 候选也常选错一条。这一层只做保守纠错：
 * - 只纠命令语境里几乎不会是原意的高频同音错字，不改正常聊天用词；
 * - 去掉句首语气词、中文间多余空格、句首误带的唤醒词；
 * - 多候选按置信度+命令词命中打分选最像人话指令的一条。
 * 纠完仍听不懂的，靠模型提示按同音原意理解、实在不行反问，不乱猜执行。
 */
object HeardText {

    /** 给模型的语音理解提示（语音来源时拼进系统提示）。 */
    const val MODEL_HINT =
        "这句是语音识别转文字，可能有同音错字或断句不准" +
            "（如威信=微信、斗音=抖音、高得地图=高德地图、删掉=删除），" +
            "请结合上下文按最可能的原意理解，不要纠正错别字本身、" +
            "不要复述识别原文；实在听不懂就用一句话简短反问确认，" +
            "不要乱猜着执行操作。"

    // 命令语境同音错字 -> 原词。只收几乎不会是用户原意的写法，
    // 且多带上下文（打开/去/搜等）或本身就是专名错字。
    private val fixes: List<Pair<String, String>> = listOf(
        "威信" to "微信", "微新" to "微信", "维信" to "微信",
        "斗音" to "抖音", "抖英" to "抖音", "豆音" to "抖音",
        "高得地图" to "高德地图", "搞得地图" to "高德地图",
        "高德地途" to "高德地图",
        "百度地途" to "百度地图", "腾迅地图" to "腾讯地图",
        "支富宝" to "支付宝", "支负宝" to "支付宝",
        "淘保" to "淘宝", "拼多多" to "拼多多", "拼朵朵" to "拼多多",
        "美团外卖" to "美团外卖", "每团" to "美团",
        "哔哩哔哩" to "哔哩哔哩", "比利比利" to "哔哩哔哩",
        "小红数" to "小红书", "小洪书" to "小红书",
        "网易云音乐" to "网易云音乐", "网一云" to "网易云",
        "扣扣音乐" to "QQ音乐", "扣扣" to "QQ",
        "手电桶" to "手电筒", "手电同" to "手电筒",
        "蓝芽" to "蓝牙", "兰牙" to "蓝牙",
        "截屏" to "截屏", "结屏" to "截屏", "节屏" to "截屏",
        "圈选翻译" to "圈选翻译", "全选翻译" to "圈选翻译",
        "圈选" to "圈选", "全选" to "圈选",
        // 只留祈使同义「删掉/删去」：删去在命令分类里没人认，
        // 不改写就识别不了；「删了」是完成式（文件都删了/删了它），
        // 改成删除会改掉口语原文时态，还会让短句删除意图
        // （ContextualDelete 认「删了它」）对不上，故保留原文，
        // 命令分类那边 deleteVerbs/ContextualDelete 本就认删了。
        "删掉" to "删除", "删去" to "删除",
        "全部删掉" to "全部删除", "全删掉" to "全部删除",
        "安装包" to "安装包", "安转包" to "安装包",
        "下载目录" to "下载目录", "下栽" to "下载",
        "提醒我" to "提醒我", "提行我" to "提醒我",
        "几点了" to "几点了", "几点啦" to "几点了",
        "电量" to "电量", "点量" to "电量",
        "打开" to "打开", "大开" to "打开", "打卡" to "打开",
        "关掉" to "关闭",
        "搜索" to "搜索", "搜一下" to "搜一下", "收一下" to "搜一下",
        "翻译" to "翻译", "繁译" to "翻译",
        "生成图片" to "生成图片", "生成图篇" to "生成图片",
        "生成视频" to "生成视频", "生成视屏" to "生成视频",
        "相册" to "相册", "相测" to "相册",
        "相机" to "相机", "相鸡" to "相机",
        "设置" to "设置", "设制" to "设置",
        "文件" to "文件", "文建" to "文件",
        "看屏" to "看屏", "看平" to "看屏", "看凭" to "看屏",
        "帖纸" to "贴纸", "才剪" to "裁剪", "去水银" to "去水印",
        "确认直行" to "确认执行"
    ).filter { it.first != it.second }

    // 长词先纠的排序只算一次：normalize 是识别回调高频路径，
    // 不许每次调用重新 sortedByDescending 整张词表
    private val fixesByLengthDesc: List<Pair<String, String>> =
        fixes.sortedByDescending { it.first.length }

    // 正则全部预编译为 object 级常量，normalize 不再每次建 Regex
    private val cjkSpaceRe =
        Regex("(?<=[\\u4e00-\\u9fff])\\s+(?=[\\u4e00-\\u9fff])")
    private val apkRe = Regex("(?i)\\ba\\s*p\\s*k\\b")
    private val wifiRe = Regex("(?i)\\bw\\s*i\\s*-?\\s*f\\s*i\\b")
    private val qqRe = Regex("(?i)\\bq\\s*q\\b")
    private val fillerPrefixRe = Regex(
        "^(嗯+|啊+|呃+|那个|就是说|就是|然后|帮我一下|麻烦你|请你|请)[，,、\\s]*")
    private val wakePrefixRe = Regex(
        "^(小欧同学|小欧|小优|小由|小鸥|晓欧)(小欧|小优|小由|小鸥|晓欧)?[，,、\\s]*")
    private val dakaOpenRe = Regex(
        "打卡(?=微信|抖音|支付宝|淘宝|设置|相册|相机|文件|应用|软件|高德|美团|小红书|哔哩)")
    private val quanxuanCircleRe = Regex("全选(?=翻译|搜索|一下)")

    private val appAndCommandWords = listOf(
        "打开", "关闭", "删除", "删了", "全部", "搜索", "搜一下", "翻译",
        "微信", "抖音", "高德", "支付宝", "淘宝", "拼多多", "美团",
        "哔哩哔哩", "小红书", "QQ", "设置", "相册", "相机", "文件",
        "下载", "截屏", "手电筒", "蓝牙", "提醒", "几点了", "电量",
        "生成图片", "生成视频", "圈选", "看屏", "确认", "取消",
        "附近", "酒店", "导航", "打电话", "发短信", "播放", "暂停",
        "下一首", "音量", "亮度", "天气", "新闻", "股票", "汇率",
        "去水印", "视频去水印", "贴纸", "裁剪", "旋转", "翻转", "滤镜",
        "美颜", "加文字", "多余的部分")

    /**
     * 纠错一句识别结果。唤醒词只在句首去掉（用户在应用内语音时
     * 顺口喊了唤醒词，不该把「小欧小欧」发给模型当正文）；
     * 句中提到小欧不动。
     */
    fun normalize(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return text
        // 中文之间多余空格去掉（识别常把「微 信」拆开），
        // 中英之间的空格保留（QQ 音乐这类不粘连）
        text = text.replace(cjkSpaceRe, "")
        // 英文缩写拆字：a p k / w i f i
        text = text.replace(apkRe, "apk")
            .replace(wifiRe, "WiFi")
            .replace(qqRe, "QQ")
        // 句首语气词/口头禅去掉，不挡指令匹配
        text = text.replace(fillerPrefixRe, "")
        // 句首唤醒词（原字/同音，连说或单说）去掉
        text = text.replace(wakePrefixRe, "")
        // 同音错字纠正（长词先纠，避免短词先吃掉一部分）；
        // 打卡/全选这类要看上下文的最后纠，先把威信纠成微信，
        // 「打卡微信」才认得出是打开
        for ((wrong, right) in fixesByLengthDesc) {
            if (wrong.isEmpty() || wrong == "打卡" || wrong == "全选") continue
            if (wrong in text) text = text.replace(wrong, right)
        }
        // 「打卡」只在后面跟应用/功能名时才是打开（打卡上班不动）
        text = text.replace(dakaOpenRe, "打开")
        // 「全选」只在翻译/搜索语境纠圈选（全选文字不动）
        text = text.replace(quanxuanCircleRe, "圈选")
        return text.trim().trim('，', ',', '、', ' ')
    }

    /**
     * 多候选选最像的一条：置信度为主，命中命令/应用词加分，
     * 纯语气词/过短扣分。没有置信度时纯按命中打分，
     * 同分取靠前（引擎排序本身有参考价值）。
     */
    fun pickBest(candidates: List<String>,
                 scores: FloatArray? = null): String {
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ""
        if (cleaned.size == 1) return normalize(cleaned[0])
        var best = cleaned[0]
        var bestScore = Double.NEGATIVE_INFINITY
        cleaned.forEachIndexed { i, raw ->
            val text = normalize(raw)
            var score = 0.0
            val conf = scores?.getOrNull(i)
            if (conf != null && conf >= 0f) score += conf * 2.0
            score += appAndCommandWords.count { it in text } * 0.35
            // 长度合理加分：太短多半没听全，太长多半串了环境声
            score += when {
                text.length < 2 -> -0.5
                text.length in 2..40 -> 0.2
                text.length > 80 -> -0.3
                else -> 0.0
            }
            // 靠前候选微加分，同分不翻盘
            score += (cleaned.size - i) * 0.01
            if (score > bestScore) { bestScore = score; best = text }
        }
        return best
    }
}
