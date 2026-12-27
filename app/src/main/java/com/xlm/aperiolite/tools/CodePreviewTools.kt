package com.xlm.aperiolite.tools

import android.content.Context
import android.content.Intent
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import java.io.File

// 高频常量正则统一缓存（避免函数内重复编译）
private val cachedOptRegexCodePreviewTools1 by lazy { Regex("^准备(?:逐个)?调用\\s*\\d+\\s*个工具.*") }
private val cachedOptRegexCodePreviewTools2 by lazy { Regex("^收到你的话[（(](?:语音|打字)[）)].*") }
private val cachedOptRegexCodePreviewTools3 by lazy { Regex("^[（(]?系统计数[:：].*") }
private val cachedOptRegexCodePreviewTools4 by lazy { Regex("\\s*[（(]系统计数[:：][^）)]*[）)]") }
private val cachedOptRegexCodePreviewTools5 by lazy { Regex("^(?:>\\s*|[-*+]\\s+|•\\s*)+") }
private val cachedOptRegexCodePreviewTools6 by lazy { Regex("^🕐\\s*\\d{1,2}:\\d{2}(?::\\d{2})?\\s*[·|]\\s*") }
private val cachedOptRegexCodePreviewTools7 by lazy { Regex("^【(?:内部)?过程】\\s*") }
private val cachedOptRegexCodePreviewTools8 by lazy { Regex("\\s*[（(](?:已收到状态确认|已回读核对)[）)]") }
private val cachedOptRegexCodePreviewTools9 by lazy { Regex("^\\[工具观察[^\\]]*\\].*") }

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexCodePreviewTools1 by lazy { Regex("```(?:html|javascript|js)?\\s*\\n" +
            "([\\s\\S]*?)```") }
private val cachedRegexCodePreviewTools2 by lazy { Regex("(跑|运行|预览|演示|执行)(一)?(个|段|下|一下)?") }
private val cachedRegexCodePreviewTools3 by lazy { Regex("(写|做|来|整|生成)(一)?(个|段|张)?") }
private val cachedRegexCodePreviewTools4 by lazy { Regex("\"(content|text|body)\"\\s*:\\s*\"\\s*\"") }
private val cachedRegexCodePreviewTools5 by lazy { Regex("\\s+") }
// 内部过程行（2026-12-23 真机整屏上屏后补全）：只认
// 过程记录的形状——带（英文名）/时刻/计数/参数回显，
// 不按内容删结果（屏幕元素列表、普通失败说明、代码块
// 都不是过程形状，见 stripInternalProcess 的围栏保护）。
// 旧的过宽模式（调用模型.*／选工具模型.*／收到你的话.*）
// 已收窄：正文渲染也过这层，讲原理的正常回复不能误删。
private const val DUR_PATTERN =
    "[\\d.]+\\s*(?:毫秒|秒|分(?:\\d{1,2}秒)?|分钟)"
private val cachedRegexCodePreviewTools6 by lazy { Regex("^过程共\\s*\\d+\\s*步.*") }
private val cachedRegexCodePreviewTools7 by lazy { Regex("^工具进度\\s*\\d+\\s*/\\s*\\d+.*") }
private val cachedRegexCodePreviewTools8 by lazy { Regex("^工具执行完[:：].*") }
private val cachedRegexCodePreviewTools9 by lazy { Regex("^工具跑完[:：].*") }
private val cachedRegexCodePreviewTools10 by lazy {
    Regex("^正在调用工具(?:「[^」]+」.*|…|\\.\\.\\.|[（(].*)?$") }
private val cachedRegexCodePreviewTools11 by lazy {
    cachedOptRegexCodePreviewTools1 }
private val cachedRegexCodePreviewTools12 by lazy { Regex("^模型决定调用\\s*\\d+\\s*个工具.*") }
private val cachedRegexCodePreviewTools13 by lazy {
    Regex("^选工具模型(?:判断[:：].*|没连上[:：].*|" +
        "选中\\s*\\d+\\s*个工具.*)$") }
private val cachedRegexCodePreviewTools14 by lazy { Regex("^自动工具路由[:：].*") }
private val cachedRegexCodePreviewTools15 by lazy {
    Regex("^调用模型(?:（[^）]*）.*|生成回复.*|汇总.*|" +
        "分析.*|合并.*|直接分析.*|重新生成.*|看图回复.*|" +
        "…|\\.\\.\\.)?$") }
private val cachedRegexCodePreviewTools16 by lazy {
    Regex("^调用聊天模型(?:（[^）]*）.*|汇总.*|生成回复.*)?$") }
private val cachedRegexCodePreviewTools17 by lazy {
    cachedOptRegexCodePreviewTools2 }
private val cachedRegexCodePreviewTools18 by lazy {
    Regex("^这(?:一)?步(?:已|耗时|用时)\\s*[:：]?\\s*" +
        DUR_PATTERN + ".*") }
private val cachedRegexCodePreviewTools19 by lazy {
    Regex("^下一步[:：](?:继续第\\s*\\d+/\\d+\\s*个工具.*|" +
        "工具跑完，汇总.*|这个工具跑完.*|生成完显示.*|" +
        "判断直接办.*|执行选中的工具.*|你确认后继续.*|" +
        "继续处理，完成后.*)$") }
private val cachedRegexCodePreviewTools20 by lazy {
    Regex("^[（(]?(?:总)?(?:耗时|用时|已用时|这步耗时|" +
        "本步耗时)\\s*[:：]?\\s*(?:约\\s*)?" + DUR_PATTERN +
        "\\s*[）)]?[。.]?$") }
private val cachedRegexCodePreviewTools21 by lazy {
    Regex("^[✓✕✗●■○]\\s*(?:\\d+\\.\\s*)?" +
        "\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s.*)?$") }
