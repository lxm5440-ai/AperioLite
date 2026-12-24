package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.SafeWebView

import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.SharedHttp

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.LogRedact
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexCodePlugins1 by lazy { Regex("""[\s'"`+]""") }
private val cachedRegexCodePlugins2 by lazy { Regex("""\\(?:x([0-9a-fA-F]{2})|u([0-9a-fA-F]{4}))""") }
private val cachedRegexCodePlugins3 by lazy { Regex("""(globalThis|window|self|this)\s*\[""") }
private val cachedRegexCodePlugins4 by lazy { Regex("""constructor\s*(?:\.|\[)""") }
private val cachedRegexCodePlugins5 by lazy { Regex("""constructor""") }
private val cachedRegexCodePlugins6 by lazy { Regex("""host\s*\.\s*(log|now|openApp|setReminder|httpGet|readFile|writeFile|readSharedFile|writeSharedFile)\b""") }
private val cachedRegexCodePlugins7 by lazy { Regex("""host\s*\[\s*['"](log|now|openApp|setReminder|httpGet|readFile|writeFile|readSharedFile|writeSharedFile)['"]\s*]""") }
private val cachedRegexCodePlugins8 by lazy { Regex("""^\d+(\.\d+){0,3}([+-][0-9A-Za-z.-]+)?$""") }
private val cachedRegexCodePlugins9 by lazy { Regex("""^[A-Za-z0-9._-]+$""") }
private val cachedRegexCodePlugins10 by lazy { Regex("""function\s+run\s*\(""") }
private val cachedRegexCodePlugins11 by lazy { Regex("""\beval\s*\(""") }
private val cachedRegexCodePlugins12 by lazy { Regex("""new\s+Function\s*\(""") }
private val cachedRegexCodePlugins13 by lazy { Regex("""while\s*\(\s*true\s*\)|for\s*\(\s*;\s*;""") }
private val cachedRegexCodePlugins14 by lazy { Regex("""(?i)(api[_-]?key|secret|token|password)\s*[:=]\s*['"][^'"]{8,}['"]""") }
private val cachedRegexCodePlugins15 by lazy { Regex("""(?m)^\s*//\s*@name\s+""") }
private val cachedRegexCodePlugins16 by lazy { Regex("""(?i)TODO|FIXME|占位|待补""") }
private val cachedRegexCodePlugins17 by lazy { Regex("""^//\s*@(name|version|description|match|permissions)\b""") }
private val cachedRegexCodePlugins18 by lazy { Regex("""\s+""") }
private val cachedRegexCodePlugins19 by lazy { Regex("""(?m)^(\s*//\s*@permissions\s+).+$""") }
private val cachedRegexCodePlugins20 by lazy { Regex("[^A-Za-z0-9._-]") }
private val cachedRegexCodePlugins21 by lazy { Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,59}\\.json") }
private val cachedRegexCodePlugins22 by lazy { Regex("\\[shared:([a-z-]+)]") }

/**
 * 用户代码插件（真代码，不是固定回复）：
 * 兼容 AP1 ToolPkg 的基本思路——manifest.json 清单 + main.js 入口，
 * 入口用 exports.run(params, host) 返回结果；单个 .js 也可直接导入，
 * 头部注释可写 @name/@version/@description/@match。
 * AP1 高级 ToolPkg 接口（ToolPkg.register 等注册子包/UI/WASM）本机暂不兼容，
 * 导入时明说未添加，不假装能跑。
 * 执行引擎：系统自带 WebView 的 JS 引擎（隐藏页面），不加依赖、不增包体积；
 * 页面禁文件/内容访问、禁页面自身联网，脚本只能走受限 host 接口。
 * 生态闭环：模板库 TEMPLATES、权限声明 @permissions 与风险分级
 * riskReport、自检 selfCheck、导出 exportJson/exportJs/
 * exportToolPkgBytes/exportAllJson（均可导回）、查重导入
 * parseImportedChecked/parseImportedMany。
 */
data class CodePlugin(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val source: String = "粘贴代码",
    val description: String = "",
    val matchWords: List<String> = emptyList(),
    val code: String
)

/** 示例模板：真 JS，可直接新建后测试运行，不是固定回复。 */
data class PluginTemplate(
    val id: String,
    val title: String,
    val description: String,
    val matchWords: List<String>,
    val code: String
)

/**
 * 权限风险分级：declared 是代码头 @permissions / 清单声明的，
 * detected 是代码里实际调用 host.* 扫出来的。两者对不上会明说。
 */
data class PluginRiskReport(
    val level: String,
    val declared: List<String>,
    val detected: List<String>,
    val undeclared: List<String>,
    val unusedDeclared: List<String>,
    val warnings: List<String>,
    val summary: String
)

/** 插件自检：errors 非空即不该保存/导入；warnings 是风险提示。 */
data class PluginSelfCheck(
    val ok: Boolean,
    val errors: List<String>,
    val warnings: List<String>,
    val risk: PluginRiskReport,
    val summary: String
)

/** 带查重/版本/风险信息的导入结果；旧 parseImported 仍可用。 */
data class PluginImportOutcome(
    val plugin: CodePlugin?,
    val error: String,
    val warnings: List<String> = emptyList(),
    val risk: PluginRiskReport? = null,
    val isUpdate: Boolean = false,
    val versionNote: String = ""
)

/** 批量导入（如导出的全部插件 JSON 数组）结果：逐个明说成败。 */
data class PluginImportManyOutcome(
    val plugins: List<CodePlugin>,
    val errors: List<String>,
    val warnings: List<String> = emptyList()
)

object CodePluginStore {
    const val MAX_CODE_CHARS = 200_000
    const val MAX_PLUGINS = 50
    const val EXPORT_FORMAT = "aperio-code-plugin"
    const val EXPORT_FORMAT_VERSION = 1

    /** 脚本能声明/用到的全部宿主权限（编号 -> 中文名），别的一律未知。 */
    val KNOWN_PERMISSIONS: Map<String, String> = linkedMapOf(
        "log" to "写日志",
        "now" to "读当前时间",
        "read_file" to "读脚本自己的文件",
        "open_app" to "打开应用",
        "set_reminder" to "设提醒",
        "write_file" to "写脚本自己的文件",
        "read_shared_file" to "读下载文件夹里的共享文件",
        "write_shared_file" to "写下载文件夹里的共享文件",
        "http_get" to "联网读取 https 网页"
    )
    private val PERMISSION_ALIASES = mapOf(
        "openapp" to "open_app", "open" to "open_app",
        "setreminder" to "set_reminder", "reminder" to "set_reminder",
        "httpget" to "http_get", "http" to "http_get",
        "network" to "http_get", "internet" to "http_get",
        "readfile" to "read_file", "file_read" to "read_file",
        "writefile" to "write_file", "file_write" to "write_file",
        "readsharedfile" to "read_shared_file",
        "writesharedfile" to "write_shared_file",
        "time" to "now", "date" to "now"
    )
    private val HOST_METHOD_TO_PERMISSION = mapOf(
        "log" to "log", "now" to "now", "openApp" to "open_app",
        "setReminder" to "set_reminder", "httpGet" to "http_get",
        "readFile" to "read_file", "writeFile" to "write_file",
        "readSharedFile" to "read_shared_file",
        "writeSharedFile" to "write_shared_file"
    )
    /** 中高风险权限：没声明就用，导入/自检必须明说。 */
    private val SENSITIVE_PERMISSIONS = setOf(
        "read_file", "open_app", "set_reminder", "write_file",
        "read_shared_file", "write_shared_file", "http_get")
    // 通用词触发词：日常一句话里到处都是，拿它直达必误触发。
    // 自检警告 + 运行时不直达（只能说「运行插件名」或模型调用）。
    private val GENERIC_MATCH_WORDS = setOf(
        "打开", "运行", "执行", "你好", "帮我", "时间", "提醒",
        "看看", "一下", "搜索", "查一下", "删除", "发送", "文件",
        "天气", "电量", "翻译", "播放", "暂停", "继续", "设置",
        "应用", "手机", "电脑", "今天", "明天", "现在", "什么",
        "怎么", "为什么", "请", "谢谢", "好的", "可以", "取消",
        "确认", "关闭", "开启", "启动", "查看", "检查", "记录",
        "笔记", "待办", "音乐", "照片", "图片", "视频", "新闻",
        "电话", "短信", "导航", "计算", "生成", "创建", "新建",
        "添加", "保存", "导出", "导入", "拍照", "打卡", "下一首",
        "上一首", "音量", "亮度", "截屏", "截图", "画", "记一下")

    fun isGenericMatchWord(word: String): Boolean =
        word.trim() in GENERIC_MATCH_WORDS

    /**
     * 直摸宿主桥的混淆写法静态识别：AP2Host 明文、拆字拼接
     * （'AP2'+'Host'）、转义写法、
     * globalThis/window/self/this 取桥、constructor.constructor
     * 拿 Function、eval/Function 动态拼。运行时还会删掉全局桥，
     * 这里先在导入/自检/校验时明说拒绝，尽量堵在门外。
     */
    fun touchesBridgeObfuscated(code: String): Boolean {
        if ("AP2Host" in code) return true
        // 去掉引号/加号/空白/反引号后拼起来的桥名
        val squashed = code.replace(cachedRegexCodePlugins1, "")
        if ("AP2Host" in squashed) return true
        // 转义写法解一层再看
        val unescaped = cachedRegexCodePlugins2
            .replace(code) { m ->
                val hex = m.groupValues[1].ifEmpty { m.groupValues[2] }
                hex.toIntOrNull(16)?.toChar()?.toString() ?: ""
            }.replace(cachedRegexCodePlugins1, "")
        if ("AP2Host" in unescaped) return true
        if (cachedRegexCodePlugins3
                .containsMatchIn(code)) return true
        if (cachedRegexCodePlugins4.containsMatchIn(code) &&
            cachedRegexCodePlugins5.findAll(code).count() >= 2)
            return true
        if ("__proto__" in code &&
            listOf("constructor", "globalThis", "window", "AP2")
                .any { it in code }) return true
        return false
    }

    fun permissionLabel(id: String): String = KNOWN_PERMISSIONS[id] ?: id

    /** 归一化一个权限名；未知返回 null（调用方明说，不默默丢）。 */
    fun normalizePermission(raw: String): String? {
        val k = raw.trim().lowercase().replace("-", "_").replace(" ", "_")
        if (k in KNOWN_PERMISSIONS) return k
        return PERMISSION_ALIASES[k] ?: PERMISSION_ALIASES[k.replace("_", "")]
    }

    private fun sortPermissions(ids: Collection<String>): List<String> =
        KNOWN_PERMISSIONS.keys.filter { it in ids }

    /** 代码里实际调用的 host.* 权限（静态扫描，只读不执行）。 */
    fun detectedPermissions(code: String): List<String> {
        val found = mutableSetOf<String>()
        cachedRegexCodePlugins6
            .findAll(code).forEach {
                HOST_METHOD_TO_PERMISSION[it.groupValues[1]]?.let(found::add)
            }
        cachedRegexCodePlugins7
            .findAll(code).forEach {
                HOST_METHOD_TO_PERMISSION[it.groupValues[1]]?.let(found::add)
            }
        // 拼接混淆：host['http'+'Get'] 去引号加号空白后也能认
        val squashed = code.replace(cachedRegexCodePlugins1, "")
        for ((method, perm) in HOST_METHOD_TO_PERMISSION) {
            if ("host[$method]" in squashed ||
                "host.$method" in squashed) found += perm
        }
        return sortPermissions(found)
    }

    /** 代码头 // @permissions 声明的权限（已归一化，未知的单独报）。 */
    fun declaredPermissions(code: String): List<String> =
        sortPermissions(parsePermissionList(meta(code, "permissions")).first)

    fun unknownDeclaredPermissions(code: String): List<String> =
        parsePermissionList(meta(code, "permissions")).second

    fun hasPermissionDeclaration(code: String): Boolean =
        meta(code, "permissions").isNotEmpty()

