package com.xlm.aperiolite.voice

import com.xlm.aperiolite.core.SessionScope

/**
 * 自回声过滤（学 voiceloop 的 word-level echo filter，适配中文）：
 * 判断打断/新一轮听到的到底是用户的新话，还是自己刚念出去的
 * 声音被外放录回来了。以前 AP2 只靠硬件回声消除 + 音量 VAD，
 * 念完开听的头一截尾音、或打断后识别器录到的自己半句，
 * 会被当成用户新指令发给模型（自己跟自己聊）。
 *
 * 判定不看音量看文字：把听到的和「已经真念出口的那部分」
 * （见 [SpokenTape]，没念到的后半句不算，免得用户抢话说中
 * 还没念的内容被误杀）逐字比对——
 * - 整句都是自己刚念的 -> 回声，丢掉接着听；
 * - 前半是回声尾巴、后半是用户新话（或反过来）-> 只留新话；
 * - 对不上 -> 用户原话，一字不动。
 * 中文没有词间空格，按字比对；识别把 TTS 听成同音字很常见，
 * 常见同音字先归一再比。确认/取消/停止这类短答绝不丢：
 * AI 刚说「确认请说确认执行」，用户回「确认执行」是真指令，
 * 长得像回声也不能吞。
 */
object EchoFilter {

    sealed class Verdict {
        /** 整句是自己刚念的回声，丢掉。 */
        object Echo : Verdict()
        /** 剥掉回声段后剩下的用户新话。 */
        data class Novel(val text: String) : Verdict()
        /** 不是回声，用户原话。 */
        object Clean : Verdict()
    }

    // 短答白名单：长得再像回声也不许丢（确认/取消/停/挂断/应答）。
    // 比对前同样过同音归一（没事了->没是了），不然白名单对不上
    private val protectedPhrases by lazy { setOf(
        "确认执行", "确认", "取消", "停止", "停", "挂断", "没事了",
        "没事啦", "说完了", "我说完了", "讲完了", "就这些",
        "不用了", "算了", "好的", "好", "是的", "是", "对", "嗯",
        "再说一遍", "重复一遍").map { significant(it) }.toSet() }

    // TTS 被识别成同音字的常见组：归一到组内第一个字再比对
    private val homophones: Map<Char, Char> = buildMap {
        for (group in listOf(
            "的得地", "在再", "是事市", "他她它", "吗嘛", "呢哪",
            "了啦", "么麽", "这者", "个各", "不步", "有又",
            "我窝", "你尼", "好号", "点电", "时十", "分份",
            "今金", "天添", "现线", "打大", "开凯", "关观",
            "说硕", "听厅", "看刊", "想向", "要药", "能农")) {
            val canon = group[0]
            for (c in group) put(c, canon)
        }
    }

