package com.xlm.aperiolite.data

/**
 * 自动记忆：对话里自动提取、只存本机、相关时喂回模型、用户可看可删。
 * 本地规则提取，不额外调模型：免费、纯聊天模型也能用、断网照常记。
 * 只记用户自己说的长期事实/偏好/习惯，不记助手猜的，不记密钥密码类敏感串。
 * 记忆就是一句话一条的事实清单。
 */
data class MemoryItem(val id: Long, val text: String, val createdAt: Long)

object AutoMemory {
    const val MAX_MEMORIES = 100
    private const val MAX_TEXT = 160
    private const val HINT_MAX_CHARS = 600

    // 敏感串绝不进记忆：密码/密钥/验证码/证件/银行卡等，哪怕用户说「记住」也不记
    private val sensitive = Regex(
        "密码|密钥|验证码|身份证|银行卡|信用卡|社保号|护照号|账号密码|" +
            "api\\s*key|access\\s*token|secret|sk-[A-Za-z0-9]{8,}",
        RegexOption.IGNORE_CASE
    )
    private val explicitPrefix = Regex(
        "^(请|帮我)?(记住|记一下|记下来|以后记住)[:：,，]?\\s*"
    )
    // 长期事实/偏好/习惯的说法；命中整句存，保留原话上下文
    private val patterns = listOf(
        Regex("^我叫.+"),
        Regex("^我的名字(是|叫).+"),
        Regex("^我是(?!(说|想|问|觉得|要|去|来|在|刚|正在|不是|没有|会|能|有问题)).+"),
        Regex("^我(住在|家在|家住|来自|老家在).+"),
        Regex("^我在.+?(工作|上班|上学|读书)"),
        Regex("^我(喜欢|爱吃|爱喝|偏好|习惯|常用|经常|每天|不喜欢|讨厌|不吃|不喝|不能吃|不能喝).+"),
        Regex("^我对.+过敏"),
        Regex("^我(养了|家养了).+"),
        Regex("^我(已婚|未婚|单身|结婚了|有孩子|有个女儿|有个儿子)"),
        // 我的X是/叫Y：常用城市、猫的名字、工作等；问题/想法/生日等不记
        Regex("^我的(?!(问题|想法|意思|手机|电话|邮箱|生日|年龄|账号|密码|天)).{1,8}(是|叫).+"),
        Regex("(以后|今后|下次)(请|都|要|别|不要|记得).+"),
        Regex("^(请)?(不要|别)(再)?(用|说|回复|回答|叫我).+"),
        Regex("(回复|回答|说话)(时|的时候)?(请|要|尽量|最好)?(简短|简洁|详细|用中文|不要英文|别用英文|口语)"),
        Regex("^我希望你.+"),
        Regex("^(以后)?(你可以)?叫我.{1,12}$")
    )
    // 分句后没主语的后半句（「我叫小明，住在杭州」），补回「我」再存
    private val barePatterns = listOf(
        Regex("^(也|还)?(住在|家在|喜欢|不喜欢|讨厌|习惯|常用|经常|每天|不吃|不能吃).+")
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
        val text = raw.replace(Regex("\\s+"), " ").trim()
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
        userText.split(Regex("[。！？!?；;\\n，,]+")).forEach { rawClause ->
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

    private fun keywords(s: String): Set<String> {
        val latin = Regex("[a-z0-9]{2,}").findAll(s.lowercase())
            .map { it.value }.toSet()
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
        val asksMemory = listOf(
            "记得", "记忆", "你了解我", "我是谁", "我的名字", "我叫什么", "关于我", "怎么称呼我"
        ).any { it in query }
        if (asksMemory) {
            return memories.sortedByDescending { it.createdAt }.take(8)
        }
        val queryKeys = keywords(query)
        if (queryKeys.isEmpty()) return emptyList()
        val wantsAdvice = listOf("推荐", "吃什么", "喝什么", "选哪个", "哪个好", "适合我")
            .any { it in query }
        val need = if (queryKeys.size <= 3) 1 else 2
        return memories.map { item ->
            var score = keywords(item.text).intersect(queryKeys).size
            if (wantsAdvice && listOf(
                    "喜欢", "不喜欢", "讨厌", "习惯", "过敏", "不吃", "偏好"
                ).any { it in item.text }
            ) score += 2
            item to score
        }.filter { it.second >= need }
            .sortedWith(
                compareByDescending<Pair<MemoryItem, Int>> { it.second }
                    .thenByDescending { it.first.createdAt }
            )
            .take(max).map { it.first }
    }

    /** 喂回模型的一段话：明说可能过时、冲突以用户刚说的为准，不让旧记忆压新话。 */
    fun hintForModel(query: String, memories: List<MemoryItem>): String {
        val picked = mutableListOf<String>()
        var total = 0
        for (item in relevant(query, memories)) {
            if (total + item.text.length > HINT_MAX_CHARS && picked.isNotEmpty()) break
            picked += item.text
            total += item.text.length
        }
        if (picked.isEmpty()) return ""
        return "相关用户记忆（本机自动提取，可能过时，与用户刚说的冲突时以刚说的为准）：" +
            picked.joinToString("；") + "。"
    }
}
