package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import org.json.JSONArray
import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexBrowserAutomationTools1 by lazy { Regex("""https?://[^\s，。；]+|[a-zA-Z0-9-]+(\.[a-zA-Z0-9-]+)+(/[^\s，。；]*)?""") }
private val cachedRegexBrowserAutomationTools2 by lazy { Regex("""^(?:在)?网页(?:里|上)?(?:点击|点一下|点)\s*(.+)$""") }
private val cachedRegexBrowserAutomationTools3 by lazy { Regex("""^(?:在)?网页(?:里|上)?填写?\s*(.+?)[:：]\s*(.+)$""") }

/**
 * 浏览器自动化工具包：模型在通用浏览器里打开网页、读页面、
 * 点击、填表、滚动，登录后连续多步操作（登录态保留在通用浏览器）。
 *
 * 集成点（父级做）：BuiltinPlugins.registerAll 的 packs 列表里
 * 加上 BrowserAutomationTools.packs() 即可，本文件不改注册表。
 * 模型调用走 toolFromModelCall 通用形状：参数 JSON 原文当 text
 * 传进来，这里按 JSON 解析；注意那条路 text 上限 2000 字，
 * 多步步骤太长会被截断，集成时可给 browser_* 工具单独放行
 * 原始参数（见汇报）。直达说法（用户原话）也认，见各工具 match。
 *
 * 密码谨慎：字段名带「密码/password」或 sensitive=true 时，
 * 值不落盘、不回显、不进 describe；结果只说已填。
 */
object BrowserAutomationTools {

    fun tools(): List<Tool> = listOf(
        BrowserOpenTool(), BrowserReadTool(), BrowserClickTool(),
        BrowserFillTool(), BrowserScrollTool(), BrowserStepsTool())

    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        PluginManifest(
            "browserauto", "浏览器自动化", "1.0.0", 1, 1,
            permissions = listOf("网页操作"),
            essential = false,
            description = "这样说：在浏览器打开 example.com / 读当前网页 / " +
                "网页点击 登录 / 网页填写 账号：xxx / 网页向下滚动。" +
                "模型也能在网页里连着点击填表，登录态保留在通用浏览器"
        ) to object : Plugin {
            override val name = "浏览器自动化"
            override fun tools() = BrowserAutomationTools.tools()
        })

    /** 模型参数 JSON（text 以 { 开头）或 null（用户原话直达）。 */
    internal fun params(text: String): JSONObject? {
        val s = stripPaymentMarker(text)
        if (!s.startsWith("{")) return null
        return runCatching { JSONObject(s) }.getOrNull()
    }

    /**
     * 付款闸门复查：直达/模型没走确认就碰付款关键词，直接拦下
     * 明说，不点下去。确认过的带标记（队列追加）或用户原话写
     * 「确认付款」才放行。返回非空 = 拒绝结果。
     */
    internal fun paymentRefusal(nameEn: String, text: String):
        ToolResult? =
        if (paymentConfirmNeeded(nameEn, text)) ToolResult(false,
            "这一步碰到付款/支付/下单类操作，没办成，先确认。" +
                "确认要做就带上「确认付款」再说一次，如" +
                "「网页点击 付款（确认付款）」")
        else null

    internal fun isSensitiveField(field: String, explicit: Boolean): Boolean =
        explicit || listOf("密码", "password", "passwd", "pwd")
            .any { it in field.lowercase() }

    /** describe 防回显：带密码字样或 JSON 里有 value 时不带原文。 */
    internal fun safeDescribe(text: String, fallback: String): String {
        val s = text.trim()
        val p = params(s)
        if (p != null) {
            val field = p.optString("field").ifBlank { p.optString("text") }
            val sensitive = isSensitiveField(field, p.optBoolean("sensitive"))
            return if (sensitive || p.has("value") || p.has("steps"))
                fallback + "（内容不回显）"
            else fallback + "：" + s.take(80)
        }
        return if (listOf("密码", "password").any { it in s.lowercase() })
            fallback + "（内容不回显）"
        else fallback + "：" + s.take(80)
    }
}

private const val SEQ_HINT =
    "用户手动接管后交回 AP 时，必须先读取并依据最新页面快照重新规划，" +
        "不能继续接管前的旧步骤。" +
        "操作顺序：先 browser_open 打开并看返回的输入框/按钮清单，" +
        "再 browser_fill 填、browser_click 点，最后 browser_read 确认结果。" +
        "通用浏览器会到前台，用户看得见可接管；登录态保留，登过一次不用重登。" +
        "若返回结果提示正文已截断，请优先调用 browser_scroll 向下滚动继续读取，不要反复 browser_open 同一网址。验证码/扫码/短信码模型过不了，要让用户打开浏览器手动完成后再继续。"

