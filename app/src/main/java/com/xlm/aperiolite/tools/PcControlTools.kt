package com.xlm.aperiolite.tools

import android.content.Context
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.PcProtocol
import com.xlm.aperiolite.core.PcRelay
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.ToolProgress
import com.xlm.aperiolite.data.Store
import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexPcControlTools1 by lazy { Regex(
            """^(?:在)?电脑(?:上|里)?(?:打字|输入|键入|打上)[:：\s]*(.*)$""",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexPcControlTools2 by lazy { Regex("""^把(.+)打到电脑(?:上|里)?$""",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexPcControlTools3 by lazy { Regex("""^给电脑打字[:：\s]*(.*)$""",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexPcControlTools4 by lazy { Regex(
            """^(?:在)?电脑(?:上|里)?(?:按一下|按下|按|发送|发)(?:快捷键)?[:：\s]*(.+)$"""
        ) }
private val cachedRegexPcControlTools5 by lazy { Regex(
            """^(?:在)?电脑(?:上|里)?快捷键[:：\s]*(.+)$"""
        ) }
private val cachedRegexPcControlTools6 by lazy { Regex("""f([1-9]|1[0-2])""") }
private val cachedRegexPcControlTools7 by lazy { Regex(
            """^(move-click|move|click|scroll)\s+(.+)$""") }
private val cachedRegexPcControlTools8 by lazy { Regex("""-?\d+""") }
private val cachedRegexPcControlTools9 by lazy { Regex("""(\d{1,2})""") }
private val cachedRegexPcControlTools10 by lazy { Regex("""(-?\d{1,5})\s*[,，、xX ]\s*(-?\d{1,5})""") }
private val cachedRegexPcControlTools11 by lazy { Regex("""^[a-z]:/?$""") }
private val cachedRegexPcControlTools12 by lazy { Regex("""^/users/[^/]+/?$""") }
private val cachedRegexPcControlTools13 by lazy { Regex("""^[a-z]:/users/[^/]+/?$""") }
private val cachedRegexPcControlTools14 by lazy { Regex("""^/home/[^/]+/?$""") }
private val cachedRegexPcControlTools15 by lazy { Regex("""^(?:删除|删掉|移除)电脑(?:上|里)?(?:的)?文件[:：\s]*(.+)$""") }
private val cachedRegexPcControlTools16 by lazy { Regex("""^把电脑(?:上|里)?(?:的)?文件[:：\s]*(.+?)(?:移到回收站|放进回收站|删掉|删除)$""") }
private val cachedRegexPcControlTools17 by lazy { Regex("""^把电脑(?:上|里)?(?:的)?(.+?)(?:移到回收站|放进回收站|删掉|删除)$""") }
private val cachedRegexPcControlTools18 by lazy { Regex("""^电脑(?:上|里)?(?:的)?文件[:：\s]*(.+?)(?:移到回收站|放进回收站|删掉|删除)$""") }
private val cachedRegexPcControlTools19 by lazy { Regex("""^(?:删除|删掉|移除)电脑(?:上|里)?(?:的)?(.+)$""") }
private val cachedRegexPcControlTools20 by lazy { Regex("""(?:[A-Za-z]:[\\/]|~/|/)[^\s，。；]+""") }
private val cachedRegexPcControlTools21 by lazy { Regex(
            """^(?:在)?电脑(?:上|里)?(?:找|搜|搜索)文件[:：\s]*(.+)$""") }
private val cachedRegexPcControlTools22 by lazy { Regex(
            """^(?:在)?电脑(?:上|里)?(?:找|搜|搜索)(.+?)文件$""") }
private val cachedRegexPcControlTools23 by lazy { Regex("""(\d{1,3})\s*天""") }
private val cachedRegexPcControlTools24 by lazy { Regex("""^(?:在)?电脑(?:上|里)?(?:新建|创建|建)(?:一个)?文件夹[:：\s]*(.+)$""") }
private val cachedRegexPcControlTools25 by lazy { Regex("""^(?:在)?电脑(?:上|里)?打开[:：\s]*(.+)$""") }
private val cachedRegexPcControlTools26 by lazy { Regex("""^把(.+)复制到电脑剪贴板$""",
                RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexPcControlTools27 by lazy { Regex("""^复制到电脑剪贴板[:：\s]*(.+)$""",
                RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexPcControlTools28 by lazy { Regex("""^电脑剪贴板(?:设为|设置为|写上)[:：\s]*(.+)$""",
                RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexPcControlTools29 by lazy { Regex("""^(?:给电脑发通知|在电脑上弹通知|电脑通知)[:：\s]*(.+)$""",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexPcControlTools30 by lazy { Regex("""(\d{1,3})""") }
private val cachedRegexPcControlTools31 by lazy { Regex("""https?://[^\s，。；]+""") }
private val cachedRegexPcControlTools32 by lazy { Regex(
                """([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}""") }
private val cachedRegexPcControlTools33 by lazy { Regex("""[A-Za-z0-9][A-Za-z0-9._-]*\.[A-Za-z0-9._-]+""") }
private val cachedRegexPcControlTools34 by lazy { Regex("""(\d{1,2})\s*次""") }
private val cachedRegexPcControlTools35 by lazy { Regex("""[A-Za-z0-9_.\- ]{1,80}""") }

/**
 * 聊天里直接远控电脑：把电脑端协议（pc/ap2_pc.py 的 kind 表）
 * 接成直达工具，不用再去设备空间点快捷键、也不用进电脑对话页。
 *
 * 规矩（和现行执行闸门一致）：
 * - 触发说法必须带「电脑」，不抢手机自己的音量/剪贴板/删文件等工具；
 *   集成时把 packs() 放在内置包前面注册，同名关键词先命中电脑工具。
 * - 危险类（打字/快捷键/鼠标/杀进程/删文件/关机重启等）直接执行，
 *   不弹确认，confirmed=true 发给电脑端（电脑端二次把关）；
 *   毁灭性操作（删整个目录/系统路径/通配批量删/杀系统关键进程）
 *   直接拒绝，那不是确认、是不做。
 * - 没配对明说去设备空间配对；电脑端能力清单里没有的 kind 明说
 *   不支持（版本旧/缺组件），不假装发了。
 * - 不接 shell：任意命令在电脑对话页已有，聊天直达只给形状明确
 *   的操作；service-control 只认启停/重启+服务名的固定形状。
 */
object PcControlTools {

    /** 供集成：BuiltinPlugins.registerAll 的 packs 列表最前面加上。 */
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        PluginManifest(
            "pccontrol", "电脑远程控制", "1.0.0", 1, 1,
            essential = false,
            description = "聊天里直接操控已配对的电脑：打字、快捷键、鼠标、" +
                "窗口/进程、文件、剪贴板、音量媒体、锁屏关机、" +
                "下载、服务、界面元素、浏览器、语音、记忆同步。" +
                "这样说：「在电脑上打字 你好」「电脑快捷键 ctrl+s」" +
                "「电脑鼠标移到500,300点击」「电脑窗口列表」" +
                "「结束电脑进程 chrome」「删除电脑文件 ~/Downloads/a.txt」。" +
                "需先在设备空间配对电脑。"
        ) to object : Plugin {
            override val name = "电脑远程控制"
            override fun tools() = PcControlTools.tools()
        }
    )

    fun tools(): List<Tool> = listOf(
        PcTypeTextTool(), PcKeyTool(), PcMouseTool(), PcWindowTool(),
        PcProcessesTool(), PcKillProcessTool(), PcDeleteFileTool(),
        PcFilesTool(), PcFileOpsTool(),
        // 新入口排在状态/剪贴板/快捷控制前：测网络、截屏翻译、
        // 重启服务、剪贴板图片不能被网络状态/截屏/重启抢走
        PcHelpTool(), PcFileTransferTool(), PcDownloadTool(),
        PcNetTool(), PcServiceTool(), PcClashTool(), PcUiTool(),
        PcBrowserPcTool(),
        PcVoicePcTool(), PcSyncTool(),
        PcScreenTool(), PcStatusTool(), PcClipboardTool(), PcControlTool()
    )
}

/** 一条要发给电脑的命令；refusal 非空表示毁灭性/不合规，直接拒绝。 */
private data class PcCmd(
    val kind: String, val payload: String, val label: String,
    val refusal: String = "", val repeat: Int = 1
) {
    companion object {
        fun refuse(msg: String) = PcCmd("", "", msg, refusal = msg)
    }
}

// 确认/只读/内容型 kind 表不在这里抄：唯一真源 pc/protocol.json，
// 手机端读生成文件 PcProtocol.kt（tools/gen_pc_protocol.py 生成，
// CI 校验两端一致）。

private fun sendPc(ctx: Context, cmd: PcCmd): ToolResult {
    if (cmd.refusal.isNotEmpty()) return ToolResult(false, cmd.refusal)
    val store = Store(ctx)
    val remoteProtocol = store.pcRemoteProtocol
    if (remoteProtocol > 0 &&
        remoteProtocol != PcProtocol.PROTOCOL_VERSION) {
        return ToolResult(false,
            "手机与电脑协议版本不一致（手机 " +
                PcProtocol.PROTOCOL_VERSION + "，电脑 " +
                remoteProtocol + "），请更新电脑端后再控制，避免命令映射错误")
    }
    if (!PcRelay.isPaired(store) && store.pcAddress.isBlank()) {
        return ToolResult(false,
            "电脑还没配对，没办成。先去设备空间→连接电脑扫码或复制配对信息" +
                "配对一次，再说这句")
    }
    // 能力清单已知时，没声明的 kind 不发：电脑端版本旧或系统缺组件
    // （如 Linux 没装 xdotool），明说比发过去等拒绝更清楚
    val caps = store.pcCapabilities.split(",")
        .map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    if (caps.isNotEmpty() && cmd.kind !in caps) {
        return ToolResult(false,
            "电脑端没声明支持这个操作（" + cmd.kind + "），没办成。" +
                "可能是电脑端版本旧或系统缺组件；去设备空间点「刷新能力」，" +
                "还不行就更新电脑端程序")
    }
    if (Stop.stopped) return ToolResult(false, "已停止，未发给电脑")
    ToolProgress.report("正在发给电脑：" + cmd.label + "…")
    var last: Pair<Boolean, String> = false to "没发出去"
    repeat(cmd.repeat.coerceIn(1, 3)) { i ->
        if (Stop.shouldAbort() || Thread.currentThread().isInterrupted())
            return ToolResult(false, "已停止，未继续发送电脑命令")
        if (i > 0) {
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                AppLog.swallowed("PcControlTools", e)
                return ToolResult(false, "已停止，后续未发送")
            }
            if (Stop.shouldAbort())
                return ToolResult(false, "已停止，后续未发送")
        }
        last = try {
            PcRelay.sendCommand(store, cmd.kind, cmd.payload,
                confirmed = cmd.kind in PcProtocol.CONFIRM_KINDS) {
                ToolProgress.report("等电脑回结果：" + cmd.label + "…")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ToolResult(false, "已停止等待电脑回执；执行结果未确认")
        } catch (_: Exception) {
            if (Stop.shouldAbort() || Thread.currentThread().isInterrupted())
                return ToolResult(false, "已停止等待电脑回执；执行结果未确认")
            false to "发给电脑失败：检查网络和电脑端程序后重试，没确认执行"
        }
        if (Stop.shouldAbort())
            return ToolResult(false, "已停止等待电脑回执；执行结果未确认")
        if (!last.first) return ToolResult(false, limitResult(last.second))
    }
    return ToolResult(last.first, limitResult(last.second))
}

/** 电脑回的结果限长进气泡，截断要明说总数。 */
private fun limitResult(text: String): String =
    if (text.length <= 6000) text
    else text.take(6000) + "\n…（结果太长已截断，共 " + text.length + " 字）"

/** 剥掉礼貌/意愿前缀（可叠加），剩下的才是触发说法。 */
private fun stripPolite(text: String): String {
    var s = text.trim()
    var changed = true
    while (changed) {
        changed = false
        for (p in listOf("请帮我", "麻烦你", "帮我", "请你", "麻烦",
            "请", "给我", "替我", "现在", "马上", "立刻")) {
            if (s.startsWith(p)) {
                s = s.removePrefix(p).trim(); changed = true
            }
        }
    }
    return s
}

/** 模型工具调用可能把参数塞成 JSON，取 text 字段；不是 JSON 原样返回。 */
private fun unwrapModelText(text: String): String {
    val s = stripPaymentMarker(text)
    if (!s.startsWith("{")) return s
    val o = runCatching { JSONObject(s) }.getOrNull() ?: return s
    for (key in listOf("text", "query", "input", "content", "path",
        "target", "keys", "combo")) {
        val v = if (o.isNull(key)) "" else o.optString(key)
        if (v.isNotBlank() && v != "null") return v
    }
    return s
}

private abstract class PcToolBase(
    override val name: String,
    override val nameEn: String,
    override val description: String,
    override val risk: Risk,
    private val usage: String
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"结合上下文补全的完整指令，必须带「电脑」，如「在电脑上打字 你好」「电脑快捷键 ctrl+s」"}},"required":["text"]}"""

    /**
     * 解析触发说法。strict=true 是直达匹配（必须带「电脑」且形状对）；
     * strict=false 是模型已明确选了这个工具时，裸参数也认
     * （如只给 ctrl+c、只给进程名）。
     */
    abstract fun parse(text: String, strict: Boolean): PcCmd?

    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 2000) return false
        // 拒绝（毁灭性/不合规）也算命中：run 里明说拒绝，
        // 不落回聊天让模型假装办了或乱答。但拒绝分支同样
        // 受下面问句/否定闸门管：疑问句不是下令，格式拒绝
        // 也不直达（如「电脑批量 [{...}] 可以吗」尾巴让 JSON
        // 不以 ] 结尾走格式拒绝，旧版 refusal 豁免闸门被
        // PcExtraToolsTest.batchEntry 第 66 行抓出）；命令式
        // 的拒绝（无问句/否定）照常命中明说。
        val cmd = parse(s, strict = true) ?: return false
        // 电脑问句/否定句不误触发动作：「电脑关机了吗」
        // 「电脑重启了吗」「不要锁屏电脑」都不是下令。
        // 只读查询（在线吗/电量多少）和内容型（打字内容里
        // 带问句/否定词）放行；音量/亮度空参数是查询也放行。
        // 疑问判定用直达窄形状（含「…可以吗」尾巴）：概念
        // 疑问收窄后 isQuestionOrNegation 认不出可以吗，
        // batch/唤醒这类写操作会被直达抢答真执行；这里只
        // 决定不走本地直达、交给模型判断，不拦模型调工具。
        if (cmd.kind !in PcProtocol.READ_KINDS &&
            (cmd.kind !in PcProtocol.CONTENT_KINDS ||
                cmd.payload == "clear") &&
            !(cmd.kind in listOf("volume", "brightness") &&
                cmd.payload.isEmpty()) &&
            (DirectRouter.isQuestionOrNegation(s) ||
                DirectRouter.isDirectQuestionShape(s)))
            return false
        return true
    }

    override fun describe(text: String): String =
        parse(unwrapModelText(text), strict = false)?.label ?: usage

    override fun run(ctx: Context, text: String): ToolResult {
        // 付款闸门复查：没走确认就碰付款/支付/下单关键词，
        // 不发给电脑；确认过的带标记或原话写「确认付款」放行
        if (paymentConfirmNeeded(nameEn, text))
            return ToolResult(false,
                "这一步碰到付款/支付/下单类操作，未发给电脑，先确认。" +
                    "确认要做就带上「确认付款」再说一次")
        val cmd = parse(unwrapModelText(text), strict = false)
            ?: return ToolResult(false, usage)
        return sendPc(ctx, cmd)
    }
}

// ---------- 打字 ----------

private class PcTypeTextTool : PcToolBase(
    "电脑打字", "pc_type_text",
    "向已配对电脑的当前窗口打字，如「在电脑上打字 你好」；内容原样打入",
    Risk.CONFIRM,
    "没打字：还没说打什么，告诉我内容就打到电脑上"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        var content: String?
        val m1 = cachedRegexPcControlTools1.find(s)
        val m2 = cachedRegexPcControlTools2.find(s)
        val m3 = cachedRegexPcControlTools3.find(s)
        content = m1?.groupValues?.get(1) ?: m2?.groupValues?.get(1)
            ?: m3?.groupValues?.get(1)
        if (content == null) {
            if (strict) return null
            // 模型已选本工具、只给内容时整段就是要打的字；
            // 但带「电脑」又对不上形状的句子不乱打
            if ("电脑" in s || s.isEmpty()) return null
            content = s
        }
        var body = content.trim()
        // 整段被引号包住时剥掉引号，里面的内容原样
        if (body.length >= 2 &&
            ((body.first() == '「' && body.last() == '」') ||
                (body.first() == '"' && body.last() == '"') ||
                (body.first() == '“' && body.last() == '”'))) {
            body = body.substring(1, body.length - 1)
        }
        if (body.isEmpty()) return PcCmd.refuse(
            "没打字：还没说打什么，告诉我内容就打到电脑上")
        if (body.length > 2000) return PcCmd.refuse(
            "一次最多向电脑打 2000 字（这次 " + body.length +
                " 字），没办成，分段说")
        return PcCmd("type-text", body,
            "向电脑当前窗口打字「" + body.take(40) +
                (if (body.length > 40) "…" else "") +
                "」（" + body.length + " 字）")
    }
}

// ---------- 快捷键 ----------

private val PC_KNOWN_KEYS = setOf(
    "ctrl", "control", "alt", "shift", "win", "cmd", "command",
    "super", "option", "meta", "enter", "return", "esc", "escape",
    "tab", "space", "backspace", "delete", "del", "home", "end",
    "pageup", "pagedown", "up", "down", "left", "right",
    "capslock", "printscreen", "insert"
)

private fun normalizeKeyCombo(raw: String): String {
    var s = raw.trim().lowercase()
        .replace('＋', '+').replace("加", "+")
    // 中文键名换成电脑端认的英文键名（长的先换，防互相吃掉）
    val cn = listOf(
        "上方向键" to "up", "下方向键" to "down",
        "左方向键" to "left", "右方向键" to "right",
        "方向键上" to "up", "方向键下" to "down",
        "方向键左" to "left", "方向键右" to "right",
        "上翻页" to "pageup", "下翻页" to "pagedown",
        "回车键" to "enter", "回车" to "enter",
        "空格键" to "space", "空格" to "space",
        "退格键" to "backspace", "退格" to "backspace",
        "删除键" to "delete", "退出键" to "esc", "退出" to "esc",
        "制表键" to "tab", "窗口键" to "win", "命令键" to "cmd",
        "选项键" to "alt", "控制键" to "ctrl"
    )
    for ((k, v) in cn) s = s.replace(k, v)
    return s.replace(" ", "").trim('+')
}

private class PcKeyTool : PcToolBase(
    "电脑快捷键", "pc_key",
    "向已配对电脑发送快捷键，如「电脑快捷键 ctrl+s」「在电脑上按 alt+tab」",
    Risk.CONFIRM,
    "没发快捷键：还没说哪个快捷键，告诉我按键就行"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        val m = cachedRegexPcControlTools4.find(s) ?: cachedRegexPcControlTools5.find(s)
        val raw = m?.groupValues?.get(1)
            ?: if (!strict && "电脑" !in s) s else return null
        val combo = normalizeKeyCombo(
            raw.trim().trimEnd('。', '！', '？', '.', '!', '?', '吧'))
        if (combo.isEmpty()) return PcCmd.refuse(
            "没发快捷键：还没说哪个快捷键，告诉我按键就行")
        val tokens = combo.split("+").filter { it.isNotEmpty() }
        val bad = tokens.firstOrNull { t ->
            t !in PC_KNOWN_KEYS &&
                !(t.length == 1 && t[0].isLetterOrDigit()) &&
                !cachedRegexPcControlTools6.matches(t)
        }
        if (bad != null) {
            // 「在电脑上按计划做事」这类纯中文句子不是快捷键，不抢聊天；
            // 带 + 或英文/数字的才算真想发快捷键，明说不认识的键
            if ('+' !in combo &&
                combo.none { it in 'a'..'z' || it in '0'..'9' })
                return null
            return PcCmd.refuse(
            "不认识按键「" + bad + "」，没办成。支持 ctrl/alt/shift/win/" +
                "字母/数字/F1-F12/回车/退出/方向键等，告诉我按键就行")
        }
        return PcCmd("key", tokens.joinToString("+"),
            "向电脑发送快捷键 " + tokens.joinToString("+"))
    }
}

// ---------- 鼠标 ----------

private class PcMouseTool : PcToolBase(
    "电脑鼠标", "pc_mouse",
    "操控已配对电脑的鼠标：移动到坐标、左/右/中键点击、滚轮滚动，" +
        "如「电脑鼠标移到500,300点击」「电脑鼠标向下滚3格」",
    Risk.CONFIRM,
    "没动鼠标：还没说移到哪、点还是滚，告诉我就行"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || DirectRouter.isQuestionOrNegation(s))) return null
        if (strict && "鼠标" !in s && "滚轮" !in s) return null
        val lower = s.lowercase()
        // 裸命令（模型直给）：move x y / click right / scroll -3
        val bare = cachedRegexPcControlTools7.find(lower)
        if (bare != null && "电脑" !in s) {
            val action = bare.groupValues[1]
            val rest = bare.groupValues[2].trim()
            return when (action) {
                "scroll" -> scrollCmd(rest.toIntOrNull())
                "click" -> clickCmd(rest.ifEmpty { "left" }, null)
                else -> {
                    val nums = cachedRegexPcControlTools8.findAll(rest)
                        .map { it.value.toInt() }.toList()
                    if (nums.size < 2) PcCmd.refuse(
                        "没动鼠标：还差要移到哪，告诉我移到哪个位置就行")
                    else if (action == "move") moveCmd(nums[0], nums[1])
                    else clickCmd(
                        listOf("left", "right", "middle")
                            .firstOrNull { it in rest } ?: "left",
                        nums[0] to nums[1])
                }
            }
        }
        // 滚轮
        if ("滚" in s) {
            val n = cachedRegexPcControlTools9.find(s)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 3
            val signed = when {
                "向下" in s || "往下" in s || "下滚" in s -> -n
                "向上" in s || "往上" in s || "上滚" in s -> n
                else -> -n // 没说方向按向下（看下面内容最常用）
            }
            return scrollCmd(signed)
        }
        val coords = cachedRegexPcControlTools10
            .find(s)
        val button = when {
            "右键" in s -> "right"
            "中键" in s -> "middle"
            else -> "left"
        }
        val wantClick = listOf("点击", "点一下", "单击", "双击",
            "左键", "右键", "中键", "点").any { it in s }
        val repeat = if ("双击" in s) 2 else 1
        return when {
            coords != null && wantClick -> clickCmd(button,
                coords.groupValues[1].toInt() to
                    coords.groupValues[2].toInt(), repeat)
            coords != null -> moveCmd(coords.groupValues[1].toInt(),
                coords.groupValues[2].toInt())
            wantClick -> clickCmd(button, null, repeat)
            strict -> null
            else -> PcCmd.refuse(
                "没动鼠标：还没说移到哪、点还是滚，告诉我就行")
        }
    }

    private fun moveCmd(x: Int, y: Int): PcCmd =
        if (x !in 0..20000 || y !in 0..20000) PcCmd.refuse(
            "鼠标坐标超出范围（0-20000），没办成：" + x + "," + y)
        else PcCmd("mouse", "move $x $y", "电脑鼠标移到 $x,$y")

    private fun clickCmd(
        button: String, at: Pair<Int, Int>?, repeat: Int = 1
    ): PcCmd {
        if (button !in listOf("left", "right", "middle"))
            return PcCmd.refuse("鼠标按键只能左/右/中键，没办成")
        val btnCn = when (button) {
            "right" -> "右键"; "middle" -> "中键"; else -> "左键"
        }
        val dbl = if (repeat > 1) "双击" else "点击"
        if (at == null) return PcCmd("mouse", "click $button",
            "电脑鼠标" + btnCn + dbl, repeat = repeat)
        if (at.first !in 0..20000 || at.second !in 0..20000)
            return PcCmd.refuse(
                "鼠标坐标超出范围（0-20000），没办成：" +
                    at.first + "," + at.second)
        return PcCmd("mouse",
            "move-click ${at.first} ${at.second} $button",
            "电脑鼠标移到 ${at.first},${at.second} " + btnCn + dbl,
            repeat = repeat)
    }

    private fun scrollCmd(n: Int?): PcCmd =
        if (n == null || n == 0 || n !in -50..50) PcCmd.refuse(
            "没滚：滚轮格数要在 1-50 之间，告诉我滚几格就行")
        else PcCmd("mouse", "scroll $n",
            "电脑鼠标" + (if (n > 0) "向上" else "向下") +
                "滚 " + kotlin.math.abs(n) + " 格")
}

// ---------- 窗口 / 进程 ----------

private class PcWindowTool : PcToolBase(
    "电脑窗口", "pc_window_list",
    "列出已配对电脑当前开着的窗口，如「电脑窗口列表」",
    Risk.SAFE,
    "没看成：没听清要看电脑的什么，告诉我想看窗口、进程还是状态"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || "窗口" !in s ||
                DirectRouter.isQuestionOrNegation(s))) return null
        if (!strict && "窗口" !in s && s != "window-list") return null
        return PcCmd("window-list", "", "看电脑窗口列表")
    }
}

private class PcProcessesTool : PcToolBase(
    "电脑进程", "pc_processes",
    "看已配对电脑的进程列表或某个进程详情，如「电脑进程列表」" +
        "「查电脑进程 chrome」「电脑进程详情 1234」",
    Risk.SAFE,
    "没看成：告诉我想看全部进程，还是查某个进程"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || "进程" !in s ||
                DirectRouter.isQuestionOrNegation(s))) return null
        if (!strict && "进程" !in s) return null
        // 详情：目标是进程名或 PID
        if (listOf("详情", "信息", "路径", "命令行").any { it in s }) {
            val target = s.replace("电脑上", "").replace("电脑", "")
                .replace("进程", "").replace("详情", "")
                .replace("信息", "").replace("查看", "")
                .replace("查一下", "").replace("查", "")
                .trim().trim('：', ':', ' ', '的')
                .trimEnd('。', '？', '?')
            if (target.isEmpty()) return PcCmd.refuse(
                "没查：还没说查哪个进程，告诉我进程名就行")
            return PcCmd("process-info", target.take(80),
                "看电脑进程详情：" + target.take(40))
        }
        var filter = s.replace("电脑上", "").replace("电脑", "")
            .replace("进程列表", "").replace("进程", "")
            .replace("列表", "").replace("有哪些", "")
            .replace("占内存", "").replace("看看", "")
            .replace("查一下", "").replace("查看", "").replace("查", "")
            .trim().trim('：', ':', ' ', '的')
            .trimEnd('。', '？', '?', '吧')
        if (filter in listOf("什么", "哪些", "全部", "所有")) filter = ""
        return PcCmd("processes", filter.take(60),
            if (filter.isEmpty()) "看电脑进程列表"
            else "查电脑进程：" + filter.take(40))
    }
}

// ---------- 杀进程 ----------

private val PC_PROTECTED_PROCS = setOf(
    "system", "system idle process", "registry", "smss", "csrss",
    "wininit", "winlogon", "services", "lsass", "svchost", "dwm",
    "fontdrvhost", "sihost", "systemd", "init", "launchd",
    "kernel_task", "kernel"
)

private class PcKillProcessTool : PcToolBase(
    "结束电脑进程", "pc_kill_process",
    "结束已配对电脑上的进程，如「结束电脑进程 chrome」；系统关键进程拒绝",
    Risk.CONFIRM,
    "没结束：还没说结束哪个进程，告诉我进程名就行"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        val verbs = listOf("结束", "杀掉", "杀死", "关掉", "关闭", "停掉")
        if (strict && ("电脑" !in s || verbs.none { it in s } ||
                DirectRouter.isQuestionOrNegation(s))) return null
        // 「关闭电脑」是关机不是杀进程；必须带进程或电脑上/里的对象
        if (strict && "进程" !in s && "电脑上" !in s && "电脑里" !in s)
            return null
        var target = s
        for (w in verbs + listOf("电脑上", "电脑里", "电脑的", "电脑",
            "进程", "的")) {
            target = target.replace(w, "")
        }
        target = target.trim().trim('：', ':', ' ')
            .trimEnd('。', '！', '？', '.', '!', '?', '吧', '了')
        if (target.isEmpty()) return PcCmd.refuse(
            "没结束：还没说结束哪个进程，告诉我进程名就行")
        if (listOf("全部", "所有", "一切").any { it in target })
            return PcCmd.refuse(
                "不批量结束全部进程，没办成。说清具体进程名")
        val pid = target.toIntOrNull()
        if (pid != null && pid <= 1) return PcCmd.refuse(
            "这个 PID 是系统核心，拒绝结束，没办成")
        val bare = target.lowercase().removeSuffix(".exe").trim()
        if (bare in PC_PROTECTED_PROCS) return PcCmd.refuse(
            target + " 是系统关键进程，拒绝结束，没办成")
        if (target.length > 80) return PcCmd.refuse(
            "进程名太长不像进程名，没办成。说清具体进程名或 PID")
        return PcCmd("kill-process", target, "结束电脑进程：" + target)
    }
}

// ---------- 删文件 ----------

/** 系统路径/根目录/用户目录本身：毁灭性，手机端先拒，电脑端还有一道。 */
private fun pcPathRefusal(path: String, allowFolder: Boolean): String? {
    val p = path.trim()
    val lower = p.lowercase().replace('\\', '/')
    if (p.isEmpty()) return "还差路径，告诉我哪个文件或文件夹就行，没办成"
    if ('*' in p || '?' in p)
        return "不支持通配符批量删，没办成。说清单个文件路径"
    if (lower in listOf("/", "~", "~/", "c:", "c:/") ||
        cachedRegexPcControlTools11.matches(lower))
        return "这是根目录/用户目录本身，拒绝删除，没办成"
    if (cachedRegexPcControlTools12.matches(lower) ||
        cachedRegexPcControlTools13.matches(lower) ||
        cachedRegexPcControlTools14.matches(lower))
        return "这是用户目录本身，拒绝删除，没办成"
    val systemPrefixes = listOf(
        "c:/windows", "c:/program files", "/etc", "/usr", "/bin",
        "/sbin", "/system", "/library", "/var", "/boot", "/proc",
        "/dev")
    if (systemPrefixes.any { lower == it || lower.startsWith(it + "/") } ||
        "/windows/system32" in lower)
        return "这是系统路径，拒绝删除，没办成：" + p.take(80)
    if (!allowFolder && (p.endsWith("/") || p.endsWith("\\")))
        return "这是文件夹，永久删除只删单个文件，没办成。" +
            "要删整个文件夹就告诉我把 " + p + " 移到回收站"
    if ('/' !in p && '\\' !in p)
        return "需要完整路径，未删除。告诉我完整路径就行；" +
            "不记得可以先让我在电脑上找「" + p.take(40) + "」"
    return null
}

private class PcDeleteFileTool : PcToolBase(
    "删除电脑文件", "pc_delete_file",
    "删除已配对电脑用户目录内的单个文件，或移到回收站，" +
        "如「删除电脑文件 ~/Downloads/a.txt」" +
        "「把电脑文件 ~/Downloads/a.txt 移到回收站」；系统路径拒绝",
    Risk.CONFIRM,
    "没删：还没说删电脑上哪个文件，告诉我路径就行"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        val trash = "回收站" in s
        val deleteWords = listOf("删除", "删掉", "删了", "移除")
        if (strict && ("电脑" !in s ||
                (deleteWords.none { it in s } && !trash) ||
                DirectRouter.isQuestionOrNegation(s))) return null
        if (listOf("全部文件", "所有文件", "整个硬盘", "格式化",
                "清空电脑", "删光").any { it in s })
            return PcCmd.refuse(
                "这是毁灭性操作，拒绝执行。只删说清路径的单个文件")
        var path: String? = null
        val patterns = listOf(
            cachedRegexPcControlTools15,
            cachedRegexPcControlTools16,
            cachedRegexPcControlTools17,
            cachedRegexPcControlTools18,
            cachedRegexPcControlTools19
        )
        for (re in patterns) {
            val m = re.find(s)
            if (m != null) { path = m.groupValues[1]; break }
        }
        if (path == null) {
            if (strict) return null
            path = s
        }
        val clean = path.trim().trim('「', '」', '"', '“', '”', '\'')
            .trimEnd('。', '！', '？', '.', '!', '?', '吧')
            .removeSuffix("文件").trim()
        pcPathRefusal(clean, allowFolder = trash)?.let {
            return PcCmd.refuse(it)
        }
        return if (trash) PcCmd("trash-file", clean,
            "把电脑文件移到回收站：" + clean)
        else PcCmd("delete-file", clean, "永久删除电脑文件：" + clean)
    }
}

// ---------- 文件（只读） ----------

private fun pcDirWord(s: String): String? = when {
    "桌面" in s -> "~/Desktop"
    "下载" in s -> "~/Downloads"
    "文档" in s -> "~/Documents"
    "图片" in s -> "~/Pictures"
    "音乐" in s -> "~/Music"
    "视频" in s -> "~/Movies"
    else -> null
}

private fun pcPathInText(s: String): String? =
    cachedRegexPcControlTools20.find(s)?.value
        ?.trimEnd('。', '，', ',')

private class PcFilesTool : PcToolBase(
    "电脑文件", "pc_files",
    "看已配对电脑的文件：列目录、按名字找文件、最近文件、文件夹大小、" +
        "文件哈希，如「看看电脑桌面有什么文件」「在电脑上找文件 报告」",
    Risk.SAFE,
    "没看成：告诉我想看电脑哪个目录，或找什么文件"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || DirectRouter.isQuestionOrNegation(s))) return null
        // 找文件
        val search = cachedRegexPcControlTools21
            .find(s) ?: cachedRegexPcControlTools22.find(s)
        if (search != null) {
            val kw = search.groupValues[1].trim()
                .trimEnd('。', '？', '?', '吧')
            if (kw.isEmpty()) return PcCmd.refuse(
                "没找：还没说在电脑上找什么，告诉我文件名或关键词就行")
            return PcCmd("file-search", kw.take(200),
                "在电脑上找文件：" + kw.take(40))
        }
        if ("最近" in s && "文件" in s) {
            val days = cachedRegexPcControlTools23.find(s)
                ?.groupValues?.get(1)?.toIntOrNull()
            val dir = pcPathInText(s) ?: pcDirWord(s) ?: ""
            val payload = when {
                dir.isNotEmpty() && days != null -> "$dir|$days"
                days != null -> "|$days"
                else -> dir
            }
            return PcCmd("recent-files", payload,
                "看电脑最近" + (days?.toString() ?: "7") + "天的文件")
        }
        if (listOf("文件夹大小", "占地方", "占空间", "目录大小")
                .any { it in s }) {
            val dir = pcPathInText(s) ?: pcDirWord(s) ?: ""
            return PcCmd("dir-size", dir,
                "看电脑文件夹大小" +
                    if (dir.isEmpty()) "（用户目录）" else "：" + dir)
        }
        if (listOf("哈希", "hash", "校验值").any { it in s.lowercase() }) {
            val path = pcPathInText(s) ?: return PcCmd.refuse(
                "没算哈希：还没说哪个文件，告诉我路径就行")
            return PcCmd("file-hash", path, "算电脑文件哈希：" + path)
        }
        // 列目录
        val listWords = listOf("文件列表", "有什么文件", "有什么", "列出",
            "列一下", "看看", "看一下", "目录")
        if ("文件" in s || "目录" in s || pcDirWord(s) != null) {
            if (strict && listWords.none { it in s }) return null
            val dir = pcPathInText(s) ?: pcDirWord(s) ?: ""
            return PcCmd("list", dir,
                "看电脑文件列表" +
                    if (dir.isEmpty()) "（用户目录）" else "：" + dir)
        }
        return null
    }
}

// ---------- 文件操作（写） ----------

private class PcFileOpsTool : PcToolBase(
    "电脑文件操作", "pc_file_ops",
    "在已配对电脑上打开文件/程序/网址、新建文件夹、重命名、复制、" +
        "压缩/解压、定位文件，如「在电脑上打开记事本」" +
        "「电脑新建文件夹 ~/Downloads/资料」",
    Risk.CONFIRM,
    "没办成：没听清对电脑文件做什么，告诉我是打开、新建、压缩还是别的"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || DirectRouter.isQuestionOrNegation(s))) return null
        // 新建文件夹
        cachedRegexPcControlTools24
            .find(s)?.let { m ->
                var path = m.groupValues[1].trim()
                    .trimEnd('。', '吧')
                if (path.isEmpty()) return PcCmd.refuse(
                    "没建：还没说在电脑上建在哪、叫什么，告诉我就行")
                if ('/' !in path && '\\' !in path) path = "~/$path"
                pcPathRefusal(path, allowFolder = true)?.let {
                    return PcCmd.refuse(it)
                }
                return PcCmd("mkdir", path, "在电脑上新建文件夹：" + path)
            }
        // 重命名：旧|新 / 把旧改名为新
        if ("重命名" in s || "改名" in s) {
            val body = s.replace("电脑上", "").replace("电脑", "")
                .replace("重命名", "").replace("把", "")
                .trim().trim('：', ':', ' ')
            val parts = when {
                "|" in body -> body.split("|", limit = 2)
                "改名为" in body -> body.split("改名为", limit = 2)
                "改成" in body -> body.split("改成", limit = 2)
                else -> emptyList()
            }
            if (parts.size != 2 || parts.any { it.isBlank() })
                return PcCmd.refuse(
                    "没重命名：还差旧名或新名，告诉我改哪个、改成什么就行")
            val old = parts[0].trim()
            var new = parts[1].trim().trimEnd('。', '吧')
            if ('/' !in new && '\\' !in new) {
                val dir = old.substringBeforeLast('/', "")
                    .ifEmpty { old.substringBeforeLast('\\', "") }
                if (dir.isNotEmpty()) new = dir + "/" + new
            }
            pcPathRefusal(old, allowFolder = true)?.let {
                return PcCmd.refuse(it)
            }
            return PcCmd("rename", "$old|$new",
                "电脑文件重命名：$old → $new")
        }
        // 复制文件：源|目标 / 把源复制到目标
        if (("复制" in s || "拷贝" in s) && "剪贴板" !in s) {
            val body = s.replace("电脑上", "").replace("电脑", "")
                .replace("复制文件", "").replace("拷贝文件", "")
                .replace("把", "").trim().trim('：', ':', ' ')
            val parts = when {
                "|" in body -> body.split("|", limit = 2)
                "复制到" in body -> body.split("复制到", limit = 2)
                "拷贝到" in body -> body.split("拷贝到", limit = 2)
                else -> emptyList()
            }
            if (parts.size != 2 || parts.any { it.isBlank() })
                return PcCmd.refuse(
                    "没复制：还差源文件或目标位置，告诉我就行")
            val src = parts[0].trim()
            var dst = parts[1].trim().trimEnd('。', '吧')
            if ('/' !in dst && '\\' !in dst) dst = "~/$dst"
            pcPathRefusal(src, allowFolder = false)?.let {
                return PcCmd.refuse(it)
            }
            return PcCmd("copy-file", "$src|$dst",
                "复制电脑文件：$src → $dst")
        }
        // 压缩 / 解压
        if ("解压" in s || "压缩" in s) {
            val unzip = "解压" in s
            val path = pcPathInText(s) ?: s
                .replace("电脑上", "").replace("电脑", "")
                .replace("解压文件", "").replace("压缩文件", "")
                .replace("解压", "").replace("压缩", "")
                .trim().trim('：', ':', ' ').trimEnd('。', '吧')
            if (path.isEmpty()) return PcCmd.refuse(
                "没" + (if (unzip) "解压" else "压缩") +
                    "：还没说哪个文件，告诉我路径就行")
            pcPathRefusal(path, allowFolder = true)?.let {
                return PcCmd.refuse(it)
            }
            return PcCmd(if (unzip) "unzip" else "zip", path,
                (if (unzip) "解压电脑文件：" else "压缩电脑文件：") + path)
        }
        // 定位文件
        if (listOf("定位", "资源管理器").any { it in s }) {
            val path = pcPathInText(s) ?: return PcCmd.refuse(
                "没定位：还没说定位哪个文件，告诉我路径就行")
            return PcCmd("reveal", path, "在电脑上定位文件：" + path)
        }
        // 打开文件/程序/网址
        cachedRegexPcControlTools25.find(s)
            ?.let { m ->
                val target = m.groupValues[1].trim()
                    .trimEnd('。', '！', '？', '吧')
                if (target.isEmpty()) return PcCmd.refuse(
                    "没打开：还没说在电脑上打开什么，告诉我应用或文件名就行")
                return PcCmd("open", target.take(500),
                    "在电脑上打开：" + target.take(60))
            }
        return null
    }
}

// ---------- 电脑桌面实时预览 ----------

/** 保存经 HMAC 验证的电脑文件；图片放 Pictures，其它文件放 Downloads。 */
private fun savePcDownloadedFile(
    ctx: Context, fileName: String, mimeType: String, bytes: ByteArray
): Pair<String, Boolean> {
    if (Build.VERSION.SDK_INT < 29)
        throw IllegalStateException("当前 Android 版本暂不支持安全保存电脑文件")
    if (bytes.isEmpty() || bytes.size > PcProtocol.FILE_GET_MAX)
        throw IllegalArgumentException("电脑文件大小无效")
    val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() }.take(180).ifBlank { "电脑文件" }
    val imageBytesValid = when (mimeType.lowercase()) {
        "image/jpeg", "image/jpg" ->
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        "image/png" -> bytes.size >= 8 &&
            bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        "image/gif" -> bytes.size >= 6 &&
            String(bytes, 0, 6, Charsets.US_ASCII).startsWith("GIF8")
        "image/webp" -> bytes.size >= 12 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
        else -> false
    }
    val image = mimeType.lowercase().startsWith("image/") && imageBytesValid
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
        put(MediaStore.MediaColumns.MIME_TYPE,
            if (image) mimeType else mimeType.take(100))
        put(MediaStore.MediaColumns.RELATIVE_PATH,
            (if (image) Environment.DIRECTORY_PICTURES
             else Environment.DIRECTORY_DOWNLOADS) + "/Aperio")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val collection = if (image) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val uri = ctx.contentResolver.insert(collection, values)
        ?: throw IllegalStateException("无法创建电脑文件")
    try {
        ctx.contentResolver.openOutputStream(uri, "w")?.use {
            it.write(bytes)
            it.flush()
        } ?: throw IllegalStateException("无法写入电脑文件")
        val publish = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        if (ctx.contentResolver.update(uri, publish, null, null) != 1)
            throw IllegalStateException("电脑文件发布失败")
        var actualSize = -1L
        ctx.contentResolver.query(uri,
            arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) actualSize = it.getLong(0)
        }
        if (actualSize != bytes.size.toLong())
            throw IllegalStateException("电脑文件保存校验失败")
        return uri.toString() to image
    } catch (e: Exception) {
        runCatching { ctx.contentResolver.delete(uri, null, null) }
            .onFailure { AppLog.swallowed("PcControlTools.file", it) }
        throw e
    }
}

/** 将经 HMAC 验证的电脑桌面帧保存为 MediaStore 内容 URI，供聊天气泡直接显示。 */
private fun savePcScreenImage(ctx: Context, bytes: ByteArray): String {
    if (bytes.size < 4 || bytes[0] != 0xFF.toByte() ||
        bytes[1] != 0xD8.toByte())
        throw IllegalArgumentException("电脑返回的不是有效 JPEG")
    val name = "电脑桌面-" + SimpleDateFormat(
        "yyyyMMdd-HHmmss", Locale.CHINA).format(Date()) + ".jpg"
    return savePcDownloadedFile(ctx, name, "image/jpeg", bytes).first
}

private class PcScreenTool : PcToolBase(
    "电脑桌面预览", "pc_screen",
    "查看已配对电脑当前桌面画面并直接显示图片，如「查看电脑桌面」" +
        "「看看电脑屏幕」「电脑实时桌面」；当前返回单帧预览，截图保存另走电脑端命令",
    Risk.SAFE,
    "没看到电脑桌面：说「查看电脑桌面」，并确保电脑已在局域网配对且屏幕共享开启"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        val screenshotToPhone = listOf(
            "发给我", "发到手机", "传到手机", "给我看",
            "显示给我", "回传手机").any { it in s } &&
            listOf("截屏", "截图", "屏幕").any { it in s }
        val explicitView = listOf(
            "查看电脑桌面", "看看电脑桌面", "看电脑桌面",
            "查看电脑屏幕", "看看电脑屏幕", "看电脑屏幕",
            "查看桌面", "看桌面", "查看屏幕", "看屏幕",
            "实时桌面", "电脑当前桌面").any { it in s }
        if (!explicitView && !screenshotToPhone) return null
        // 「截屏保存到电脑」仍走 PC 本地截图；明确要求回传手机
        // 或查看实时桌面时，才调用经认证的 /screen 图片通道。
        if (listOf("截屏", "截图").any { it in s } && !screenshotToPhone)
            return null
        // 本地预览仍用协议中已存在的 screenshot 标识作路由标签；
        // run() 直接取 /screen，不会向 PC 发送 screenshot 命令。
        return PcCmd("screenshot", "", "获取电脑桌面画面并回传手机")
    }

    override fun run(ctx: Context, text: String): ToolResult {
        if (paymentConfirmNeeded(nameEn, text))
            return ToolResult(false, "未执行：这不是需要付款的操作")
        if (parse(unwrapModelText(text), strict = false) == null)
            return ToolResult(false, "没看成：说「查看电脑桌面」")
        if (Stop.shouldAbort())
            return ToolResult(false, "已停止，未获取电脑桌面")
        ToolProgress.report("正在获取电脑桌面画面…")
        val result = PcRelay.fetchScreen(Store(ctx))
        val bytes = result.bytes
            ?: return ToolResult(false, result.message)
        if (Stop.shouldAbort())
            return ToolResult(false, "已停止，桌面图片未保存")
        return try {
            val uri = savePcScreenImage(ctx, bytes)
            ToolResult(true, result.message + "（" +
                (bytes.size / 1024).coerceAtLeast(1) + "KB）\n" +
                "[生成图片：" + uri + "]")
        } catch (e: Exception) {
            AppLog.swallowed("PcControlTools.screen", e)
            ToolResult(false, "桌面已从电脑取回，但手机保存图片失败：" +
                (e.message ?: "存储失败").take(100))
        }
    }
}

// ---------- 状态 ----------

private class PcStatusTool : PcToolBase(
    "电脑状态", "pc_status",
    "看已配对电脑的状态/系统信息/磁盘/电量/网络/WiFi/开机时长，" +
        "如「电脑状态」「电脑磁盘还剩多少」「电脑在线吗」",
    Risk.SAFE,
    "没看成：告诉我想看电脑状态、磁盘还是在线情况"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if ("电脑" !in s && "pc" !in s.lowercase()) return null
        val lower = s.lowercase()
        return when {
            listOf("在线", "通不通", "开机了吗", "连上没", "活着")
                .any { it in s } ->
                PcCmd("ping", "", "看电脑在线没有")
            listOf("系统信息", "配置", "什么系统", "内存多大")
                .any { it in s } ->
                PcCmd("sysinfo", "", "看电脑系统信息")
            listOf("磁盘", "硬盘", "空间还剩", "还剩多少空间", "存储")
                .any { it in s } ->
                PcCmd("disk", "", "看电脑磁盘空间")
            listOf("电量", "电池").any { it in s } ->
                PcCmd("battery", "", "看电脑电量")
            "wifi" in lower || "无线网" in s ->
                PcCmd("wifi", "", "看电脑 WiFi")
            listOf("网络", "网速", "ip").any { it in lower } ->
                PcCmd("network", "", "看电脑网络")
            listOf("开机时长", "运行多久", "开了多久").any { it in s } ->
                PcCmd("uptime", "", "看电脑开机时长")
            listOf("状态", "情况").any { it in s } ->
                PcCmd("status", "", "看电脑状态")
            else -> null
        }
    }
}

// ---------- 剪贴板 ----------

private class PcClipboardTool : PcToolBase(
    "电脑剪贴板", "pc_clipboard",
    "读/写/清空已配对电脑的剪贴板，如「电脑剪贴板有什么」" +
        "「把你好复制到电脑剪贴板」",
    // SAFE 是为了直达排序赢过手机剪贴板工具（同含「剪贴板有什么」）；
    // 执行闸门本来就直接执行，不影响确认规矩
    Risk.SAFE,
    "没办成：告诉我是看电脑剪贴板，还是把文字复制过去"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || "剪贴板" !in s)) return null
        if (listOf("清空", "清除").any { it in s } && "剪贴板" in s)
            return PcCmd("clipboard-set", "clear", "清空电脑剪贴板")
        // 写入：内容原样，不查问句/否定词（内容里可能有）
        val setPatterns = listOf(
            cachedRegexPcControlTools26,
            cachedRegexPcControlTools27,
            cachedRegexPcControlTools28
        )
        for (re in setPatterns) {
            val m = re.find(s) ?: continue
            val body = m.groupValues[1].trim()
            if (body.isEmpty()) return PcCmd.refuse(
                "说清复制什么到电脑剪贴板，没办成")
            if (body.length > PcProtocol.CLOUD_TEXT_MAX)
                return PcCmd.refuse(
                "一次最多复制 " + PcProtocol.CLOUD_TEXT_MAX +
                    " 字到电脑剪贴板（这次 " +
                    body.length + " 字），没办成，分段说")
            return PcCmd("clipboard-set", body,
                "复制到电脑剪贴板「" + body.take(40) +
                    (if (body.length > 40) "…" else "") + "」")
        }
        if ("剪贴板" in s && listOf("有什么", "看看", "读", "内容",
                "是什么").any { it in s })
            return PcCmd("clipboard-get", "", "读电脑剪贴板")
        return null
    }
}

// ---------- 快捷控制：音量/媒体/通知/截屏/电源 ----------

private class PcControlTool : PcToolBase(
    "电脑快捷控制", "pc_control",
    "控制已配对电脑的音量、亮度、媒体播放、弹通知、截屏、锁屏、" +
        "睡眠、关机/重启/取消关机，如「电脑音量调到50」「电脑下一首」" +
        "「给电脑发通知 开会了」「锁屏电脑」",
    Risk.CONFIRM,
    "没办成：没听清对电脑做什么，告诉我是音量、播放、锁屏还是别的"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s && s != "取消关机") return null
        if (strict && DirectRouter.isQuestionOrNegation(s) &&
            listOf("音量多少", "亮度多少").none { it in s }) return null
        // 取消关机先于关机判
        if ("取消" in s && ("关机" in s || "重启" in s))
            return PcCmd("shutdown-cancel", "", "取消电脑关机/重启")
        // 「关闭电脑上的微信」是关应用（走结束进程），不是关机
        val onPcObject = "电脑上" in s || "电脑里" in s
        if (!onPcObject && listOf("关机", "关闭电脑").any { it in s })
            return PcCmd("shutdown", "",
                "关闭电脑（Windows 15 秒、Linux 1 分钟内可说取消关机）")
        if (!onPcObject && "重启" in s)
            return PcCmd("restart", "",
                "重启电脑（Windows 15 秒、Linux 1 分钟内可说取消关机）")
        if ("锁屏" in s)
            return PcCmd("lock", "", "锁屏电脑")
        if (listOf("睡眠", "休眠").any { it in s })
            return PcCmd("sleep", "", "让电脑睡眠（远程连接会断）")
        // 明确要求把截图回传手机时，交给本地 PcScreenTool；
        // 不要把它误路由成电脑本地保存截图。
        val screenshotToPhone = listOf(
            "发给我", "发到手机", "传到手机", "给我看",
            "显示给我", "回传手机").any { it in s } &&
            listOf("截屏", "截图", "屏幕").any { it in s }
        if (screenshotToPhone) return null
        if (listOf("截屏", "截图").any { it in s })
            return PcCmd("screenshot", "",
                "给电脑截屏（存到电脑的 AP2接收 文件夹）")
        // 通知：内容原样
        cachedRegexPcControlTools29.find(s)?.let { m ->
            val body = m.groupValues[1].trim()
            if (body.isEmpty()) return PcCmd.refuse(
                "没发通知：还没说通知内容，告诉我就行")
            val payload = if ("|" in body) body.take(260)
                else "AP2|" + body.take(200)
            return PcCmd("notify", payload,
                "给电脑发通知「" + body.take(40) + "」")
        }
        // 音量
        if ("音量" in s || "静音" in s) {
            val pct = cachedRegexPcControlTools30.find(s)
                ?.groupValues?.get(1)?.toIntOrNull()
            return when {
                "取消静音" in s ->
                    PcCmd("volume", "unmute", "取消电脑静音")
                "静音" in s -> PcCmd("volume", "mute", "电脑静音")
                listOf("大一点", "大点", "调大", "增大").any { it in s } ->
                    PcCmd("volume", "up", "电脑音量调大")
                listOf("小一点", "小点", "调小", "减小").any { it in s } ->
                    PcCmd("volume", "down", "电脑音量调小")
                pct != null && pct in 0..100 ->
                    PcCmd("volume", pct.toString(),
                        "电脑音量调到 $pct%")
                listOf("多少", "查看", "看看").any { it in s } ->
                    PcCmd("volume", "", "看电脑音量")
                else -> PcCmd.refuse(
                    "没调音量：还没说调到多少或静音，告诉我就行")
            }
        }
        // 亮度
        if ("亮度" in s) {
            val pct = cachedRegexPcControlTools30.find(s)
                ?.groupValues?.get(1)?.toIntOrNull()
            return when {
                pct != null && pct in 0..100 ->
                    PcCmd("brightness", pct.toString(),
                        "电脑亮度调到 $pct%")
                listOf("多少", "查看", "看看").any { it in s } ->
                    PcCmd("brightness", "", "看电脑亮度")
                else -> PcCmd.refuse(
                    "没调亮度：还没说调到多少，告诉我数值就行")
            }
        }
        // 媒体
        return when {
            "下一首" in s || "下一曲" in s ->
                PcCmd("media", "next", "电脑下一首")
            "上一首" in s || "上一曲" in s ->
                PcCmd("media", "prev", "电脑上一首")
            "停止播放" in s ->
                PcCmd("media", "stop", "电脑停止播放")
            listOf("暂停", "继续播放", "播放").any { it in s } ->
                PcCmd("media", "play-pause", "电脑切换播放/暂停")
            else -> null
        }
    }
}

// ---------- 帮助 / 能力清单 ----------

private class PcHelpTool : PcToolBase(
    "电脑帮助", "pc_help",
    "看已配对电脑能做什么：命令帮助或能力清单，如「电脑帮助」" +
        "「电脑能做什么」「电脑能力清单」",
    Risk.SAFE,
    "没看成：告诉我想看电脑能做什么，我列给你看"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        return when {
            // 电脑批量：一次多件（电脑端 batch，防失控顶
            // PcProtocol.BATCH_MAX 件，逐件确认把关逐件回执）
            // 说法「电脑批量 [{...},{...}]」，JSON 原样转发不解析
            "电脑批量" in s -> {
                val json = s.substringAfter("电脑批量").trim()
                if (json.startsWith("[") && json.endsWith("]"))
                    PcCmd("batch", json, "电脑批量执行")
                else PcCmd.refuse("电脑批量没执行：后面得是 JSON 数组，"
                    + "件数不限（防失控顶 " + PcProtocol.BATCH_MAX
                    + " 件），把要批量办的几件发我就行")
            }
            listOf("能力清单", "支持什么", "有哪些能力").any { it in s } ->
                PcCmd("capabilities", "", "看电脑能力清单")
            // 「怎么用」只认整句问电脑本身：「电脑下载怎么用」
            // 是问具体功能，不直达帮助，落回模型答（同类问法
            // 「电脑服务怎么用」一样不抢）
            listOf("帮助", "能做什么", "命令列表", "有什么命令")
                .any { it in s } ||
                s.trimEnd('。', '？', '?', '！', '!') in
                listOf("电脑怎么用", "电脑版怎么用") ->
                PcCmd("help", "", "看电脑命令帮助")
            else -> null
        }
    }
}

// ---------- 下载到电脑 ----------

private class PcDownloadTool : PcToolBase(
    "电脑下载", "pc_download",
    "让已配对电脑下载网址文件到电脑接收目录，如" +
        "「电脑下载 https://example.com/a.zip」",
    Risk.CONFIRM,
    "没下载：还没给我网址，把链接发我就行"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || "下载" !in s)) return null
        val url = cachedRegexPcControlTools31.find(s)?.value
            ?.trimEnd('。', '，', ',', '）', ')')
        // 没网址不抢：「下载电脑文件 路径」是取文件，走传输工具
        if (url == null) return null
        if (url.length > 2000) return PcCmd.refuse(
            "网址太长，没办成")
        return PcCmd("download", url, "让电脑下载：" + url.take(80))
    }
}

// ---------- 测网络 / 唤醒设备 ----------

private class PcNetTool : PcToolBase(
    "电脑网络工具", "pc_net",
    "让已配对电脑测网络通不通、或唤醒同网设备，如" +
        "「电脑测网络 192.168.1.1」「电脑唤醒设备 aa:bb:cc:dd:ee:ff」",
    Risk.SAFE,
    "没办成：告诉我是测哪个主机，还是唤醒哪台设备"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        // 唤醒状态是语音工具的，不抢
        if ("唤醒状态" in s || "离线唤醒" in s) return null
        if ("唤醒" in s) {
            val mac = cachedRegexPcControlTools32
                .find(s)?.value
            if (mac == null) return PcCmd.refuse(
                "没唤醒：还没说设备 MAC 地址，告诉我就行")
            return PcCmd("wake", mac.lowercase().replace('-', ':'),
                "让电脑唤醒同网设备：" + mac)
        }
        if (listOf("测网络", "ping", "通不通").any { it in s.lowercase() }) {
            val host = cachedRegexPcControlTools33
                .findAll(s).map { it.value }
                .firstOrNull { it.lowercase() != "ping" }
            if (host == null) return PcCmd.refuse(
                "没测：还没说测哪个主机，告诉我地址就行")
            val count = cachedRegexPcControlTools34.find(s)
                ?.groupValues?.get(1)?.toIntOrNull()
            val payload = if (count != null && count in 1..10)
                "$host|$count" else host
            return PcCmd("net-ping", payload, "让电脑测网络：" + host)
        }
        return null
    }
}

// ---------- 系统服务 ----------

private class PcServiceTool : PcToolBase(
    "电脑服务", "pc_service",
    "看/启停已配对电脑的系统服务，如「电脑服务列表」" +
        "「启动电脑服务 Spooler」「停止电脑服务 Spooler」",
    Risk.CONFIRM,
    "没办成：告诉我是看服务列表，还是启停哪个服务"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && ("电脑" !in s || "服务" !in s)) return null
        val action = when {
            listOf("启动", "开启", "打开").any { it in s } -> "start"
            listOf("停止", "停掉", "关闭").any { it in s } -> "stop"
            "重启" in s -> "restart"
            else -> null
        }
        if (action != null) {
            var name = s.replace("电脑上", "").replace("电脑", "")
                .replace("服务", "")
            for (w in listOf("启动", "开启", "打开", "停止", "停掉",
                "关闭", "重启")) name = name.replace(w, "")
            name = name.trim().trim('：', ':', ' ')
                .trimEnd('。', '吧', '了')
            if (name.isEmpty()) return PcCmd.refuse(
                "没办成：还没说哪个服务，告诉我服务名就行；" +
                    "不知道名字我先列给你看")
            if (!cachedRegexPcControlTools35.matches(name))
                return PcCmd.refuse(
                    "服务名只能字母数字和 _.- 空格，没办成；" +
                        "不知道名字我先列服务给你看")
            val verb = when (action) {
                "start" -> "启动"; "stop" -> "停止"; else -> "重启"
            }
            return PcCmd("service-control", "$action|$name",
                verb + "电脑服务：" + name)
        }
        if (listOf("列表", "有哪些", "看看", "查看").any { it in s } ||
            s.endsWith("服务")) {
            var kw = s.replace("电脑上", "").replace("电脑", "")
                .replace("服务列表", "").replace("服务", "")
                .replace("有哪些", "").replace("看看", "")
                .replace("查看", "").trim().trim('：', ':', ' ')
            if (kw in listOf("什么", "哪些", "全部")) kw = ""
            return PcCmd("services", kw.take(60),
                "看电脑服务列表" +
                    if (kw.isEmpty()) "" else "（过滤：" + kw + "）")
        }
        return null
    }
}

// ---------- 电脑内置 Clash（精简：只要能上网） ----------

private class PcClashTool : PcToolBase(
    "电脑Clash", "pc_clash",
    "操控已配对电脑内置的 Clash 代理：看状态、启动、停止、更新订阅、" +
        "测连通、开/关系统代理，如「电脑Clash状态」「启动电脑Clash」" +
        "「停止电脑Clash」「电脑Clash更新订阅」「电脑Clash测连通」" +
        "「开电脑系统代理」。订阅链接只在电脑上填，不远程发",
    // SAFE 是为了状态查询疑问句能直达；动作类疑问句在 parse 里拦
    Risk.SAFE,
    "没办成：告诉我是看电脑 Clash 状态、启停、更新订阅还是测连通"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        val low = s.lowercase()
        if (strict && "电脑" !in s) return null
        if ("clash" !in low && "系统代理" !in s) return null
        // 问原理/教程不直达，落回模型答；否定句不反向执行
        if (listOf("怎么", "为什么", "教程", "区别", "原理")
                .any { it in s }) return null
        if (listOf("不要", "别开", "别关", "别停", "不用开", "不用关")
                .any { it in s })
            return PcCmd.refuse("听你的，电脑 Clash 没动")
        if ("http://" in low || "https://" in low)
            return PcCmd.refuse(
                "订阅链接不要远程发，只在电脑上填：双击电脑端目录里的" +
                    "「电脑Clash设置.bat」，链接只存电脑本机")
        val action = when {
            "更新订阅" in s || ("更新" in s && "核心" !in s) -> "update"
            "更新核心" in s -> "update-core"
            "开系统代理" in s || "打开系统代理" in s -> "proxy-on"
            "关系统代理" in s || "关闭系统代理" in s -> "proxy-off"
            listOf("测连通", "测谷歌", "通不通", "测试").any { it in s } ->
                "test"
            listOf("停止", "停掉", "关闭", "关掉").any { it in s } -> "stop"
            listOf("启动", "开启", "打开", "开一下").any { it in s } ->
                "start"
            else -> "status"
        }
        // 疑问句只许查状态/测连通：「启动电脑Clash吗」不是下令
        val question = s.endsWith("吗") || s.endsWith("？") ||
            s.endsWith("?") || "怎么样" in s || "开着吗" in s
        if (question && action !in listOf("status", "test")) return null
        val label = when (action) {
            "start" -> "启动电脑 Clash"
            "stop" -> "停止电脑 Clash"
            "update" -> "更新电脑 Clash 订阅"
            "update-core" -> "更新电脑 Clash 核心"
            "test" -> "测电脑 Clash 连通"
            "proxy-on" -> "开电脑系统代理"
            "proxy-off" -> "关电脑系统代理"
            else -> "看电脑 Clash 状态"
        }
        return PcCmd("clash", action, label)
    }
}

// ---------- 文件传输 / 剪贴板图片 ----------

private class PcFileTransferTool : PcToolBase(
    "电脑文件传输", "pc_file_transfer",
    "从已配对电脑下载小文件到手机（图片直接显示）、传文件到电脑、" +
        "取/设电脑剪贴板图片，如「取电脑文件 ~/Downloads/a.txt」" +
        "「电脑剪贴板图片」「把电脑图片 ~/Pictures/a.png 设为剪贴板」",
    Risk.CONFIRM,
    "没取：告诉我取电脑上哪个文件，或要剪贴板图片"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        // 剪贴板图片：设（带图片路径）/ 取（存到电脑接收目录）
        if ("剪贴板" in s && "图片" in s) {
            val path = pcPathInText(s)
            return if (path != null && listOf("设为", "设置为", "放进",
                    "复制到").any { it in s })
                PcCmd("clipboard-image", path,
                    "把电脑图片设为剪贴板图片：" + path)
            else PcCmd("clipboard-image", "",
                "取电脑剪贴板图片（存到电脑接收目录）")
        }
        // 传文件到电脑：文件名|base64（模型工具调用给）
        if (listOf("传文件到电脑", "发送文件到电脑", "上传文件到电脑")
                .any { it in s }) {
            val body = s.substringAfter("电脑").trim()
                .trim('：', ':', ' ')
            if ("|" !in body) return PcCmd.refuse(
                "传文件要给 文件名|base64 内容，没办成；" +
                    "大文件走设备空间文件传输")
            val name = body.substringBefore("|").trim()
            val b64 = body.substringAfter("|").trim()
            if (name.isEmpty() || '/' in name || '\\' in name)
                return PcCmd.refuse("文件名不对，没办成")
            if (b64.length > 2_800_000) return PcCmd.refuse(
                "文件太大（电脑端上限 2MB），没办成")
            return PcCmd("file-put", "$name|$b64",
                "传文件到电脑：" + name)
        }
        // 取电脑文件（≤200KB），由 run() 使用独立 HMAC 二进制通道回传
        if (listOf("取电脑文件", "拿电脑文件", "读电脑文件",
                "下载电脑文件").any { it in s }) {
            val path = pcPathInText(s) ?: return PcCmd.refuse(
                "没取：还没说取哪个文件，告诉我路径就行")
            return PcCmd("file-get", path, "取电脑文件：" + path)
        }
        return null
    }

    override fun run(ctx: Context, text: String): ToolResult {
        if (paymentConfirmNeeded(nameEn, text))
            return ToolResult(false, "这一步未确认，未从电脑取文件")
        val cmd = parse(unwrapModelText(text), strict = false)
            ?: return ToolResult(false, "没取成：告诉我电脑上的文件完整路径")
        if (cmd.refusal.isNotEmpty()) return ToolResult(false, cmd.refusal)
        if (cmd.kind != "file-get") return super.run(ctx, text)
        if (Stop.shouldAbort())
            return ToolResult(false, "已停止，未下载电脑文件")
        ToolProgress.report("正在从电脑安全下载文件：" + cmd.payload.take(80))
        val result = PcRelay.fetchFile(Store(ctx), cmd.payload)
        val bytes = result.bytes
            ?: return ToolResult(false, result.message)
        if (Stop.shouldAbort())
            return ToolResult(false, "已停止，下载完成但未保存到手机")
        return try {
            val (uri, image) = savePcDownloadedFile(
                ctx, result.fileName, result.mimeType, bytes)
            val destination = if (image) "Pictures/Aperio" else "Downloads/Aperio"
            val display = result.fileName.take(100)
            ToolResult(true, "已从电脑下载「" + display + "」（" +
                bytes.size + " 字节），保存到手机 " + destination +
                if (image) "\n[生成图片：" + uri + "]"
                else "\n文件位置：" + uri)
        } catch (e: Exception) {
            AppLog.swallowed("PcControlTools.file", e)
            ToolResult(false, "电脑文件已取回，但手机保存失败：" +
                (e.message ?: "存储失败").take(120))
        }
    }
}

// ---------- 无障碍树界面操作 ----------

private class PcUiTool : PcToolBase(
    "电脑界面操作", "pc_ui",
    "按无障碍树操作已配对电脑界面（Windows）：列元素、按名字点击、" +
        "填字、读文本，如「电脑界面元素」「点击电脑界面 确定」" +
        "「电脑界面填字 搜索框|天气」「读电脑界面」",
    Risk.CONFIRM,
    "没办成：告诉我点电脑界面上的哪个元素，或往哪个框填字"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        if (listOf("界面元素", "无障碍树", "界面列表").any { it in s }) {
            var kw = s.replace("电脑上", "").replace("电脑", "")
                .replace("界面元素", "").replace("无障碍树", "")
                .replace("界面列表", "").replace("看看", "")
                .trim().trim('：', ':', ' ')
            if (kw in listOf("什么", "全部")) kw = ""
            return PcCmd("ui-tree", kw.take(60),
                "看电脑界面元素" +
                    if (kw.isEmpty()) "" else "（窗口含：" + kw + "）")
        }
        if ("填字" in s || "填写" in s) {
            val body = s.replace("电脑上", "").replace("电脑", "")
                .replace("界面填字", "").replace("界面填写", "")
                .replace("填字", "").replace("填写", "")
                .trim().trim('：', ':', ' ')
            val parts = when {
                "|" in body -> body.split("|", limit = 2)
                "填" in body -> body.split("填", limit = 2)
                else -> emptyList()
            }
            if (parts.size != 2 || parts.any { it.isBlank() })
                return PcCmd.refuse(
                    "没填：还差哪个框、填什么，告诉我就行")
            return PcCmd("ui-set-text",
                parts[0].trim() + "|" + parts[1].trim().take(1000),
                "向电脑界面「" + parts[0].trim() + "」填字")
        }
        if (listOf("点击电脑界面", "点电脑界面", "电脑界面点击")
                .any { it in s }) {
            var name = s.replace("点击电脑界面", "")
                .replace("点电脑界面", "").replace("电脑界面点击", "")
                .trim().trim('：', ':', ' ', '「', '」')
                .trimEnd('。', '吧')
            if (name.isEmpty()) return PcCmd.refuse(
                "没点：还没说点哪个元素，告诉我元素上的字就行；" +
                    "不知道有哪些我先列给你看")
            return PcCmd("ui-click", name.take(80),
                "点击电脑界面元素：" + name.take(40))
        }
        if (listOf("读电脑界面", "电脑界面文本", "电脑界面写了什么")
                .any { it in s }) {
            var name = s.replace("读电脑界面", "")
                .replace("电脑界面文本", "")
                .replace("电脑界面写了什么", "")
                .trim().trim('：', ':', ' ').trimEnd('。', '？', '?')
            if (name in listOf("什么", "全部", "内容")) name = ""
            return PcCmd("ui-read", name.take(80),
                "读电脑界面文本" +
                    if (name.isEmpty()) "" else "：" + name)
        }
        return null
    }
}

// ---------- 电脑浏览器 ----------

private class PcBrowserPcTool : PcToolBase(
    "电脑浏览器", "pc_browser",
    "让已配对电脑的浏览器打开网址、搜索、抓网页正文，如" +
        "「电脑浏览器打开 https://example.com」「电脑浏览器搜索 天气」" +
        "「电脑抓网页 https://example.com」",
    Risk.SAFE,
    "没办成：告诉我用电脑浏览器搜什么，或抓哪个网页"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        val url = cachedRegexPcControlTools31.find(s)?.value
            ?.trimEnd('。', '，', ',', '）', ')')
        if (listOf("抓网页", "抓取网页", "网页正文").any { it in s }) {
            if (url == null) return PcCmd.refuse(
                "没抓网页：还没给我网址，把链接发我就行")
            return PcCmd("browser-fetch", url,
                "让电脑抓网页正文：" + url.take(80))
        }
        if ("浏览器" in s && listOf("搜索", "搜一下", "搜")
                .any { it in s }) {
            var kw = s.replace("电脑上", "").replace("电脑", "")
                .replace("浏览器", "").replace("搜索", "")
                .replace("搜一下", "").replace("搜", "")
                .trim().trim('：', ':', ' ').trimEnd('。', '吧')
            if (kw.isEmpty()) return PcCmd.refuse(
                "没搜：还没说搜什么，告诉我关键词就行")
            return PcCmd("browser-search", kw.take(200),
                "让电脑浏览器搜索：" + kw.take(40))
        }
        if ("浏览器" in s && "打开" in s) {
            val target = url ?: s.replace("电脑上", "")
                .replace("电脑", "").replace("浏览器", "")
                .replace("打开", "").trim().trim('：', ':', ' ')
                .trimEnd('。', '吧')
            if (target.isEmpty()) return PcCmd.refuse(
                "没打开：还没说打开哪个网址，告诉我网址就行")
            return PcCmd("browser-open", target.take(2000),
                "让电脑浏览器打开：" + target.take(80))
        }
        return null
    }
}

// ---------- 电脑语音：唤醒指令 / 通话 / 朗读 ----------

private class PcVoicePcTool : PcToolBase(
    "电脑语音", "pc_voice",
    "已配对电脑的语音唤醒指令、语音通话、朗读，如" +
        "「电脑语音指令 打开记事本」「电脑唤醒状态」" +
        "「开始电脑语音通话」「让电脑说话 你好」",
    Risk.CONFIRM,
    "没办成：告诉我是让电脑说话，还是给电脑下语音指令"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        if ("唤醒状态" in s || "离线唤醒" in s)
            return PcCmd("voice-wake-status", "", "看电脑离线唤醒状态")
        if ("语音通话" in s) {
            return when {
                listOf("开始", "开启", "打开").any { it in s } ->
                    PcCmd("voice-call-start", "", "开始电脑语音通话")
                listOf("结束", "停止", "关闭", "挂断").any { it in s } ->
                    PcCmd("voice-call-stop", "", "结束电脑语音通话")
                else -> PcCmd("voice-call-status", "",
                    "看电脑语音通话状态")
            }
        }
        if (listOf("让电脑说话", "电脑朗读", "电脑说")
                .any { it in s }) {
            var body = s.replace("让电脑说话", "")
                .replace("电脑朗读", "").replace("电脑说", "")
                .trim().trim('：', ':', ' ')
            if (body.startsWith("话")) body = body.drop(1).trim()
            if (body.isEmpty()) return PcCmd.refuse(
                "没让电脑说话：还没说说什么，告诉我内容就行")
            if (body.length > 500) return PcCmd.refuse(
                "一次最多让电脑说 500 字，没办成，分段说")
            return PcCmd("voice-speak", body,
                "让电脑朗读「" + body.take(40) + "」")
        }
        if ("语音指令" in s) {
            var body = s.replace("电脑语音指令", "")
                .replace("语音指令", "").trim().trim('：', ':', ' ')
            if (body.isEmpty()) return PcCmd.refuse(
                "没下指令：还没说指令内容，告诉我就行")
            // 电脑端认唤醒词开头，没带就补上
            if (listOf("小欧小欧", "小欧同学", "小欧")
                    .none { body.startsWith(it) })
                body = "小欧小欧 " + body
            return PcCmd("voice-command", body.take(500),
                "向电脑发语音指令：" + body.take(40))
        }
        return null
    }
}

// ---------- 同步：记忆/插件/模型配置/截屏翻译 ----------

private class PcSyncTool : PcToolBase(
    "电脑同步", "pc_sync",
    "手机电脑同步：记忆/限定词同步到电脑、看电脑记忆、电脑插件、" +
        "模型配置导出导入、电脑截屏翻译，如「同步记忆到电脑 喜欢简洁」" +
        "「电脑插件列表」「电脑截屏翻译」",
    Risk.CONFIRM,
    "没办成：告诉我是同步什么到电脑，还是看电脑插件"
) {
    override fun parse(text: String, strict: Boolean): PcCmd? {
        val s = stripPolite(text)
        if (strict && "电脑" !in s) return null
        if ("截屏翻译" in s || "截图翻译" in s)
            return PcCmd("screenshot-translate", "", "让电脑截屏翻译")
        if ("插件列表" in s)
            return PcCmd("plugin-list", "", "看电脑插件列表")
        if (listOf("运行电脑插件", "电脑插件运行").any { it in s }) {
            var body = s.replace("运行电脑插件", "")
                .replace("电脑插件运行", "")
                .trim().trim('：', ':', ' ')
            if (body.isEmpty()) return PcCmd.refuse(
                "没运行：还没说运行哪个电脑插件，告诉我插件名就行；" +
                    "不知道有哪些我先列给你看")
            return PcCmd("plugin-run", body.take(500),
                "运行电脑插件：" + body.substringBefore("|").take(40))
        }
        if ("模型配置" in s && "导出" in s)
            return PcCmd("model-config-export", "",
                "导出电脑模型配置（密钥打码）")
        if ("模型配置" in s && "导入" in s) {
            val json = s.substringAfter("导入").trim()
                .trim('：', ':', ' ')
            if (!json.startsWith("{")) return PcCmd.refuse(
                "没导入：还缺 JSON 配置，把配置发我就行")
            if (json.length > 20000) return PcCmd.refuse(
                "配置太长，没办成")
            return PcCmd("model-config-import", json,
                "导入电脑模型配置（密钥不明文同步）")
        }
        if (listOf("同步记忆到电脑", "同步限定词到电脑",
                "记忆同步到电脑", "限定词同步到电脑")
                .any { it in s }) {
            val qualifier = "限定词" in s
            var body = s
            for (w in listOf("同步记忆到电脑", "同步限定词到电脑",
                "记忆同步到电脑", "限定词同步到电脑"))
                body = body.replace(w, "")
            body = body.trim().trim('：', ':', ' ')
            if (body.isEmpty()) return PcCmd.refuse(
                "没同步：还没说同步什么到电脑，告诉我内容就行")
            return PcCmd("memory-put",
                (if (qualifier) "qualifier|" else "memory|") +
                    body.take(500),
                "同步" + (if (qualifier) "限定词" else "记忆") +
                    "到电脑：" + body.take(40))
        }
        if (listOf("电脑记忆", "电脑限定词").any { it in s } &&
            listOf("列表", "看看", "有什么", "查看").any { it in s })
            return PcCmd("memory-list", "", "看电脑已同步的记忆/限定词")
        return null
    }
}