private val cachedRegexCodePreviewTools22 by lazy { Regex("^（\\d+/\\d+）正在.*") }
private val cachedRegexCodePreviewTools23 by lazy { Regex("^\\(\\d+/\\d+\\)\\s*正在.*") }
private val cachedRegexCodePreviewTools24 by lazy {
    cachedOptRegexCodePreviewTools3 }
private val cachedRegexCodePreviewTools25 by lazy { Regex("\n{3,}") }
// 工具完成/失败步：带（英文名）才算过程行；不带英文名
// 的「x」失败：原因 是结果说明，保留（失败原因主体）
private val cachedRegexCodePreviewTools26 by lazy {
    Regex("^工具「[^」]+」[（(][A-Za-z][A-Za-z0-9_]*[）)]" +
        "(?:完成|失败|执行完成|执行失败|报错|未执行|" +
        "已停止)?(?:[:：，].*)?$") }
private val cachedRegexCodePreviewTools27 by lazy {
    Regex("^工具「[^」]+」执行(?:完成|失败)[。.]?$") }
private val cachedRegexCodePreviewTools28 by lazy {
    Regex("^(?:直达)?调用工具「[^」]+」" +
        "(?:[（(][A-Za-z][A-Za-z0-9_]*[）)].*|[:：].*|，.*)?$") }
private val cachedRegexCodePreviewTools29 by lazy {
    Regex("^调用「[^」]+」[（(][A-Za-z][A-Za-z0-9_]*[）)].*$") }
private val cachedRegexCodePreviewTools30 by lazy {
    Regex("^直达命中(?:[:：].*|" +
        "(?:禁止工具|工具)?「[^」]+」.*)$") }
// （i/n）非「正在」开头：带（英文名），参数：回显才算
private val cachedRegexCodePreviewTools31 by lazy {
    Regex("^[（(]\\d+\\s*/\\s*\\d+[）)]\\s*(?:正在.*|" +
        ".*[（(][A-Za-z][A-Za-z0-9_]*[）)]，参数[:：].*)$") }
// 动作（英文名），参数：…（单工具步/队列步的回显形状）
private val cachedRegexCodePreviewTools32 by lazy {
    Regex("^[^，。；：]{1,24}[（(][A-Za-z][A-Za-z0-9_]*[）)]" +
        "，参数[:：].*$") }
private val cachedRegexCodePreviewTools33 by lazy {
    Regex("^进行中\\s*(?:[·|：:]|（)?\\s*(?:已|已用时)\\s*" +
        DUR_PATTERN + "\\s*[）)]?[。.]?$") }
private val cachedRegexCodePreviewTools34 by lazy {
    Regex("^等你确认(?:[…。]|[:：][^，。？?！!；;]{1,40})?$") }
private val cachedRegexCodePreviewTools35 by lazy {
    Regex("^(?:付款需确认|是看过外部内容后要发送/删除)，" +
        "等你确认.*$") }
private val cachedRegexCodePreviewTools36 by lazy {
    Regex("^(?:正在汇总(?:工具结果|结果)?.*|" +
        "汇总(?:工具结果|结果)(?:组织回复|生成回复|" +
        "交给下一步|中)?(?:…|\\.\\.\\.|。)?|" +
        "正在生成回复.*|生成回复(?:…|\\.\\.\\.)|" +
        "模型第一个字到了.*|正在想(?:…|\\.\\.\\.|。)?|" +
        "正在自动选工具.*)$") }
private val cachedRegexCodePreviewTools37 by lazy {
    Regex("^(?:短句闲聊跳过选工具模型.*|" +
        "跳过选工具模型(?:（不问.*|，直接.*|[:：].*))$") }
private val cachedRegexCodePreviewTools38 by lazy {
    Regex("^参数有问题，(?:精准重试一次|" +
        "精准重试选工具一次)[:：].*$") }
private val cachedRegexCodePreviewTools39 by lazy {
    Regex("^(?:分析第\\s*\\d+\\s*/\\s*\\d+\\s*段.*|" +
        "第\\s*\\d+\\s*/\\s*\\d+\\s*段分析完成[。.]?|" +
        "调用[^\\s，。]{0,20}模型(?:（[^）]*）)?" +
        "(?:汇总|生成回复|分析|合并|重新生成|直接分析).*)$") }
private val cachedRegexCodePreviewTools40 by lazy {
    Regex("^(?:追问承接本地答[:：].*|问能力本地总览|" +
        "执行中收到补充，合并处理[:：].*|" +
        "重试上一条（原文不重复追加.*|" +
        "日常聊天自动选快[:：].*|你确认了，继续执行|" +
        "你取消了|已停止，(?:剩余工具未执行|工具结果寄存|" +
        "工具「[^」]+」结果如上)|" +
        "工具执行中收到补充，合并处理|" +
        "…?过程太长，后面的步骤省略（已记\\s*\\d+\\s*步）)" +
        "[。.]?$") }
private val cachedRegexCodePreviewTools41 by lazy {
    Regex("^[●✓✕✗■]?\\s*第\\s*\\d+\\s*步\\s*[·|]\\s*.*" +
        "已用时\\s*" + DUR_PATTERN + ".*$") }
private val cachedRegexCodePreviewTools42 by lazy {
    Regex("^(?:[✓✗✕]\\s*「[^」]+」(?:完成|失败)" +
        "[（(]\\d+/\\d+[）)](?:，接着下一个)?|" +
        "[✗✕]\\s*「[^」]+」失败，接着下一个)[。.]?$") }
private val cachedRegexCodePreviewTools43 by lazy {
    Regex("^(?:工具执行(?:完成|完)(?:，有失败，看结果)?|" +
        "工具跑完|调用工具(?:…|\\.\\.\\.)|展开\\s*›|" +
        "收起\\s*⌄)[。.]?$") }
