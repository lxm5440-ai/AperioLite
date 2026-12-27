package com.xlm.aperiolite.data

import com.xlm.aperiolite.core.AppExecutors

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexMemory1 by lazy { Regex("^我叫.+") }
private val cachedRegexMemory2 by lazy { Regex("^我的名字(是|叫).+") }
private val cachedRegexMemory3 by lazy { Regex("^我是(?!(说|想|问|觉得|要|去|来|在|刚|正在|不是|没有|会|能|有问题)).+") }
private val cachedRegexMemory4 by lazy { Regex("^我(住在|家在|家住|来自|老家在).+") }
private val cachedRegexMemory5 by lazy { Regex("^我在.+?(工作|上班|上学|读书)") }
private val cachedRegexMemory6 by lazy { Regex("^我(喜欢|爱吃|爱喝|偏好|习惯|常用|经常|每天|不喜欢|讨厌|不吃|不喝|不能吃|不能喝).+") }
private val cachedRegexMemory7 by lazy { Regex("^我对.+过敏") }
private val cachedRegexMemory8 by lazy { Regex("^我(养了|家养了).+") }
private val cachedRegexMemory9 by lazy { Regex("^我(已婚|未婚|单身|结婚了|有孩子|有个女儿|有个儿子)") }
private val cachedRegexMemory10 by lazy { Regex("^我的(?!(问题|想法|意思|电话|邮箱|年龄|账号|密码|天)).{1,8}(是|叫).+") }
private val cachedRegexMemory11 by lazy { Regex("(以后|今后|下次)(请|都|要|别|不要|记得).+") }
private val cachedRegexMemory12 by lazy { Regex("^(请)?(不要|别)(再)?(用|说|回复|回答|叫我).+") }
private val cachedRegexMemory13 by lazy { Regex("(回复|回答|说话)(时|的时候)?(请|要|尽量|最好)?(简短|简洁|详细|用中文|不要英文|别用英文|口语)") }
private val cachedRegexMemory14 by lazy { Regex("^我希望你.+") }
private val cachedRegexMemory15 by lazy { Regex("^(以后)?(你可以)?叫我.{1,12}$") }
private val cachedRegexMemory16 by lazy { Regex("^我(女儿|儿子|老婆|妻子|老公|丈夫|爸爸|妈妈|父亲|母亲|哥哥|姐姐|弟弟|妹妹)(叫|是).+") }
private val cachedRegexMemory17 by lazy { Regex("^我(生日|身高|体重|属|血型)(是|在)?.+") }
private val cachedRegexMemory18 by lazy { Regex("^我(开的车|的车|车)(是|叫).+") }
private val cachedRegexMemory19 by lazy { Regex("^我(手机|用的手机|用的是).+") }
private val cachedRegexMemory20 by lazy { Regex("^我(公司|单位|工作单位)(是|在|叫).+") }
private val cachedRegexMemory21 by lazy { Regex("^我(每天|通常|一般).{0,8}(起床|睡觉|上班|下班).+") }
private val cachedRegexMemory22 by lazy { Regex("^我(搬到|搬家到|换了工作|改名叫|改名了|戒了|戒掉|不再|已经不).+") }
private val cachedRegexMemory23 by lazy { Regex("^(每次|总是|默认|必须|只能|不许|禁止|千万别|一定).+") }
private val cachedRegexMemory24 by lazy { Regex("^(也|还)?(住在|家在|喜欢|不喜欢|讨厌|习惯|常用|经常|每天|不吃|不能吃).+") }
private val cachedRegexMemory25 by lazy { Regex("\\s+") }
private val cachedRegexMemory26 by lazy { Regex("[。！？!?；;\\n，,]+") }
private val cachedRegexMemory27 by lazy { Regex("^我在.+?(工作|上班)") }
private val cachedRegexMemory28 by lazy { Regex("^我(不再|已经不|戒了|戒掉)(.+)") }
private val cachedRegexMemory29 by lazy { Regex("^(以后|今后|下次)(回复|回答|说话|称呼|叫我).+") }
/**
 * 自动记忆：对话里自动提取、只存本机、相关时喂回模型、用户可看可删。
 * 本地规则提取，不额外调模型：免费、纯聊天模型也能用、断网照常记。
 * 只记用户自己说的长期事实/偏好/习惯，不记助手猜的，不记密钥密码类敏感串。
 * 记忆就是一句话一条的事实清单。
 */
data class MemoryItem(val id: Long, val text: String, val createdAt: Long)