    /** 扫描到的敏感调用（联网/读写文件/打开应用/设提醒等）。 */
    fun sensitiveDetected(code: String): List<String> =
        detectedPermissions(code).filter { it in SENSITIVE_PERMISSIONS }

    /** 解析权限列表文本/数组元素，返回 (已知, 未知原文)。 */
    fun parsePermissionList(raw: String): Pair<List<String>, List<String>> {
        val known = mutableSetOf<String>()
        val unknown = mutableListOf<String>()
        raw.split(",", "，", "、", ";", "；", " ", "\t")
            .map { it.trim() }.filter { it.isNotEmpty() }
            .forEach { item ->
                if (item == "none" || item == "无" || item == "不需要") {
                    return@forEach
                }
                val n = normalizePermission(item)
                if (n == null) unknown += item.take(30) else known += n
            }
        return sortPermissions(known) to unknown.distinct()
    }

    fun isValidVersion(raw: String): Boolean =
        cachedRegexCodePlugins8
            .matches(raw.trim().removePrefix("v").removePrefix("V"))

    fun normalizeVersion(raw: String): String {
        val v = raw.trim().removePrefix("v").removePrefix("V").take(20)
        return if (isValidVersion(v)) v else "1.0.0"
    }

    /** 版本比较：正数 a 更新，负数 a 更旧，0 相同。 */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String): List<Int> = normalizeVersion(v)
            .substringBefore("-").substringBefore("+")
            .split(".").map { it.toIntOrNull() ?: 0 }
        val pa = parts(a); val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    fun sha256Hex(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 触发词清洗：去重、限长限量；单字词保留但运行时不直达（防误触发）。 */
    fun sanitizeMatchWords(words: List<String>): List<String> =
        words.map { it.trim().take(40) }.filter { it.isNotEmpty() }
            .distinct().take(10)

    private fun cleanName(raw: String): String =
        raw.filter { !it.isISOControl() }.trim().take(40)

    private fun nameProblem(name: String): String? = when {
        name.isBlank() -> "脚本名字是空的"
        name.any { it.isISOControl() } -> "脚本名字里有看不见的控制字符"
        name.any { it == '/' || it == '\\' } -> "脚本名字里不能有 / 或 \\"
        else -> null
    }

    private fun idProblem(id: String): String? = when {
        id.isBlank() -> "脚本编号是空的"
        id.length > 80 -> "脚本编号太长"
        !cachedRegexCodePlugins9.matches(id) ->
            "脚本编号只能用字母、数字、点、下划线、横线"
        else -> null
    }

    fun parse(json: String): List<CodePlugin> = try {
        val arr = JSONArray(json)
        val out = mutableListOf<CodePlugin>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = fromJson(o) ?: continue
            if (out.none { it.id == p.id }) out += p
        }
        out.take(MAX_PLUGINS)
    } catch (_: Exception) { emptyList() }

    fun fromJson(o: JSONObject): CodePlugin? {
        val id = o.optString("id").trim().take(80)
        val name = cleanName(o.optString("name"))
        val code = o.optString("code")
        if (id.isEmpty() || name.isEmpty() || code.isBlank() ||
            code.length > MAX_CODE_CHARS) return null
        val match = mutableListOf<String>()
        val ma = o.optJSONArray("match")
        if (ma != null) for (i in 0 until ma.length()) {
            val w = ma.optString(i).trim().take(40)
            if (w.isNotEmpty()) match += w
        }
        // 已存数据宽容读：版本写坏了归一成 1.0.0，不丢用户脚本；
        // 导入新文件则走 checkEntry 严格校验并明说。
        return CodePlugin(
            id, name,
            normalizeVersion(o.optString("version")),
            o.optString("source").trim().take(60).ifEmpty { "粘贴代码" },
            o.optString("description").trim().take(120),
            sanitizeMatchWords(match), code
        )
    }

    fun toJson(list: List<CodePlugin>): String {
        val arr = JSONArray()
        list.take(MAX_PLUGINS).forEach { p ->
            arr.put(JSONObject()
                .put("id", p.id).put("name", p.name).put("version", p.version)
                .put("source", p.source).put("description", p.description)
                .put("match", JSONArray(p.matchWords)).put("code", p.code))
        }
        return arr.toString()
    }

    fun newId(): String = "script_" +
        System.currentTimeMillis().toString(36) + "_" +
        (0..5).map { "abcdefghijklmnopqrstuvwxyz0123456789"[
            java.security.SecureRandom().nextInt(36)] }.joinToString("")

    /** 工具英文名：由编号摘要生成，稳定且不与核心/内置重名。 */
    fun toolNameEn(id: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8))
        return "script_" + digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    val TEMPLATE: String = """
        // @name 我的脚本
        // @version 1.0.0
        // @description 返回当前时间，并处理你说的话
        // @match 我的脚本
        // @permissions log, now
        exports.run = function (params, host) {
          host.log("脚本开始运行");
          var text = (params && params.text) || "";
          return "现在是 " + host.now() + (text ? "；你说的是：" + text : "");
        };
    """.trimIndent()

    /**
     * 示例模板库：每个都是真 JS、声明了实际用到的权限，
     * 新建后点「测试运行」就能验证，可改可删。
     */
    val TEMPLATES: List<PluginTemplate> = listOf(
        PluginTemplate(
            "time-text", "时间与回话", "返回当前时间，并处理你说的话",
            listOf("我的脚本"), TEMPLATE),
        PluginTemplate(
            "word-count", "字数统计", "统计总字数、汉字、英文词和行数",
            listOf("字数统计"), """
            // @name 字数统计
            // @version 1.0.0
            // @description 统计总字数、汉字、英文词和行数
            // @match 字数统计
            // @permissions log
            exports.run = function (params, host) {
              var text = String((params && params.text) || "")
                .replace(/^.*?字数统计[:：]?\s*/, "");
              if (!text) return "把要统计的文字发给我，例如：字数统计 你好世界 hello";
              var han = (text.match(/[\u4e00-\u9fff]/g) || []).length;
              var words = (text.match(/[A-Za-z]+(?:'[A-Za-z]+)?/g) || []).length;
              var lines = text.split(/\n/).filter(function (s) {
                return s.trim().length > 0;
              }).length;
              host.log("已统计 " + text.length + " 字");
              return "共 " + text.length + " 字（汉字 " + han +
                "，英文词 " + words + "，共 " + lines + " 行）";
            };
            """.trimIndent()),
        PluginTemplate(
            "calculator", "安全计算器", "算加减乘除和括号，不用 eval",
            listOf("计算器", "计算"), """
            // @name 安全计算器
            // @version 1.0.0
            // @description 算加减乘除、括号和取余，不用 eval
            // @match 计算器, 计算
            // @permissions log
            exports.run = function (params, host) {
              var src = String((params && params.text) || "")
                .replace(/×/g, "*").replace(/÷/g, "/")
                .replace(/（/g, "(").replace(/）/g, ")")
                .replace(/，/g, ",");
              var start = src.search(/\(|-?\d/);
              var m = start < 0 ? null :
                src.slice(start).match(/^[0-9.+\-*/%()\s]+/);
              var expr = m ? m[0].replace(/\s+/g, "") : "";
              if (!expr || !/\d/.test(expr))
                return "没找到算式，例如：计算 (12+8)*3/4";
              var pos = 0;
              function peek() { return expr.charAt(pos); }
              function parseExpr() {
                var v = parseTerm();
                while (peek() === "+" || peek() === "-") {
                  var op = expr.charAt(pos++);
                  var r = parseTerm();
                  v = op === "+" ? v + r : v - r;
                }
                return v;
              }
              function parseTerm() {
                var v = parseFactor();
                while (peek() === "*" || peek() === "/" || peek() === "%") {
                  var op = expr.charAt(pos++);
                  var r = parseFactor();
                  if ((op === "/" || op === "%") && r === 0)
                    throw new Error("不能除以 0");
                  v = op === "*" ? v * r : (op === "/" ? v / r : v % r);
                }
                return v;
              }
              function parseFactor() {
                if (peek() === "-") { pos++; return -parseFactor(); }
                if (peek() === "+") { pos++; return parseFactor(); }
                if (peek() === "(") {
                  pos++;
                  var v = parseExpr();
                  if (peek() !== ")") throw new Error("括号没对上");
                  pos++;
                  return v;
                }
                var start = pos;
                while (pos < expr.length && /[0-9.]/.test(expr.charAt(pos))) pos++;
                if (start === pos) throw new Error("算式写错了");
                return parseFloat(expr.slice(start, pos));
              }
              try {
                var result = parseExpr();
                if (pos !== expr.length) throw new Error("算式后面有多余内容");
                if (!isFinite(result)) throw new Error("结果太大");
                var shown = Math.round(result * 1e10) / 1e10;
                host.log("已计算 " + expr);
                return expr + " = " + shown;
              } catch (e) {
                return "算不了：" + e.message + "（算式：" + expr + "）";
              }
            };
            """.trimIndent()),
        PluginTemplate(
            "text-clean", "文本整理", "去多余空格、转大小写、反转文字",
            listOf("文本整理"), """
            // @name 文本整理
            // @version 1.0.0
            // @description 去多余空格、转大小写、反转文字
            // @match 文本整理
            // @permissions log
            exports.run = function (params, host) {
              var text = String((params && params.text) || "")
                .replace(/^.*?文本整理[:：]?\s*/, "");
              var mode = "clean";
              if (/大写/.test(text)) mode = "upper";
              else if (/小写/.test(text)) mode = "lower";
              else if (/反转|倒过来/.test(text)) mode = "reverse";
              else if (/去空格|去掉空格/.test(text)) mode = "nospace";
              text = text.replace(/^(转)?(大写|小写|反转|倒过来|去空格|去掉空格)[:：]?\s*/, "");
              if (!text) return "把文字发给我，例如：文本整理 大写 hello world";
              var out;
              if (mode === "upper") out = text.toUpperCase();
              else if (mode === "lower") out = text.toLowerCase();
              else if (mode === "reverse") out = text.split("").reverse().join("");
              else if (mode === "nospace") out = text.replace(/\s+/g, "");
              else out = text.replace(/[ \t]+/g, " ")
                .replace(/\s+([，。！？；：、,.!?;:])/g, "${'$'}1").trim();
              host.log("文本整理完成");
              return out;
            };
            """.trimIndent()),
        PluginTemplate(
            "dice", "随机抽签", "在几个选项里随机选一个，没选项就掷骰子",
            listOf("抽签", "随机选"), """
            // @name 随机抽签
            // @version 1.0.0
            // @description 在几个选项里随机选一个，没选项就掷骰子
            // @match 抽签, 随机选
            // @permissions log
            exports.run = function (params, host) {
              var text = String((params && params.text) || "")
                .replace(/^.*?(抽签|随机选)[:：]?\s*/, "");
              var options = text.split(/[、,，\/|]/)
                .map(function (s) { return s.trim(); })
                .filter(function (s) { return s.length > 0; });
              if (options.length < 2) {
                var n = 1 + Math.floor(Math.random() * 6);
                host.log("掷骰子得到 " + n);
                return "🎲 骰子点数：" + n +
                  "（也可以这样用：抽签 苹果、香蕉、橙子）";
              }
              var pick = options[Math.floor(Math.random() * options.length)];
              host.log("从 " + options.length + " 个选项里抽中一个");
              return "抽中了：" + pick + "（共 " + options.length + " 个选项）";
            };
            """.trimIndent()),
        PluginTemplate(
            "countdown", "日期倒计时", "算到某个日期还有多少天",
            listOf("倒计时"), """
            // @name 日期倒计时
            // @version 1.0.0
            // @description 算到某个日期还有多少天
            // @match 倒计时
            // @permissions now, log
            exports.run = function (params, host) {
              var text = String((params && params.text) || "");
              var y = null, mo = null, d = null;
              var m1 = text.match(/(\d{4})[-年\/](\d{1,2})[-月\/](\d{1,2})/);
              var m2 = text.match(/(\d{1,2})月(\d{1,2})[日号]/);
              if (m1) { y = +m1[1]; mo = +m1[2]; d = +m1[3]; }
              else if (m2) { mo = +m2[1]; d = +m2[2]; }
              if (!mo || !d) return "告诉我日期，例如：倒计时 2027-01-01 或 倒计时 10月1日";
              var today = new Date();
              today.setHours(0, 0, 0, 0);
              var target = new Date(y || today.getFullYear(), mo - 1, d);
              if (!y && target < today)
                target = new Date(today.getFullYear() + 1, mo - 1, d);
              if (target.getMonth() !== mo - 1 || target.getDate() !== d)
                return "这个日期不存在，请检查月和日";
              var days = Math.round((target - today) / 86400000);
              var label = target.getFullYear() + "年" + mo + "月" + d + "日";
              host.log("倒计时目标 " + label);
              if (days > 0) return "距离 " + label + " 还有 " + days + " 天";
              if (days === 0) return label + " 就是今天";
              return label + " 已经过去 " + (-days) + " 天了";
            };
            """.trimIndent()),
        PluginTemplate(
            "note-file", "记事本", "把一句话存进脚本自己的文件，随时查看",
            listOf("记事本", "记一笔", "查看笔记"), """
            // @name 记事本
            // @version 1.0.0
            // @description 把一句话存进脚本自己的文件，随时查看
            // @match 记事本, 记一笔, 查看笔记
            // @permissions log, now, read_file, write_file
            exports.run = function (params, host) {
              var text = String((params && params.text) || "");
              if (/查看笔记|看笔记|记事本${'$'}/.test(text.trim())) {
                var old = host.readFile("notes.txt");
                if (!old.ok) return "还没有笔记。用「记一笔 买牛奶」记第一条";
                return "你的笔记：\n" + old.text;
              }
              var line = text.replace(/^.*?(记一笔|记事本)[:：]?\s*/, "").trim();
              if (!line) return "要记什么？例如：记一笔 明天带身份证";
              var prev = host.readFile("notes.txt");
              var body = (prev.ok ? prev.text.replace(/\n${'$'}/, "") + "\n" : "") +
                host.now() + " " + line;
              var w = host.writeFile("notes.txt", body);
              if (!w.ok) return "没记上：" + w.text;
              host.log("已记一笔");
              return "记好了：" + line + "（说「查看笔记」能看全部）";
            };
            """.trimIndent()),
        PluginTemplate(
            "reminder-helper", "快速提醒", "把你说的时间和事情设成提醒",
            listOf("快速提醒"), """
            // @name 快速提醒
            // @version 1.0.0
            // @description 把你说的时间和事情设成提醒
            // @match 快速提醒
            // @permissions log, set_reminder
            exports.run = function (params, host) {
              var text = String((params && params.text) || "")
                .replace(/^.*?快速提醒[:：]?\s*/, "").trim();
              if (!text) return "告诉我时间和事情，例如：快速提醒 明天早上8点开会";
              var r = host.setReminder(text);
              host.log("提醒设置结果：" + (r.ok ? "成功" : "失败"));
              return r.text;
            };
            """.trimIndent()),
        PluginTemplate(
            "web-title", "网页标题", "读取一个 https 网页的标题",
            listOf("网页标题"), """
            // @name 网页标题
            // @version 1.0.0
            // @description 读取一个 https 网页的标题
            // @match 网页标题
            // @permissions log, http_get
            exports.run = function (params, host) {
              var text = String((params && params.text) || "");
              var m = text.match(/https:\/\/[^\s，。；]+/);
              if (!m) return "把 https 网址发给我，例如：网页标题 https://example.com";
              var r = host.httpGet(m[0]);
              if (!r.ok) return "读不到这个网页：" + r.text;
              var t = r.text.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
              host.log("已读取网页");
              if (!t) return "网页读到了，但里面没有标题";
              var title = t[1].replace(/<[^>]+>/g, "")
                .replace(/&amp;/g, "&").replace(/&lt;/g, "<")
                .replace(/&gt;/g, ">").replace(/&quot;/g, '"')
                .replace(/\s+/g, " ").trim();
              return "网页标题：" + (title || "（空标题）");
            };
            """.trimIndent())
    )

    fun templateById(id: String): PluginTemplate? =
        TEMPLATES.firstOrNull { it.id == id }

    /** 旧固定回复插件转成真实 JS 代码，用户可看可改可删，不丢内容。 */
    fun legacyToCode(id: String, name: String, keyword: String, reply: String): CodePlugin {
        val code = "// 由旧插件转成代码，可直接改。\n" +
            "// @name " + name.replace("\n", " ") + "\n" +
            "// @match " + keyword.replace("\n", " ") + "\n" +
            "// @permissions log\n" +
            "exports.run = function (params, host) {\n" +
            "  host.log(\"旧插件已转代码运行\");\n" +
            "  return " + JSONObject.quote(reply) + ";\n" +
            "};\n"
        return CodePlugin(id, name, "1.0.0", "旧插件转代码",
            "由旧插件转成代码，可查看/编辑", listOf(keyword), code)
    }

    private fun meta(code: String, key: String): String {
        val m = Regex("""(?m)^\s*//\s*@""" + key + """\s+(.+)$""").find(code)
        return m?.groupValues?.get(1)?.trim().orEmpty()
    }

    private fun localized(v: Any?): String = when (v) {
        is String -> v.trim()
        is JSONObject -> listOf("zh-CN", "zh", "default", "en")
            .firstNotNullOfOrNull { v.optString(it).trim().ifEmpty { null } }
            ?: ""
        else -> ""
    }

    private fun looksAdvancedToolPkg(code: String): Boolean =
        listOf("ToolPkg.", "registerPackage", "registerToolPkg", "composeDsl",
            "wasm.open").any { it in code }

    private fun hasRunEntry(code: String): Boolean =
        "exports.run" in code || "module.exports" in code ||
            cachedRegexCodePlugins10.containsMatchIn(code)

    /**
     * 权限风险分级（静态扫描，不执行代码）：
     * 低=只写日志/读时间；中=打开应用/设提醒/读脚本文件；
     * 高=联网+写文件、eval、直摸宿主桥等。确认框和自检都用它。
     */
    fun riskReport(code: String, extraDeclared: List<String> = emptyList()):
        PluginRiskReport {
        val declared = sortPermissions(
            declaredPermissions(code) + extraDeclared)
        val detected = detectedPermissions(code)
        val undeclared = detected.filter { it !in declared }
        val unused = declared.filter { it !in detected }
        val warnings = mutableListOf<String>()
        val touchesBridge = touchesBridgeObfuscated(code) ||
            "globalThis" in code
        if (touchesBridge)
            warnings += "代码直摸宿主桥（AP2Host/globalThis），不允许，会被拒绝"
        if (cachedRegexCodePlugins11.containsMatchIn(code) ||
            cachedRegexCodePlugins12.containsMatchIn(code))
            warnings += "用了 eval/Function 动态执行，风险高，确认来源可信再运行"
        if (listOf("fetch(", "XMLHttpRequest", "WebSocket", "EventSource",
                "sendBeacon").any { it in code })
            warnings += "代码想自己联网（页面联网已被禁），联网请用 host.httpGet"
        if (listOf("document.cookie", "localStorage", "sessionStorage",
                "indexedDB").any { it in code })
            warnings += "代码想读页面存储（已禁用），读不到东西"
        if (cachedRegexCodePlugins13
                .containsMatchIn(code))
            warnings += "有无限循环写法，可能跑满超时被停掉"
        if ("setInterval" in code)
            warnings += "用了 setInterval 定时器，脚本返回后页面就销毁，不会持续跑"
        if ("http://" in code)
            warnings += "代码里有 http 明文地址，host.httpGet 只允许 https"
        if (cachedRegexCodePlugins14
                .containsMatchIn(code))
            warnings += "代码里疑似写死了密钥/令牌，导出或分享前先删掉"
        val sensitiveUndeclared =
            undeclared.filter { it in SENSITIVE_PERMISSIONS }
        if (!hasPermissionDeclaration(code) && extraDeclared.isEmpty() &&
            detected.isNotEmpty())
            warnings += "没声明 @permissions，实际用到：" +
                detected.joinToString("、") { permissionLabel(it) }
        else if (sensitiveUndeclared.isNotEmpty())
            warnings += "用了没声明的权限：" +
                sensitiveUndeclared.joinToString("、") { permissionLabel(it) }
        if (unused.isNotEmpty())
            warnings += "声明了但没用到的权限：" +
                unused.joinToString("、") { permissionLabel(it) }
        val unknown = unknownDeclaredPermissions(code)
        if (unknown.isNotEmpty())
            warnings += "声明了未知权限（会被拒绝）：" + unknown.joinToString("、")
        val level = when {
            touchesBridge ||
                ("http_get" in detected && "write_file" in detected) ||
                cachedRegexCodePlugins11.containsMatchIn(code) -> "高"
            detected.any { it in SENSITIVE_PERMISSIONS } -> "中"
            else -> "低"
        }
        val summary = "风险" + level + " · 用到：" +
            (if (detected.isEmpty()) "无宿主权限"
             else detected.joinToString("、") { permissionLabel(it) }) +
            if (undeclared.isEmpty()) "" else
                "；未声明：" + undeclared.joinToString("、") {
                    permissionLabel(it) }
        return PluginRiskReport(level, declared, detected, undeclared,
            unused, warnings, summary)
    }

    fun riskReport(plugin: CodePlugin): PluginRiskReport =
        riskReport(plugin.code)

    /**
     * 插件自检：保存/导入前查名字、版本、入口、重名、触发词冲突、
     * 权限声明与实际调用是否对得上。只查不执行、不改数据。
     */
    fun selfCheck(plugin: CodePlugin,
                  existing: List<CodePlugin> = emptyList()):
        PluginSelfCheck {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        nameProblem(plugin.name)?.let(errors::add)
        idProblem(plugin.id)?.let(errors::add)
        if (!isValidVersion(plugin.version))
            errors += "版本号「" + plugin.version.take(20) +
                "」格式不对，应像 1.0.0"
        when {
            plugin.code.isBlank() -> errors += "代码是空的"
            plugin.code.length > MAX_CODE_CHARS ->
                errors += "代码超过 20 万字"
        }
        if (looksAdvancedToolPkg(plugin.code))
            errors += "这个插件是旧版 Aperio 的格式，现在这个版本装不了；找它的 AP 版新包，或转成新版脚本格式"
        if (plugin.code.isNotBlank() && !hasRunEntry(plugin.code))
            errors += "代码里没有新版脚本入口，旧版格式装不了"
        if (touchesBridgeObfuscated(plugin.code))
            errors += "代码直摸宿主桥 AP2Host（含拼接/转义混淆），不允许，请用 host 接口"
        val risk = riskReport(plugin)
        // 强制声明（ToolGuard）：没写 @permissions 不许保存，
        // 不再自动按实际调用补——声明是作者对权限的承诺，
        // 自动补等于没人核对过。没用宿主能力就写 none。
        if (!hasPermissionDeclaration(plugin.code))
            errors += "没声明 @permissions：在代码头写 " +
                "// @permissions " +
                (if (risk.detected.isEmpty()) "none"
                 else risk.detected.joinToString(", ")) +
                "（按实际用到的宿主能力核对后写）"
        if (unknownDeclaredPermissions(plugin.code).isNotEmpty())
            errors += "声明了未知权限：" +
                unknownDeclaredPermissions(plugin.code).joinToString("、")
        val sameName = existing.firstOrNull {
            it.name == plugin.name && it.id != plugin.id }
        if (sameName != null)
            errors += "已有同名脚本「" + plugin.name + "」，换个名字"
        val sameId = existing.firstOrNull { it.id == plugin.id }
        if (sameId != null && sameId.name != plugin.name)
            warnings += "编号与已有脚本「" + sameId.name +
                "」相同，保存会覆盖它"
        if (sameId != null &&
            compareVersions(plugin.version, sameId.version) < 0)
            warnings += "版本比已装的 " + sameId.version +
                " 还旧，保存等于降级"
        val matchWords = sanitizeMatchWords(plugin.matchWords)
        if (matchWords.isEmpty())
            warnings += "没设触发词，只能说「运行" + plugin.name + "」调用"
        matchWords.forEach { w ->
            if (w.length < 2)
                warnings += "触发词「" + w + "」太短，不会直达触发"
            else if (w in GENERIC_MATCH_WORDS)
                warnings += "触发词「" + w + "」太常用，容易误触发"
            val clash = existing.firstOrNull {
                it.id != plugin.id && w in it.matchWords }
            if (clash != null)
                warnings += "触发词「" + w + "」和脚本「" +
                    clash.name + "」撞了，先匹配到的先跑"
        }
        if (plugin.description.isBlank())
            warnings += "没写说明，模型和你都看不出它是干什么的"
        if (plugin.code.length > 50_000)
            warnings += "代码较大（" + plugin.code.length + " 字），启动会慢一点"
        val metaCount = cachedRegexCodePlugins15
            .findAll(plugin.code).count()
        if (metaCount > 1)
            warnings += "代码头有 " + metaCount + " 处 @name，只认第一处"
        if (cachedRegexCodePlugins16.containsMatchIn(plugin.code))
            warnings += "代码里还有 TODO/占位字样，可能没写完"
        warnings += risk.warnings
        val ok = errors.isEmpty()
        val summary = (if (ok) "自检通过" else
            "自检没过：" + errors.joinToString("；")) +
            " · " + risk.summary +
            if (warnings.isEmpty()) "" else
                " · 提醒：" + warnings.distinct().joinToString("；")
        return PluginSelfCheck(ok, errors, warnings.distinct(), risk, summary)
    }

    private fun stripLeadingMeta(code: String): String {
        val lines = code.lines()
        var i = 0
        while (i < lines.size) {
            val t = lines[i].trim()
            if (t.isEmpty() ||
                cachedRegexCodePlugins17
                    .containsMatchIn(t)) i++ else break
        }
        return lines.drop(i).joinToString("\n").trimStart('\n')
    }

    private fun metaHeader(p: CodePlugin): String {
        val perms = sortPermissions(
            declaredPermissions(p.code) + detectedPermissions(p.code))
        return "// @name " + p.name.replace("\n", " ") + "\n" +
            "// @version " + normalizeVersion(p.version) + "\n" +
            (if (p.description.isBlank()) "" else
                "// @description " + p.description.replace("\n", " ") + "\n") +
            (if (p.matchWords.isEmpty()) "" else
                "// @match " + sanitizeMatchWords(p.matchWords)
                    .joinToString(", ") + "\n") +
            "// @permissions " +
            (if (perms.isEmpty()) "none" else perms.joinToString(", ")) + "\n"
    }

    /** 导出建议文件名（保留中文，去掉路径分隔符等危险字符）。 */
    fun exportFileName(p: CodePlugin, ext: String = "json"): String {
        val safe = p.name.filter {
            it.isLetterOrDigit() || it == '-' || it == '_' || it == ' '
        }.trim().replace(cachedRegexCodePlugins18, "-").take(40)
        return (safe.ifEmpty { "code-plugin" }) + "-" +
            normalizeVersion(p.version) + "." +
            ext.trim().trimStart('.').ifEmpty { "json" }
    }

    /** 导出成单文件 .js 文本：头注释带齐声明，可直接再导入。 */
    fun exportJs(p: CodePlugin): String =
        metaHeader(p) + stripLeadingMeta(p.code).trimEnd() + "\n"

    private fun exportObject(p: CodePlugin): JSONObject {
        val perms = sortPermissions(
            declaredPermissions(p.code) + detectedPermissions(p.code))
        return JSONObject()
            .put("format", EXPORT_FORMAT)
            .put("formatVersion", EXPORT_FORMAT_VERSION)
            .put("id", p.id).put("name", p.name)
            .put("version", normalizeVersion(p.version))
            .put("description", p.description)
            .put("match", JSONArray(sanitizeMatchWords(p.matchWords)))
            .put("permissions", JSONArray(perms))
            .put("checksum", sha256Hex(p.code))
            .put("code", p.code)
    }

    /** 导出成 .json 代码包文本（含权限声明和代码校验和）。 */
    fun exportJson(p: CodePlugin): String = exportObject(p).toString(2)

    /** 导出全部插件为 JSON 数组文本，parseImportedMany 可整批导回。 */
    fun exportAllJson(list: List<CodePlugin>): String {
        val arr = JSONArray()
        list.take(MAX_PLUGINS).forEach { arr.put(exportObject(it)) }
        return arr.toString(2)
    }

    /** 导出 toolpkg 清单文本（manifest.json 内容）。 */
    fun exportManifestJson(p: CodePlugin): String {
        val perms = sortPermissions(
            declaredPermissions(p.code) + detectedPermissions(p.code))
        return JSONObject()
            .put("toolpkg_id", p.id)
            .put("display_name", p.name)
            .put("version", normalizeVersion(p.version))
            .put("main", "main.js")
            .put("description", p.description)
            .put("permissions", JSONArray(perms))
            .put("checksum", sha256Hex(exportJs(p)))
            .toString(2)
    }

    /**
     * 导出成 .toolpkg 包字节（manifest.json + main.js），
     * 本机 parseImported 可直接导回。界面层负责让用户选保存位置。
     */
    fun exportToolPkgBytes(p: CodePlugin): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun entry(name: String, text: String) {
                val e = ZipEntry(name)
                e.time = 315_532_800_000L
                zip.putNextEntry(e)
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("manifest.json", exportManifestJson(p))
            entry("main.js", exportJs(p))
        }
        return out.toByteArray()
    }

    /** 严格 UTF-8 解码：坏字节明说，不用乱码凑数。 */
    private fun strictUtf8(bytes: ByteArray): String? = try {
        val body = if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()) bytes.copyOfRange(3, bytes.size)
        else bytes
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(body)).toString()
    } catch (_: Exception) { null }

    private fun declaredFromJson(o: JSONObject):
        Pair<List<String>, List<String>> {
        val arr = o.optJSONArray("permissions") ?: return emptyList<String>() to
            emptyList()
        val known = mutableSetOf<String>()
        val unknown = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val raw = arr.optString(i).trim()
            if (raw.isEmpty() || raw == "none" || raw == "无") continue
            val n = normalizePermission(raw)
            if (n == null) unknown += raw.take(30) else known += n
        }
        return sortPermissions(known) to unknown.distinct()
    }

    /**
     * 解析导入文件：按内容识别，不看后缀（下载时后缀常被改成
     * .bin/无扩展/多一截，后缀只作参考）。PK 魔数=插件包
     * （manifest.json + main.js），{ 开头=JSON 代码包，
     * [ 开头=合集（走批量），其余文本=单脚本。
     * 解析只读不执行；格式不对明说未添加。
     * 严格校验：大小、UTF-8、名字/编号/版本格式、权限声明与实际
     * host.* 调用对账、导出包校验和。没声明权限的脚本导入时自动
     * 把实际用到的权限补进代码头，编辑器里看得见，不静默放行。
     */
    fun parseImported(fileName: String, bytes: ByteArray): Pair<CodePlugin?, String> {
        if (bytes.isEmpty()) return null to "文件是空的，未添加"
        if (bytes.size > 2 * 1024 * 1024)
            return null to "文件超过 2MB，未添加"
        return try {
            if (isZipMagic(bytes)) {
                parseZip(fileName, bytes)
            } else {
                // BOM 头剥掉再认：带 BOM 的脚本代码头 @name/
                // @permissions 原先认不出，敏感声明会被误判没声明
                val text = strictUtf8(bytes)?.trimStart('\uFEFF')
                    ?: return null to "文件不是插件包也不是文本代码，未添加"
                val head = text.trimStart(' ', '\t', '\r', '\n')
                when {
                    head.startsWith("[") ->
                        null to "这是多个插件的合集文件，请用批量导入，未添加"
                    head.startsWith("{") ->
                        importJsonObject(JSONObject(text), fileName)
                    else -> {
                        val code = text
                        val name = meta(code, "name").ifEmpty {
                            fileName.substringBeforeLast(".").take(40)
                        }
                        val match = meta(code, "match")
                            .split(",", "，").map { it.trim() }
                            .filter { it.isNotEmpty() }
                        checkEntry(CodePlugin(
                            newId(), name.ifEmpty { "导入脚本" },
                            meta(code, "version").ifEmpty { "1.0.0" },
                            "导入文件 " + fileName,
                            meta(code, "description").take(120),
                            sanitizeMatchWords(match), code))
                    }
                }
            }
        } catch (_: Exception) {
            null to "文件读不懂（格式不对或已损坏），未添加"
        }
    }

    /** zip 魔数 PK\x03\x04（普通包）/PK\x05\x06（空包）/PK\x07\x08（分卷）。 */
    private fun isZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 'P'.code.toByte() &&
            bytes[1] == 'K'.code.toByte() &&
            ((bytes[2] == 3.toByte() && bytes[3] == 4.toByte()) ||
                (bytes[2] == 5.toByte() && bytes[3] == 6.toByte()) ||
                (bytes[2] == 7.toByte() && bytes[3] == 8.toByte()))

    private fun importJsonObject(o: JSONObject, fileName: String):
        Pair<CodePlugin?, String> {
        if (o.has("toolpkg_id") && !o.has("code"))
            return null to "这是插件包清单（manifest），没有代码，未添加；" +
                "请导入完整的 .toolpkg 包或 main.js"
        val format = o.optString("format").trim()
        if (format.isNotEmpty() && format != EXPORT_FORMAT)
            return null to "这是别的格式（" + format.take(30) +
                "）的代码包，未添加"
        if (o.optInt("formatVersion", EXPORT_FORMAT_VERSION) >
            EXPORT_FORMAT_VERSION)
            return null to "代码包格式太新（版本 " +
                o.optInt("formatVersion") + "），先更新 Aperio，未添加"
        val p = fromJson(o.copyWithIdIfMissing())
            ?: return null to "JSON 格式不对：要有 name 和 code，未添加"
        val checksum = o.optString("checksum").trim().lowercase()
        if (checksum.isNotEmpty() && checksum != sha256Hex(p.code))
            return null to "代码包校验和对不上（文件可能损坏或被改过），未添加"
        val (declared, unknown) = declaredFromJson(o)
        if (unknown.isNotEmpty())
            return null to "代码包声明了未知权限：" +
                unknown.joinToString("、") + "，未添加"
        // fromJson 对已存数据宽容归一版本；导入要严格：原文版本写坏明说
        val rawVersion = o.optString("version").trim()
        val plugin = p.copy(
            version = rawVersion.ifEmpty { "1.0.0" },
            source = "导入文件 " + fileName)
        return checkEntry(plugin, declared)
    }

    /**
     * 带查重的导入：同编号=更新（报版本新旧），同名不同编号拒绝，
     * 代码一模一样疑似重复导入会提醒。界面接线后导入前先调它。
     */
    fun parseImportedChecked(fileName: String, bytes: ByteArray,
                             existing: List<CodePlugin>):
        PluginImportOutcome {
        val (p, err) = parseImported(fileName, bytes)
        if (p == null) return PluginImportOutcome(null, err)
        val sameId = existing.firstOrNull { it.id == p.id }
        val sameName = existing.firstOrNull {
            it.name == p.name && it.id != p.id }
        if (sameName != null)
            return PluginImportOutcome(null,
                "已有同名脚本「" + p.name + "」，先改名或删旧的，未添加",
                risk = riskReport(p))
        val warnings = selfCheck(p, existing).warnings
            .toMutableList()
        val dupCode = existing.firstOrNull {
            it.id != p.id && sha256Hex(it.code) == sha256Hex(p.code) }
        if (dupCode != null)
            warnings += "代码和已有脚本「" + dupCode.name +
                "」一模一样，疑似重复导入"
        val versionNote = when {
            sameId == null -> "新插件"
            compareVersions(p.version, sameId.version) > 0 ->
                "更新已有插件：" + sameId.version + " → " + p.version
            compareVersions(p.version, sameId.version) < 0 ->
                "版本比已装的 " + sameId.version + " 还旧，保存等于降级"
            else -> "同版本覆盖已有插件（" + p.version + "）"
        }
        return PluginImportOutcome(p, "", warnings.distinct(),
            riskReport(p), sameId != null, versionNote)
    }

    /**
     * 批量导入：exportAllJson 导出的 JSON 数组整批导回，
     * 也兼容单个文件。逐个校验，坏的明说跳过，好的照常返回；
     * 批内重名/重编号、同名撞已有都跳过并报原因。
     */
    fun parseImportedMany(fileName: String, bytes: ByteArray,
                          existing: List<CodePlugin>):
        PluginImportManyOutcome {
        // 同样按内容识别不看后缀：只有 [ 开头的合集走整批，
        // 插件包/代码包/脚本改了后缀也照常单件导入
        if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024)
            return PluginImportManyOutcome(emptyList(),
                listOf("文件是空的或超过 2MB，未添加"))
        val text = if (isZipMagic(bytes)) null else strictUtf8(bytes)
        if (text == null ||
            !text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("[")) {
            val outcome = parseImportedChecked(fileName, bytes, existing)
            return if (outcome.plugin == null)
                PluginImportManyOutcome(emptyList(), listOf(outcome.error))
            else PluginImportManyOutcome(listOf(outcome.plugin),
                emptyList(), outcome.warnings)
        }
        val arr = try { JSONArray(text) } catch (apErr: Exception) { AppLog.swallowed("CodePlugins", apErr);
            return PluginImportManyOutcome(emptyList(),
                listOf("JSON 数组读不懂，未添加"))
        }
        if (arr.length() > MAX_PLUGINS)
            return PluginImportManyOutcome(emptyList(),
                listOf("合集里有 " + arr.length() + " 个插件，超过上限 " +
                    MAX_PLUGINS + " 个，未添加"))
        val plugins = mutableListOf<CodePlugin>()
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) {
                errors += "第 " + (i + 1) + " 个不是插件对象，已跳过"
                continue
            }
            val (p, err) = try { importJsonObject(o, fileName) }
            catch (_: Exception) { null to "读不懂，已跳过" }
            if (p == null) {
                errors += "第 " + (i + 1) + " 个：" + err
                continue
            }
            if (plugins.any { it.id == p.id || it.name == p.name }) {
                errors += "「" + p.name + "」在合集里重名/重编号，已跳过"
                continue
            }
            if (existing.any { it.name == p.name && it.id != p.id }) {
                errors += "「" + p.name + "」与已有脚本同名，已跳过"
                continue
            }
            plugins += p
            warnings += selfCheck(p, existing + plugins).warnings
                .map { "「" + p.name + "」" + it }
        }
        return PluginImportManyOutcome(plugins, errors, warnings.distinct())
    }

    private fun JSONObject.copyWithIdIfMissing(): JSONObject {
        if (optString("id").isBlank()) put("id", newId())
        return this
    }

    /**
     * 导入严格校验。declaredExtra 是 JSON/manifest 里声明的权限；
     * 声明必须覆盖实际调用；没声明且无敏感调用自动补声明放行，
     * 有敏感调用才拒绝并说人话。
     */
    private fun checkEntry(p: CodePlugin,
                           declaredExtra: List<String> = emptyList()):
        Pair<CodePlugin?, String> {
        nameProblem(p.name)?.let { return null to it + "，未添加" }
        idProblem(p.id)?.let { return null to it + "，未添加" }
        if (!isValidVersion(p.version))
            return null to "版本号「" + p.version.take(20) +
                "」格式不对（应像 1.0.0），未添加"
        if (p.code.isBlank() || p.code.length > MAX_CODE_CHARS)
            return null to "代码为空或超过 20 万字，未添加"
        if (looksAdvancedToolPkg(p.code))
            return null to "这个插件包是旧版 Aperio 的格式，现在这个版本装不了，未添加。" +
                "出路：找这个插件的 AP 版新包导入（口腔就诊登记已有 AP 版包），" +
                "或让插件作者转成新版脚本格式再导入"
        if (touchesBridgeObfuscated(p.code))
            return null to "这个插件用了不允许的内部接口，未添加；" +
                "请用正规插件接口"
        if (!hasRunEntry(p.code))
            return null to "这个文件不是能用的插件，未添加；" +
                "请导入完整的插件包"
        val unknown = unknownDeclaredPermissions(p.code)
        if (unknown.isNotEmpty())
            return null to "代码声明了未知权限：" +
                unknown.joinToString("、") + "，未添加"
        val declared = sortPermissions(
            declaredPermissions(p.code) + declaredExtra)
        val detected = detectedPermissions(p.code)
        // 没写声明不让用户改代码头：扫描无敏感调用（联网/读写文件/
        // 打开应用/设提醒等）就自动补声明放行——没用到宿主能力补
        // none，只用日志/时间这类低风险的按实际补，编辑器里看得见。
        // 有敏感调用又没声明才拦，说人话讲清要补什么。
        var code = p.code
        if (!hasPermissionDeclaration(p.code)) {
            val sensitiveUndeclared = detected.filter {
                it in SENSITIVE_PERMISSIONS && it !in declaredExtra }
            if (sensitiveUndeclared.isNotEmpty())
                return null to "这个插件会用到要紧能力（" +
                    sensitiveUndeclared.joinToString("、") {
                        permissionLabel(it) } +
                    "），但没声明，未添加。让插件作者在代码头写 " +
                    "// @permissions " +
                    detected.joinToString(", ") + " 再导入"
            val auto = sortPermissions(declaredExtra + detected)
            code = "// @permissions " +
                (if (auto.isEmpty()) "none" else auto.joinToString(", ")) +
                "\n" + p.code
        } else {
            val undeclared = detected.filter { it !in declared }
            val sensitiveUndeclared = undeclared.filter {
                it in SENSITIVE_PERMISSIONS }
            if (sensitiveUndeclared.isNotEmpty())
                return null to "代码用了没声明的权限：" +
                    sensitiveUndeclared.joinToString("、") {
                        permissionLabel(it) } +
                    "，在代码头 @permissions 里补上再导入，未添加"
            // 只漏声明日志/时间这类低风险：自动补进代码头放行，
            // 不为 log/now 拒收整个插件（敏感调用仍拦，见上）
            if (undeclared.isNotEmpty()) {
                val merged = sortPermissions(declared + detected)
                code = cachedRegexCodePlugins19
                    .replaceFirst(code,
                        "$1" + merged.joinToString(", "))
            }
        }
        val normalized = p.copy(
            code = code,
            version = normalizeVersion(p.version),
            matchWords = sanitizeMatchWords(p.matchWords))
        return normalized to ""
    }

    private fun parseZip(fileName: String, bytes: ByteArray): Pair<CodePlugin?, String> {
        val entries = mutableMapOf<String, ByteArray>()
        var total = 0L
        var count = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var e = zip.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    if (++count > 200)
                        return null to "插件包文件太多，未添加"
                    val entryName = e.name.trimStart('/')
                    if (entryName.contains('\\') ||
                        entryName.split('/').any { it == ".." } ||
                        entryName.isBlank())
                        return null to "插件包里有路径不对的文件：" +
                            e.name.take(60) + "，未添加"
                    if (entryName in entries)
                        return null to "插件包里有重名文件：" +
                            entryName.take(60) + "，未添加"
                    // 流式累计：以前 readBytes() 先把整个条目读进内存
                    // 才查 4MB，高压缩比条目能直接 OOM 闪退（Error 兜不住）
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 4 * 1024 * 1024)
                            return null to "插件包解压后超过 4MB，未添加"
                        out.write(buf, 0, n)
                    }
                    entries[entryName] = out.toByteArray()
                }
                e = zip.nextEntry
            }
        }
        // 下载解压常多套一层文件夹（oral/manifest.json）：
        // 根目录没有清单、且全包只有一个清单时按它所在
        // 文件夹为根认包，不让用户自己重新打包
        val manifestKey = when {
            entries.containsKey("manifest.json") -> "manifest.json"
            else -> entries.keys.filter {
                it.endsWith("/manifest.json") }
                .singleOrNull()
                ?: return null to
                    "插件包里没有 manifest.json 清单，未添加"
        }
        val rootPrefix = manifestKey.removeSuffix("manifest.json")
        val manifestBytes = entries.getValue(manifestKey)
        if (manifestBytes.size > 64 * 1024)
            return null to "插件包清单 manifest.json 太大，未添加"
        val manifestText = strictUtf8(manifestBytes)
            ?.trimStart('\uFEFF')
            ?: return null to "插件包清单不是 UTF-8 文本，未添加"
        val m = JSONObject(manifestText)
        val mainPath = m.optString("main").trim().ifEmpty { "main.js" }
        if (mainPath.contains('\\') ||
            mainPath.split('/').any { it == ".." } ||
            !(mainPath.endsWith(".js") || mainPath.endsWith(".mjs")))
            return null to "插件包清单指向的入口 " + mainPath.take(60) +
                " 不对（应是包内 .js 文件），未添加"
        val mainBytes = entries[rootPrefix + mainPath]
            ?: entries[mainPath]
            ?: return null to "插件包清单指向的入口 " + mainPath + " 不在包里，未添加"
        var code = strictUtf8(mainBytes)?.trimStart('\uFEFF')
            ?: return null to "插件包入口代码不是 UTF-8 文本，未添加"
        // 旧版高级包兼容（自补）：清单带 subpackages 子包时，把子包
        // 代码拼进来并补一个统一入口，子包导出的函数按名字分发；
        // 带界面/WASM 的仍在 checkEntry 明说装不了，不假装兼容。
        val subs = m.optJSONArray("subpackages")
        if (subs != null && subs.length() > 0) {
            val parts = mutableListOf<String>()
            for (i in 0 until subs.length()) {
                val entry = subs.optJSONObject(i)?.optString("entry")
                    ?.trim().orEmpty()
                // 子包缺失/路径不对不许静默跳过装半个插件：
                // 装上了功能却缺一块，运行时才发现更坑
                if (entry.isEmpty() || entry.contains('\\') ||
                    entry.split('/').any { it == ".." })
                    return null to "插件包子包入口写得不对，未添加"
                val subBytes = entries[rootPrefix + entry]
                    ?: entries[entry]
                    ?: return null to "插件包子包 " +
                        entry.take(60) + " 不在包里，未添加"
                val subCode = strictUtf8(subBytes)
                    ?.trimStart('\uFEFF')
                    ?: return null to "插件包子包 " +
                        entry.take(60) + " 不是 UTF-8 文本，未添加"
                parts += subCode
            }
            if (parts.isNotEmpty()) {
                code = parts.joinToString("\n") + "\n" +
                    "exports.run = async function (params, host) {" +
                    " var names = Object.keys(exports).filter(function (k) {" +
                    " return typeof exports[k] === 'function' &&" +
                    " k !== 'run' && k.indexOf('register') !== 0 &&" +
                    " k.indexOf('test') !== 0 && k.indexOf('parse') !== 0; });" +
                    " var pick = (params && params.tool && exports[params.tool])" +
                    " ? params.tool : names[0];" +
                    " if (!pick) return { ok: false, text: '这个插件没有能用的功能' };" +
                    " var r = await exports[pick](params || {});" +
                    " return { ok: !!(r && r.ok !== false)," +
                    " text: (r && (r.message || r.text)) || String(r) }; };"
            }
        }
        val checksum = m.optString("checksum").trim().lowercase()
        if (checksum.isNotEmpty() && checksum != sha256Hex(code))
            return null to "插件包校验和对不上（包可能损坏或被改过），未添加"
        val (declared, unknown) = declaredFromJson(m)
        if (unknown.isNotEmpty())
            return null to "插件包声明了未知权限：" +
                unknown.joinToString("、") + "，未添加"
        val name = localized(m.opt("display_name"))
            .ifEmpty { meta(code, "name") }
            .ifEmpty { fileName.substringBeforeLast(".") }.take(40)
        val id = m.optString("toolpkg_id").trim()
            .ifEmpty { newId() }
        val match = meta(code, "match")
            .split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
        return checkEntry(CodePlugin(
            id, name.ifEmpty { "导入插件包" },
            m.optString("version").trim().ifEmpty { "1.0.0" },
            "导入包 " + fileName,
            localized(m.opt("description")).take(120)
                .ifEmpty { meta(code, "description").take(120) },
            sanitizeMatchWords(match), code), declared)
    }
}

