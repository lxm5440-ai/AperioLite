package com.xlm.aperiolite.core

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexFollowUpReply1 by lazy { Regex("【[^】]*】") }
private val cachedRegexFollowUpReply2 by lazy { Regex("【失败恢复】[^\n]*") }
private val cachedRegexFollowUpReply3 by lazy { Regex("权限[「『]([^」』]{2,16})[」』]") }
private val cachedRegexFollowUpReply4 by lazy { Regex("[「『]([^」』]{2,16})[」』]权限") }
private val cachedRegexFollowUpReply5 by lazy { Regex("（([a-z][a-z0-9_]{2,40})）") }
private val cachedRegexFollowUpReply6 by lazy { Regex("\\b([a-z]+(?:_[a-z0-9]+)+)\\b") }

/**
 * 上一件事没办成，用户短句追问时怎么答。
 *
 * 真机病灶：「？」「？？接入app」被当新指令去查同名
 * 应用、失败文案原样复读、还教用户换说法。规矩：
 * 追问绑定上一件任务，先说清卡在哪再重试/给下一步，
 * 禁止复读上一条原话，禁止教换说法；隔太久不强绑
 * 旧上下文，按新话处理。
 *
 * 多轮状态（2026-12-22 外壳优化B）：追问绑的是上一
 * 任务的状态，不是每轮重答同一句。attempts 记已追问
 * 轮数——第二轮起不再原样报同一卡点，升级给模型换
 * 完全不同路径；状态时间不可信（过期/来自未来）不
 * 强绑。上游真因由 derivePrevTask 从真实历史派生
 * （attempts 数历史里已追问轮数、atMs 取任务/回复
 * 真时刻、stuckReason 摘失败行不截断整条回复、
 * missingPermission/toolName 从回复与过程记录里认），
 * 主聊天与唤醒窗都走它，不再手拼半截 PrevTask。
 *
 * 和 FollowUpLogic 的分工：它管「重试哪条原话」
 * （直达重试），本文件管「直达重试不了时，追问怎么
 * 答、怎么把上一件的摘要喂给模型」，不重复造轮子。
 */
data class PrevTask(
    /** 上一件事的用户原话。 */
    val taskText: String,
    /** 上一轮助手回复（判复读、比对失败原因用）。 */
    val prevReply: String = "",
    /** 上一件事卡在哪（明确的失败原因）。 */
    val stuckReason: String? = null,
    val toolName: String? = null,
    /** 卡在哪个系统权限没开，有就直达说明出路。 */
    val missingPermission: String? = null,
    /** 上一件事发生时间；0=调用方没传，按刚发生处理。 */
    val atMs: Long = 0L,
    /** 这件已经历的追问轮数：0=第一次追问。 */
    val attempts: Int = 0)

object FollowUpReply {
    /** 超过这个时长，追问不再绑旧任务（30 分钟->2 小时：
     *  隔一会儿回来追问「？」仍是同一件，承接提示只是
     *  给模型多一份摘要、不是硬绑执行，绑错了模型结合
     *  历史也能纠正；断链让模型当新话查同名应用更糟）。 */
    const val STALE_AFTER_MS = 120 * 60_000L
    /** 状态时间比现在还晚超过这个量，视为不可信。 */
    const val FUTURE_SKEW_MS = 5 * 60_000L
    private val ONLY_PUNCT_RE = Regex("^[?？!！。…\\s]+$")

    sealed class Plan {
        /** 本地直接答（仅 modelFirst=false 兜底/单测用；
         *  默认模型为主，缺权限/纯问号都走 HintForModel
         *  交模型决定怎么办，不本地固定话术抢答）。 */
        data class AnswerHere(val text: String) : Plan()
        /** 给模型的承接提示（内部，不上屏）。 */
        data class HintForModel(val prompt: String) : Plan()
        /** 不绑旧上下文，按新话处理。 */
        object TreatAsNew : Plan()
    }

    /** 归一化比对：剥直达标注、标点、空白，只留实质。 */
    private fun normalize(s: String): String =
        s.replace(cachedRegexFollowUpReply1, "")
            .lowercase()
            .filter { it.isLetterOrDigit() }

    /** 历史一轮（调用方从 Msg 映射，trace 是过程记录）。 */
    data class PrevTurn(val role: String, val text: String,
                        val atMs: Long = 0L,
                        val trace: String = "")

