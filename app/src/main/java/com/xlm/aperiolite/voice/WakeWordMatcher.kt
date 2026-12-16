package com.xlm.aperiolite.voice

/**
 * 唤醒词判定（纯逻辑，可单测）。
 *
 * 收紧原则（评审指出旧版太松：子串匹配 + 小二/小儿/单个「欧」，
 * 「店小二」「小儿科」这类日常词都会误唤醒）：
 * - 只认句首：唤醒词必须在开头，句子中间提到不算；
 * - 原字「小欧」句首出现一次就算（可连着指令说）；
 * - 同音字（小优/小由/小鸥…）必须连说两遍才算，单次不唤醒；
 * - 删除「小二」「小儿」，单个「欧/鸥」不再算唤醒。
 */
object WakeWordMatcher {
    // 原字及识别合并写法（小欧欧/小欧儿多半是「小欧小欧」被识别粘连）
    private val exact = listOf("小欧欧", "小欧儿", "小欧")
    // 同音字：只在连说两遍时认
    private val homophones = listOf(
        "小鸥", "小偶", "小哦", "小喔", "晓欧", "晓鸥", "小优", "小由")
    private val all = (exact + homophones).sortedByDescending { it.length }

    private fun clean(heard: String): String =
        heard.replace(Regex("[\\s，。！？、,.!?~～]"), "")

    /** 从句首连续吃掉唤醒词，返回 (吃掉几个, 其中是否含原字, 剩余文本)。 */
    private fun consumeLeading(clean: String): Triple<Int, Boolean, String> {
        var rest = clean
        var count = 0
        var hasExact = false
        while (count < 2) {
            val hit = all.firstOrNull { rest.startsWith(it) } ?: break
            if (hit in exact) hasExact = true
            rest = rest.removePrefix(hit)
            count++
        }
        return Triple(count, hasExact, rest)
    }

    fun isWakeWord(heard: String): Boolean {
        val (count, hasExact, _) = consumeLeading(clean(heard))
        // 连说两遍（原字/同音任意组合）算；原字一次也算；
        // 同音字只说一遍不算，日常词不误触发
        return count >= 2 || (count == 1 && hasExact)
    }

    /** 连着唤醒词一起说（「小欧小欧打开抖音」）时去掉开头唤醒词，只留指令。
     *  最多去掉两个，指令本身以同音词开头时不误删。 */
    fun stripWakePrefix(heard: String): String {
        var text = heard.trim()
        var stripped = 0
        while (stripped < 2) {
            val hit = all.firstOrNull { text.startsWith(it) } ?: break
            text = text.removePrefix(hit)
                .trimStart(' ', '，', '。', '！', '？', '、', ',', '.', '!', '?', '~', '～')
            stripped++
        }
        return text.trim()
    }
}