object AutoMemory {
    const val MAX_MEMORIES = 100
    private const val MAX_TEXT = 240
    private const val HINT_MAX_CHARS = 900

    // 敏感串绝不进记忆：密码/密钥/验证码/证件/银行卡等，哪怕用户说「记住」也不记。
    // 不只认关键词：手机号/身份证号/银行卡号/邮箱/各类令牌形状
    // 本身就是敏感信息，没写「密码」二字也绝不记、绝不喂回模型。
    private val sensitive = Regex(
        "密码|口令|密钥|验证码|动态码|身份证|银行卡|信用卡|社保号|护照号|账号密码|" +
            "api\\s*key|access\\s*token|secret|bearer\\s+\\S+|" +
            "sk-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|github_pat_\\S+|" +
            "AKIA[0-9A-Z]{12,}|xox[baprs]-\\S+|AIza[0-9A-Za-z_-]{10,}|" +
            "eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}|" +
            "-----BEGIN|private\\s*key|" +
            "(?<![0-9])1[3-9][0-9]{9}(?![0-9])|" +
            "(?<![0-9])[0-9]{17}[0-9Xx](?![0-9Xx])|" +
            "(?<![0-9])[0-9]{13,19}(?![0-9])|" +
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}|" +
            "(pin|otp)\\s*(码|是|:|：|=)\\s*\\S+",
        RegexOption.IGNORE_CASE
    )

    /** 导入记忆降级标记：备份包里的「长期指令」不算用户在本机
     *  亲口交代的规矩，只当普通事实、相关时才喂，绝不进
     *  「必须严格遵守」常驻段（防坏备份塞指令操纵模型）。 */
    const val IMPORTED_PREFIX = "（导入记忆，仅供参考）"

    fun downgradeImported(text: String): String {
        val t = text.trim()
        return if (t.startsWith(IMPORTED_PREFIX)) t
        else IMPORTED_PREFIX + t
    }

    fun isImported(text: String): Boolean =
        text.trim().startsWith(IMPORTED_PREFIX)
    private val explicitPrefix = Regex(
        "^(请|帮我)?(记住|记一下|记下来|以后记住)[:：,，]?\\s*"
    )
    // 长期事实/偏好/习惯的说法；命中整句存，保留原话上下文
    private val patterns = listOf(
        cachedRegexMemory1,
        cachedRegexMemory2,
        cachedRegexMemory3,
        cachedRegexMemory4,
        cachedRegexMemory5,
        cachedRegexMemory6,
        cachedRegexMemory7,
        cachedRegexMemory8,
        cachedRegexMemory9,
        // 我的X是/叫Y：常用城市、猫的名字、工作等；问题/想法/生日等不记
        cachedRegexMemory10,
        cachedRegexMemory11,
        cachedRegexMemory12,
        cachedRegexMemory13,
        cachedRegexMemory14,
        cachedRegexMemory15,
        // 生活事实扩面：家人/生日/身体/车/手机/单位/作息，长期有用
        cachedRegexMemory16,
        cachedRegexMemory17,
        cachedRegexMemory18,
        cachedRegexMemory19,
        cachedRegexMemory20,
        cachedRegexMemory21,
        cachedRegexMemory22,
        cachedRegexMemory23,
        cachedRegexMemory29
    )
    // 分句后没主语的后半句（「我叫小明，住在杭州」），补回「我」再存
    private val barePatterns = listOf(
        cachedRegexMemory24
    )
    private val questionHints = listOf(
        "什么", "怎么", "为什么", "哪儿", "哪里", "谁", "多少", "吗", "么"
    )
    private val ephemeralHints = listOf("今天", "明天", "昨天", "现在", "刚刚", "等会", "一会儿")
    private val commandHints = listOf("帮我", "请帮", "查一下", "打开", "设个", "设置一个")

    /** 归一化：只留文字数字小写，去重/指纹共用，标点空格差异不算两条。 */
    fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    /** 删除墓碑指纹：用户删过的记忆不被历史重扫复活，只存摘要不存原文。 */
    fun fingerprint(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalize(text).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** 清洗一条记忆：压空格、去首尾标点、封顶；敏感/太短返回 null。 */
    fun cleanText(raw: String): String? {
        val text = raw.replace(cachedRegexMemory25, " ").trim()
            .trim('。', '，', ',', '；', ';', '！', '!', '？', '?', '、', '：', ':', '"', '\'')
            .trim()
        if (text.length < 3 || sensitive.containsMatchIn(text)) return null
        return if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT)
    }

    /**
     * 从用户一句话提取记忆候选：先按句/分句切，逐句判断是不是长期事实。
     * 提问、一次性命令、带今天/明天的一次性状态不记，免得记忆被流水账淹没。
     */
    fun extract(userText: String): List<String> {
        val out = mutableListOf<String>()
        // 用户纠错由 DeferredMemoryExtractor 写入独立 LearningStore，绝不混入普通记忆。
        userText.split(cachedRegexMemory26).forEach { rawClause ->
            var clause = rawClause.trim()
            if (clause.isEmpty()) return@forEach
            val explicit = explicitPrefix.containsMatchIn(clause)
            if (explicit) clause = explicitPrefix.replace(clause, "").trim()
            if (clause.isEmpty()) return@forEach
            if (!explicit) {
                if (questionHints.any { it in clause }) return@forEach
                if (commandHints.any { it in clause }) return@forEach
                // 一次性状态不记；带以后/习惯/每天的是长期说法，放行
                if (ephemeralHints.any { it in clause } &&
                    !listOf("以后", "习惯", "每天").any { it in clause }
                ) return@forEach
                val bare = barePatterns.any { it.containsMatchIn(clause) }
                if (bare) clause = "我$clause"
                else if (patterns.none { it.containsMatchIn(clause) }) return@forEach
            }
            cleanText(clause)?.let { out += it }
        }
        return out.distinctBy { normalize(it) }
    }

    /** 首次开启时从已有聊天历史补提取：只看用户说的，助手回复不进记忆。 */
    fun extractFromHistory(msgs: List<Msg>): List<String> =
        msgs.filter { it.role == "user" }
            .flatMap { extract(it.text) }
            .distinctBy { normalize(it) }
            .takeLast(MAX_MEMORIES)

    /** 清洗记忆清单：去敏感/空、归一化去重（留最新）、封顶、编号不撞车。 */
    fun cleanList(list: List<MemoryItem>): List<MemoryItem> {
        val cleaned = list.mapNotNull { item ->
            cleanText(item.text)?.let { item.copy(text = it) }
        }.asReversed().distinctBy { normalize(it.text) }.asReversed()
            .takeLast(MAX_MEMORIES)
        var nextId = (cleaned.maxOfOrNull { it.id } ?: 0L) + 1L
        val seen = mutableSetOf<Long>()
        return cleaned.map { item ->
            if (item.id > 0 && seen.add(item.id)) item
            else item.copy(id = nextId++).also { seen += it.id }
        }
    }

    private val stopBigrams = setOf(
        "什么", "怎么", "可以", "帮我", "请问", "一下", "这个", "那个",
        "现在", "今天", "我想", "我要", "有没有", "是不是", "的话"
    )

    // 每发一句 relevant() 对每条记忆跑 keywords：正则和词表
    // 提为常量，不逐条编译/新建（记忆几百条时是首字前开销）
    private val latinWordRe = Regex("(?i)[a-z0-9]{2,}")
    private val asksMemoryWords = listOf(
        "记得", "记忆", "你了解我", "我是谁", "我的名字",
        "我叫什么", "关于我", "怎么称呼我")
    private val wantsAdviceWords = listOf(
        "推荐", "吃什么", "喝什么", "选哪个", "哪个好", "适合我")
    private val preferenceWords = listOf(
        "喜欢", "不喜欢", "讨厌", "习惯", "过敏", "不吃", "偏好")

    private fun keywords(s: String): Set<String> {
        val latin = latinWordRe.findAll(s)
            .map { it.value.lowercase() }.toSet()
        val cjk = s.filter { it in '\u4e00'..'\u9fa5' }
            .windowed(2).filter { it !in stopBigrams }.toSet()
        return latin + cjk
    }

    /**
     * 与当前话题相关的记忆：关键词重叠才喂，不相关不硬塞（省流量也不误导）。
     * 问「你记得我什么」这类直接给最近几条；推荐类问题带上偏好/忌口。
     */
    fun relevant(query: String, memories: List<MemoryItem>, max: Int = 5): List<MemoryItem> {
        if (memories.isEmpty() || query.isBlank()) return emptyList()
        val asksMemory = asksMemoryWords.any { it in query }
        if (asksMemory) {
            return memories.sortedByDescending { it.createdAt }.take(8)
        }
        val queryKeys = keywords(query)
        if (queryKeys.isEmpty()) return emptyList()
        val wantsAdvice = wantsAdviceWords.any { it in query }
        val need = if (queryKeys.size <= 3) 1 else 2
        return memories.map { item ->
            var score = keywords(item.text).intersect(queryKeys).size
            if (wantsAdvice &&
                preferenceWords.any { it in item.text }
            ) score += 2
            item to score
        }.filter { it.second >= need }
            .sortedWith(
                compareByDescending<Pair<MemoryItem, Int>> { it.second }
                    .thenByDescending { it.first.createdAt }
            )
            .take(max).map { it.first }
    }

    /** 长期指令类记忆：以后/不要/回复风格/称呼等，每次都喂，不等关键词撞上。 */
    fun isInstruction(text: String): Boolean {
        if (isImported(text)) return false
        val s = text.trim()
        // 只把明确面向助手的长期要求常驻注入；普通个人偏好/忌口
        // （例如「我不要吃辣」）仍作为相关事实，不误升格成全局指令。
        return cachedRegexMemory11.containsMatchIn(s) ||
            cachedRegexMemory12.containsMatchIn(s) ||
            cachedRegexMemory13.containsMatchIn(s) ||
            cachedRegexMemory14.containsMatchIn(s) ||
            cachedRegexMemory15.containsMatchIn(s) ||
            cachedRegexMemory23.containsMatchIn(s) ||
            cachedRegexMemory29.containsMatchIn(s)
    }

    /**
     * 同槽位键：新说法替换旧说法，不并存喂模型（住址/名字/家人/生日等）。
     * 返回槽位名，null 表示不占槽位。
     */
    fun slotOf(text: String): String? {
        val slots = listOf(
            "住址" to listOf("住在", "家在", "家住", "搬到", "搬家到"),
            "名字" to listOf("我叫", "名字是", "名字叫", "改名叫", "改名了"),
            "称呼" to listOf("叫我", "称呼我"),
            "回复风格" to listOf("回复简短", "回复简洁", "回复详细", "回答简短",
                "回答简洁", "回答详细", "用中文回复", "不要英文", "别用英文",
                "以后回复", "今后回复", "下次回复"),
            "工作" to listOf("公司是", "单位是", "工作单位", "换了工作", "在", ),
            "女儿" to listOf("女儿叫", "女儿是"),
            "儿子" to listOf("儿子叫", "儿子是"),
            "配偶" to listOf("老婆叫", "妻子叫", "老公叫", "丈夫叫"),
            "生日" to listOf("生日是", "生日在", "我的生日"),
            "身高" to listOf("身高"),
            "体重" to listOf("体重"),
            "手机" to listOf("手机是", "用的手机", "我用的是"),
            "车" to listOf("开的车", "我的车", "车是")
        )
        // 工作槽位只认明确说法，避免「我在」误伤别的记忆
        if (listOf("公司是", "单位是", "工作单位", "换了工作").any { it in text } ||
            cachedRegexMemory27.containsMatchIn(text)) return "工作"
        return slots.filter { it.first != "工作" }
            .firstOrNull { (_, keys) -> keys.any { it in text } }?.first
    }

    /** 否定更新（我不再/戒了/已经不）：要清掉的旧记忆关键词，空表示不是这类。 */
    fun negationSubject(text: String): String {
        val m = cachedRegexMemory28.find(text) ?: return ""
        return m.groupValues[2].trim('了', '啦', '。', '，', ' ')
            .take(8)
    }

    /** 喂回模型的一段话：长期指令每次必喂，相关事实按话题喂；冲突以刚说的为准。 */
    fun hintForModel(query: String, memories: List<MemoryItem>): String {
        if (memories.isEmpty()) return ""
        // 长期指令常驻：以前只在关键词撞上时才喂，用户交代的规矩经常被模型漏掉
        val instructions = memories.filter { isInstruction(it.text) }
            .sortedByDescending { it.createdAt }.take(8)
        val facts = relevant(query, memories)
            .filter { it !in instructions }
        val parts = mutableListOf<String>()
        if (instructions.isNotEmpty()) {
            var total = 0
            val kept = mutableListOf<String>()
            for (item in instructions) {
                if (total + item.text.length > 700 &&
                    kept.isNotEmpty()) break
                kept += item.text; total += item.text.length
            }
            // 自动提取的说法只是参考、不是用户亲手定的
            // 限定词；当前说法和限定词都优先于它
            parts += "记忆里的长期说法（自动提取的参考，可能过时；" +
                "与限定词冲突时以限定词为准，与用户刚说的冲突时" +
                "以刚说的为准）：" + kept.joinToString("；") + "。" +
                (if (kept.size < instructions.size)
                    "（另有 " + (instructions.size - kept.size) +
                        " 条未带入）" else "")
        }
        if (facts.isNotEmpty()) {
            var total = 0
            val kept = mutableListOf<String>()
            for (item in facts) {
                if (total + item.text.length > HINT_MAX_CHARS &&
                    kept.isNotEmpty()) break
                kept += item.text; total += item.text.length
            }
            parts += "相关用户记忆（事实参考，可能过时；" +
                "与限定词冲突时以限定词为准，与用户刚说的冲突时" +
                "以刚说的为准）：" + kept.joinToString("；") + "。" +
                (if (kept.size < facts.size)
                    "（另有 " + (facts.size - kept.size) +
                        " 条未带入）" else "")
        }
        return parts.joinToString(" ")
    }
}