/** 代码插件注册成普通 Tool：直达匹配与模型工具调用走同一确认闸门。 */
class CodePluginTool(private val plugin: CodePlugin) : Tool {
    override val name: String = plugin.name
    override val nameEn: String = CodePluginStore.toolNameEn(plugin.id)
    // 风险扫描只算一次，确认框/模型描述共用
    private val report: PluginRiskReport =
        CodePluginStore.riskReport(plugin)
    override val description: String =
        (plugin.description.ifEmpty { "用户代码脚本" }) +
            "（代码插件，" + report.summary + "，在本机直接运行）"
    override val paramsSchema: String =
        """{"type":"object","properties":{"text":{"type":"string","description":"传给脚本的话"}},"required":["text"]}"""
    // 风险分类保留供展示；按用户规矩直接执行（扣费生成除外）
    override val risk: Risk = Risk.CONFIRM

    override fun match(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 500) return false
        // 单字/通用词触发词不直达，防日常一句话误触发脚本
        // （「打开微信」不许被触发词「打开」的插件抢走）
        if (plugin.matchWords.any {
                it.length >= 2 &&
                    !CodePluginStore.isGenericMatchWord(it) && it in t
            }) return true
        // 点名插件+录入动作也直达：「<信息>填入口腔就诊
        // 登记工具」里插件名在句中，不靠触发词配置
        // （2026-12-22 真机没路由到登记插件回了能力清单）
        val core = com.xlm.aperiolite.core.RecordEntryRouter
            .targetCore(plugin.name)
        if (core.length >= 3 && core in t &&
            listOf("填入", "填到", "录入", "记入", "登记到",
                "登记进", "存入").any { it in t }) return true
        // 简称也认：「填入口腔登记」对插件「口腔就诊登记」
        // 抽字简称，解析出目标后按同一套别名匹配判定
        com.xlm.aperiolite.core.RecordEntryRouter.parse(t)
            ?.let { p ->
                if (com.xlm.aperiolite.core.RecordEntryRouter
                        .findTool(listOf(this), p.target) != null)
                    return true
            }
        return t == plugin.name || t.startsWith("运行" + plugin.name) ||
            t.startsWith("执行" + plugin.name)
    }

    // 说明里带风险等级和实际用到的权限
    override fun describe(text: String): String =
        "运行代码插件「" + plugin.name + "」（" + report.summary +
            "）：" + LogRedact.redact(text).take(60)

    override fun run(ctx: Context, text: String): ToolResult =
        // 共享收件箱插件要等对方回执+自救打开对方应用轮询，给 30 秒
        ScriptEngine.run(ctx, plugin, text,
            if (CodePluginStore.declaredPermissions(plugin.code)
                    .any { it.endsWith("shared_file") })
                30_000L else 8_000L)
}