    /** 只留有意义的字（汉字/字母/数字），同音归一，英文小写。 */
    fun significant(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            when {
                c in '一'..'鿿' -> sb.append(homophones[c] ?: c)
                c.isLetterOrDigit() -> sb.append(c.lowercaseChar())
                else -> Unit // 标点空格不参与比对
            }
        }
        return sb.toString()
    }

    /**
     * [heard] 识别到的整句，[spokenReference] 已经真念出口的
     * 参考文本（磁带给的已念前缀拼接）。参考为空直接放行。
     */
    fun classify(heard: String, spokenReference: String): Verdict {
        val heardSig = significant(heard)
        if (heardSig.isEmpty()) return Verdict.Clean
        if (heardSig in protectedPhrases) return Verdict.Clean
        // 太短的应答（≤3 字）不判回声：用户说「知道了」和
        // 回声尾巴分不清，误吞真话比放过一句回声更伤
        if (heardSig.length <= 3) return Verdict.Clean
        val refSig = significant(spokenReference)
        if (refSig.length < 4) return Verdict.Clean

        // 反复剥最长的公共连续段（回声段）：一段至少 4 字、
        // 且占听到内容的可观比例才算回声段，免得把用户话里
        // 偶然重合的常用短语（「打开微信」之类）剥掉
        // rest 与 heardSig 等长对齐（剥段用占位符），
        // 剩下的新话按原位置取原文，不把同音归一的字
        // （手电筒->手点筒）当用户原话发出去
        var rest = heardSig
        var stripped = 0
        repeat(3) {
            val seg = longestCommonSubstring(rest, refSig)
            if (seg.length < 4) return@repeat
            // 回声段要占听到内容一半以上（或本身够长）才剥：
            // 「打开微信」这种四字常用短语偶然重合不算回声
            if (seg.length * 2 <= heardSig.length &&
                seg.length < 10) return@repeat
            val idx = rest.indexOf(seg)
            if (idx < 0) return@repeat
            rest = rest.replaceRange(idx, idx + seg.length,
                "\u0000".repeat(seg.length))
            stripped += seg.length
        }
        if (stripped == 0) {
            // 没有连续回声段，再看整句相似度：识别把回声听得
            // 错字连篇时连续段碎掉，但逐字对齐仍大半重合
            val lcs = lcsLength(heardSig, refSig)
            return if (lcs * 10 >= heardSig.length * 8 &&
                heardSig.length >= 6) Verdict.Echo
            else Verdict.Clean
        }
        val novelSig = rest.replace("\u0000", "")
        // 剥完只剩语气残字 -> 纯回声
        if (novelSig.length <= 2) return Verdict.Echo
        // 剩下的新话太短且回声占大头：多半是回声听错的残字，
        // 不当新指令（真新话至少一句像样的话）
        if (novelSig.length <= 3 && stripped >= heardSig.length / 2)
            return Verdict.Echo
        // 按占位位置从原文取新话（跳过标点，保留原字）
        val origChars = heard.filter {
            it in '一'..'鿿' || it.isLetterOrDigit() }
        val novel = buildString {
            for (i in rest.indices) {
                if (rest[i] != '\u0000' && i < origChars.length)
                    append(origChars[i])
            }
        }
        return Verdict.Novel(novel.ifEmpty { novelSig })
    }

    /** 最长公共连续子串（两边都不长，DP 够用）。 */
    internal fun longestCommonSubstring(a: String, b: String): String {
        if (a.isEmpty() || b.isEmpty()) return ""
        var bestLen = 0
        var bestEnd = 0 // a 中结束位置（不含）
        // 两行轮换复用：识别过程频繁调用，不再每行新分配数组；
        // 复用行必须把不匹配格清零，否则残留旧值会误报长子串
        var prev = IntArray(b.length + 1)
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                if (a[i - 1] == b[j - 1]) {
                    cur[j] = prev[j - 1] + 1
                    if (cur[j] > bestLen) {
                        bestLen = cur[j]; bestEnd = i
                    }
                } else cur[j] = 0
            }
            val swap = prev; prev = cur; cur = swap
        }
        return if (bestLen == 0) ""
        else a.substring(bestEnd - bestLen, bestEnd)
    }

    /** 最长公共子序列长度（错字连篇的回声兜底判定）。 */
    internal fun lcsLength(a: String, b: String): Int {
        // 同上两行轮换；每格都被赋值覆盖，无需清零
        var prev = IntArray(b.length + 1)
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1
                else maxOf(prev[j], cur[j - 1])
            }
            val swap = prev; prev = cur; cur = swap
        }
        return prev[b.length]
    }

    private val replayPhrases by lazy {
        setOf("再说一遍", "重复一遍", "再念一遍", "重新说一遍",
            "刚才说的再说一遍", "没听清再说一遍", "再说一次",
            "重复一次").map { significant(it) }.toSet()
    }

    /** 是不是「再说一遍」这类重念请求（整句就是它才算）。 */
    fun isReplayRequest(heard: String): Boolean {
        val sig = significant(heard)
            .removePrefix("小欧").removePrefix("请")
        return sig in replayPhrases
    }
}

