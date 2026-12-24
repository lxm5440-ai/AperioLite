package com.xlm.aperiolite.core

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexRoutePriority1 by lazy { Regex("^(不对|不是)[，,、：:]?(是|应该是|改成|换成).+") }

/**
 * 一句话进来，先按哪条路办——AP 的优先级表，写死不商量。
 *
 * 为什么单独成表：守卫以前散在各处插 if 拦句式，拦错了
 * 还查不出是哪层拦的。现在冲突时按这张表裁：
 *   毁系统拒绝 > 付款/注入先确认 > 等确认答复 >
 *   追问承接上一件 > 无歧义直达 > 问能力给总览 > 模型。
 * 不确定是不是直达，一律放行模型；禁止用宽泛正则拦正常
 * 对话问句（「为什么天是蓝色的」不是追问）。
 *
 * 置信分档（2026-12-22 外壳优化B）：确定性规则只管硬
 * 边界与无歧义形状。追问词分强/弱两档——强失败短语
 * （为什么没填/没接入/没办成）子串命中即可绑上一件；
 * 弱词（不行/不对/怎么了/没反应）只认整句形状，句子里
 * 带主语或新信息（「手机没反应」「不对，是李四」
 * 「打开微信行不行」）是低置信，一律放行模型结合历史
 * 理解，不强绑上一件、更不整句重试。否定叫停
 * （「别再试试了」「不用换个办法」）不是追问重试。
 *
 * 和 AP 现有入口的分工（别重复造轮子）：真执行前的闸门
 * 是 tools.gateDecisionWithReason（ModelFirstGate 三
 * 例外：毁系统/付款/注入发送删除），直达命中是
 * DirectRouter，问能力判定是 isCapabilityListRequest，
 * 追问重试原话是 FollowUpLogic、真因派生是
 * FollowUpReply.derivePrevTask。统一入口已启用：
 * 主聊天每句组装真事实走 explain 裁决+logChoice 记
 * 命中层，裁决参与分发（否定不直达兜底、问能力本地
 * 总览、追问本地答）；日志只记层与原因，不记原文。
 */
enum class RouteKind {
    /** 毁系统操作，直接拒绝，不弹确认也不执行。 */
    REFUSE_DESTRUCTIVE,
    /** 付款最后一下 / 外部内容触发的发送删除，先确认。 */
    CONFIRM_FIRST,
    /** 正在等用户确认/取消，先处理这个答复。 */
    ANSWER_PENDING_CONFIRM,
    /** 短追问绑定上一件没办成的事，不过问句守卫。 */
    FOLLOW_UP_PREV_TASK,
    /** 用户主动问能力，本地精简总览，不喂清单给模型。 */
    LOCAL_CATALOG,
    /** 无歧义直达（调用方已判定命中且参数齐）。 */
    DIRECT_TOOL,
    /** 放行模型自由推理，守卫不抢话。 */
    LET_MODEL_DECIDE
}

/** 裁决要看的事实，由调用方按 AP 真实状态填：
 *  付款/注入/毁系统来自 gateDecision 与 ExternalTaint
 *  的判定结果，直达来自 DirectRouter 命中且参数齐。 */
data class RouteFacts(
    val userText: String,
    /** 上一轮有没办完的事，追问才有得承接。 */
    val hasPrevTask: Boolean = false,
    val paymentFinalTap: Boolean = false,
    val destructiveSystemOp: Boolean = false,
    val injectedSendOrDelete: Boolean = false,
    val waitingConfirmAnswer: Boolean = false,
    /** 直达判定：命中且必填参数齐才 true。 */
    val directHitReady: Boolean = false,
    /** 直达命中的是真只读工具（查电量/搜索/时间这类，
     *  DirectRouter.isReadOnlyDirect 判定）：只读疑问
     *  （「电量多少？」）放行直达真查，不被疑问句规则
     *  杀掉落模型编数；动作类疑问仍交模型。 */
    val directReadOnly: Boolean = false,
    /** 模型是主、工具辅助（用户 2026-12-23 定死）：
     *  true 时疑问句不被直达抢答、追问带摘要交模型承接；
     *  硬安全边界（毁系统/付款/注入）不受影响，仍先拦。 */
    val modelFirst: Boolean = true)

