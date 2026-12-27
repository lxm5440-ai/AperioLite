package com.xlm.aperiolite.data

/**
 * 自主学习闭环（本地、零密钥、不改模型权重）：
 * 纠错学习 + 工具成败经验 + 相关召回。经验以【经验】前缀存进
 * 现有自动记忆（Store.addMemories），与限定词/自动记忆同池，
 * 优先级仍是：用户当下的话 > 限定词 > 经验/自动记忆。
 * 有界：单条封顶、召回封顶、敏感串不记（复用 AutoMemory.cleanText）。
 */
object SelfLearning {
    const val LESSON_PREFIX = "【经验】"
    private const val MAX_LESSON = 200
    private val correctionHeads = listOf(
        "不对", "错了", "不是这样", "不是这个", "纠正一下",
        "更正一下", "你记错了", "记错了", "我说的是", "应该是")

    /** 用户纠错句 -> 可存记忆；非纠错返回 null。 */
    fun extractCorrection(userText: String): String? {
        val t = userText.trim().trim('。', '！', '!', '？', '?')
        val head = correctionHeads.firstOrNull {
            t.startsWith(it)
        } ?: return null
        var body = t.removePrefix(head).trim()
            .trim('，', ',', '：', ':', '、', ' ')
        if (body.startsWith("是")) body = body.removePrefix("是").trim()
        if (body.length < 3) return null
        return AutoMemory.cleanText(body)
    }

    /** 工具成败 -> 经验条目；成功记路径，失败记避坑。 */
    fun lessonFromOutcome(
        tool: String, ok: Boolean, detail: String
    ): String? {
        val name = tool.trim().take(40)
        val what = detail.replace(Regex("\\s+"), " ").trim().take(140)
        if (name.isEmpty() || what.length < 3) return null
        val text = LESSON_PREFIX + name +
            (if (ok) " 成功路径：" else " 失败避坑：") + what
        return AutoMemory.cleanText(text.take(MAX_LESSON))
    }

    /** 自由经验/偏好记录（模型或用户主动教的）。 */
    fun lessonFromText(raw: String): String? {
        val t = raw.trim().removePrefix(LESSON_PREFIX).trim()
        if (t.length < 3) return null
        return AutoMemory.cleanText((LESSON_PREFIX + t).take(MAX_LESSON))
    }

    fun isLesson(text: String): Boolean =
        text.trim().startsWith(LESSON_PREFIX)

    /**
     * 相关召回：经验优先于普通记忆，同相关度新者优先；
     * 不相关不硬塞（与 AutoMemory.relevant 同口径）。
     */
    fun recall(
        query: String, memories: List<MemoryItem>, max: Int = 6
    ): List<MemoryItem> {
        val relevant = AutoMemory.relevant(query, memories, max * 2)
        val lessons = relevant.filter { isLesson(it.text) }
        val facts = relevant.filterNot { isLesson(it.text) }
        return (lessons + facts).take(max)
    }

    /** 给模型的经验提示块：只带相关经验，封顶防塞爆上下文。 */
    fun hintForModel(query: String, memories: List<MemoryItem>): String {
        val lessons = recall(query, memories)
            .filter { isLesson(it.text) }
        if (lessons.isEmpty()) return ""
        return "【过往经验，仅供参考，用户当下的话优先】" +
            lessons.joinToString("；") {
                it.text.removePrefix(LESSON_PREFIX)
            }.take(600)
    }
}