private val cachedRegexCodePreviewTools44 by lazy {
    Regex("^模型决定调用(?:[:：「].*|\\s*「[^」]+」.*)$") }
// 编号+时刻的步骤头（无图标）：整行只有编号时刻，
// 或后面跟的是过程话；行程表「1. 08:15:47 出发」不删
private val cachedRegexCodePreviewTools45 by lazy {
    Regex("^\\d+\\.\\s*\\d{1,2}:\\d{2}:\\d{2}" +
        "(?:\\s+(?:正在|工具|调用|直达|等你确认|进行中|" +
        "耗时|过程|模型|选工具|自动工具|收到你的话|" +
        "汇总).*)?$") }
// 当前步卡片：正在动作 · 0.1秒
private val cachedRegexCodePreviewTools46 by lazy {
    Regex("^正在[^\\n]{0,40}\\s*[·|]\\s*" + DUR_PATTERN + "$") }
// 行内系统计数括注：只删括注，保留同行结果
private val cachedRegexCodePreviewTools47 by lazy {
    cachedOptRegexCodePreviewTools4 }
// 匹配前剥的装饰：列表符/引用/时钟摘要头/过程标签/加粗
private val cachedRegexCodePreviewTools48 by lazy {
    cachedOptRegexCodePreviewTools5 }
private val cachedRegexCodePreviewTools49 by lazy {
    cachedOptRegexCodePreviewTools6 }
private val cachedRegexCodePreviewTools50 by lazy {
    cachedOptRegexCodePreviewTools7 }
private val cachedRegexCodePreviewTools51 by lazy {
    Regex("^参数[:：].*$") }
// 内部判断话术永不上屏（兜底）：疑问/否定判定是路由
// 内部结论，不是答复；带「x」未执行：包装/队列编号/
// 直达失败标签的同类一并剥。真失败原因（「x」未执行：
// 内容是空的）不是判定话术，保留主体
private const val JUDGE_PATTERN =
    "(?:这句是在问(?:能不能|是不是|能否|是否)" +
        "(?:/(?:能不能|是不是|能否|是否))?|" +
        "你说了不要(?:/别做这件事|，别做这件事)?|" +
        "用户说了不要(?:/别做这件事)?|" +
        "(?:判断|判定)为(?:疑问句|否定句|疑问|否定)|" +
        "这是(?:疑问句|否定句))"
private const val JUDGE_PREFIX_PATTERN =
    "^(?:\\d+\\.\\s*)?(?:【直达执行失败·[^】]+】\\s*)?" +
        "(?:「[^」]+」失败[:：]\\s*)?" +
        "(?:「[^」]+」未执行[:：]\\s*|未执行[:：]\\s*)?"
private val cachedRegexCodePreviewTools52 by lazy {
    Regex(JUDGE_PREFIX_PATTERN + JUDGE_PATTERN +
        "[，,、]?\\s*未执行[。.]?$") }
// 无「未执行」尾巴的原句判定行（整句就是判定话术）
private val cachedRegexCodePreviewTools53 by lazy {
    Regex(JUDGE_PREFIX_PATTERN +
        "(?:这句是在问(?:能不能/是不是|是不是/能不能)|" +
        "你说了不要/别做这件事)[。.]?$") }
// 混在正常回复里的判定句：只认句首/句号后的整句，
// 引号里举例讨论这句话的不动
private val cachedRegexCodePreviewTools54 by lazy {
    Regex("(?:^|[。；;]\\s*)(?:「[^」]+」未执行[:：]\\s*)?" +
        JUDGE_PATTERN + "[，,、]?\\s*未执行[。.]?") }
// 括号尾巴（已收到状态确认/已回读核对）：内部核实
// 结论不上屏，主体结果保留；括号里还有真信息时
// 只删尾巴一段（123 字节，已回读核对）->（123 字节）
private val cachedRegexCodePreviewTools55 by lazy {
    cachedOptRegexCodePreviewTools8 }
private val cachedRegexCodePreviewTools56 by lazy {
    Regex("[，,；;]\\s*(?:已收到状态确认|已回读核对)" +
        "(?=[）)])") }
private val cachedRegexCodePreviewTools57 by lazy {
    Regex("([（(])(?:已收到状态确认|已回读核对)" +
        "[，,；;]\\s*") }

// v187 新形状：摘要不显示步数、工具观察结构化行，
// 模型复读上屏时同样剥掉（状态行只认带 status= 的）
private val cachedRegexCodePreviewTools58 by lazy {
    Regex("^过程\\s*[·|]\\s*用时\\s*[:：]?\\s*" + DUR_PATTERN + ".*$") }
private val cachedRegexCodePreviewTools59 by lazy {
    Regex("^[●✓✕✗■]\\s*[^·|]{1,24}[·|]\\s*已用时\\s*" +
        DUR_PATTERN + ".*$") }
private val cachedRegexCodePreviewTools60 by lazy {
    cachedOptRegexCodePreviewTools9 }
private val cachedRegexCodePreviewTools61 by lazy {
    Regex("^\\[状态\\].*\\bstatus=(?:done|partial|failed|" +
        "refused|cancelled)\\b.*") }

/**
 * 代码预览（2026-12-23 真机翻车：用户说「虚拟屏跑个烟花
 * 代码」，模型乱调写文件空参+当前屏幕，内部过程整屏上屏）。
 *
 * 修法三件：
 * 1. 虚拟屏/跑代码/预览效果意图供模型按需调用（不抢答）：
 *    常见效果（烟花/
 *    雪花/星空/彩虹/爱心/粒子/时钟/弹球/樱花/雨/波浪/代码雨）
 *    用本地模板生成网页动画打开预览，不经模型填参；
 *    用户粘贴的 HTML/JS 代码原样进预览窗真跑。
 * 2. 工具乱调拦截（isIrrelevantCall）：这类意图下模型调
 *    写文件/当前屏幕等无关工具一律拦，队列转回本工具办；
 *    写文件空参、拿整句当文件名、没提屏幕却读屏同类全拦。
 * 3. 内部过程不上屏（stripInternalProcess）：步骤/耗时/工具
 *    进度这类过程行从给用户看的文字里剥掉，只报结果；
 *    过程仍在气泡底部折叠区可展开，不丢记录。
 *
 * 纯逻辑在 CodePreviewLogic，单测直跑；工具层只写缓存文件
 * + 打开预览窗并回读核对，不假报已打开。
 */