object RoutePriority {
    private val ONLY_PUNCT_RE = Regex("^[?？!！。…\\s]{1,6}$")
    // 强失败短语：说的是「上一件没办成」这件事本身，
    // 句子里出现即可绑（FollowUpLogic 重试标记同源）。
    private val STRONG_FOLLOW_UP = listOf(
        "为什么没填", "怎么没填", "咋没填", "没填进去",
        "没填入", "没填", "为什么没接入", "怎么没接入",
        "没接入", "接入app", "接入应用", "没办成", "没成功",
        "没进去", "没弄好",
        // 质疑追问（2026-12-23 真机：手电筒没打开，用户
        // 追问「你不是能打开」，被当疑问句拦下回内部判断
        // 「这句是在问能不能，未执行」上屏）：这是催上一
        // 件接着办，绑上一任务交模型真重试，不当新疑问
        "你不是能", "你不是会", "不是说能", "不是说会",
        "你刚才不是", "刚才不是说", "你到底行不行",
        "到底能不能", "怎么又不行", "又不行了", "还是不行",
        "你不是说", "说好的")
    // 弱追问词：单独成句才是追问上一件；带主语/宾语/
    // 新信息就是正常说话（手机没反应/他怎么了/故事然后
    // 呢），低置信放行模型，不子串强绑。
    private val WEAK_FOLLOW_UP = listOf(
        "咋回事", "怎么回事", "没反应", "还没好",
        "换个办法", "换一种办法", "换个方法", "换一种方法",
        "再试试", "然后呢", "所以呢", "怎么了", "咋了",
        "不对", "不行")
    // 弱词整句形状允许的句首前缀与语气尾巴：
    // 「还是不行啊」「到底怎么回事？」仍是追问。
    private val WEAK_PREFIXES = listOf(
        "还是", "依然", "到底", "怎么", "咋", "又", "仍",
        "？？", "??", "？", "?")
    private val TAIL_CHARS = "啊呀呢吧嘛了么吗？?！!。…~～ "
    // 叫停/否定重试：用户说别弄了，不是催重试。
    private val STOP_HEADS = listOf(
        "算了", "不用了", "别弄了", "不要弄了", "别再",
        "不用再", "不要再", "别试了", "不用试了", "停下",
        "不用换", "别换", "不要换")
    // 「为什么没+具体新动作」是问新事/问原理，上一件
    // 是否相关只有模型结合历史才知道，低置信放行；
    // 填入/接入类强短语已在上面先命中，不受此影响。
    private val NEW_ACTION_AFTER_WHY = listOf(
        "打开", "关闭", "关掉", "发送", "发给", "删除",
        "删掉", "生成", "播放", "搜索", "保存", "下载",
        "安装", "卸载", "付款", "转账", "打电话", "拍照")
    // 问能力的口头形状。真判定以 isCapabilityListRequest
    // 为准（它还挡任务句/教程句），这里是优先级表里
    // 「问能力走本地总览」这一层的形状参考。
    private val CATALOG_PHRASES = listOf(
        "你能做什么", "你能干什么", "你有什么功能",
        "有哪些工具", "有什么工具", "能力清单", "工具清单",
        "你会什么", "你会干什么", "有什么本事")
    // 问能力短语后面接这些才是问 AP 本事；接别的宾语
    // （做什么菜/会什么语言）是正常聊天，放行模型。
    private val CATALOG_SUFFIX_OK = listOf(
        "事", "技能", "功能", "工具", "本事", "给", "发",
        "列", "看", "吗", "呢", "啊", "吧", "？", "?", "，",
        ",", "。", "！", "!")
    // 复合任务标记：问能力又带具体活儿，不被清单吞掉
    // 后件，落直达/模型逐件办。
    private val COMPOUND_TASK_WORDS = listOf(
        "填入", "录入", "登记到", "存入", "打开", "关闭",
        "发送", "删除", "生成一张", "生成一个", "播放")

