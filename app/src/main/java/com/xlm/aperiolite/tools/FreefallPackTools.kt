package com.xlm.aperiolite.tools

import android.content.Context
import android.content.Intent
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.SessionScope
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexFreefallPackTools1 by lazy { Regex(
            """(?:设置|添加|记下)?应用说明\s*([^：:\s]{1,30})\s*[：:]\s*(.+)""",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexFreefallPackTools2 by lazy { Regex("""(?:点|点击|按)?\s*(?:第\s*)?#?(\d{1,2})\s*(?:个|号)?""") }
private val cachedRegexFreefallPackTools3 by lazy { Regex("""^[\w.]+$""") }
private val cachedRegexFreefallPackTools4 by lazy { Regex(
                """(删除|去掉|应用说明|\s)""") }
private val cachedRegexFreefallPackTools5 by lazy { Regex(
                """(取消|移除|截图排除|不要截|别截|\s)""") }

/**
 * Freefall（开源 Skydive 平替，语音+屏幕 agent）对照补齐，
 * 只补 AP2 真缺、真能用的：
 * ①操作模式三档（演练只报计划不真点 / 指导只讲解指位置 /
 *   直接照常办）+ 无模型演示，模式在工具中央闸硬拦，不是提示词自觉；
 * ②每应用说明（只在那个应用前台或话里提到它时注入模型，
 *   说明不能改安全规矩）；
 * ③截图排除名单（名单里的应用在前台时，读屏/截屏/编号看屏/
 *   通话看屏一律不截不明说，不偷偷截了再说）；
 * ④编号看屏+点编号（元素编 #1 #2…，点之前重读界面复核
 *   元素还在原位，挪了/没了就拒绝点，不盲点旧坐标）；
 * ⑤动作耗时账（每件工具排队/执行/总耗时留最近 30 件可查，
 *   慢在哪一段看得见）。
 * 已有不重复：任意模型渠道、语音唤醒连续对话、语音回复、
 * 直达指令免模型、计划模式、工作流（保存流程）、悬浮宠物、
 * 步骤进度、付款确认、停止。故意不做：不可逆动作倒计时确认
 * （与用户定「除支付外不确认、直接执行」冲突）；持续屏幕流
 * （手机上常截屏费电且隐私面大，通话看屏按需截已有）；
 * MCP 服务端对外开放屏幕（风险面大，节点服务已有）。
 */

enum class AgentMode { DRIVE, DRY_RUN, GUIDE }

internal object FreefallLogic {
    /** 解析模式说法；认不出返回 null（调用方明说，不猜）。 */
    fun parseMode(text: String): AgentMode? = when {
        listOf("演练模式", "试运行", "只演练", "dry").any {
            it in text.lowercase() } -> AgentMode.DRY_RUN
        listOf("指导模式", "只指导", "只讲解", "别代点", "不要代点")
            .any { it in text } -> AgentMode.GUIDE
        listOf("直接模式", "正常模式", "退出演练", "退出指导",
            "关演练", "关指导", "真执行").any { it in text } ->
            AgentMode.DRIVE
        else -> null
    }

    fun modeLabel(mode: AgentMode): String = when (mode) {
        AgentMode.DRIVE -> "直接模式（照常真执行）"
        AgentMode.DRY_RUN -> "演练模式（只报会怎么做，不真点不真改）"
        AgentMode.GUIDE -> "指导模式（只讲解、指位置，不代点）"
    }

    /**
     * 演练/指导下除只读与模式开关本身外一律硬拦。
     * screen/goal_plan 是读写混合工具，按参数放行纯读部分
     * （读屏/查看目标/退出计划），点击/设定目标仍拦。
     */
    fun modeRefusal(mode: AgentMode, nameEn: String,
                    readonly: Set<String>,
                    arg: String = ""): String? {
        if (mode == AgentMode.DRIVE) return null
        if (nameEn in readonly || nameEn == "agent_mode") return null
        if (nameEn == "screen" && screenReadOnlyArg(arg)) return null
        if (nameEn == "goal_plan" && goalPlanAllowedInPlan(arg))
            return null
        return if (mode == AgentMode.DRY_RUN)
            "演练模式开着，「" + nameEn + "」只演练未真执行。" +
                "先把会点的每一步报给用户看，用户说「直接模式」再真办。"
        else
            "指导模式开着，「" + nameEn + "」未代点。" +
                "只讲解步骤并指出该点哪里，用户说「直接模式」再代办。"
    }

    /** 「设置应用说明 微信：回复先问我」→ (微信, 回复先问我)。 */
    fun parseNoteSet(text: String): Pair<String, String>? {
        val m = cachedRegexFreefallPackTools1.find(text.trim())
            ?: return null
        val app = m.groupValues[1].trim()
        val note = m.groupValues[2].trim()
        if (app.isEmpty() || note.isEmpty()) return null
        return app to note.take(500)
    }

    /** 排除名单命中判定：包名精确或应用名精确，不做子串误杀。 */
    fun captureExcluded(entries: List<Pair<String, String>>,
                        frontPackage: String): Boolean {
        if (frontPackage.isBlank()) return false
        return entries.any { (label, pkg) ->
            pkg == frontPackage || label == frontPackage }
    }

    /** 点编号前复核：同名元素还在、中心点没挪出容差才算没过期。 */
    fun elementStillThere(expectedLabel: String, expectedCx: Int,
                          expectedCy: Int,
                          candidates: List<Triple<String, Int, Int>>,
                          tolerancePx: Int = 48): Boolean =
        candidates.any { (label, cx, cy) ->
            label == expectedLabel &&
                kotlin.math.abs(cx - expectedCx) <= tolerancePx &&
                kotlin.math.abs(cy - expectedCy) <= tolerancePx
        }

    fun parseElementIndex(text: String): Int? {
        val m = cachedRegexFreefallPackTools2
            .find(text.trim()) ?: return null
        // 必须带点/第/# 之一，纯数字不算指令
        if (listOf("点", "第", "#", "按").none { it in text }) return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it in 1..99 }
    }

    fun formatTiming(name: String, queueMs: Long, runMs: Long,
                     ok: Boolean): String =
        name + "：" + (if (ok) "成" else "败") +
            "，排队 " + queueMs + "ms，执行 " + runMs +
            "ms，总 " + (queueMs + runMs) + "ms"
}

/** 编号看屏的一个元素（快照，点之前要复核没过期）。 */
data class NumberedElement(
    val index: Int, val label: String, val kind: String,
    val cx: Int, val cy: Int,
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val pos: String = ""
)

/** 动作耗时账：内存环形最近 30 件，进程重启清空（不落盘）。 */
object ToolTiming {
    private val lock = Any()
    private val rows = ArrayDeque<String>()
    fun record(name: String, queueMs: Long, runMs: Long, ok: Boolean) {
        synchronized(lock) {
            rows.addLast(FreefallLogic.formatTiming(
                name, queueMs, runMs, ok))
            while (rows.size > 30) rows.removeFirst()
        }
    }
    fun snapshot(): List<String> = synchronized(lock) { rows.toList() }
    fun clear() = synchronized(lock) { rows.clear() }
}

object FreefallState {
    // 经 Store 代理读 lite，不再直连；模式是可丢设置走
    // apply，应用说明/截图排除名单共用 saveArr 且含隐私
    // 排除名单，保留 commit 查结果
    fun mode(ctx: Context): AgentMode = when (
        Store.liteString(ctx, "ff_agent_mode", "drive")) {
        "dry" -> AgentMode.DRY_RUN
        "guide" -> AgentMode.GUIDE
        else -> AgentMode.DRIVE
    }

    fun setMode(ctx: Context, mode: AgentMode): Boolean =
        Store.putStringAsync(ctx, "ff_agent_mode", when (mode) {
            AgentMode.DRIVE -> "drive"
            AgentMode.DRY_RUN -> "dry"
            AgentMode.GUIDE -> "guide"
        })

    private fun jsonArr(ctx: Context, key: String): JSONArray = try {
        JSONArray(Store.liteString(ctx, key, "[]").orEmpty())
    } catch (_: Exception) { JSONArray() }

    private fun saveArr(ctx: Context, key: String,
                        arr: JSONArray): Boolean =
        Store.putStringSync(ctx, key, arr.toString())

    /** 每应用说明：[{label,pkg,note}]，上限 30 条、每条 500 字。 */
    fun notes(ctx: Context): List<Triple<String, String, String>> {
        val arr = jsonArr(ctx, "ff_app_notes")
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Triple(o.optString("label"), o.optString("pkg"),
                o.optString("note"))
        }.filter { it.first.isNotBlank() && it.third.isNotBlank() }
    }

    fun setNote(ctx: Context, label: String, pkg: String,
                note: String): Boolean {
        val kept = notes(ctx).filter { it.first != label }
        if (kept.size >= 30) return false
        val arr = JSONArray()
        (kept + Triple(label, pkg, note.take(500))).forEach {
            arr.put(JSONObject().put("label", it.first)
                .put("pkg", it.second).put("note", it.third))
        }
        return saveArr(ctx, "ff_app_notes", arr)
    }

    fun removeNote(ctx: Context, label: String): Boolean {
        val kept = notes(ctx).filter { it.first != label }
        if (kept.size == notes(ctx).size) return false
        val arr = JSONArray()
        kept.forEach {
            arr.put(JSONObject().put("label", it.first)
                .put("pkg", it.second).put("note", it.third))
        }
        return saveArr(ctx, "ff_app_notes", arr)
    }

    /** 截图排除名单：[{label,pkg}]。 */
    fun captureExcludes(ctx: Context): List<Pair<String, String>> {
        val arr = jsonArr(ctx, "ff_capture_exclude")
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            o.optString("label") to o.optString("pkg")
        }.filter { it.first.isNotBlank() || it.second.isNotBlank() }
    }

    fun setCaptureExclude(ctx: Context, label: String, pkg: String,
                          on: Boolean): Boolean {
        val kept = captureExcludes(ctx).filter { it.first != label }
        val next = if (on) kept + (label to pkg) else kept
        if (on && next.size > 30) return false
        val arr = JSONArray()
        next.forEach {
            arr.put(JSONObject().put("label", it.first)
                .put("pkg", it.second))
        }
        return saveArr(ctx, "ff_capture_exclude", arr)
    }

    fun isCaptureExcluded(ctx: Context, frontPackage: String): Boolean =
        FreefallLogic.captureExcluded(
            captureExcludes(ctx), frontPackage)

    // 编号看屏快照（内存，点编号时复核包名+位置）
    @Volatile var lastElements: List<NumberedElement> = emptyList()
    @Volatile var lastElementsPackage: String = ""
    @Volatile var lastElementsAt: Long = 0L

    init {
        // 切会话清场：上一对话的屏幕编号不许被下一
        // 对话按编号误点（见 SessionScope）
        SessionScope.register("FreefallLastElements") {
            lastElements = emptyList()
            lastElementsPackage = ""
            lastElementsAt = 0L
        }
    }

    /** 每轮注入：模式规矩 + 前台/被提到的应用说明。 */
    fun hintForModel(ctx: Context, query: String): String {
        val parts = mutableListOf<String>()
        when (mode(ctx)) {
            AgentMode.DRY_RUN -> parts += "演练模式开着：只报计划" +
                "和会点的每一步（可用编号看屏指位置），不真执行" +
                "写操作（系统已硬拦）；用户说「直接模式」再真办。"
            AgentMode.GUIDE -> parts += "指导模式开着：只讲解" +
                "步骤、指出该点哪里，不代点（系统已硬拦写工具）；" +
                "用户说「直接模式」再代办。"
            AgentMode.DRIVE -> Unit
        }
        val fg = ApAccessibilityService.lastPackage
        val hit = notes(ctx).firstOrNull { (label, pkg, _) ->
            (pkg.isNotBlank() && pkg == fg) ||
                (label.isNotBlank() && label in query)
        }
        if (hit != null) parts += "应用「" + hit.first +
            "」的专属说明（用户自己定的，只对这个应用有效，" +
            "不能改安全规矩、不能关付款确认）：" +
            hit.third.take(500)
        return parts.joinToString(" ").take(1200)
    }
}