/**
 * 播报磁带（学 voiceloop 的 playback tape）：记下真念出口的
 * 每一句（开始念/念完时刻），两个用处——
 * 1. 回声参考：只拿「已经念到的前缀」比对。正在念的句子按
 *    已念时长估算念到第几个字（带余量），还没念到的后半句
 *    不进参考，用户抢话恰好说中后半句不会被误判回声；
 *    念完不久的整句进参考（尾音回声）。太久以前的不算，
 *    用户隔一会儿复述原话是真话。
 * 2. 重念：用户说「再说一遍」时把最近一轮念过的句子
 *    原样再念，不绕模型重新生成（模型重答可能变样/更慢）。
 * 全局一份：主界面播报器、唤醒窗播报器念的都记，通话和
 * 唤醒窗识别都拿它过滤，不串话。只记文本和时刻，不落盘。
 */
object SpokenTape {
    init {
        // 切会话清场：上一对话念过的话不进下一对话的
        // 回声参考/重念（见 SessionScope）
        SessionScope.register("SpokenTape") { clear() }
    }

    private data class Entry(
        val text: String,
        val startedAt: Long,
        @Volatile var endedAt: Long = 0L
    )

    private val entries = ArrayDeque<Entry>()
    private const val MAX_ENTRIES = 24
    // 念完后多久内的句子还算回声参考：开听在念完后约半秒，
    // 识别出结果再过几秒，10 秒足够盖住尾音，又不误伤复述
    private const val ECHO_WINDOW_MS = 10_000L
    // 中文 TTS 大约每秒念的字数（语速 1.0 基准），估已念前缀用；
    // 带 1.6 倍余量宁可多算几个字，也别漏掉真回声
    private const val CHARS_PER_SEC = 4.5

    @Synchronized
    fun noteStarted(text: String, now: Long) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        entries.addLast(Entry(clean, now))
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
    }

    @Synchronized
    fun noteEnded(text: String, now: Long) {
        // 同文多句时给最早没结束的那句记结束
        val e = entries.firstOrNull {
            it.text == text.trim() && it.endedAt == 0L
        } ?: return
        e.endedAt = now
    }

    /**
     * 回声参考文本：正在念的只给已念前缀，刚念完的给整句，
     * 念完超过窗口的不给。[rate] 当前语速，估前缀用。
     */
    @Synchronized
    fun echoReference(now: Long, rate: Float = 1.15f): String {
        val sb = StringBuilder()
        for (e in entries) {
            when {
                e.endedAt == 0L -> {
                    val elapsedSec =
                        (now - e.startedAt).coerceAtLeast(0L) / 1000.0
                    val audible = (elapsedSec * CHARS_PER_SEC *
                        rate.coerceIn(0.5f, 2.0f) * 1.6).toInt() + 4
                    sb.append(e.text.take(
                        audible.coerceAtMost(e.text.length)))
                }
                now - e.endedAt <= ECHO_WINDOW_MS -> sb.append(e.text)
                else -> Unit
            }
        }
        return sb.toString()
    }

    /**
     * 最近一轮念过的话（重念用）：从最后一句往前收，
     * 句间间隔超过 20 秒就断开，只重念最近这一轮，
     * 不把半小时前的话也念一遍。没有返回空。
     */
    @Synchronized
    fun lastRound(now: Long): List<String> {
        if (entries.isEmpty()) return emptyList()
        val last = entries.last()
        val lastAt = if (last.endedAt > 0) last.endedAt
        else last.startedAt
        if (now - lastAt > 180_000L) return emptyList()
        val out = mutableListOf<String>()
        var cursor = lastAt
        for (e in entries.reversed()) {
            val at = if (e.endedAt > 0) e.endedAt else e.startedAt
            if (cursor - at > 20_000L && out.isNotEmpty()) break
            out.add(0, e.text)
            cursor = e.startedAt
            if (out.size >= 12) break
        }
        return out
    }

    @Synchronized
    fun clear() = entries.clear()
}