object CodePreviewLogic {

    data class Plan(val effect: String, val title: String,
                    val html: String, val hint: String)

    /** 效果名 -> (标题, 操作提示)。 */
    val EFFECTS: Map<String, Pair<String, String>> = linkedMapOf(
        "fireworks" to ("烟花" to "点画面放一朵烟花"),
        "snow" to ("雪花" to "雪花飘落，点画面刮一阵风"),
        "stars" to ("星空" to "星星闪烁，偶尔有流星"),
        "rainbow" to ("彩虹" to "彩虹弧光慢慢流动"),
        "heart" to ("爱心" to "爱心粒子聚散，点画面炸开"),
        "particles" to ("粒子" to "粒子连线，手指划过会躲开"),
        "clock" to ("时钟" to "实时时钟"),
        "ball" to ("弹球" to "小球弹跳，点画面加一个球"),
        "sakura" to ("樱花" to "樱花瓣飘落"),
        "rain" to ("下雨" to "雨丝落下溅起水花"),
        "wave" to ("波浪" to "波浪起伏"),
        "matrix" to ("代码雨" to "字符雨下落"))

    private val EFFECT_WORDS: List<Pair<String, String>> = listOf(
        "烟花" to "fireworks", "放烟花" to "fireworks",
        "雪花" to "snow", "下雪" to "snow", "飘雪" to "snow",
        "星空" to "stars", "流星" to "stars", "星星" to "stars",
        "彩虹" to "rainbow",
        "爱心" to "heart", "心形" to "heart",
        "粒子" to "particles",
        "时钟" to "clock", "钟表" to "clock",
        "弹球" to "ball", "小球" to "ball",
        "樱花" to "sakura", "花瓣" to "sakura",
        "下雨" to "rain", "雨滴" to "rain",
        "波浪" to "wave", "海浪" to "wave",
        "代码雨" to "matrix", "字符雨" to "matrix",
        "黑客帝国" to "matrix")

    // 问概念/问方法/讨论不直达，落回模型正常答
    private val CONCEPT_WORDS = listOf(
        "怎么", "如何", "为什么", "教程", "原理", "区别",
        "是什么", "什么意思", "能不能赚钱", "靠谱吗")

    fun effectOf(text: String): String? =
        EFFECT_WORDS.firstOrNull { it.first in text }?.second

    /** 粘贴的代码本体：HTML 文档或带 canvas/function 的 JS。 */
    fun pastedCode(text: String): String? {
        val s = text.trim()
        val fence = cachedRegexCodePreviewTools1.find(s)?.groupValues?.get(1)?.trim()
        val body = fence ?: s
        val looksHtml = body.contains("<html", true) ||
            body.contains("<canvas", true) ||
            body.contains("<body", true) ||
            (body.contains("<script", true) && body.contains("<"))
        val looksJs = (body.contains("function ") ||
            body.contains("=>") || body.contains("const ") ||
            body.contains("document.")) &&
            (body.contains("{") && body.length >= 40)
        return if (looksHtml || looksJs) body else null
    }

    /**
     * 是不是「跑/预览一段代码或效果」指令。
     * 认形状：虚拟屏/预览屏/小窗+跑/来/做/代码/效果；
     * 跑/运行/预览/演示+代码/网页/小游戏/动画/效果/效果名；
     * 写/做/来+效果名+代码/动画/效果；粘贴代码+跑/预览。
     * 问概念、否定、纯聊天（写代码赚钱/学编程）不认。
     */
    fun isRequest(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return false
        if (DirectRouter.isNegated(s)) return false
        // 请求式疑问是办事：「能不能跑个烟花」照办；
        // 纯概念问（怎么实现烟花代码）不直达
        val requestForm = listOf("能不能帮我", "可以帮我",
            "能帮我", "帮我", "麻烦你", "请你", "能不能",
            "可以").any { s.startsWith(it) }
        if (!requestForm && CONCEPT_WORDS.any { it in s })
            return false
        val effect = effectOf(s)
        val code = pastedCode(s)
        // 粘贴了代码且说了跑/预览/运行/打开看
        if (code != null && listOf("跑", "运行", "预览", "演示",
                "打开看", "执行", "试试", "看看效果")
                .any { it in s }) return true
        // 虚拟屏/预览屏/小窗里跑东西（真机原句形状）；
        // 「打开虚拟屏烟花」同理认效果，「打开虚拟屏微信」
        // 没效果/代码词不认，落开应用剥前缀找微信
        if (listOf("虚拟屏", "预览屏", "预览窗", "小窗里",
                "小窗口").any { it in s } &&
            listOf("跑", "运行", "来", "做", "写", "放", "显示",
                "打开", "开启",
                "代码", "效果", "动画", "预览").any { it in s } &&
            (effect != null || "代码" in s || "效果" in s ||
                "动画" in s || code != null)) return true
        // 跑/运行/预览/演示 + 代码/网页/动画/效果/效果名
        if (cachedRegexCodePreviewTools2
                .containsMatchIn(s) &&
            (effect != null || listOf("代码", "网页", "html",
                "小游戏", "动画", "效果", "这段", "这个")
                .any { it in s.lowercase() })) return true
        // 写/做/来/整 + 效果名 + 代码/动画/效果/网页
        if (effect != null &&
            cachedRegexCodePreviewTools3
                .containsMatchIn(s) &&
            listOf("代码", "动画", "效果", "网页", "预览",
                "跑", "放").any { it in s }) return true
        // 光秃秃「烟花代码/烟花动画」短句
        if (effect != null && s.length <= 12 &&
            listOf("代码", "动画", "效果").any { it in s })
            return true
        return false
    }