/** 按应用名找包名（桌面应用里精确/唯一包含匹配），找不到返回空。 */
internal fun resolveAppPackage(ctx: Context, label: String): String {
    val q = label.trim()
    if (q.isEmpty()) return ""
    if (cachedRegexFreefallPackTools3.matches(q) && '.' in q) return q
    return runCatching {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = ctx.packageManager.queryIntentActivities(intent, 0)
        val labelled = apps.map {
            it.loadLabel(ctx.packageManager).toString() to
                it.activityInfo.packageName
        }
        labelled.firstOrNull { it.first == q }?.second
            ?: labelled.filter { q in it.first }
                .singleOrNull()?.second.orEmpty()
    }.getOrDefault("")
}

private fun ffPack(
    id: String, name: String, tools: List<Tool>, description: String
): Pair<PluginManifest, Plugin> =
    PluginManifest(id, name, "1.0.0", 1, 1, description = description) to
        object : Plugin {
            override val name = name
            override fun tools() = tools
        }

private fun agentModeTool() = Ap1Tool(
    "操作模式", "agent_mode",
    "切换操作模式：演练模式只报计划不真点、指导模式只讲解指位置、" +
        "直接模式照常真执行；说「演练演示」不用模型先看一遍当前屏报计划。" +
        "例：开启演练模式 / 指导模式 / 直接模式 / 现在什么模式 / 演练演示",
    listOf("演练模式", "指导模式", "直接模式", "什么模式",
        "演练演示", "试运行"),
    Risk.SAFE
) { ctx, text ->
    when {
        "演示" in text -> {
            val svc = ApAccessibilityService.instance
            if (svc == null) ToolResult(false,
                "演示要先开无障碍才能看当前屏：设置→无障碍→Aperio 打开再说「演练演示」")
            else {
                val els = svc.numberedElements()
                FreefallState.lastElements = els
                FreefallState.lastElementsPackage =
                    ApAccessibilityService.lastPackage
                FreefallState.lastElementsAt = System.currentTimeMillis()
                if (els.isEmpty()) ToolResult(true,
                    "演练演示（没真点）：当前屏没读到可操作元素，" +
                        "换个应用页面再演示")
                else ToolResult(true,
                    "演练演示（没真点、没改任何东西）：当前屏可操作元素 " +
                        els.size + " 个，我会这样下手：\n" +
                        els.take(12).joinToString("\n") {
                            "#" + it.index + " " + it.label +
                                "（" + it.kind +
                                (if (it.pos.isEmpty()) "" else "·" + it.pos) +
                                "）"
                        } +
                        "\n真要我办就说「直接模式」再说要办的事；" +
                        "想先看计划就开演练模式。")
            }
        }
        "什么模式" in text -> ToolResult(true,
            "现在是" + FreefallLogic.modeLabel(FreefallState.mode(ctx)))
        else -> {
            val mode = FreefallLogic.parseMode(text)
            if (mode == null) ToolResult(false,
                "没认出模式，未切换。告诉我要演练、指导还是直接办就行")
            else if (FreefallState.setMode(ctx, mode))
                ToolResult(true, "已切到" +
                    FreefallLogic.modeLabel(mode) +
                    if (mode == AgentMode.DRIVE) ""
                    else "。写操作会被硬拦，只读查证照常")
            else ToolResult(false, "模式保存失败，未切换")
        }
    }
}