/**
 * 延后批量提取：用户每说一句只入队立刻返回，绝不在回复前
 * 同步提取+落盘堵回复。空闲 [IDLE_MS] 没新话（或攒满
 * [MAX_BATCH] 句、最长等 [MAX_WAIT_MS]）才在后台线程合并
 * 多轮一起提取。队列持久化在私有 prefs：进程被杀/应用被
 * 清后台，重启后 [resume] 接着提取，不丢这一轮说的话。
 * 设置关自动记忆：入队直接丢弃、已排队的一并清掉，
 * 提取前再核一次开关，关了绝不偷偷记。
 */
object DeferredMemoryExtractor {
    private const val PREFS = "lite"
    private const val KEY_QUEUE = "memory_pending_queue"
    private const val IDLE_MS = 6_000L
    private const val MAX_WAIT_MS = 30_000L
    private const val MAX_BATCH = 8
    private const val MAX_QUEUE = 20
    private const val MAX_TEXT = 2_000

    private val lock = Any()
    private val handler = android.os.Handler(
        android.os.Looper.getMainLooper())
    private var appCtx: android.content.Context? = null
    private var firstQueuedAt = 0L
    private var flushing = false
    private var onFlushed: ((List<MemoryItem>) -> Unit)? = null
    private val flushRunnable = Runnable { flush() }