/**
 * 隐藏 WebView JS 引擎。run 在后台线程调用并等结果；
 * 超时 8 秒、用户停止都会销毁页面并明说未完成。
 * host 只给受限能力：日志、时间、开应用、设提醒、https 读取、
 * 脚本自己目录读写。删除/发送/付款/终端命令不提供，脚本调了明说不支持。
 */
object ScriptEngine {
    private const val TIMEOUT_MS = 8_000L
    private const val MAX_INPUT_CHARS = 10_000
    private const val MAX_OUTPUT_CHARS = 4_000
    private const val MAX_HOST_CALLS = 80
    // 单次运行各宿主能力的次数上限：脚本循环调用也打不爆
    private val HOST_CALL_LIMITS = mapOf(
        "open_app" to 3, "set_reminder" to 5, "http_get" to 5,
        "read_file" to 20, "write_file" to 10,
        "read_shared_file" to 60, "write_shared_file" to 5)
    private val runningGuard = AtomicBoolean(false)

    class Bridge(
        private val ctx: Context,
        private val plugin: CodePlugin,
        private val latch: CountDownLatch,
        private val result: AtomicReference<ToolResult?>,
        private val logs: MutableList<String>,
        /** 真正执行过的宿主调用数：超时/停止时判断副作用可能已发生。 */
        private val hostActivity: AtomicInteger = AtomicInteger(0)
    ) {
        private val callCount = AtomicInteger(0)
        private val perAction = mutableMapOf<String, Int>()
        private var logChars = 0
        // done/fail 后冻结：setTimeout 里迟到的 host 调用一律拒绝，
        // 不许脚本报完结果又在后台偷偷产生副作用
        private val frozen = AtomicBoolean(false)
        // 宿主能力失败记账：脚本忽略失败继续报成功时降级部分失败。
        // 唯一例外 read_file 文件不存在——记事本类脚本靠它探有没有
        // 旧内容，是正常分支，不算失败（仍把 ok=false 给脚本）
        private val hostFailures = mutableListOf<String>()

        @JavascriptInterface
        fun done(json: String) {
            if (!frozen.compareAndSet(false, true)) return
            val failures = synchronized(hostFailures) {
                hostFailures.toList() }
            result.compareAndSet(null, parseResult(json, logs, failures))
            latch.countDown()
        }

        @JavascriptInterface
        fun fail(message: String) {
            if (!frozen.compareAndSet(false, true)) return
            val failures = synchronized(hostFailures) {
                hostFailures.toList() }
            result.compareAndSet(null, ToolResult(false,
                "代码插件「" + plugin.name + "」运行出错：" +
                    message.take(200) + "，未完成" +
                    failureNote(failures)))
            latch.countDown()
        }

        /** 无权限声明默认拒宿主能力：log/now 也要声明了才给。 */
        private fun hostAllowed(action: String): Boolean =
            action in CodePluginStore.declaredPermissions(plugin.code)

        private fun noteDenied(action: String) {
            synchronized(hostFailures) {
                val note = CodePluginStore.permissionLabel(action) +
                    "：没声明 @permissions 权限，未执行"
                if (hostFailures.size < 10 && note !in hostFailures)
                    hostFailures += note
            }
        }

        @JavascriptInterface
        fun log(message: String) {
            if (frozen.get()) return
            if (!hostAllowed("log")) { noteDenied("log"); return }
            synchronized(logs) {
                val line = message.take(200)
                if (logs.size < 20 && logChars + line.length <= 2_000) {
                    logs += line; logChars += line.length
                }
            }
        }

        @JavascriptInterface
        fun now(): String {
            if (!hostAllowed("now")) { noteDenied("now"); return "" }
            return SimpleDateFormat(
                "yyyy年M月d日 EEEE HH:mm:ss", Locale.CHINA).format(Date())
        }

        @JavascriptInterface
        fun call(action: String, argsJson: String): String {
            if (frozen.get()) return JSONObject().put("ok", false)
                .put("text", "脚本已返回结果，宿主调用已冻结，未执行")
                .toString()
            hostActivity.incrementAndGet()
            val r = try {
                val limit = HOST_CALL_LIMITS[action]
                val used = synchronized(perAction) {
                    val n = (perAction[action] ?: 0) + 1
                    perAction[action] = n; n
                }
                when {
                    Stop.shouldAbort() -> ToolResult(false, "已停止，未执行")
                    callCount.incrementAndGet() > MAX_HOST_CALLS ->
                        ToolResult(false, "单次运行宿主能力调用超过 " +
                            MAX_HOST_CALLS + " 次，未执行")
                    limit != null && used > limit ->
                        ToolResult(false, "单次运行「" + action +
                            "」超过 " + limit + " 次，未执行")
                    argsJson.length > 120_000 ->
                        ToolResult(false, "传给宿主的内容太长，未执行")
                    else -> hostCall(ctx, plugin, action, JSONObject(argsJson))
                }
            } catch (_: Exception) {
                ToolResult(false, "宿主能力调用失败，未执行")
            }
            if (!r.ok && !(action == "read_file" &&
                    r.text.contains("不存在"))) {
                synchronized(hostFailures) {
                    if (hostFailures.size < 10) hostFailures +=
                        CodePluginStore.permissionLabel(action) +
                            "：" + r.text.take(120)
                }
            }
            return JSONObject().put("ok", r.ok).put("text", r.text).toString()
        }
    }