    /** 生成预览计划：粘贴代码优先，其次效果模板，兜底粒子。 */
    fun plan(text: String): Plan {
        pastedCode(text)?.let { code ->
            val html = if (code.contains("<html", true) ||
                code.contains("<body", true) ||
                code.contains("<canvas", true)) code
            else wrapJs(code)
            return Plan("custom", "代码预览", html,
                "你给的代码已在预览窗运行")
        }
        val effect = effectOf(text) ?: "particles"
        val (title, hint) = EFFECTS.getValue(effect)
        return Plan(effect, title, templateHtml(effect), hint)
    }

    private fun wrapJs(js: String): String =
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
        "<meta name=\"viewport\" content=\"width=device-width," +
        "initial-scale=1\"><style>html,body{margin:0;height:100%;" +
        "background:#0b1026;color:#fff;font-family:sans-serif}" +
        "canvas{display:block}</style></head><body><script>\n" +
        js + "\n</script></body></html>"

    /** 本地效果模板：单文件 canvas 动画，无外部资源。 */
    fun templateHtml(effect: String): String {
        val title = EFFECTS[effect]?.first ?: "效果"
        return "<!DOCTYPE html><html><head><meta charset=" +
            "\"utf-8\"><meta name=\"viewport\" content=" +
            "\"width=device-width,initial-scale=1\">" +
            "<title>" + title + "</title><style>" +
            "html,body{margin:0;height:100%;overflow:hidden;" +
            "background:#070b1d}canvas{display:block;width:100%;" +
            "height:100%;touch-action:none}</style></head><body>" +
            "<canvas id=\"c\"></canvas><script>" +
            "var KIND='" + effect + "';" + TEMPLATE_JS +
            "</script></body></html>"
    }