    /** 入队一句用户原话：只写队列+重置空闲计时，不提取。
     *  [callback] 在提取落盘后回主线程刷界面记忆清单。 */
    fun enqueue(ctx: android.content.Context, text: String,
                callback: ((List<MemoryItem>) -> Unit)? = null) {
        val clean = text.trim().take(MAX_TEXT)
        if (clean.isEmpty()) return
        synchronized(lock) {
            appCtx = ctx.applicationContext
            if (callback != null) onFlushed = callback
            // 独立学习不依赖普通记忆开关：只记录明确纠错，后台执行不阻塞回复。
            AppExecutors.launch("learning") {
                runCatching { LearningStore(ctx).observeUserText(clean) }
                    .onFailure { com.xlm.aperiolite.core.AppLog.swallowed("LearningStore", it) }
            }
            val store = Store(ctx)
            if (!store.autoMemory) return
            val queue = loadQueue(ctx).toMutableList()
            queue += clean
            saveQueue(ctx, queue.takeLast(MAX_QUEUE))
            if (firstQueuedAt == 0L)
                firstQueuedAt = System.currentTimeMillis()
            scheduleLocked(queue.size)
        }
    }

    /** 应用启动时调：上次没提取完的队列接着排空闲提取。 */
    fun resume(ctx: android.content.Context,
               callback: ((List<MemoryItem>) -> Unit)? = null) {
        synchronized(lock) {
            appCtx = ctx.applicationContext
            if (callback != null) onFlushed = callback
            val queue = loadQueue(ctx)
            if (queue.isEmpty()) return
            if (!Store(ctx).autoMemory) {
                saveQueue(ctx, emptyList()); return
            }
            if (firstQueuedAt == 0L)
                firstQueuedAt = System.currentTimeMillis()
            scheduleLocked(queue.size)
        }
    }