class BrowserOpenTool : Tool {
    override val name = "打开网页并读"
    override val nameEn = "browser_open"
    override val description =
        "在通用浏览器打开网址并返回页面文字、链接、输入框、按钮清单。$SEQ_HINT"
    override val paramsSchema =
        """{"type":"object","properties":{"url":{"type":"string","description":"http/https 网址"}},"required":["url"]}"""
    override val risk: Risk get() = Risk.CONFIRM

    private fun urlOf(text: String): String {
        val p = BrowserAutomationTools.params(text)
        if (p != null) {
            val direct = p.optString("url").trim()
            if (direct.isNotEmpty()) return direct
            // url 在 text/query 里也认，不报还没说网址
            for (k in listOf("text", "query", "input")) {
                val m = cachedRegexBrowserAutomationTools1
                    .find(p.optString(k))
                if (m != null) return m.value
                    .trimEnd('。', '，', '；', ')', '）')
            }
            return ""
        }
        val m = cachedRegexBrowserAutomationTools1
            .find(stripPaymentMarker(text)) ?: return ""
        return m.value.trimEnd('。', '，', '；', ')', '）')
    }

    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.length > 300) return false
        if (listOf("怎么", "为什么", "如何", "能不能").any { it in s }) return false
        val hasBrowser = listOf("浏览器", "网页").any { it in s }
        return hasBrowser && urlOf(s).isNotEmpty() &&
            listOf("打开", "去", "访问", "进").any { it in s }
    }

    override fun describe(text: String): String {
        val u = urlOf(text)
        return if (u.isEmpty()) "在通用浏览器打开网页"
        else "在通用浏览器打开 " + BrowserAutomation.redactUrl(u)
    }

    override fun run(ctx: Context, text: String): ToolResult {
        BrowserAutomationTools.paymentRefusal(nameEn, text)?.let { return it }
        val url = urlOf(text)
        if (url.isEmpty())
            return ToolResult(false, "没打开：还没说打开哪个网址，告诉我网址就行")
        val out = BrowserAutomation.execute(ctx, "open", url = url)
        return ToolResult(out.ok, out.text)
    }
}

class BrowserReadTool : Tool {
    override val name = "读当前网页"
    override val nameEn = "browser_read"
    override val description =
        "读通用浏览器当前页面：文字、链接、输入框、按钮清单，不重新打开。" +
            "点完/填完/用户手动登录后用它确认现在到哪一步了"
    override val paramsSchema =
        """{"type":"object","properties":{}}"""
    override val risk: Risk get() = Risk.SAFE

    override fun match(text: String): Boolean = text.trim() in listOf(
        "读当前网页", "当前网页有什么", "网页上有什么", "看看当前网页",
        "读一下当前网页", "当前网页", "网页现在是什么")

    override fun describe(text: String) = "读通用浏览器当前网页"

    override fun run(ctx: Context, text: String): ToolResult {
        val out = BrowserAutomation.execute(ctx, "read")
        return ToolResult(out.ok, out.text)
    }
}