    // 通用粒子引擎：按 KIND 分支，全部自研无外部库
    private val TEMPLATE_JS = """
var cv=document.getElementById('c'),x=cv.getContext('2d'),W,H,ps=[],t=0,mx=-999,my=-999;
function rs(){W=cv.width=innerWidth*devicePixelRatio;H=cv.height=innerHeight*devicePixelRatio}
addEventListener('resize',rs);rs();
function R(a,b){return a+Math.random()*(b-a)}
function hue(){return Math.floor(R(0,360))}
function boom(cx,cy){var h=hue();for(var i=0;i<90;i++){var a=R(0,6.283),v=R(1,7)*devicePixelRatio;
ps.push({x:cx,y:cy,vx:Math.cos(a)*v,vy:Math.sin(a)*v,l:1,h:h+R(-25,25),s:R(1.5,3.2)*devicePixelRatio})}}
function spawn(){var k=KIND;
if(k=='fireworks'){if(Math.random()<0.03)boom(R(W*0.15,W*0.85),R(H*0.15,H*0.5))}
else if(k=='snow'||k=='sakura'){if(ps.length<220)ps.push({x:R(0,W),y:-10,vx:R(-.4,.4),vy:R(.6,1.8)*devicePixelRatio,s:R(2,5)*devicePixelRatio,a:R(0,6.28)})}
else if(k=='stars'){if(ps.length<260)ps.push({x:R(0,W),y:R(0,H),s:R(.6,2.2)*devicePixelRatio,a:R(0,6.28),v:R(.01,.05)})}
else if(k=='heart'){if(ps.length<160){var a=R(0,6.283);ps.push({a:a,l:R(0,1),s:R(1.5,3)*devicePixelRatio})}}
else if(k=='particles'){if(ps.length<90)ps.push({x:R(0,W),y:R(0,H),vx:R(-.7,.7)*devicePixelRatio,vy:R(-.7,.7)*devicePixelRatio,s:2*devicePixelRatio})}
else if(k=='ball'){if(ps.length<7)ps.push({x:R(60,W-60),y:R(60,H*0.4),vx:R(-3,3)*devicePixelRatio,vy:R(0,2),s:R(14,30)*devicePixelRatio,h:hue()})}
else if(k=='rain'){if(ps.length<260)ps.push({x:R(0,W),y:R(-H,0),vy:R(9,15)*devicePixelRatio,s:R(10,22)*devicePixelRatio})}
else if(k=='matrix'){if(ps.length<70)ps.push({x:Math.floor(R(0,W/18))*18*devicePixelRatio,y:R(-H,0),vy:R(2,5)*devicePixelRatio,c:String.fromCharCode(0x30A0+Math.floor(R(0,80)))})}}
function draw(){t++;x.fillStyle=(KIND=='snow'||KIND=='sakura'||KIND=='rainbow'||KIND=='wave')?'rgba(16,22,48,0.35)':'rgba(7,11,29,0.22)';
x.fillRect(0,0,W,H);spawn();
if(KIND=='rainbow'){for(var i=0;i<7;i++){x.beginPath();x.strokeStyle='hsl('+(i*45+t)%360+',85%,62%)';
x.lineWidth=16*devicePixelRatio;x.arc(W/2,H*0.95,(W*0.42-i*17*devicePixelRatio)+Math.sin(t/40+i)*6,Math.PI,2*Math.PI);x.stroke()}}
if(KIND=='wave'){for(var j=0;j<4;j++){x.beginPath();x.fillStyle='hsla('+(200+j*22)+',85%,'+(45+j*8)+'%,0.55)';
x.moveTo(0,H);for(var px=0;px<=W;px+=8){x.lineTo(px,H*0.55+j*H*0.09+Math.sin(px/90+t/28+j)*22*devicePixelRatio)}
x.lineTo(W,H);x.fill()}}
if(KIND=='clock'){var d=new Date(),cx=W/2,cy=H/2,r=Math.min(W,H)*0.36;
x.strokeStyle='rgba(255,255,255,.85)';x.lineWidth=4*devicePixelRatio;
x.beginPath();x.arc(cx,cy,r,0,6.283);x.stroke();
for(var m=0;m<60;m++){var a=m/60*6.283;x.beginPath();
x.moveTo(cx+Math.cos(a)*r*0.92,cy+Math.sin(a)*r*0.92);
x.lineTo(cx+Math.cos(a)*r,cy+Math.sin(a)*r);x.stroke()}
function hand(f,len,col,w){var a=f*6.283-1.571;x.strokeStyle=col;x.lineWidth=w*devicePixelRatio;
x.beginPath();x.moveTo(cx,cy);x.lineTo(cx+Math.cos(a)*len,cy+Math.sin(a)*len);x.stroke()}
hand((d.getHours()%12+d.getMinutes()/60)/12,r*0.5,'#fff',7);
hand((d.getMinutes()+d.getSeconds()/60)/60,r*0.75,'#9fd8ff',5);
hand((d.getSeconds()+d.getMilliseconds()/1000)/60,r*0.88,'#ff7aa2',2);
x.fillStyle='#fff';x.font=(20*devicePixelRatio)+'px sans-serif';x.textAlign='center';
x.fillText(d.toLocaleTimeString(),cx,cy+r+44*devicePixelRatio)}
ps=ps.filter(function(p){var k=KIND;
if(k=='fireworks'||k=='heart'&&p.vx!==undefined){p.x+=p.vx;p.y+=p.vy;p.vy+=0.045*devicePixelRatio;p.vx*=0.985;p.l-=0.011;
x.fillStyle='hsla('+p.h+',95%,65%,'+Math.max(p.l,0)+')';
x.beginPath();x.arc(p.x,p.y,p.s,0,6.283);x.fill();return p.l>0}
if(k=='snow'||k=='sakura'){p.a+=0.02;p.x+=p.vx+Math.sin(p.a)*0.8;p.y+=p.vy;
x.save();x.translate(p.x,p.y);x.rotate(p.a);
x.fillStyle=k=='snow'?'rgba(255,255,255,.92)':'rgba(255,183,213,.92)';
x.beginPath();x.ellipse(0,0,p.s,p.s*0.55,0,0,6.283);x.fill();x.restore();return p.y<H+20}
if(k=='stars'){p.a+=p.v;var al=0.35+0.65*Math.abs(Math.sin(p.a));
x.fillStyle='rgba(255,255,240,'+al+')';x.beginPath();x.arc(p.x,p.y,p.s,0,6.283);x.fill();return true}
if(k=='heart'){p.l+=0.008;if(p.l>1)p.l=0;var sc=Math.min(W,H)*0.021*(0.75+0.25*Math.sin(t/16));
var hx=16*Math.pow(Math.sin(p.a),3),hy=13*Math.cos(p.a)-5*Math.cos(2*p.a)-2*Math.cos(3*p.a)-Math.cos(4*p.a);
x.fillStyle='hsla(340,90%,'+(55+p.l*25)+'%,'+(1-p.l*0.5)+')';
x.beginPath();x.arc(W/2+hx*sc,H/2-hy*sc,p.s,0,6.283);x.fill();return true}
if(k=='particles'){var dx=p.x-mx,dy=p.y-my,d2=dx*dx+dy*dy;
if(d2<14000*devicePixelRatio){p.vx+=dx/900;p.vy+=dy/900}
p.x+=p.vx;p.y+=p.vy;if(p.x<0||p.x>W)p.vx*=-1;if(p.y<0||p.y>H)p.vy*=-1;
x.fillStyle='rgba(160,220,255,.95)';x.beginPath();x.arc(p.x,p.y,p.s,0,6.283);x.fill();return true}
if(k=='ball'){p.vy+=0.22*devicePixelRatio;p.x+=p.vx;p.y+=p.vy;
if(p.y>H-p.s){p.y=H-p.s;p.vy*=-0.82}if(p.x<p.s||p.x>W-p.s)p.vx*=-1;
x.fillStyle='hsl('+p.h+',85%,62%)';x.beginPath();x.arc(p.x,p.y,p.s,0,6.283);x.fill();return true}
if(k=='rain'){p.y+=p.vy;x.strokeStyle='rgba(160,205,255,.65)';x.lineWidth=1.4*devicePixelRatio;
x.beginPath();x.moveTo(p.x,p.y);x.lineTo(p.x-2,p.y+p.s);x.stroke();return p.y<H+30}
if(k=='matrix'){p.y+=p.vy;x.fillStyle='rgba(90,255,140,.9)';
x.font=(16*devicePixelRatio)+'px monospace';x.fillText(p.c,p.x,p.y);
if(Math.random()<0.02)p.c=String.fromCharCode(0x30A0+Math.floor(R(0,80)));
return p.y<H+30}
return false});
if(KIND=='particles'){x.strokeStyle='rgba(120,190,255,.28)';x.lineWidth=devicePixelRatio;
for(var i=0;i<ps.length;i++)for(var j=i+1;j<ps.length;j++){var a=ps[i],b=ps[j],dx=a.x-b.x,dy=a.y-b.y;
if(dx*dx+dy*dy<11000*devicePixelRatio){x.beginPath();x.moveTo(a.x,a.y);x.lineTo(b.x,b.y);x.stroke()}}}
requestAnimationFrame(draw)}
cv.addEventListener('pointerdown',function(e){var px=e.clientX*devicePixelRatio,py=e.clientY*devicePixelRatio;mx=px;my=py;
if(KIND=='fireworks')boom(px,py);
else if(KIND=='heart'){for(var i=0;i<40;i++){var a=R(0,6.283),v=R(1,5)*devicePixelRatio;
ps.push({x:px,y:py,vx:Math.cos(a)*v,vy:Math.sin(a)*v,l:1,h:340,s:2.4*devicePixelRatio})}}
else if(KIND=='ball')ps.push({x:px,y:py,vx:R(-3,3)*devicePixelRatio,vy:-2,s:R(14,28)*devicePixelRatio,h:hue()});
else if(KIND=='snow'||KIND=='sakura')ps.forEach(function(p){p.vx+=R(-1.5,1.5)})});
cv.addEventListener('pointermove',function(e){mx=e.clientX*devicePixelRatio;my=e.clientY*devicePixelRatio});
draw();
""".trimIndent()