    private fun failureNote(failures: List<String>): String =
        if (failures.isEmpty()) ""
        else "\n部分失败：宿主能力失败 " + failures.size + " 项（" +
            failures.joinToString("；") + "），脚本自报结果未全达成"

    private fun capOutput(text: String): String =
        if (text.length <= MAX_OUTPUT_CHARS) text
        else text.take(MAX_OUTPUT_CHARS) +
            "\n（结果太长，只显示前 " + MAX_OUTPUT_CHARS +
            " 字，共 " + text.length + " 字）"

    /**
     * 脚本返回值不等于系统验证成功：
     * - {ok:true}（严格布尔）才算脚本明确报成功；
     * - {ok:false} 报失败；ok 不是布尔值判未确认成功；
     * - 纯字符串/无 ok 对象等只是脚本自报，标「系统未验证」；
     * - 无返回（null）、JSON 解析失败判失败，不假装完成；
     * - 任一宿主能力失败过，整体降级部分失败并附明细，
     *   脚本忽略失败报成功也不背书。
     */
    private fun parseResult(json: String, logs: List<String>,
                            failures: List<String>): ToolResult {
        val logText = synchronized(logs) {
            if (logs.isEmpty()) "" else "\n日志：" + logs.joinToString("；")
        }
        val base = try {
            val v = JSONObject("{\"v\":" + json + "}").opt("v")
            when (v) {
                null, JSONObject.NULL -> ToolResult(false,
                    "脚本没有返回结果，未确认是否完成")
                is String -> ToolResult(true,
                    "脚本自报（系统未验证）：" + capOutput(v))
                is JSONObject -> when {
                    !v.has("ok") -> ToolResult(true,
                        "脚本自报（系统未验证）：" + capOutput(
                            v.optString("text").ifEmpty { v.toString() }))
                    v.opt("ok") is Boolean && v.optBoolean("ok") -> ToolResult(true, capOutput(
                        v.optString("text").ifEmpty { "脚本报成功" }))
                    v.opt("ok") is Boolean && !v.optBoolean("ok") -> ToolResult(false, capOutput(
                        v.optString("text").ifEmpty { "脚本报失败" }))
                    else -> ToolResult(false,
                        "脚本返回的 ok 不是 true/false，未确认成功：" +
                            capOutput(v.toString().take(300)))
                }
                else -> ToolResult(true,
                    "脚本自报（系统未验证）：" + capOutput(v.toString()))
            }
        } catch (_: Exception) {
            ToolResult(false, "脚本返回看不懂（不是合法结果），" +
                "未确认成功：" + capOutput(json.take(300)))
        }
        return if (failures.isEmpty())
            ToolResult(base.ok, base.text + logText)
        else ToolResult(false, base.text + failureNote(failures) + logText)
    }