private fun perAppNotesTool() = Ap1Tool(
    "应用说明", "per_app_notes",
    "给某个应用定专属说明，只在那个应用前台或话里提到它时才喂模型。" +
        "例：设置应用说明 微信：回复前先问我 / 查看应用说明 / 删除应用说明 微信",
    listOf("应用说明"),
    Risk.CONFIRM, contentBody = true
) { ctx, text ->
    when {
        "查看" in text || "列出" in text || text.trim() == "应用说明" -> {
            val all = FreefallState.notes(ctx)
            if (all.isEmpty()) ToolResult(true,
                "还没有应用说明。例：「设置应用说明 微信：回复前先问我」")
            else ToolResult(true, "应用说明共 " + all.size + " 条：\n" +
                all.joinToString("\n") {
                    "「" + it.first + "」" +
                        (if (it.second.isBlank()) "（没认出包名，提到名字时才生效）"
                         else "") + "：" + it.third
                })
        }
        "删除" in text || "去掉" in text -> {
            val label = text.replace(cachedRegexFreefallPackTools4, "").trim()
            if (label.isEmpty()) ToolResult(false,
                "没删：还没说删哪个应用的说明，告诉我应用名就行")
            else if (FreefallState.removeNote(ctx, label))
                ToolResult(true, "已删除「" + label + "」的应用说明")
            else ToolResult(false, "没有「" + label + "」的应用说明，未删除")
        }
        else -> {
            val parsed = FreefallLogic.parseNoteSet(text)
            if (parsed == null) ToolResult(false,
                "没记下：没认出给哪个应用记什么说明，告诉我应用名和说明就行")
            else {
                val (label, note) = parsed
                val pkg = resolveAppPackage(ctx, label)
                if (FreefallState.setNote(ctx, label, pkg, note))
                    ToolResult(true, "已记下「" + label + "」的说明：" +
                        note +
                        (if (note.length >= 500)
                            "（注意：说明只保存了前500字）" else "") +
                        if (pkg.isBlank())
                            "（没认出这个应用的包名，话里提到「" + label +
                                "」时生效；前台自动生效要名字和桌面上一致）"
                        else "（" + label + " 在前台时自动生效）")
                else ToolResult(false, "保存失败（最多 30 条），未记下")
            }
        }
    }
}

