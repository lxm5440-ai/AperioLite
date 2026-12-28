package com.xlm.aperiolite.core

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexFollowUpLogic1 by lazy { Regex("^【[^】]*】") }

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/**
 * 上一轮任务没办成后的短句追问承接（2026-12-22 真机：
 * 填入失败后用户问「？？接入app」，AP 把它当新指令去
 * 查同名应用、还教用户换说法）。追问短句先承接上一条
 * 用户任务重试正确路径，不查同名应用、不教换说法。
 */
object FollowUpLogic {
    private val MARKERS = listOf(
        "？？", "??", "为什么没", "怎么没", "咋没", "没填",
        "没接入", "接入app", "接入应用", "没办成", "没成功",
        "咋回事", "怎么回事", "没反应", "不行啊", "没进去",
        "没弄好", "还没好",
        // 与 RoutePriority 强追问短语对齐：质疑催办也是
        // 追问上一件，原标记表漏了这类，承接断链落新话
        "你不是能", "你不是会", "不是说能", "不是说会",
        "你刚才不是", "刚才不是说", "你不是说", "说好的",
        "还是不行", "又不行了", "怎么又不行", "到底能不能",
        "你到底行不行")
    // 与 RoutePriority 的追问形状对齐：换个办法/再试试/
    // 不对/不行也是追问上一件。只认整句（可带语气尾巴），
    // 不做子串匹配——「不对，是李四」是纠正新信息，
    // 不能把上一条原样重试；「换个办法打开微信」是新指令。
    private val EXACT = setOf(
        "？", "?", "？？", "??", "！？", "？！", "…",
        "然后呢", "所以呢", "呢",
        "怎么了", "咋了", "换个办法", "换一种办法",
        "换个办法试试", "再试试", "试试别的", "不对", "不行")

    fun isFollowUp(text: String, prevUserText: String?): Boolean {
        val t = text.trim()
        val prev = prevUserText?.trim().orEmpty()
        // 长度上限与 RoutePriority 对齐放宽到 40、上一条
        // 短任务（拍照/开灯）也承接：原 24/4 一刀切让带
        // 对象名的追问与短任务追问断链，落模型当新话
        if (t.isEmpty() || t.length > 40 || prev.length < 2)
            return false
        // 叫停/吐槽/质问「我叫你查了？」不是盲目重跑上一条工具指令
        if (isNoRetryComplaint(t))
            return false
        // 纠正带新信息不是整句重试：「不对，是李四」
        // 交模型按纠正处理，不把上一条原样重跑
        if (t.startsWith("不对") &&
            listOf("是", "应该", "改成", "换成").any {
                it in t.drop(2).take(4) }) return false
        // 上一条本身是追问/问功能，不拿它当任务重试
        if (prev.length <= 24 &&
            (MARKERS.any { it in prev } || prev in EXACT))
            return false
        if (listOf("有什么工具", "有哪些工具", "有什么功能",
                "你能做什么").any { it in prev }) return false
        val lower = t.lowercase().replace(" ", "")
        // 语气尾巴不影响整句形状：「换个办法吧」「再试试啊」
        val bare = t.trimEnd('吧', '啊', '呀', '。', '！', '!')
        return t in EXACT || bare in EXACT ||
            MARKERS.any { it in lower }
    }

    /**
     * 追问重试后还是同一失败：不原样复读。说明已自动
     * 重试自救、仍卡同一步，把原失败里的一步出路保留
     * 但换说法领起（真机：追问「？」原样重复失败文案）。
     */
    fun escalateIfRepeated(prevAssistant: String?,
                           newText: String): String {
        val prev = prevAssistant.orEmpty()
        val core = newText.trim()
        if (core.isEmpty() || prev.isEmpty()) return newText
        val repeated = core in prev ||
            prev.replace(cachedRegexFollowUpLogic1, "").trim() == core
        if (!repeated) return newText
        return "刚才那件我已经自动重试并自救过一遍，还是" +
            "卡在同一步，没办成。卡点是：" + core +
            "\n这一步处理完告诉我一声，我接着办原来的，" +
            "不用把原话再发一遍。"
    }

    /** 统一判定：叫停、催促、吐槽、辱骂或质疑型短句，严禁触发盲目重试/重查。 */
    fun isNoRetryComplaint(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        val lower = t.lowercase()
        val stopPrefixes = listOf(
            "算了", "不用了", "别弄了", "不要弄了",
            "别再", "不用再", "不要再", "别试了",
            "不用试了", "停下", "停止", "别查了", "不用查了", "别定位了", "不用定位了"
        )
        if (stopPrefixes.any { t.startsWith(it) }) return true
        val complaintContains = listOf(
            "你怎么这么慢", "怎么这么慢", "这么慢", "太慢了", "慢死了",
            "我叫你查了", "谁叫你查", "没让你查", "谁让你查", "别重查", "别再查",
            "煞笔", "傻逼", "sb", "智障", "弱智", "废话", "啰嗦", "气笑了"
        )
        return complaintContains.any { it in lower }
    }

    /** 追问时要重试的上一条任务原话；不是追问返回 null。 */
    fun retryText(text: String,
                  userHistory: List<String>): String? {
        val prev = userHistory.lastOrNull {
            it.isNotBlank() && it.trim() != text.trim()
        } ?: return null
        return if (isFollowUp(text, prev)) prev.trim() else null
    }
}