    private fun hostCall(
        ctx: Context, plugin: CodePlugin, action: String, args: JSONObject
    ): ToolResult {
        // 运行时权限闸门：只能用 @permissions 声明过的能力。
        // 没声明默认全拒（导入时已自动补声明，没声明的多半是
        // 手改/绕过导入的代码）；拼接混淆调用也在这里被拦。
        if (action !in CodePluginStore.declaredPermissions(plugin.code)) {
            return ToolResult(false, "代码插件没声明「" +
                CodePluginStore.permissionLabel(action) +
                "」权限，未执行；在代码头 @permissions 里补上再运行")
        }
        return when (action) {
        "open_app" -> {
            val app = args.optString("app").trim().take(30)
            if (app.isEmpty()) ToolResult(false, "还差要打开哪个应用，告诉我应用名就行，未执行")
            else OpenAppTool().safe().run(ctx, "打开" + app)
        }
        "set_reminder" -> {
            val text = args.optString("text").trim().take(60)
            if (text.isEmpty()) ToolResult(false, "还差提醒时间，告诉我几点提醒就行，未执行")
            else ReminderTool().safe().run(ctx, text)
        }
        "http_get" -> httpGet(args.optString("url").trim())
        "read_file", "write_file" -> scriptFile(ctx, plugin, action, args)
        "read_shared_file", "write_shared_file" ->
            sharedFile(ctx, action, args)
        else -> ToolResult(false,
            "宿主不提供「" + action.take(30) + "」能力" +
                "（删除/发送/付款/终端命令都不给脚本），未执行")
        }
    }