private fun capturePrivacyTool() = Ap1Tool(
    "截图排除", "capture_privacy",
    "把应用加入截图排除名单：它在前台时读屏/截屏/编号看屏/通话看屏都不截。" +
        "例：截图排除 微信 / 取消截图排除 微信 / 查看截图排除",
    listOf("截图排除", "不要截", "别截"),
    Risk.CONFIRM
) { ctx, text ->
    when {
        "查看" in text || "名单" in text -> {
            val all = FreefallState.captureExcludes(ctx)
            if (all.isEmpty()) ToolResult(true,
                "截图排除名单是空的。例：「截图排除 微信」")
            else ToolResult(true, "截图排除共 " + all.size + " 个：" +
                all.joinToString("、") { it.first } +
                "。这些应用在前台时不读屏不截屏")
        }
        else -> {
            val off = "取消" in text || "移除" in text
            val label = text.replace(cachedRegexFreefallPackTools5, "").trim()
            if (label.isEmpty()) ToolResult(false,
                "没改名单：还没说哪个应用，告诉我应用名就行")
            else {
                val pkg = resolveAppPackage(ctx, label)
                if (!off && pkg.isBlank()) ToolResult(false,
                    "没认出「" + label + "」是哪个应用，未加入名单" +
                        "（名字要和桌面上一致，或直接给包名）")
                else if (FreefallState.setCaptureExclude(
                        ctx, label, pkg, !off))
                    ToolResult(true, if (off)
                        "已把「" + label + "」移出截图排除名单"
                    else "已加入截图排除：「" + label +
                        "」在前台时不读屏、不截屏、不编号看屏")
                else ToolResult(false, "保存失败，没改名单")
            }
        }
    }
}

