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
    // 原字及识别合并写法（小欧欧/小欧儿多半是「小欧小欧」被识别粘连）；
    // 「小欧同学」长形排前面整段吃掉，不然剥前缀只吃「小欧」，
    // 剩下的「同学打开微信」会被当指令发出去（外部方案此点可取，
    // 但只认句首，不学它句中子串命中）
    private val exact = listOf("小欧同学", "小欧欧", "小欧儿", "小欧")
    // 同音字：只在连说两遍时认
    private val homophones = listOf(
        "小鸥", "小偶", "小哦", "小喔", "晓欧", "晓鸥", "小优", "小由")
    private val all = (exact + homophones).sortedByDescending { it.length }

    private fun clean(heard: String): String = heard
        // 识别偶尔把「欧」出成拉丁字母 O，按原字处理
        .replace("小O", "小欧").replace("小o", "小欧")
        .replace(Regex("[\\s，。！？、,.!?~～；：;:\"'“”‘’]"), "")

    /** 从句首连续吃掉唤醒词，返回 (吃掉几个, 其中是否含原字, 剩余文本)。
     *  两遍之间夹语气词（「小欧啊小欧」）也连续吃掉，不把第二遍
     *  当指令发出去。 */
    private fun consumeLeading(clean: String): Triple<Int, Boolean, String> {
        var rest = clean
        var count = 0
        var hasExact = false
        while (count < 2) {
            val hit = all.firstOrNull { rest.startsWith(it) } ?: break
            if (hit in exact) hasExact = true
            rest = rest.removePrefix(hit)
            count++
            if (count == 1) {
                while (rest.isNotEmpty() && rest[0] in "嗯啊喂嘿") {
                    rest = rest.drop(1)
                }
            }
        }
        return Triple(count, hasExact, rest)
    }

    fun isWakeWord(heard: String): Boolean {
        var text = clean(heard)
        // 句首语气词不挡唤醒（「嗯小欧小欧」「喂小欧」）
        while (text.isNotEmpty() && text[0] in "嗯啊喂嘿") text = text.drop(1)
        val (count, hasExact, _) = consumeLeading(text)
        // 连说两遍（原字/同音任意组合）算；原字一次也算。
        // 同音字单次绝不算——哪怕整句只有它（「小优」一个人名/
        // 日常词就会误唤醒，与文件头原则一致；旧版 count==1 且
        // 剩余为空就放行，把单次同音字也放了进来）。
        if (count >= 2 || (count == 1 && hasExact)) return true
        // 确认识别启动有延迟，第一个「小欧」常被吃掉，只听到尾巴。
        // 只剩尾音形态（欧/欧小欧等，见下）才算唤醒残段。
        if (text in setOf("欧", "鸥", "欧欧", "鸥鸥", "欧小欧", "小欧小")) {
            return true
        }
        // 尾音形态后面连着指令（「欧小欧打开微信」「小欧小打开微信」）
        return text.startsWith("欧小欧") || text.startsWith("小欧小")
    }

    /** 连着唤醒词一起说（「小欧小欧打开抖音」）时去掉开头唤醒词，只留指令。
     *  最多去掉两个，指令本身以同音词开头时不误删。 */
    fun stripWakePrefix(heard: String): String {
        var text = heard.trim()
            .replace("小O", "小欧").replace("小o", "小欧")
        // 先剥句首标点/空白与语气词（可交替出现：「，小欧…」
        // 「嗯，小欧…」），不剥的话 startsWith 唤醒词永远对不上，
        // 整句会连唤醒词一起当指令发出去
        while (true) {
            val t = text.trimStart(
                ' ', '\t', '\n', '，', '。', '！', '？', '、',
                ',', '.', '!', '?', '~', '～', '：', ':', '；', ';',
                '"', '\'', '“', '”', '‘', '’')
            text = if (t.isNotEmpty() && t[0] in "嗯啊喂嘿") t.drop(1) else t
            if (text == t) break
        }
        // 只听到尾音形态时整句就是唤醒残段，不当指令发出去
        if (clean(text) in setOf("欧", "鸥", "欧欧", "鸥鸥", "欧小欧", "小欧小")) {
            return ""
        }
        // 尾音形态连着指令时把残段一起去掉，只留指令。
        // 注意别把完整双遍「小欧小欧」误当尾音「小欧小」切掉一截
        if (text.startsWith("欧") &&
            all.any { text.drop(1).startsWith(it) }) {
            text = text.drop(1)
        } else {
            for (tail in listOf("欧小欧", "小欧小")) {
                if (text.startsWith(tail) &&
                    all.none { text.startsWith("小欧$it") }) {
                    return text.removePrefix(tail)
                        .trimStart(' ', '，', '。', '！', '？', '、', ',', '.', '!', '?', '；', ';', '：', ':', '"', '\'', '“', '”', '‘', '’')
                        .trim()
                }
            }
        }
        var stripped = 0
        while (stripped < 2) {
            val hit = all.firstOrNull { text.startsWith(it) } ?: break
            text = text.removePrefix(hit)
                .trimStart(' ', '，', '。', '！', '？', '、', ',', '.', '!', '?', '~', '～',
                    '；', ';', '：', ':', '"', '\'', '“', '”', '‘', '’')
            stripped++
            if (stripped == 1) {
                while (text.isNotEmpty() && text[0] in "嗯啊喂嘿") {
                    text = text.drop(1).trimStart(
                        ' ', '，', '。', '！', '？', '、', ',', '.', '!', '?', '~', '～',
                        '；', ';', '：', ':', '"', '\'', '“', '”', '‘', '’')
                }
            }
        }
        return text.trim()
    }
}