    /** 内网/回环不给脚本打：字面量（含整数/十六进制写法）
     *  与域名解析结果都查，防脚本探路由器、局域网设备。 */
    private fun isPrivateHost(host: String): Boolean =
        com.xlm.aperiolite.data.HostGuard.resolvesToPrivate(host)

    private fun httpGet(url: String): ToolResult {
        if (!url.startsWith("https://"))
            return ToolResult(false, "脚本联网只允许 https 地址，未请求")
        val uri = try { URI(url) } catch (_: Exception) { null }
        val host = uri?.host
        if (uri == null || host.isNullOrBlank() || uri.userInfo != null)
            return ToolResult(false, "网址格式不对，未请求")
        if (isPrivateHost(host))
            return ToolResult(false,
                "脚本不能访问内网/本机地址（" + host.take(40) + "），未请求")
        return try {
            val client = SharedHttp.base.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                // 不自动跟随跳转：防 https 跳到 http/内网绕过上面校验，
                // 跳转目标明说，脚本可拿新地址再调一次（重新校验）
                .followRedirects(false)
                .followSslRedirects(false).build()
            client.newCall(Request.Builder().url(url)
                .header("User-Agent", "Aperio-script").build()).execute().use { resp ->
                    when {
                        resp.isSuccessful -> {
                            val declared = resp.body?.contentLength() ?: -1L
                            val raw = SharedHttp.limitedTruncate(
                                resp, 64 * 1024)
                            val text = raw.take(20_000)
                            if (text.isEmpty()) ToolResult(false,
                                "网页返回空内容，未读到东西")
                            else ToolResult(true, text +
                                if (declared > 64 * 1024 ||
                                    raw.length > 20_000 ||
                                    raw.toByteArray(Charsets.UTF_8).size >=
                                        64 * 1024)
                                    "\n（网页内容太长，只读了前一段，已截断）"
                                else "")
                        }
                        resp.code in 300..399 -> ToolResult(false,
                            "网页跳转到 " +
                                (resp.header("Location")?.take(200)
                                    ?: "别处") +
                                "，脚本联网不自动跟随，可用新地址再调")
                        else -> ToolResult(false,
                            "请求失败（代码 " + resp.code + "）")
                    }
                }
        } catch (_: Exception) {
            ToolResult(false, "联网请求失败，检查网络和地址")
        }
    }

    private fun scriptFile(
        ctx: Context, plugin: CodePlugin, action: String, args: JSONObject
    ): ToolResult {
        val rawName = args.optString("name").trim()
        val safeName = rawName.replace(cachedRegexCodePlugins20, "_").take(60)
        if (safeName.isEmpty() || safeName == "." || safeName == "..")
            return ToolResult(false, "文件名不对，未执行")
        // 清洗改名明说：a/b.txt 与 a_b.txt 会撞同一个文件，
        // 脚本必须知道实际落的是哪个名字
        val renamedNote = if (safeName != rawName)
            "（文件名已改：原「" + rawName.take(60) +
                "」→「" + safeName + "」）" else ""
        val dir = File(ctx.filesDir,
            "code-plugins/" + CodePluginStore.toolNameEn(plugin.id))
        val file = File(dir, safeName)
        return try {
            // 清洗后再验真实路径，脚本文件只能待在自己目录里
            if (!file.canonicalPath.startsWith(
                    dir.canonicalPath + File.separator))
                return ToolResult(false, "文件名不对，未执行")
            if (action == "write_file") {
                val raw = args.optString("content")
                if (raw.length > 100_000) return ToolResult(false,
                    "内容太长（超 10 万字），未写入")
                dir.mkdirs()
                val existing = dir.listFiles()?.filter { it.isFile }
                    ?: emptyList()
                if (!file.exists() && existing.size >= 20)
                    return ToolResult(false,
                        "脚本文件已满 20 个，先删旧的，未写入")
                val usedBytes = existing.sumOf { it.length() } -
                    (if (file.exists()) file.length() else 0L)
                if (usedBytes + raw.toByteArray(Charsets.UTF_8).size >
                    1024 * 1024)
                    return ToolResult(false,
                        "脚本文件总大小超 1MB，未写入")
                AtomicFileStore.writeText(file, raw,
                    AtomicFileStore.Options(rethrow = true))
                // 写后回读校验：写没写全以盘上内容为准
                val back = runCatching { file.readText() }.getOrNull()
                if (back != raw) ToolResult(false,
                    "脚本文件 " + safeName + " 没写完整，未确认写入" +
                        renamedNote)
                else ToolResult(true, "已写入脚本文件 " + safeName +
                    "（" + raw.length + " 字，已回读校验）" + renamedNote)
            } else {
                when {
                    !file.exists() ->
                        ToolResult(false, "脚本文件 " + safeName +
                            " 不存在" + renamedNote)
                    file.length() > 200_000 ->
                        ToolResult(false,
                            "脚本文件 " + safeName + " 太大，未读取")
                    else -> {
                        val text = file.readText()
                        ToolResult(true, text.take(20_000) +
                            (if (text.length > 20_000)
                                "\n（只显示前 2 万字，共 " +
                                    text.length + " 字）" else "") +
                            renamedNote)
                    }
                }
            }
        } catch (_: Exception) {
            ToolResult(false, "脚本文件读写失败，未完成")
        }
    }

    /**
     * 共享收件箱文件（2026-12-22 口腔插件转 AP 版需要）：
     * 脚本只能读写下载文件夹根目录下 .json 文件，靠它与
     * 另一个应用直连。最小范围：不许子目录、限 256KB、
     * 写后回读校验；权限须在 @permissions 明说声明。
     * 卡点分清并自救（真机：用户在普通应用权限页根本
     * 找不到「所有文件访问」，它是特殊访问）：
     * ①没开所有文件访问→直接拉起系统特殊访问授权页
     * （带本包名），不让用户自己找；麦克风/通知也没开
     * 的一并请求。②权限齐但文件不在→对方应用还没准备
     * 好，插件据标记自动打开对方应用等它建好再重试。
     * 标记放文案尾部 [shared:xxx] 给插件分辨，不上屏。
     */
    @Volatile private var lastAllFilesPromptAt = 0L