    private val PERMISSION_NAMES = listOf(
        "无障碍", "通知", "悬浮窗", "显示在其他应用上层",
        "麦克风", "录音", "相机", "定位", "位置", "存储",
        "文件访问", "蓝牙", "短信", "通话", "电话", "日历",
        "联系人", "闹钟", "后台运行", "自启动", "电池优化")
    private val FAILURE_WORDS = listOf(
        "失败", "没办成", "未办成", "未执行", "没成功",
        "未成功", "卡在", "卡点", "权限", "没开", "未授权",
        "没找到", "不存在", "超时", "连不上", "被拒绝",
        "不可用", "没填", "未填", "报错", "出错")

    /** 从上一条回复摘真失败原因：剥直达/队列标注后取
     *  带失败字样的那一行（去「失败：」前缀），不是把
     *  整条回复截 160 字冒充卡点（那正是复读来源）。
     *  回复里没有失败字样返回 null，不编卡点。 */
    fun extractStuckReason(prevReply: String): String? {
        val cleaned = prevReply
            .replace(cachedRegexFollowUpReply1, "")
            .replace(cachedRegexFollowUpReply2, "")
        val lines = cleaned.lines().map { it.trim() }
            .filter { it.isNotEmpty() }
        val hit = lines.firstOrNull { line ->
            FAILURE_WORDS.any { it in line } } ?: return null
        return hit.removePrefix("失败：").removePrefix("失败:")
            .trim().take(160).ifBlank { null }
    }

    /** 回复明说缺哪个系统权限才认（权限语境+已知权限名
     *  同现），普通提及「通知」不冒充缺权限。 */
    fun extractMissingPermission(prevReply: String): String? {
        val t = prevReply
        val permContext = listOf("权限", "未授权", "没授权",
            "需要开启", "请开启", "打开后", "没开", "未开启",
            "被拒绝").any { it in t }
        if (!permContext) return null
        // 「权限「无障碍」」「「无障碍」权限」两种写法优先
        cachedRegexFollowUpReply3
            .find(t)?.let { return it.groupValues[1] }
        cachedRegexFollowUpReply4
            .find(t)?.let { return it.groupValues[1] }
        return PERMISSION_NAMES.firstOrNull { it in t }
    }

    /** 涉及工具英文名：过程记录「工具「名」（nameEn）」
     *  优先，其次回复直达标注里的中文名不冒充英文名。 */
    fun extractToolName(prevReply: String,
                        trace: String = ""): String? {
        cachedRegexFollowUpReply5
            .findAll(trace).lastOrNull()
            ?.let { return it.groupValues[1] }
        return cachedRegexFollowUpReply6
            .find(prevReply)?.groupValues?.get(1)
    }

    /**
     * 从真实历史派生上一件任务（不含本轮追问本身）：
     * 向前跳过追问/问能力短句找到真任务，中间夹的追问
     * 轮数就是 attempts（第二句「？？」绑的还是原任务，
     * 不再因为上一条用户话是「？」就丢绑定）；atMs 取
     * 任务与后续回复里最晚的真时刻（都为 0=旧记录没
     * 记，按刚发生兼容）；失败原因/权限/工具名从最后
     * 一条助手回复与它的过程记录里摘。找不到真任务
     * 返回 null。
     */
    fun derivePrevTask(history: List<PrevTurn>): PrevTask? {
        var attempts = 0
        var task: PrevTurn? = null
        var taskIndex = -1
        for (i in history.indices.reversed()) {
            val m = history[i]
            if (m.role != "user" || m.text.isBlank()) continue
            val t = m.text.trim()
            if (RoutePriority.looksLikeFollowUp(t)) {
                attempts++
                continue
            }
            if (RoutePriority.looksLikeCatalogRequest(t))
                continue
            task = m; taskIndex = i; break
        }
        val found = task ?: return null
        val after = history.drop(taskIndex + 1)
        val lastAssistant = after.lastOrNull {
            it.role == "assistant" && it.text.isNotBlank() }
            ?: history.lastOrNull {
                it.role == "assistant" && it.text.isNotBlank() }
        val prevReply = lastAssistant?.text.orEmpty()
        val atMs = listOf(found.atMs,
            lastAssistant?.atMs ?: 0L).max()
        // 工具名/卡点/权限在任务后各轮回复里找，不只看
        // 最后一条：追问轮的回复常只有一句卡点，过程记录
        // （工具英文名）在第一轮失败回复上，只看最后一条
        // 就丢工具名、追问承接断链
        val assistants = after.filter {
            it.role == "assistant" && it.text.isNotBlank() }
        val toolName = assistants.asReversed()
            .firstNotNullOfOrNull {
                extractToolName(it.text, it.trace) }
        val stuck = extractStuckReason(prevReply)
            ?: assistants.asReversed().firstNotNullOfOrNull {
                extractStuckReason(it.text) }
        val perm = extractMissingPermission(prevReply)
            ?: assistants.asReversed().firstNotNullOfOrNull {
                extractMissingPermission(it.text) }
        return PrevTask(
            taskText = found.text.trim(),
            prevReply = prevReply,
            stuckReason = stuck,
            toolName = toolName,
            missingPermission = perm,
            atMs = atMs,
            attempts = attempts)
    }

