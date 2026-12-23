package com.xlm.aperiolite.voice

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexWakeWordMatcher1 by lazy { Regex("[\\s，。！？、,.!?~～；：;:\"'“”‘’]") }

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

    // 只剩尾音的形态集合只建一次，判定与剥前缀共用同一份，
    // 免得两处各写一份以后改漏一处对不上
    private val tailOnlyForms =
        setOf("欧", "鸥", "欧欧", "鸥鸥", "欧小欧", "小欧小")

    private fun clean(heard: String): String = heard
        // 识别偶尔把「欧」出成拉丁字母 O，按原字处理
        .replace("小O", "小欧").replace("小o", "小欧")
        .replace(cachedRegexWakeWordMatcher1, "")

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

    fun isWakeWord(heard: String): Boolean = score(heard) > 0.0

    /**
     * 命中分级（学 sherpa-onnx 每关键词 boosting score + trigger
     * threshold、openWakeWord threshold + trigger_level 的平衡法：
     * 不是所有命中同等可信，不该同等速度触发）：
     * - 1.00 原字句首（小欧/小欧同学/小欧欧）：强命中，临时文字
     *   一出现就立刻唤醒，不等整句（低延迟）；
     * - 0.95 连说两遍（同音任意组合）：强命中同上；
     * - 0.80 尾音残段连着指令（欧小欧打开微信）：首字被识别
     *   启动延迟吃掉的典型形态，强命中；
     * - 0.55 只剩尾音（欧/欧欧/欧小欧/小欧小）：弱命中——电视/
     *   旁人说话的临时文字也常闪出单个「欧」，旧版一闪就唤醒
     *   是误触发来源。弱命中走 WakeHitGate 复核（连续两次
     *   临时文字都弱命中、或最终结果确认才唤醒），对应 sherpa
     *   的 num_trailing_blanks（词后要跟空白才确认触发）；
     * - 0 同音字单次/句中出现/无关文本：不唤醒。
     */
    fun score(heard: String): Double {
        var text = clean(heard)
        // 句首语气词不挡唤醒（「嗯小欧小欧」「喂小欧」）
        while (text.isNotEmpty() && text[0] in "嗯啊喂嘿") text = text.drop(1)
        val (count, hasExact, _) = consumeLeading(text)
        // 连说两遍（原字/同音任意组合）算；原字一次也算。
        // 同音字单次绝不算——哪怕整句只有它（「小优」一个人名/
        // 日常词就会误唤醒，与文件头原则一致；旧版 count==1 且
        // 剩余为空就放行，把单次同音字也放了进来）。
        if (hasExact && count >= 1) return 1.0
        if (count >= 2) return 0.95
        // 确认识别启动有延迟，第一个「小欧」常被吃掉，只听到尾巴。
        // 只剩尾音形态（欧/欧小欧等，见下）才算唤醒残段。
        if (text in tailOnlyForms) {
            return 0.55
        }
        // 尾音形态后面连着指令（「欧小欧打开微信」「小欧小打开微信」）
        if (text.startsWith("欧小欧") || text.startsWith("小欧小")) return 0.80
        return 0.0
    }

    /** 强命中线：达到就不用复核、临时文字即唤醒。 */
    const val STRONG_SCORE = 0.80

    /**
     * 多候选挑最佳（学 sherpa beam search max_active_paths 保留
     * 多条假设、按分取胜，不只看第一条）：先比命中分，分同取
     * 更长的（指令更全）；全没命中退回第一条供上层显示/判定。
     */
    fun bestCandidate(candidates: List<String>): String {
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ""
        return cleaned.maxWithOrNull(
            compareBy<String> { score(it) }.thenBy { it.length })
            ?.takeIf { score(it) > 0.0 } ?: cleaned.first()
    }

    /**
     * 弱命中复核门（纯逻辑）：强命中立刻放行；弱命中要连续
     * [weakNeeded] 次临时文字都弱命中以上才放行，中间出现
     * 不命中就清零重数（闪一下的「欧」不算）；最终结果
     * （isFinal）弱命中直接放行——整句说完识别器已定稿，
     * 不再等。每轮确认识别开始/重试换流时 reset（学
     * openWakeWord/sherpa 命中后 reset stream 防残音重触发）。
     */
    class WakeHitGate(private val weakNeeded: Int = 2) {
        private var weakStreak = 0

        fun feed(score: Double, isFinal: Boolean = false): Boolean {
            if (score >= STRONG_SCORE) {
                weakStreak = 0
                return true
            }
            if (score <= 0.0) {
                weakStreak = 0
                return false
            }
            if (isFinal) {
                weakStreak = 0
                return true
            }
            weakStreak++
            if (weakStreak >= weakNeeded) {
                weakStreak = 0
                return true
            }
            return false
        }

        fun reset() {
            weakStreak = 0
        }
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
        if (clean(text) in tailOnlyForms) {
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