    private fun sharedFile(ctx: Context, action: String,
                           args: JSONObject): ToolResult {
        val rawName = args.optString("name").trim()
        val name = rawName.substringAfterLast('/')
            .substringAfterLast('\\')
        if (!cachedRegexCodePlugins21
                .matches(name) || ".." in name)
            return ToolResult(false,
                "共享文件名不对，未执行 [shared:bad-name]")
        if (Build.VERSION.SDK_INT >= 30 &&
            !Environment.isExternalStorageManager()) {
            val opened = openAllFilesAccess(ctx)
            val extra = requestMicNotifIfMissing(ctx)
            return ToolResult(false,
                "Aperio 还没开「所有文件访问」，没法和对方" +
                    "应用直连。" + (if (opened)
                        "已帮你打开系统授权页，点开开关后" +
                        "回来把这句话再发一次就直接办。"
                    else "去系统设置「特殊访问」里给 " +
                        "Aperio 打开「所有文件访问」后" +
                        "再发一次。") + extra +
                    " [shared:no-permission]")
        }
        val dir = try {
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS)
        } catch (_: Exception) { null } ?: File("/sdcard/Download")
        // 对方用 MediaStore 建文件可能落成 oral-inbox (1).json
        // 这类副本名： exact 不在时认最新副本，两边对齐同一份
        val file = SharedInboxLogic.resolve(dir, name)
        return try {
            if (file.canonicalFile.parentFile?.canonicalPath !=
                dir.canonicalPath)
                return ToolResult(false,
                    "共享文件路径不对，未执行 [shared:bad-name]")
            if (action == "write_shared_file") {
                val content = args.optString("content")
                if (content.length > 256 * 1024)
                    return ToolResult(false,
                        "内容太长，未写入 [shared:too-big]")
                AtomicFileStore.writeText(file, content,
                    AtomicFileStore.Options(rethrow = true))
                val back = runCatching { file.readText() }
                    .getOrNull()
                if (back != content) ToolResult(false,
                    "没写完整，未确认送达 [shared:io]")
                else ToolResult(true, "已送达（已回读校验）")
            } else {
                when {
                    !file.exists() -> ToolResult(false,
                        "对方应用还没准备好直连" +
                            " [shared:not-found]")
                    file.length() > 256 * 1024 ->
                        ToolResult(false,
                            "对方直连文件太大，未读取" +
                                " [shared:too-big]")
                    else -> ToolResult(true, file.readText())
                }
            }
        } catch (_: Exception) {
            ToolResult(false,
                "直连文件读写失败 [shared:io]")
        }
    }

    /** 拉起「所有文件访问」特殊访问授权页（带本包名），
     *  1 分钟内不重复拉，防插件轮询连环弹窗。 */
    private fun openAllFilesAccess(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAllFilesPromptAt < 60_000) return true
        val ok = runCatching {
            ctx.startActivity(Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess || runCatching {
            ctx.startActivity(Intent(
                Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (ok) lastAllFilesPromptAt = now
        return ok
    }

    /** 麦克风/通知也没开时一并请求（真机截图两项不允许，
     *  唤醒/提醒都要用），只在前台 Activity 上请求。 */
    private fun requestMicNotifIfMissing(ctx: Context): String {
        val act = ctx as? Activity ?: return ""
        val missing = mutableListOf<String>()
        val labels = mutableListOf<String>()
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.RECORD_AUDIO
            labels += "麦克风"
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            act.checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.POST_NOTIFICATIONS
            labels += "通知"
        }
        if (missing.isEmpty()) return ""
        runCatching {
            act.requestPermissions(missing.toTypedArray(), 4711)
        }.onFailure { AppLog.swallowed("CodePlugins", it) }
        return "另外" + labels.joinToString("和") +
            "也没开，已一并请求，顺手允许一下，唤醒和提醒要用。"
    }

    private fun wrapper(plugin: CodePlugin, input: String): String {
        val params = JSONObject().put("text", input).put("input", input).toString()
        // 桥只留在闭包里：用户代码在内层函数跑，参数 AP2Host 被
        // 遮成 undefined，直摸桥拿不到；host 冻结防脚本改接口。
        // 结果先在 JS 侧限长再过桥，超大字符串不冲内存；
        // 循环引用转不成 JSON 时明说，不再干等超时。
        return """
            (function () {
              var bridge = AP2Host;
              // 桥只留闭包：删掉/封死全局 AP2Host，脚本用
              // globalThis/window/拼接/constructor 绕回来也拿不到
              try { delete window.AP2Host; } catch (e) {}
              try {
                Object.defineProperty(window, 'AP2Host',
                  { value: undefined, writable: false,
                    configurable: false });
              } catch (e) {
                try { window.AP2Host = undefined; } catch (e2) {}
              }
              try {
                var exports = {};
                var module = { exports: exports };
                var host = {
                  log: function (m) { bridge.log(String(m)); },
                  now: function () { return bridge.now(); },
                  openApp: function (n) {
                    return JSON.parse(bridge.call('open_app',
                      JSON.stringify({ app: String(n) })));
                  },
                  setReminder: function (t) {
                    return JSON.parse(bridge.call('set_reminder',
                      JSON.stringify({ text: String(t) })));
                  },
                  httpGet: function (u) {
                    return JSON.parse(bridge.call('http_get',
                      JSON.stringify({ url: String(u) })));
                  },
                  readFile: function (n) {
                    return JSON.parse(bridge.call('read_file',
                      JSON.stringify({ name: String(n) })));
                  },
                  writeFile: function (n, c) {
                    return JSON.parse(bridge.call('write_file',
                      JSON.stringify({ name: String(n), content: String(c) })));
                  },
                  readSharedFile: function (n) {
                    return JSON.parse(bridge.call('read_shared_file',
                      JSON.stringify({ name: String(n) })));
                  },
                  writeSharedFile: function (n, c) {
                    return JSON.parse(bridge.call('write_shared_file',
                      JSON.stringify({ name: String(n), content: String(c) })));
                  }
                };
                if (Object.freeze) Object.freeze(host);
                var params = JSON.parse(${JSONObject.quote(params)});
                var fn = (function (AP2Host, window, globalThis,
                    self, document, location, navigator, fetch,
                    XMLHttpRequest, WebSocket, EventSource,
                    localStorage, sessionStorage, indexedDB) {
                ${plugin.code}
                return exports.run || module.exports.run ||
                  (typeof run !== 'undefined' ? run : null);
                })(undefined, undefined, undefined, undefined,
                  undefined, undefined, undefined, undefined,
                  undefined, undefined, undefined, undefined,
                  undefined, undefined);
                if (typeof fn !== 'function')
                  throw new Error('代码里没有 exports.run 函数');
                Promise.resolve(fn(params, host)).then(function (r) {
                  var s;
                  try {
                    s = JSON.stringify(r === undefined ? null : r);
                  } catch (e) {
                    bridge.fail('结果转不成文本（可能有循环引用）：' +
                      String((e && e.message) || e));
                    return;
                  }
                  if (s && s.length > 24000) {
                    s = JSON.stringify(String(r).slice(0, 4000) +
                      '\n（结果太长，已截断）');
                  }
                  bridge.done(s);
                }).catch(function (e) {
                  bridge.fail(String((e && e.message) || e));
                });
              } catch (e) {
                bridge.fail(String((e && e.message) || e));
              }
            })();
        """.trimIndent()
    }

    /**
     * 运行脚本：默认超时 8 秒（可调 1~30 秒），输入限 1 万字，
     * 同一时间只跑一个脚本，防两个脚本的副作用互相打架。
     * 调用方仍须先走确认闸门（CodePluginTool 已是 CONFIRM）。
     */
    fun run(ctx: Context, plugin: CodePlugin, input: String,
            timeoutMs: Long = TIMEOUT_MS): ToolResult {
        if (input.length > MAX_INPUT_CHARS)
            return ToolResult(false, "传给代码插件「" + plugin.name +
                "」的内容超过 1 万字，未运行")
        if (!runningGuard.compareAndSet(false, true))
            return ToolResult(false,
                "已有代码插件在运行，等它跑完再试，「" +
                    plugin.name + "」未运行")
        return try {
            runInternal(ctx, plugin, input,
                timeoutMs.coerceIn(1_000L, 30_000L))
        } finally {
            runningGuard.set(false)
        }
    }

    private fun runInternal(ctx: Context, plugin: CodePlugin,
                            input: String, timeoutMs: Long): ToolResult {
        if (Stop.shouldAbort())
            return ToolResult(false, "已停止，代码插件「" + plugin.name + "」未运行")
        val latch = CountDownLatch(1)
        val result = AtomicReference<ToolResult?>(null)
        val logs = mutableListOf<String>()
        val hostActivity = AtomicInteger(0)
        fun sideEffectNote(): String =
            if (hostActivity.get() > 0)
                "。脚本已调用宿主能力 " + hostActivity.get() +
                    " 次，副作用可能已发生（打开应用/写文件/设提醒等），" +
                    "未确认完成，别直接重试，先核对"
            else "，未完成"
        val finished = AtomicBoolean(false)
        var webView: WebView? = null
        val main = Handler(Looper.getMainLooper())
        fun destroy() {
            main.post {
                try { webView?.stopLoading(); webView?.destroy() }
                catch (e: Exception) { AppLog.swallowed("CodePlugins", e) }
                webView = null
            }
        }
        val unregisterStop = Stop.addListener {
            result.compareAndSet(null, ToolResult(false,
                "已停止，代码插件「" + plugin.name + "」" +
                    sideEffectNote()))
            destroy(); latch.countDown()
        }
        main.post {
            try {
                // 安全基线统一走 SafeWebView 锁定离线档
                val wv = SafeWebView.create(ctx.applicationContext,
                    SafeWebView.Profile.LOCKED_OFFLINE)
                webView = wv
                wv.addJavascriptInterface(
                    Bridge(ctx.applicationContext, plugin, latch, result,
                        logs, hostActivity),
                    "AP2Host")
                val started = AtomicBoolean(false)
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (started.compareAndSet(false, true)) {
                            wv.evaluateJavascript(wrapper(plugin, input), null)
                        }
                    }
                }
                wv.loadDataWithBaseURL(null, "<html></html>", "text/html", "utf-8", null)
            } catch (_: Exception) {
                result.compareAndSet(null, ToolResult(false,
                    "本机 JS 引擎起不来，代码插件「" + plugin.name + "」未运行"))
                latch.countDown()
            }
        }
        val done = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) { false }
        unregisterStop()
        destroy()
        if (!done) return ToolResult(false,
            "代码插件「" + plugin.name + "」运行超过 " +
                (timeoutMs / 1000) + " 秒，已停掉" + sideEffectNote())
        finished.set(true)
        return result.get() ?: ToolResult(false,
            "代码插件「" + plugin.name + "」没有返回结果，未完成")
    }

    class ValidateBridge(private val callback: (String?) -> Unit) {
        @JavascriptInterface
        fun doneOk() { callback(null) }

        @JavascriptInterface
        fun fail(message: String) { callback(message) }
    }

    /**
     * 只查语法不执行：用 Function 构造器解析整段代码，
     * 顶层语句不会跑。结果在主线程回调。
     */
    fun validate(ctx: Context, code: String, done: (ToolResult) -> Unit) {
        if (code.isBlank()) {
            done(ToolResult(false, "代码是空的，未添加")); return
        }
        if (code.length > CodePluginStore.MAX_CODE_CHARS) {
            done(ToolResult(false, "代码超过 20 万字，未添加")); return
        }
        if (!("exports.run" in code || "module.exports" in code ||
                cachedRegexCodePlugins10.containsMatchIn(code))) {
            done(ToolResult(false,
                "这个文件不是能用的插件，未添加；" +
                    "请导入完整的插件包"))
            return
        }
        if (CodePluginStore.touchesBridgeObfuscated(code)) {
            done(ToolResult(false,
                "这个插件用了不允许的内部接口，未添加；请用 host 接口"))
            return
        }
        if (listOf("ToolPkg.", "registerPackage", "registerToolPkg",
                "composeDsl", "wasm.open").any { it in code }) {
            done(ToolResult(false,
                "这个插件是旧版 Aperio 的格式，现在这个版本装不了，未添加；" +
                    "找它的 AP 版新包导入，或转成新版脚本格式"))
            return
        }
        val unknown = CodePluginStore.unknownDeclaredPermissions(code)
        if (unknown.isNotEmpty()) {
            done(ToolResult(false, "代码声明了未知权限：" +
                unknown.joinToString("、") + "，未添加"))
            return
        }
        // 没写声明同导入口径：无敏感调用自动按 none/低风险放行，
        // 不让用户改代码头；有敏感调用才拦并说清要补什么。
        if (!CodePluginStore.hasPermissionDeclaration(code)) {
            val sensitive = CodePluginStore.sensitiveDetected(code)
            if (sensitive.isNotEmpty()) {
                done(ToolResult(false,
                    "这个插件会用到要紧能力（" +
                        sensitive.joinToString("、") {
                            CodePluginStore.permissionLabel(it) } +
                        "），但没声明，未添加。在代码头写 " +
                        "// @permissions " +
                        CodePluginStore.detectedPermissions(code)
                            .joinToString(", ") + " 再保存"))
                return
            }
        }
        val undeclared = if (!CodePluginStore
                .hasPermissionDeclaration(code)) emptyList()
            else CodePluginStore.detectedPermissions(code)
                .filter { it !in CodePluginStore.declaredPermissions(code) }
        if (undeclared.isNotEmpty()) {
            done(ToolResult(false, "代码用了没声明的权限：" +
                undeclared.joinToString("、") {
                    CodePluginStore.permissionLabel(it) } +
                "，在代码头 @permissions 里补上再保存，未添加"))
            return
        }
        // 语法通过时把风险分级带回去，界面可直接显示给用户看
        val risk = CodePluginStore.riskReport(code)
        val main = Handler(Looper.getMainLooper())
        val answered = AtomicBoolean(false)
        var webView: WebView? = null
        fun answer(r: ToolResult) {
            if (answered.compareAndSet(false, true)) {
                main.post {
                    try { webView?.destroy() } catch (e: Exception) { AppLog.swallowed("CodePlugins", e) }
                    done(r)
                }
            }
        }
        val bridge = ValidateBridge { message ->
            if (message == null) answer(ToolResult(true,
                "语法没问题 · " + risk.summary +
                    if (risk.warnings.isEmpty()) "" else
                        " · 提醒：" + risk.warnings.joinToString("；")))
            else answer(ToolResult(false,
                "代码语法错误，未添加：" + message.take(200)))
        }
        main.post {
            try {
                // 同上锁定离线档（原先漏关 domStorage，
                // 基线统一后补齐）
                val wv = SafeWebView.create(ctx.applicationContext,
                    SafeWebView.Profile.LOCKED_OFFLINE)
                webView = wv
                wv.addJavascriptInterface(bridge, "AP2Check")
                val body = "var exports={};var module={exports:exports};" + code
                val started = AtomicBoolean(false)
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (started.compareAndSet(false, true)) {
                            wv.evaluateJavascript(
                                "try{new Function(" + JSONObject.quote(body) +
                                    ");AP2Check.doneOk();}catch(e){" +
                                    "AP2Check.fail(String((e&&e.message)||e));}",
                                null)
                        }
                    }
                }
                wv.loadDataWithBaseURL(null, "<html></html>", "text/html", "utf-8", null)
                main.postDelayed({
                    answer(ToolResult(false, "语法检查超时，未添加，稍后再试"))
                }, 3_000L)
            } catch (_: Exception) {
                answer(ToolResult(false, "本机 JS 引擎起不来，未添加"))
            }
        }
    }
}

/** 共享收件箱文件名对齐：exact 优先；对方 MediaStore 建出
 *  「name (1).json」副本时认最新那份，不两边各写各的。 */
object SharedInboxLogic {
    fun resolve(dir: File, name: String): File {
        val exact = File(dir, name)
        if (exact.exists()) return exact
        val base = name.removeSuffix(".json")
        val variants = runCatching {
            dir.listFiles()?.filter {
                it.isFile && Regex(
                    Regex.escape(base) + " \\([0-9]+\\)\\.json")
                    .matches(it.name)
            }.orEmpty()
        }.getOrDefault(emptyList())
        return variants.maxByOrNull { it.lastModified() } ?: exact
    }

    /** 宿主失败标记：no-permission/not-found/io/…，无标记回空。 */
    fun failureKind(text: String): String =
        cachedRegexCodePlugins22.find(text)
            ?.groupValues?.get(1).orEmpty()
}