    /** 状态过期/时间不可信（与 plan 同口径，调用方据此
     *  不强绑旧任务直达重试）。atMs=0 没记时间不算过期。 */
    fun isStale(prev: PrevTask?,
                nowMs: Long = System.currentTimeMillis()):
            Boolean {
        if (prev == null || prev.atMs <= 0) return false
        return nowMs - prev.atMs > STALE_AFTER_MS ||
            prev.atMs - nowMs > FUTURE_SKEW_MS
    }

    /** 上一件真没办成的证据：卡点/缺权限/回复带失败
     *  字样。上一件已成功时「不行/说好的/他没成功」
     *  这类短句是闲聊/纠正，不许绑回上一件重演指令
     *  （打开微信成功后说「不行」又打开一遍）。 */
    fun hasFailureEvidence(prev: PrevTask?): Boolean {
        if (prev == null) return false
        if (!prev.stuckReason.isNullOrBlank() ||
            !prev.missingPermission.isNullOrBlank())
            return true
        return FAILURE_WORDS.any { it in prev.prevReply } ||
            listOf("没办", "未办", "还没", "办不了",
                "做不了", "没法", "无法").any {
                it in prev.prevReply }
    }

    fun plan(followUpText: String, prev: PrevTask?,
             nowMs: Long = System.currentTimeMillis(),
             modelFirst: Boolean = true): Plan {
        if (prev == null || prev.taskText.isBlank())
            return Plan.TreatAsNew
        // 上一条本身是追问/问能力，不是真任务，绑它只会
        // 把原任务弄丢；放行模型靠历史理解
        if (RoutePriority.looksLikeFollowUp(prev.taskText) ||
            RoutePriority.looksLikeCatalogRequest(
                prev.taskText))
            return Plan.TreatAsNew
        // 状态过期不强绑；时间来自未来说明状态不可信，
        // 同样不绑（atMs=0 是调用方没传，兼容按刚发生）
        if (isStale(prev, nowMs)) return Plan.TreatAsNew
        if (!RoutePriority.looksLikeFollowUp(followUpText))
            return Plan.TreatAsNew
        // 没失败证据不绑：上一件已成功/只是普通问答，
        // 短句交模型结合上下文，不直达重试上一件
        if (!hasFailureEvidence(prev))
            return Plan.TreatAsNew
        val stuck = prev.stuckReason?.trim().orEmpty()
        val perm = prev.missingPermission?.trim().orEmpty()
        // 多轮升级：已追问过还卡着，本地同一句卡点说
        // 第二遍就是复读。转模型换完全不同路径，或
        // 明确说清只差用户哪一步，不再原样报卡点。
        if (prev.attempts >= 2 ||
            (prev.attempts >= 1 && perm.isEmpty()))
            return Plan.HintForModel(hintPrompt(
                followUpText, prev, stuck, escalate = true))
        // 明确缺权限也交模型（2026-12-24 模型为主）：
        // 原本地固定话术断言「绕不过去」就抢答，模型没
        // 机会想不用该权限的路（换通道/换工具/先办能办
        // 的部分）。缺权限是事实、写进承接提示，怎么办
        // 模型决定；实在绕不过再由模型通俗说明打开哪项。
        if (perm.isNotEmpty())
            return Plan.HintForModel(hintPrompt(
                followUpText, prev, stuck,
                escalate = prev.attempts >= 1))
        // 纯问号+有明确失败原因：原因+下一步，禁止原样
        // 复读。卡点若是上一条回复的长段原文（调用方拿
        // 上一条截断当卡点时最常见），报出来就是复读，
        // 转模型承接；短卡点引用一句不算复读，照常答。
        val stuckNorm = normalize(stuck)
        val prevNorm = normalize(prev.prevReply)
        val stuckIsVerbatim = stuckNorm.isNotEmpty() &&
            prevNorm.isNotEmpty() &&
            (stuckNorm == prevNorm ||
                (stuckNorm.length >= 80 &&
                    stuckNorm in prevNorm) ||
                (stuckNorm.length >= 20 &&
                    stuckNorm in prevNorm &&
                    stuckNorm.length * 4 >= prevNorm.length * 3))
        // 模型是主：纯问号追问默认不拿本地固定话术抢答，
        // 落到下面 HintForModel 带卡点摘要交模型自然说明
        // 并换路重试；缺权限同样交模型（上一分支）。
        // modelFirst=false 保留旧本地直答（单测/兜底用）。
        if (!modelFirst &&
            ONLY_PUNCT_RE.matches(followUpText.trim()) &&
            stuck.isNotEmpty() && !stuckIsVerbatim)
            return Plan.AnswerHere(
                "刚才没办成，卡点是：" + stuck.take(160) +
                    "。我可以换一种方法继续试，或者你把缺的条件补给我。")
        // 其余追问：上一件的摘要喂给模型，不当孤立新命令
        return Plan.HintForModel(hintPrompt(
            followUpText, prev, stuck, escalate = false))
    }