    /** 这句话长得像不像在追问上一件（纯标点/强短语/
     *  弱词整句）。低置信形状一律 false，放行模型。
     *  长度上限 24->40：带对象名的追问（你刚才不是说
     *  能打开微信吗为什么又不行）原被长度一刀切成新话，
     *  承接断链；强短语/弱词整句形状本身已足够窄。 */
    fun looksLikeFollowUp(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 40) return false
        if (ONLY_PUNCT_RE.matches(t)) return true
        val lower = t.lowercase().replace(" ", "")
        // 否定叫停不是追问：「别再试试了」「不用换个办法」
        if (STOP_HEADS.any { lower.startsWith(it) }) return false
        // 纠正带新信息不是整句重试：「不对，是李四」
        // 「不对，应该是明天」放行模型按纠正处理
        if (cachedRegexRoutePriority1
                .matches(lower)) return false
        // 强失败短语子串命中即可绑，先于疑问尾巴判定：
        // 「你到底行不行」本身就是强短语，尾巴检查先跑
        // 会把它误杀成问新动作（强短语成死条目）
        if (STRONG_FOLLOW_UP.any { it in lower }) return true
        // 问新动作行不行/对不对：弱词是疑问尾巴，不是
        // 上一件失败：「打开微信行不行」「这样对不对」
        val bare = lower.trimEnd { it in TAIL_CHARS }
        if (listOf("行不行", "对不对", "好不好", "是不是")
                .any { bare.endsWith(it) && bare.length > it.length })
            return false
        // 为什么没/怎么没+具体新动作：低置信放行模型。
        // 「还没」长头在前（2026-12-24 评测补强）：「为什么
        // 还没弄好/怎么还没完成/咋还没搞定」是催上一件，
        // 短头先命中会把 rest 剩成「还弄好」对不上尾词误放；
        // 「为什么还没打开微信」仍是问新动作，先拦不绑。
        for (head in listOf("为什么还没", "怎么还没", "咋还没",
                "为什么没", "怎么没", "咋没")) {
            val at = lower.indexOf(head)
            if (at >= 0) {
                val rest = lower.substring(at + head.length)
                if (NEW_ACTION_AFTER_WHY.any {
                        rest.startsWith(it) }) return false
                // 为什么没好/没反应/还没弄好/没完成/还没搞定：
                // 催上一件，算追问
                if (listOf("好", "反应", "弄好", "完成", "搞定")
                        .any { rest.startsWith(it) }) return true
                return false
            }
        }
        // 弱词只认整句：摘掉句首前缀与语气尾巴后全等。
        // 三个候选都试——「然后呢/怎么了」的呢/了是词
        // 本身不能摘，「不行啊/还没好吗」的尾巴要摘，
        // 「然后呢啊/怎么了啊」只摘最外层啊、留呢/了。
        val punctBare = lower.trimEnd(
            '？', '?', '！', '!', '。', '…', ' ', '~', '～')
        val softTailBare = punctBare.trimEnd(
            '啊', '呀', '吧', '嘛', '哦')
        for (cand in listOf(punctBare, softTailBare, bare)
                .distinct()) {
            var core = cand
            var changed = true
            // 整句本身就是弱词时不许再剥前缀：「怎么了/
            // 咋回事/怎么回事」的怎么/咋是词本身，剥掉
            // 只剩了/回事永远对不上（到底怎么回事剥掉
            // 到底后同理停在怎么回事）
            while (changed && core !in WEAK_FOLLOW_UP) {
                changed = false
                for (p in WEAK_PREFIXES) {
                    if (core in WEAK_FOLLOW_UP) break
                    if (core.startsWith(p) &&
                        core.length > p.length) {
                        core = core.removePrefix(p)
                        changed = true
                    }
                }
            }
            if (core in WEAK_FOLLOW_UP) return true
            // 两个弱追问连说整句拼满（「换个办法再试试」
            // 「不行就换个办法」）也是催上一件；带主语/
            // 新信息拼不满，仍放行模型
            var rest = core
            var parts = 0
            while (rest.isNotEmpty()) {
                if (parts > 0 && (rest.startsWith("就") ||
                        rest.startsWith("那"))) {
                    rest = rest.substring(1); continue
                }
                val hit = WEAK_FOLLOW_UP
                    .sortedByDescending { it.length }
                    .firstOrNull { rest.startsWith(it) }
                    ?: break
                parts++
                rest = rest.removePrefix(hit)
            }
            if (parts >= 2 && rest.isEmpty()) return true
        }
        return false
    }

    /** 问能力形状（本层口径）：否定/讨论/带宾语/复合
     *  任务都不算，低置信放行模型，不回清单抢话。 */
    fun looksLikeCatalogRequest(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 32) return false
        if (COMPOUND_TASK_WORDS.any { it in t }) return false
        for (phrase in CATALOG_PHRASES) {
            val at = t.indexOf(phrase)
            if (at < 0) continue
            val before = t.substring(0, at)
            // 否定/讨论不是问能力：「不要列能力清单」
            // 「别说你能做什么了」「为什么你能做什么」
            if (listOf("不要", "别", "不用", "不想", "为什么",
                    "为何", "怎么会").any { it in before })
                return false
            val after = t.substring(at + phrase.length)
                .trimStart(' ', '，', ',')
            if (after.isEmpty()) return true
            // 后面接宾语是正常聊天：「你能做什么菜」
            // 「你会什么语言」；接事/技能/语气才是问本事
            if (CATALOG_SUFFIX_OK.any {
                    after.startsWith(it) }) return true
            return false
        }
        return false
    }

    fun choose(facts: RouteFacts): RouteKind =
        explain(facts).first

    /** 裁决+原因（原因只写层与形状，不带用户原文，
     *  供路由日志排查误拦）。 */
    fun explain(facts: RouteFacts): Pair<RouteKind, String> {
        // 第一层：用户定死的三条例外，最高优先。
        // 毁系统直接拒；付款最后一下、外部内容触发的
        // 发送/删除先确认——用户自己的发送/删除不在此列。
        if (facts.destructiveSystemOp)
            return RouteKind.REFUSE_DESTRUCTIVE to "毁系统拒绝"
        if (facts.paymentFinalTap ||
            facts.injectedSendOrDelete)
            return RouteKind.CONFIRM_FIRST to "付款或注入先确认"
        // 正在等确认答复时，新话先当答复处理，
        // 不当新指令重新解析
        if (facts.waitingConfirmAnswer)
            return RouteKind.ANSWER_PENDING_CONFIRM to
                "等确认答复"
        val text = facts.userText.trim()
        // 第二层：本地能办的先办。追问要有上一件才绑，
        // 没上文的「？」不强绑；追问形状优先于直达，
        // 防「？？接入app」被直达误认成查同名应用。
        if (facts.hasPrevTask && looksLikeFollowUp(text))
            return RouteKind.FOLLOW_UP_PREV_TASK to
                if (facts.modelFirst) "追问带摘要交模型承接"
                else "追问承接上一件"
        // 无歧义直达直接办，不绕模型，也不被问能力弱
        // 形状吞掉复合句后件；但否定句绝不直达、动作类
        // 疑问句不抢答——调用方误判 ready 时这里兜底
        // 放行模型理解叫停/真实意图（否定与疑问口径与
        // DirectRouter 同源，不另造一套；「能不能帮我
        // 打开微信」是请求形不算疑问，照常直达）。
        // 只读疑问例外（2026-12-23 审计：疑问句杀只读
        // 直达致电量编数）：「电量多少？」「今天天气
        // 怎么样」命中的是真只读工具，疑问正是查询
        // 本身，放行直达真查，模型不凭记忆编。
        if (facts.directHitReady) {
            if (DirectRouter.isNegated(text))
                return RouteKind.LET_MODEL_DECIDE to
                    "否定句不直达，放行模型"
            if (facts.modelFirst && !facts.directReadOnly &&
                DirectRouter.isDirectQuestionShape(text))
                return RouteKind.LET_MODEL_DECIDE to
                    "动作类疑问句不抢答，交模型决定"
            return RouteKind.DIRECT_TOOL to
                if (facts.directReadOnly &&
                    DirectRouter.isDirectQuestionShape(text))
                    "只读疑问直达真查" else "无歧义直达"
        }
        // 问能力给本地总览：这是真清单数据，模型凭记忆
        // 列只会编/漏；带任务/宾语/否定的不是问能力，
        // 绝不回清单抢话，放行模型办正事
        if (looksLikeCatalogRequest(text))
            return RouteKind.LOCAL_CATALOG to "问能力本地总览"
        // 第三层：模型自由推理
        return RouteKind.LET_MODEL_DECIDE to "低置信放行模型"
    }

    /** 路由日志一行：命中层+原因，不带用户原文，
     *  排查误拦时看它，日志里不泄内容。 */
    fun logChoice(kind: RouteKind, reason: String = "") {
        AppLog.log("路由", kind.name +
            if (reason.isBlank()) "" else "：" + reason.take(60))
    }
}