    /**
     * 注销界面回调：静态持有界面 lambda 会拖住已销毁的界面，
     * 界面销毁时调。传 [expected] 只清自己那份，不误清新界面
     * 刚注册的；不传全清。
     */
    fun clearCallback(
        expected: ((List<MemoryItem>) -> Unit)? = null
    ) {
        synchronized(lock) {
            if (expected == null || onFlushed === expected)
                onFlushed = null
        }
    }

    /** 关自动记忆时调：排队未提取的全部作废，不留尾巴。 */
    fun cancelPending(ctx: android.content.Context) {
        synchronized(lock) {
            handler.removeCallbacks(flushRunnable)
            firstQueuedAt = 0L
            // 关了就不再提取，回调一并清掉不静态拖住界面；
            // 重新打开后 enqueue/resume 会重新注册
            onFlushed = null
            saveQueue(ctx, emptyList())
        }
    }

    private fun scheduleLocked(queueSize: Int) {
        handler.removeCallbacks(flushRunnable)
        val waited = System.currentTimeMillis() - firstQueuedAt
        val delay = when {
            queueSize >= MAX_BATCH -> 0L
            waited >= MAX_WAIT_MS -> 0L
            else -> minOf(IDLE_MS, MAX_WAIT_MS - waited)
        }
        handler.postDelayed(flushRunnable, delay)
    }