    /** 给模型的承接提示（内部标记，上屏前由
     *  ResultAudience 剥掉）。 */
    private fun hintPrompt(followUpText: String,
                           prev: PrevTask, stuck: String,
                           escalate: Boolean): String =
        buildString {
            append("【上一轮摘要】用户说：")
            append(prev.taskText.take(300))
            if (stuck.isNotEmpty())
                append("；卡点：").append(stuck.take(240))
            if (!prev.toolName.isNullOrBlank())
                append("；涉及工具：").append(prev.toolName)
            if (!prev.missingPermission.isNullOrBlank())
                append("；缺权限：")
                    .append(prev.missingPermission)
            if (prev.attempts > 0)
                append("；已追问").append(prev.attempts)
                    .append("轮仍未办成")
            append("\n【本轮追问】").append(followUpText.trim())
            append("\n要求：承接上一轮，先通俗说明卡在哪，再用正确" +
                "工具重试办成；不要把追问当新指令查同名应用，" +
                "不要列能力清单，不要复读上一轮原话，" +
                "不要教用户换说法，内部排查过程不要写给用户看。")
            if (stuck.isNotEmpty())
                append("卡点已经告诉过用户，不要原样再说一遍，" +
                    "先给新进展或下一步。")
            if (!prev.missingPermission.isNullOrBlank())
                append("缺权限是事实，但先想有没有不用这个" +
                    "权限的路（换通道/换工具/先办能办的部分），" +
                    "实在绕不过再通俗说明打开哪一项、打开后" +
                    "你直接接着办，不要让用户把原话再发一遍。")
            if (escalate)
                append("这件已经追问多轮还卡着：换一条完全不同" +
                    "的路径办，不要重复上一轮的说法和做法；" +
                    "确实办不了就明确说清只差用户做哪一步，" +
                    "不要假报已办成。")
        }

    /**
     * 防复读收口：新回复和上一条助手回复实质相同
     * （归一化后全等，或一方包住另一方且长度接近）时，
     * 换成升级说法：已重试自救、仍卡同一步、给一步
     * 出路。标点/标注/空白差异不算新回复。长度差得多
     * 不算复读（新回复可能只是引用了旧话的一部分）；
     * 新回复带明确进展（已办成/已补上）也不算复读，
     * 免得把真新结果误换成失败话术。不同则原样。
     */
    fun avoidVerbatimRepeat(prevReply: String?,
                            newText: String): String {
        val prev = prevReply.orEmpty().trim()
        val core = newText.trim()
        if (prev.isEmpty() || core.isEmpty()) return newText
        val prevNorm = normalize(prev)
        val coreNorm = normalize(core)
        if (prevNorm.isEmpty() || coreNorm.isEmpty())
            return newText
        val progress = listOf("已办成", "办成了", "已完成",
            "完成了", "已补上", "补上了", "已填入", "填好了",
            "成功了", "已经好了")
            .any { it in core && it !in prev }
        val repeated = !progress && (
            prevNorm == coreNorm ||
                (coreNorm in prevNorm &&
                    coreNorm.length >= 12 &&
                    prevNorm.length - coreNorm.length <= 30) ||
                (prevNorm in coreNorm &&
                    prevNorm.length >= 12 &&
                    coreNorm.length - prevNorm.length <= 30))
        if (!repeated) return newText
        return "刚才那件我已经自动重试并自救过一遍，还是卡在" +
            "同一步，没办成。卡点是：" + core.take(200) +
            "\n这一步处理完告诉我一声，我接着办原来的，" +
            "不用把原话再发一遍。"
    }
}