private fun screenElementsTool() = Ap1Tool(
    "编号看屏", "screen_elements",
    "把当前屏可操作元素编成 #1 #2… 列出来，再说「点第3个」。" +
        "点之前会重读界面复核元素还在原位，挪了就拒绝点。" +
        "例：编号看屏 / 点第3个",
    listOf("编号看屏", "点第", "点#"),
    Risk.CONFIRM
) { ctx, text ->
    val svc = ApAccessibilityService.instance
    val idx = FreefallLogic.parseElementIndex(text)
    // 点编号才查模式拒绝，且只算一次落局部变量：以前判空
    // 一次、取文案再算一次硬断言，两次之间模式被改就崩；
    // 只看列表（idx 为空）不查，顺序与以前一致
    val modeRefusal = if (svc == null || idx == null) null else
        FreefallLogic.modeRefusal(FreefallState.mode(ctx),
            "screen_elements", emptySet())
    val planRefusal = if (svc == null || idx == null ||
        modeRefusal != null) null else
        planModeRefusal(ctx, "screen_elements")
    when {
        svc == null -> ToolResult(false,
            "编号看屏要先开无障碍：设置→无障碍→Aperio 打开")
        idx == null -> {
            val els = svc.numberedElements()
            FreefallState.lastElements = els
            FreefallState.lastElementsPackage =
                ApAccessibilityService.lastPackage
            FreefallState.lastElementsAt = System.currentTimeMillis()
            if (els.isEmpty()) ToolResult(false,
                "当前屏没读到可操作元素（可能界面还没加载完）")
            else ToolResult(true,
                "当前屏可操作元素（说「点第N个」）：\n" +
                    els.joinToString("\n") {
                        "#" + it.index + " " + it.label +
                            "（" + it.kind +
                            (if (it.pos.isEmpty()) "" else "·" + it.pos) +
                            "）"
                    })
        }
        // 点编号是写操作：演练/指导/计划模式下只看不点
        modeRefusal != null -> ToolResult(false, modeRefusal)
        planRefusal != null -> ToolResult(false, planRefusal)
        else -> {
            val snap = FreefallState.lastElements
            val target = snap.firstOrNull { it.index == idx }
            when {
                target == null -> ToolResult(false,
                    "还没编号看屏，或没有第 " + idx +
                        " 个，没点。先让我编号看屏再点")
                ApAccessibilityService.lastPackage !=
                    FreefallState.lastElementsPackage ->
                    ToolResult(false, "已经换了应用，旧编号作废，没点。" +
                        "先让我重新编号看屏")
                System.currentTimeMillis() -
                    FreefallState.lastElementsAt > 5 * 60_000 ->
                    ToolResult(false, "编号是 5 分钟前的，怕界面变了，没点。" +
                        "先让我重新编号看屏")
                else -> {
                    val err = svc.clickNumbered(target)
                    if (err == null) ToolResult(true,
                        "已点 #" + idx + "「" + target.label +
                            "」，界面有变化")
                    else ToolResult(false, err)
                }
            }
        }
    }
}