    /**
     * 工具乱调拦截：模型挑的工具和用户原话对不上时判误调。
     * 队列层据此拦截并转回原任务直达，内部排查不上屏。
     * 保守口径：只拦形状明确的乱调，真办事不误伤——
     * 多意图（顺便/然后/还有）时除写文件空参/读屏外放行。
     */
    fun isIrrelevantCall(nameEn: String, argsJson: String,
                         userText: String): Boolean {
        val u = userText.trim()
        if (u.isEmpty() || nameEn == "code_preview") return false
        val args = argsJson.trim()
        // 写文件：没说写/存文件却调，或内容空、拿整句当文件名
        if (nameEn in listOf("write_file", "make_doc")) {
            val saidWrite = listOf("写文件", "写入文件", "存成文件",
                "保存成文件", "保存为", "保存到", "生成文档",
                "写到文件", "存文件", "保存文件", "导出文件",
                "导出成", "另存").any { it in u }
            if (!saidWrite) {
                val emptyish = args in listOf("", "{}", "null") ||
                    cachedRegexCodePreviewTools4
                        .containsMatchIn(args)
                val wholeSentence = u.length >= 6 &&
                    args.replace(cachedRegexCodePreviewTools5, "")
                        .contains(u.replace(cachedRegexCodePreviewTools5, "")
                            .take(24))
                if (emptyish || wholeSentence ||
                    isRequest(u)) return true
            }
        }
        // 读屏/截屏：原话没提屏幕/截图/点击操作却读屏排查
        if (nameEn in listOf("screen", "screen_elements",
                "screenshot_save")) {
            val saidScreen = listOf("屏幕", "截屏", "截图",
                "看屏", "当前页面", "点一下", "点击", "帮我点",
                "点开", "点选", "点按",
                "操作", "打开", "看看", "界面上", "虚拟屏接管",
                "返回上一页", "回桌面").any { it in u } ||
                // 「点确定/点发送」句首点+目标就是点按操作
                u.startsWith("点")
            if (!saidScreen) return true
            // 说了虚拟屏但要的是跑代码，不是读屏接管
            if (isRequest(u)) return true
        }
        // 其余工具一律放行：工具不干扰模型发挥，用不用
        // 模型决定；只拦上面写文件空参/整句当文件名、
        // 没提屏幕却读屏这两类硬伤
        return false
    }

    // 内部过程行：步骤/耗时/工具进度/模型调用记录
    private val PROCESS_LINE_RES = listOf(
        cachedRegexCodePreviewTools6,
        cachedRegexCodePreviewTools7,
        cachedRegexCodePreviewTools8,
        cachedRegexCodePreviewTools9,
        cachedRegexCodePreviewTools10,
        cachedRegexCodePreviewTools11,
        cachedRegexCodePreviewTools12,
        cachedRegexCodePreviewTools13,
        cachedRegexCodePreviewTools14,
        cachedRegexCodePreviewTools15,
        cachedRegexCodePreviewTools16,
        cachedRegexCodePreviewTools17,
        cachedRegexCodePreviewTools18,
        cachedRegexCodePreviewTools19,
        cachedRegexCodePreviewTools20,
        cachedRegexCodePreviewTools21,
        cachedRegexCodePreviewTools22,
        cachedRegexCodePreviewTools23,
        cachedRegexCodePreviewTools24,
        cachedRegexCodePreviewTools26,
        cachedRegexCodePreviewTools27,
        cachedRegexCodePreviewTools28,
        cachedRegexCodePreviewTools29,
        cachedRegexCodePreviewTools30,
        cachedRegexCodePreviewTools31,
        cachedRegexCodePreviewTools32,
        cachedRegexCodePreviewTools33,
        cachedRegexCodePreviewTools34,
        cachedRegexCodePreviewTools35,
        cachedRegexCodePreviewTools36,
        cachedRegexCodePreviewTools37,
        cachedRegexCodePreviewTools38,
        cachedRegexCodePreviewTools39,
        cachedRegexCodePreviewTools40,
        cachedRegexCodePreviewTools41,
        cachedRegexCodePreviewTools42,
        cachedRegexCodePreviewTools43,
        cachedRegexCodePreviewTools44,
        cachedRegexCodePreviewTools45,
        cachedRegexCodePreviewTools46,
        cachedRegexCodePreviewTools52,
        cachedRegexCodePreviewTools53,
        cachedRegexCodePreviewTools58,
        cachedRegexCodePreviewTools59,
        cachedRegexCodePreviewTools60,
        cachedRegexCodePreviewTools61)

    /** 匹配前剥装饰（列表符/引用/时钟头/加粗），只用于
     *  判断是不是过程行；保留的行仍输出原文。 */
    private fun processCore(line: String): String {
        var t = line.trim()
        t = t.replace(cachedRegexCodePreviewTools48, "")
        t = t.replace(cachedRegexCodePreviewTools49, "")
        t = t.replace(cachedRegexCodePreviewTools50, "")
        if (t.startsWith("**") && t.endsWith("**") &&
            t.length > 4) t = t.substring(2, t.length - 2).trim()
        return t
    }