class BrowserClickTool : Tool {
    override val name = "点击网页"
    override val nameEn = "browser_click"
    override val description =
        "在通用浏览器当前页面按文字或 CSS 选择器点击按钮/链接，" +
            "点完返回新页面清单。重名按钮会明说并给出选择器，改用 selector 再点"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"按钮/链接上的文字，如 登录"},"selector":{"type":"string","description":"CSS 选择器，与 text 二选一"}},"required":[]}"""
    override val risk: Risk get() = Risk.CONFIRM

    private fun targetOf(text: String): Pair<String, String> {
        val p = BrowserAutomationTools.params(text)
        if (p != null) return p.optString("text").trim() to
            p.optString("selector").trim()
        val m = cachedRegexBrowserAutomationTools2
            .find(stripPaymentMarker(text)) ?: return "" to ""
        return m.groupValues[1].trim().trim('「', '」', '"', '。') to ""
    }

    override fun match(text: String): Boolean {
        val s = text.trim()
        return s.length <= 80 && targetOf(s).first.isNotEmpty() &&
            listOf("怎么", "为什么", "如何").none { it in s } &&
            !com.xlm.aperiolite.core.DirectRouter.isNegated(s)
    }

    override fun describe(text: String): String {
        val (t, sel) = targetOf(text)
        return when {
            t.isNotEmpty() -> "在网页里点击「$t」"
            sel.isNotEmpty() -> "在网页里点击选择器 $sel"
            else -> "在网页里点击"
        }
    }

    override fun run(ctx: Context, text: String): ToolResult {
        BrowserAutomationTools.paymentRefusal(nameEn, text)
            ?.let { return it }
        val (t, sel) = targetOf(text)
        if (t.isEmpty() && sel.isEmpty())
            return ToolResult(false, "没点：还没说点哪个，告诉我按钮或链接上的字就行")
        val out = BrowserAutomation.execute(ctx, "click",
            targetText = t, selector = sel)
        return ToolResult(out.ok, out.text)
    }
}

class BrowserFillTool : Tool {
    override val name = "填网页表单"
    override val nameEn = "browser_fill"
    override val description =
        "在通用浏览器当前页面填输入框：field 是输入框提示词/标签（如 账号、密码），" +
            "或用 selector 指定。填密码必须 sensitive=true（不落盘不回显）；" +
            "submit=true 填完直接提交表单。填完返回页面清单确认"
    override val paramsSchema =
        """{"type":"object","properties":{"field":{"type":"string","description":"输入框提示词/标签"},"selector":{"type":"string","description":"CSS 选择器，与 field 二选一"},"value":{"type":"string","description":"要填的内容"},"sensitive":{"type":"boolean","description":"密码等敏感内容填 true"},"submit":{"type":"boolean","description":"填完是否直接提交"}},"required":["value"]}"""
    override val risk: Risk get() = Risk.CONFIRM

    /** 返回 (字段, 选择器, 值, 敏感, 提交)。用户原话：网页填写 账号：xxx */
    private fun parse(text: String): List<Any> {
        val p = BrowserAutomationTools.params(text)
        if (p != null) {
            val field = p.optString("field").trim()
            return listOf(field, p.optString("selector").trim(),
                p.optString("value"),
                BrowserAutomationTools.isSensitiveField(
                    field, p.optBoolean("sensitive")),
                p.optBoolean("submit"))
        }
        val m = cachedRegexBrowserAutomationTools3
            .find(stripPaymentMarker(text))
            ?: return listOf("", "", "", false, false)
        val field = m.groupValues[1].trim()
        return listOf(field, "", m.groupValues[2].trim(),
            BrowserAutomationTools.isSensitiveField(field, false), false)
    }

    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.length > 300) return false
        if (com.xlm.aperiolite.core.DirectRouter.isNegated(s))
            return false
        val parsed = parse(s)
        return (parsed[0] as String).isNotEmpty() &&
            (parsed[2] as String).isNotEmpty()
    }

    override fun describe(text: String): String {
        val parsed = parse(text)
        val field = parsed[0] as String
        val sensitive = parsed[3] as Boolean
        return when {
            field.isNotEmpty() && sensitive ->
                "在网页里填写「$field」（内容不回显）"
            field.isNotEmpty() -> "在网页里填写「$field」"
            else -> BrowserAutomationTools.safeDescribe(text, "在网页里填表")
        }
    }

    override fun run(ctx: Context, text: String): ToolResult {
        BrowserAutomationTools.paymentRefusal(nameEn, text)
            ?.let { return it }
        val parsed = parse(text)
        val field = parsed[0] as String
        val selector = parsed[1] as String
        val value = parsed[2] as String
        if (field.isEmpty() && selector.isEmpty())
            return ToolResult(false, "没填：还没说填哪个输入框，告诉我是哪个框就行")
        if (value.isEmpty())
            return ToolResult(false, "还差要填的内容，告诉我填什么就行，未填写")
        val out = BrowserAutomation.execute(ctx, "fill",
            targetText = field, selector = selector, value = value,
            sensitive = parsed[3] as Boolean, submit = parsed[4] as Boolean)
        return ToolResult(out.ok, out.text)
    }
}

class BrowserScrollTool : Tool {
    override val name = "滚动网页"
    override val nameEn = "browser_scroll"
    override val description =
        "在通用浏览器当前页面滚动：direction 为 down/up/top/bottom，" +
            "amount 为像素（不给滚一屏）。滚完返回页面清单（懒加载内容会出现）"
    override val paramsSchema =
        """{"type":"object","properties":{"direction":{"type":"string","enum":["down","up","top","bottom"]},"amount":{"type":"integer","description":"像素，可选"}},"required":["direction"]}"""
    override val risk: Risk get() = Risk.SAFE

    private fun dirOf(text: String): Pair<String, Int> {
        val p = BrowserAutomationTools.params(text)
        if (p != null) {
            val rawDir = p.optString("direction").trim()
                .lowercase()
            val norm = when (rawDir) {
                "down", "scroll_down", "向下", "向下滚动",
                "下滑", "下滚" -> "down"
                "up", "scroll_up", "向上", "向上滚动",
                "上滑", "上滚" -> "up"
                "top", "顶部", "最上" -> "top"
                "bottom", "底部", "最下" -> "bottom"
                else -> ""
            }
            if (norm.isNotEmpty())
                return norm to p.optInt("amount", 0)
            // direction 缺失从 text 判断，不默认向下办反
            val t = listOf("text", "query", "input")
                .joinToString(" ") { p.optString(it) }
            val inferred = when {
                listOf("顶部", "最上", "回到顶")
                    .any { it in t } -> "top"
                listOf("底部", "最下", "到底")
                    .any { it in t } -> "bottom"
                listOf("向上", "上滚", "往上", "上滑")
                    .any { it in t } -> "up"
                listOf("向下", "下滚", "往下", "下滑")
                    .any { it in t } -> "down"
                else -> ""
            }
            return inferred to p.optInt("amount", 0)
        }
        val s = text.trim()
        val dir = when {
            listOf("顶部", "最上", "回到顶").any { it in s } -> "top"
            listOf("底部", "最下", "到底").any { it in s } -> "bottom"
            listOf("向上", "上滚", "往上").any { it in s } -> "up"
            else -> "down"
        }
        return dir to 0
    }

    override fun match(text: String): Boolean {
        val s = text.trim()
        return s.length <= 40 && "网页" in s &&
            listOf("滚动", "下滚", "上滚", "向下", "向上", "到底部", "到顶部")
                .any { it in s }
    }

    override fun describe(text: String): String =
        "在网页里" + when (dirOf(text).first) {
            "up" -> "向上滚动"; "top" -> "滚到顶部"
            "bottom" -> "滚到底部"; else -> "向下滚动"
        }

    override fun run(ctx: Context, text: String): ToolResult {
        val (dir, amount) = dirOf(text)
        if (dir !in listOf("down", "up", "top", "bottom"))
            return ToolResult(false, "滚动方向只认 down/up/top/bottom，未滚动")
        val out = BrowserAutomation.execute(ctx, "scroll",
            direction = dir, amount = amount.coerceIn(0, 20000))
        return ToolResult(out.ok, out.text)
    }
}

class BrowserStepsTool : Tool {
    override val name = "网页多步操作"
    override val nameEn = "browser_steps"
    override val description =
        "在通用浏览器连做多步（步数不限，防失控顶 " +
            BrowserAutomation.MAX_STEPS + " 步）：steps 每步 {action:open/read/click/" +
            "fill/scroll/back/reload, url, text, selector, field, value, " +
            "sensitive, submit, direction, amount}。如登录：open 登录页→fill 账号→" +
            "fill 密码(sensitive=true)→click 登录。逐件回执，" +
            "任一步失败停下明说停在哪步、前面成了几步。" + SEQ_HINT
    override val paramsSchema =
        """{"type":"object","properties":{"steps":{"type":"array","items":{"type":"object","properties":{"action":{"type":"string"},"url":{"type":"string"},"text":{"type":"string"},"selector":{"type":"string"},"field":{"type":"string"},"value":{"type":"string"},"sensitive":{"type":"boolean"},"submit":{"type":"boolean"},"direction":{"type":"string"},"amount":{"type":"integer","description":"scroll像素，可选"}},"required":["action"]}}},"required":["steps"]}"""
    override val risk: Risk get() = Risk.CONFIRM

    override fun match(text: String): Boolean =
        text.trim().startsWith("网页多步")

    override fun describe(text: String) = "在网页里连做多步（内容不回显）"

    override fun run(ctx: Context, text: String): ToolResult {
        BrowserAutomationTools.paymentRefusal(nameEn, text)
            ?.let { return it }
        val p = BrowserAutomationTools.params(
            text.trim().removePrefix("网页多步").trim())
            ?: return ToolResult(false,
                "多步操作要给步骤清单，如 {\"steps\":[{\"action\":\"open\",\"url\":\"…\"}]}")
        val steps: JSONArray = p.optJSONArray("steps")
            ?: return ToolResult(false, "没给 steps 步骤清单，没办成")
        val out = BrowserAutomation.executeSteps(ctx, steps)
        return ToolResult(out.ok, out.text)
    }
}