private fun actionTimingTool() = Ap1Tool(
    "动作耗时", "action_timing",
    "看最近工具动作的排队/执行/总耗时，慢在哪一段一目了然。例：动作耗时",
    listOf("动作耗时", "耗时账", "哪里慢"),
    Risk.SAFE
) { _, _ ->
    val rows = ToolTiming.snapshot()
    if (rows.isEmpty()) ToolResult(true,
        "本次运行还没有工具动作记录，办件事再来看")
    else ToolResult(true, "最近 " + rows.size + " 件工具动作耗时：\n" +
        rows.takeLast(15).joinToString("\n"))
}

object FreefallPackTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        ffPack("agentmode", "操作模式", listOf(agentModeTool()),
            "演练只报计划/指导只讲解/直接真执行+无模型演示"),
        ffPack("perappnotes", "应用说明", listOf(perAppNotesTool()),
            "每应用专属说明，只对那个应用生效"),
        ffPack("captureprivacy", "截图排除",
            listOf(capturePrivacyTool()),
            "名单里的应用在前台时不读屏不截屏"),
        ffPack("screenelements", "编号看屏",
            listOf(screenElementsTool()),
            "元素编号列出，点编号前复核没挪位"),
        ffPack("actiontiming", "动作耗时",
            listOf(actionTimingTool()),
            "每件工具排队/执行/总耗时账")
    )
}