    /**
     * 保留行的行内清理：系统计数括注、（已收到状态确认）/
     * （已回读核对）括号尾巴、混在回复里的内部判定句，
     * 只删这些内部件，同行主体结果保留。判定句带走的
     * 句号补回，前后句不断尾。
     */
    private fun cleanKeptLine(line: String): String {
        var t = line.replace(cachedRegexCodePreviewTools47, "")
        t = t.replace(cachedRegexCodePreviewTools55, "")
        t = t.replace(cachedRegexCodePreviewTools56, "")
        t = t.replace(cachedRegexCodePreviewTools57, "$1")
        val matches = cachedRegexCodePreviewTools54
            .findAll(t).toList()
        if (matches.isNotEmpty()) {
            val sb = StringBuilder()
            var pos = 0
            for (m in matches) {
                if (m.range.first > pos)
                    sb.append(t, pos, m.range.first)
                // 匹配以句号/分号开头时留住分隔符
                val head = m.value.firstOrNull()
                if (head == '。' || head == '；' || head == ';')
                    sb.append(head)
                pos = maxOf(pos, m.range.last + 1)
            }
            if (pos < t.length) sb.append(t, pos, t.length)
            t = sb.toString()
        }
        return t
    }

    /**
     * 剥内部过程：给用户看的文字只留结果。过程行整行删，
     * 其余原样保留；删完只剩空就返回空，调用方明说没结果。
     * 代码块（```／~~~ 围栏内）一字不动——用户要看的代码
     * 里写了过程字样也是代码；屏幕元素列表（#编号 标签）
     * 不是过程形状，不按内容删。独立「参数：」行只在紧跟
     * 过程行时才算参数回显删，正常讲参数的回复保留。
     * 内部判断话术（这句是在问…/你说了不要…，未执行）
     * 与核实括号尾巴永不上屏，见 cleanKeptLine。
     */
    fun stripInternalProcess(text: String): String {
        if (text.isBlank()) return text.trim()
        val kept = mutableListOf<String>()
        var inFence = false
        var prevWasProcess = false
        for (line in text.lines()) {
            val t = line.trim()
            if (t.startsWith("```") || t.startsWith("~~~")) {
                inFence = !inFence
                kept += line
                prevWasProcess = false
                continue
            }
            if (inFence || t.isEmpty()) {
                kept += line
                if (t.isNotEmpty()) prevWasProcess = false
                continue
            }
            val core = processCore(line)
            val isProcess = PROCESS_LINE_RES.any {
                it.containsMatchIn(core) } ||
                (prevWasProcess &&
                    cachedRegexCodePreviewTools51
                        .containsMatchIn(core))
            if (isProcess) {
                prevWasProcess = true
                continue
            }
            prevWasProcess = false
            val cleaned = cleanKeptLine(line)
            // 整行只剩括注/判定句的删干净后不留空行占位
            if (cleaned.isNotBlank()) kept += cleaned
        }
        return kept.joinToString("\n")
            .replace(cachedRegexCodePreviewTools25, "\n\n").trim()
    }
}

/** 代码预览工具：本地模板/粘贴代码打开预览窗真跑。 */
class CodePreviewTool : Tool {
    override val name = "代码预览"
    override val nameEn = "code_preview"
    override val description =
        "在预览窗运行代码或动画效果：虚拟屏跑个烟花代码、" +
            "跑一段网页代码、做个雪花/星空/爱心动画都用它，" +
            "本地模板生成并打开预览；不要用写文件或当前屏幕代替"
    override val paramsSchema =
        "{\"type\":\"object\",\"properties\":{\"text\":" +
            "{\"type\":\"string\",\"description\":\"用户原话或要" +
            "运行的 HTML/JS 代码原文\"}},\"required\":[\"text\"]}"
    override val risk: Risk get() = Risk.SAFE
    // 工具不干扰模型发挥（用户 2026-12-23 定）：不走
    // 直达抢答，match 恒 false；只在原话相关时进短名单，
    // 用不用由模型决定。isRequest 只用于短名单口语命中
    // 与乱调硬伤判定，不替模型做决定。
    override fun match(text: String): Boolean = false
    override fun describe(text: String): String =
        "打开代码预览：" + CodePreviewLogic.plan(text).title
    override fun run(ctx: Context, text: String): ToolResult {
        val plan = CodePreviewLogic.plan(text)
        return try {
            val dir = File(ctx.cacheDir, "code_preview")
                .apply { mkdirs() }
            val file = File(dir, plan.effect + "-" +
                System.currentTimeMillis() + ".html")
            file.writeText(plan.html, Charsets.UTF_8)
            // 回读核对：文件真写上、大小对得上才说已打开
            if (!file.exists() || file.length() <= 0L)
                return ToolResult(false,
                    "代码预览没打开：预览文件没写上，未执行")
            val intent = Intent(ctx,
                com.xlm.aperiolite.ui.CodePreviewActivity::class.java)
                .putExtra("path", file.absolutePath)
                .putExtra("title", plan.title)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            ToolResult(true, "已打开代码预览：" + plan.title +
                "（" + plan.hint + "，返回键关闭）")
        } catch (_: Exception) {
            ToolResult(false, "代码预览没打开，未执行，稍后再试")
        }
    }
}

object CodePreviewTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        ap1Pack("codepreview", "代码预览",
            listOf(CodePreviewTool()),
            "虚拟屏/预览窗跑代码和动画效果：烟花/雪花/星空/" +
                "彩虹/爱心/粒子/时钟/弹球/樱花/雨/波浪/代码雨" +
                "本地模板，粘贴的 HTML/JS 代码原样运行"))
}