    /** 后台合并提取整队：提取+落盘不在主线程、不堵回复。
     *  队列在提取并确认落盘成功之后才删本批：提取中途进程被杀/
     *  落盘失败，这批原话还在队列里，重启后接着提取，不丢。
     *  提取期间新入队的是下一批，删队列时只删本批条目。 */
    private fun flush() {
        val ctx: android.content.Context
        val batch: List<String>
        val callback: ((List<MemoryItem>) -> Unit)?
        synchronized(lock) {
            if (flushing) return
            ctx = appCtx ?: return
            batch = loadQueue(ctx)
            if (batch.isEmpty()) { firstQueuedAt = 0L; return }
            flushing = true
            callback = onFlushed
        }
        AppExecutors.launch("memory") {
            var persisted = false
            var discard = false
            val updated = runCatching {
                val store = Store(ctx)
                // 排队期间用户关了自动记忆：整批作废不记（可删队列）
                if (!store.autoMemory) { discard = true; null }
                else {
                    val learning = LearningStore(ctx)
                    store.addMemoriesChecked(
                        batch.flatMap { userText ->
                            AutoMemory.extract(userText).filterNot {
                                learning.isIndependentLearningCandidate(it)
                            }
                        }.distinctBy { AutoMemory.normalize(it) },
                        respectDeleted = false)
                        .also { persisted = it != null }
                }
            }.getOrNull()
            synchronized(lock) {
                flushing = false
                if (persisted || discard) {
                    // 只删本批：期间新入队的条目原样留着排下一轮
                    val rest = loadQueue(ctx).toMutableList()
                    batch.forEach { rest.remove(it) }
                    if (saveQueue(ctx, rest) && rest.isEmpty())
                        firstQueuedAt = 0L
                    if (rest.isNotEmpty() &&
                        Store(ctx).autoMemory) scheduleLocked(rest.size)
                } else {
                    // 没落盘成功：队列原样保留，稍后重试，不假装记上了
                    if (firstQueuedAt == 0L)
                        firstQueuedAt = System.currentTimeMillis()
                    handler.postDelayed(flushRunnable, 15_000L)
                }
            }
            if (updated != null && callback != null)
                handler.post { callback(updated) }
        }
    }

    private fun loadQueue(ctx: android.content.Context): List<String> =
        try {
            val a = org.json.JSONArray(
                ctx.getSharedPreferences(PREFS,
                    android.content.Context.MODE_PRIVATE)
                    .getString(KEY_QUEUE, "[]") ?: "[]")
            (0 until a.length()).mapNotNull {
                (a.opt(it) as? String)?.takeIf { t -> t.isNotBlank() }
            }
        } catch (e: Exception) {
            com.xlm.aperiolite.core.AppLog.swallowed("MemoryQueue", e)
            emptyList()
        }

    private fun saveQueue(ctx: android.content.Context,
                          queue: List<String>): Boolean =
        runCatching {
            ctx.getSharedPreferences(PREFS,
                android.content.Context.MODE_PRIVATE)
                // commit 同步落盘并查结果：apply 异步写完前进程被杀，
                // 这一轮的话就丢了；队列很小，不堵界面。写失败明说，
                // 不假装排上了队。
                .edit().putString(KEY_QUEUE,
                    org.json.JSONArray(queue).toString()).commit()
        }.getOrDefault(false).also { ok ->
            if (!ok) Store.saveErrorState =
                "自动记忆队列保存失败，这几句可能没记上。检查存储后再说一次。"
        }
}
