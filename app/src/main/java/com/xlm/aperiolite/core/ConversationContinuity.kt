package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.Msg

/**
 * 主聊天与自动工具路由共用的短句承接器。
 *
 * 只对明确的省略/指代/续办表达建立任务锚点；完整的新请求不继承旧任务，
 * 避免把「打开微信」这类短但完整的命令污染成上一件事。
 */
object ConversationContinuity {
    private const val STALE_AFTER_MS = 4 * 60 * 60 * 1000L
    private const val MAX_TASK_CHARS = 960
    private const val MAX_PROGRESS_CHARS = 1_800

    private val exactFollowUps = setOf(
        "好", "好的", "可以", "对", "不对", "是", "不是", "嗯", "行",
        "继续", "接着", "还有", "还有呢", "然后呢", "好了", "打开了", "开了",
        "允许了", "授权了", "给了", "开启了", "开好了", "弄好了", "再试", "?", "？",
        "失败了", "又失败了", "还是不行", "没好", "一样", "照旧",
        "下一步", "就这样", "开始吧", "做吧", "修好", "再来"
    )
    private val followUpPrefixes = listOf(
        "继续", "接着", "然后呢", "还有", "再来", "再试", "再改",
        "再优化", "再调整", "再推进", "仍然", "还是", "不行",
        "失败了", "又失败", "那个", "这个", "它", "一样", "照旧",
        "按刚才", "按之前", "照之前", "上面那个", "刚才那个",
        "上面", "刚才", "顺便", "把那个", "这里", "这个方案", "前面",
        "第二个", "第三个", "第一个", "下一步", "多一点",
        "换一批", "继续推进", "就这样", "开始吧", "做吧", "打开了", "开了", "允许了", "给了"
    )
    private val trimPunctuation = Regex("^[\\s，。！？!?、,.：:；;]+|[\\s，。！？!?、,.：:；;]+$")

    fun isShortFollowUp(raw: String): Boolean {
        val text = raw.trim().replace(trimPunctuation, "").trim()
        if (text.isEmpty()) return false
        // 复用全仓已评测的追问形状判定（含否定/新动作保护），
        // 再补「第二个也处理」「换一批」等明确续办口语。
        if (RoutePriority.looksLikeFollowUp(raw)) return true
        if (text in exactFollowUps) return true
        return followUpPrefixes.any { text.startsWith(it) }
    }

    /**
     * 输出少量明确任务锚点，不复制整段聊天记录。
     * 找最近一条完整用户任务，再带上它之后的助手/工具进展。
     */
    fun buildHint(history: List<Msg>, currentText: String =
        history.lastOrNull { it.role == "user" }?.text.orEmpty()): String {
        if (!isShortFollowUp(currentText)) return ""
        val currentIndex = history.indexOfLast {
            it.role == "user" && it.text == currentText
        }
        val before = if (currentIndex >= 0) history.take(currentIndex)
            else history
        val taskIndex = before.indices.reversed().firstOrNull { i ->
            before[i].role == "user" && before[i].text.isNotBlank() &&
                !isShortFollowUp(before[i].text)
        } ?: return ""
        val task = before[taskIndex]
        val now = history.getOrNull(currentIndex)?.at ?: 0L
        if (now > 0L && task.at > 0L &&
            now - task.at > STALE_AFTER_MS) return ""

        val progress = before.drop(taskIndex + 1)
            .filter { it.text.isNotBlank() &&
                it.role in setOf("assistant", "tool") }
            .takeLast(5)
            .map { m ->
                val label = if (m.role == "tool") "工具结果" else "最近回复"
                "$label：${m.text.trim().take(700)}"
            }
        return buildString {
            append("【当前任务承接】本轮是短句/指代/续办表达，不应孤立理解。")
            append("最近完整任务：").append(task.text.trim().take(MAX_TASK_CHARS))
            if (progress.isNotEmpty()) {
                append("；前序进展：")
                append(progress.joinToString("；").take(MAX_PROGRESS_CHARS))
            }
            append("；本轮原话：").append(currentText.trim().take(200))
            append("。按同一任务继续，继承仍有效的对象、范围、数量、坐标和限制；")
            append("先核对已经完成与尚未完成的部分，不重复已完成步骤。")
            append("若前序进展已包含完整真结果，且本轮只是催促、吐槽、质疑或追问细节，直接基于已有结果回复，严禁重复调用同一工具或反复重新定位/重查。")
            append("如果本轮实际提出了新的明确目标，以新目标为准，不强行套用旧任务。")
        }.take(2_800)
    }

    /** 自动工具短名单使用同一任务锚点，避免「继续/第二个也处理」漏掉相关工具。 */
    fun routingQuery(history: List<Msg>, userText: String): String {
        val hint = buildHint(history, userText)
        return if (hint.isBlank()) userText else
            (userText + "\n" + hint).take(2_600)
    }
}
