package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.SharedHttp

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.xlm.aperiolite.core.Stop
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

/**
 * 用户代码插件（真代码，不是固定回复）：
 * 兼容 AP1 ToolPkg 的基本思路——manifest.json 清单 + main.js 入口，
 * 入口用 exports.run(params, host) 返回结果；单个 .js 也可直接导入，
 * 头部注释可写 @name/@version/@description/@match。
 * AP1 高级 ToolPkg 接口（ToolPkg.register 等注册子包/UI/WASM）本机暂不兼容，
 * 导入时明说未添加，不假装能跑。
 * 执行引擎：系统自带 WebView 的 JS 引擎（隐藏页面），不加依赖、不增包体积；
 * 页面禁文件/内容访问、禁页面自身联网，脚本只能走受限 host 接口。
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

object CodePluginStore {
    const val MAX_CODE_CHARS = 200_000
    const val MAX_PLUGINS = 50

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
        val name = o.optString("name").trim().take(40)
        val code = o.optString("code")
        if (id.isEmpty() || name.isEmpty() || code.isBlank() ||
            code.length > MAX_CODE_CHARS) return null
        val match = mutableListOf<String>()
        val ma = o.optJSONArray("match")
        if (ma != null) for (i in 0 until ma.length()) {
            val w = ma.optString(i).trim().take(40)
            if (w.isNotEmpty()) match += w
        }
        return CodePlugin(
            id, name,
            o.optString("version").trim().take(20).ifEmpty { "1.0.0" },
            o.optString("source").trim().take(60).ifEmpty { "粘贴代码" },
            o.optString("description").trim().take(120),
            match.take(10), code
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
        exports.run = function (params, host) {
          host.log("脚本开始运行");
          var text = (params && params.text) || "";
          return "现在是 " + host.now() + (text ? "；你说的是：" + text : "");
        };
    """.trimIndent()

    /** 旧固定回复插件转成真实 JS 代码，用户可看可改可删，不丢内容。 */
    fun legacyToCode(id: String, name: String, keyword: String, reply: String): CodePlugin {
        val code = "// 由旧插件转成代码，可直接改。\n" +
            "// @name " + name.replace("\n", " ") + "\n" +
            "// @match " + keyword.replace("\n", " ") + "\n" +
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
            Regex("""function\s+run\s*\(""").containsMatchIn(code)

    /**
     * 解析导入文件：.js/.mjs/.txt 单脚本、.json 代码包、.toolpkg/.zip 包
     * （manifest.json + main.js）。解析只读不执行；格式不对明说未添加。
     */
    fun parseImported(fileName: String, bytes: ByteArray): Pair<CodePlugin?, String> {
        val lower = fileName.lowercase()
        if (bytes.size > 2 * 1024 * 1024)
            return null to "文件超过 2MB，未添加"
        return try {
            when {
                lower.endsWith(".toolpkg") || lower.endsWith(".zip") ->
                    parseZip(fileName, bytes)
                lower.endsWith(".json") -> {
                    val o = JSONObject(String(bytes, Charsets.UTF_8))
                    if (o.has("toolpkg_id") && !o.has("code"))
                        null to "这是插件包清单（manifest），没有代码，未添加；" +
                            "请导入完整的 .toolpkg 包或 main.js"
                    else {
                        val p = fromJson(o.copyWithIdIfMissing())
                        if (p == null) null to "JSON 格式不对：要有 name 和 code，未添加"
                        else checkEntry(p.copy(source = "导入文件 " + fileName))
                    }
                }
                lower.endsWith(".js") || lower.endsWith(".mjs") ||
                    lower.endsWith(".txt") -> {
                    val code = String(bytes, Charsets.UTF_8)
                    val name = meta(code, "name").ifEmpty {
                        fileName.substringBeforeLast(".").take(40)
                    }
                    val match = meta(code, "match")
                        .split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
                    checkEntry(CodePlugin(
                        newId(), name.ifEmpty { "导入脚本" },
                        meta(code, "version").ifEmpty { "1.0.0" },
                        "导入文件 " + fileName,
                        meta(code, "description"), match, code))
                }
                else -> null to "只支持 .js 脚本、.json 代码包、.toolpkg 插件包，未添加"
            }
        } catch (_: Exception) {
            null to "文件读不懂（格式不对或已损坏），未添加"
        }
    }

    private fun JSONObject.copyWithIdIfMissing(): JSONObject {
        if (optString("id").isBlank()) put("id", newId())
        return this
    }

    private fun checkEntry(p: CodePlugin): Pair<CodePlugin?, String> = when {
        p.code.isBlank() || p.code.length > MAX_CODE_CHARS ->
            null to "代码为空或超过 20 万字，未添加"
        looksAdvancedToolPkg(p.code) ->
            null to "这是 AP1 高级 ToolPkg 包（注册子包/UI/WASM 接口），" +
                "Aperio 暂不兼容，未添加；exports.run 形式的脚本可以导入"
        !hasRunEntry(p.code) ->
            null to "代码里没有 exports.run 入口，未添加；" +
                "请写 exports.run = function (params, host) { return \"结果\"; }"
        else -> p to ""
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
                    // 流式累计：以前 readBytes() 先把整个条目读进内存
                    // 才查 4MB，高压缩比条目能直接 OOM 闪退（Error 兜不住）
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 4 * 1024 * 1024)
                            return null to "插件包解压后超过 4MB，未添加"
                        out.write(buf, 0, n)
                    }
                    entries[e.name.trimStart('/')] = out.toByteArray()
                }
                e = zip.nextEntry
            }
        }
        val manifestBytes = entries["manifest.json"]
            ?: return null to "插件包里没有 manifest.json 清单，未添加"
        val m = JSONObject(String(manifestBytes, Charsets.UTF_8))
        val mainPath = m.optString("main").trim().ifEmpty { "main.js" }
        val mainBytes = entries[mainPath]
            ?: return null to "插件包清单指向的入口 " + mainPath + " 不在包里，未添加"
        val code = String(mainBytes, Charsets.UTF_8)
        val name = localized(m.opt("display_name"))
            .ifEmpty { fileName.substringBeforeLast(".") }.take(40)
        val id = m.optString("toolpkg_id").trim().take(80)
            .ifEmpty { newId() }
        return checkEntry(CodePlugin(
            id, name.ifEmpty { "导入插件包" },
            m.optString("version").trim().take(20).ifEmpty { "1.0.0" },
            "导入包 " + fileName,
            localized(m.opt("description")).take(120),
            emptyList(), code))
    }
}

/** 代码插件注册成普通 Tool：直达匹配与模型工具调用走同一确认闸门。 */
class CodePluginTool(private val plugin: CodePlugin) : Tool {
    override val name: String = plugin.name
    override val nameEn: String = CodePluginStore.toolNameEn(plugin.id)
    override val description: String =
        (plugin.description.ifEmpty { "用户代码脚本" }) +
            "（代码插件，确认后在本机运行）"
    override val paramsSchema: String =
        """{"type":"object","properties":{"text":{"type":"string","description":"传给脚本的话"}},"required":["text"]}"""
    // 用户代码一律先确认：取消零副作用，危险能力也走这道闸
    override val risk: Risk = Risk.CONFIRM

    override fun match(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 500) return false
        if (plugin.matchWords.any { it.isNotEmpty() && it in t }) return true
        return t == plugin.name || t.startsWith("运行" + plugin.name) ||
            t.startsWith("执行" + plugin.name)
    }

    override fun describe(text: String): String =
        "运行代码插件「" + plugin.name + "」：" + text.take(60)

    override fun run(ctx: Context, text: String): ToolResult =
        ScriptEngine.run(ctx, plugin, text)
}

/**
 * 隐藏 WebView JS 引擎。run 在后台线程调用并等结果；
 * 超时 8 秒、用户停止都会销毁页面并明说未完成。
 * host 只给受限能力：日志、时间、开应用、设提醒、https 读取、
 * 脚本自己目录读写。删除/发送/付款/终端命令不提供，脚本调了明说不支持。
 */
object ScriptEngine {
    private const val TIMEOUT_MS = 8_000L

    class Bridge(
        private val ctx: Context,
        private val plugin: CodePlugin,
        private val latch: CountDownLatch,
        private val result: AtomicReference<ToolResult?>,
        private val logs: MutableList<String>
    ) {
        @JavascriptInterface
        fun done(json: String) {
            result.compareAndSet(null, parseResult(json, logs))
            latch.countDown()
        }

        @JavascriptInterface
        fun fail(message: String) {
            result.compareAndSet(null, ToolResult(false,
                "代码插件「" + plugin.name + "」运行出错：" +
                    message.take(200) + "，未完成"))
            latch.countDown()
        }

        @JavascriptInterface
        fun log(message: String) {
            synchronized(logs) {
                if (logs.size < 20) logs += message.take(200)
            }
        }

        @JavascriptInterface
        fun now(): String = SimpleDateFormat(
            "yyyy年M月d日 EEEE HH:mm:ss", Locale.CHINA).format(Date())

        @JavascriptInterface
        fun call(action: String, argsJson: String): String {
            val r = try {
                if (Stop.shouldAbort()) ToolResult(false, "已停止，未执行")
                else hostCall(ctx, plugin, action, JSONObject(argsJson))
            } catch (_: Exception) {
                ToolResult(false, "宿主能力调用失败，未执行")
            }
            return JSONObject().put("ok", r.ok).put("text", r.text).toString()
        }
    }

    private fun parseResult(json: String, logs: List<String>): ToolResult {
        val logText = synchronized(logs) {
            if (logs.isEmpty()) "" else "\n日志：" + logs.joinToString("；")
        }
        return try {
            val v = JSONObject("{\"v\":" + json + "}").opt("v")
            when (v) {
                null, JSONObject.NULL ->
                    ToolResult(true, "脚本运行完成，无返回" + logText)
                is String -> ToolResult(true, v.take(4000) + logText)
                is JSONObject -> {
                    val ok = if (v.has("ok")) v.optBoolean("ok", true) else true
                    val text = v.optString("text")
                        .ifEmpty { v.toString() }.take(4000)
                    ToolResult(ok, text + logText)
                }
                else -> ToolResult(true, v.toString().take(4000) + logText)
            }
        } catch (_: Exception) {
            ToolResult(true, json.take(4000) + logText)
        }
    }

    private fun hostCall(
        ctx: Context, plugin: CodePlugin, action: String, args: JSONObject
    ): ToolResult = when (action) {
        "open_app" -> {
            val app = args.optString("app").trim().take(30)
            if (app.isEmpty()) ToolResult(false, "没说清打开哪个应用，未执行")
            else OpenAppTool().run(ctx, "打开" + app)
        }
        "set_reminder" -> {
            val text = args.optString("text").trim().take(60)
            if (text.isEmpty()) ToolResult(false, "没说清提醒时间，未执行")
            else ReminderTool().run(ctx, text)
        }
        "http_get" -> httpGet(args.optString("url").trim())
        "read_file", "write_file" -> scriptFile(ctx, plugin, action, args)
        else -> ToolResult(false,
            "宿主不提供「" + action.take(30) + "」能力" +
                "（删除/发送/付款/终端命令都不给脚本），未执行")
    }

    private fun httpGet(url: String): ToolResult {
        if (!url.startsWith("https://"))
            return ToolResult(false, "脚本联网只允许 https 地址，未请求")
        return try {
            val client = SharedHttp.base.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(url)
                .header("User-Agent", "Aperio-script").build()).execute().use { resp ->
                    val body = SharedHttp.limitedTruncate(resp, 64 * 1024).take(20_000)
                    if (resp.isSuccessful) ToolResult(true, body)
                    else ToolResult(false, "请求失败（代码 " + resp.code + "）")
                }
        } catch (_: Exception) {
            ToolResult(false, "联网请求失败，检查网络和地址")
        }
    }

    private fun scriptFile(
        ctx: Context, plugin: CodePlugin, action: String, args: JSONObject
    ): ToolResult {
        val rawName = args.optString("name").trim()
        val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60)
        if (safeName.isEmpty() || safeName == "." || safeName == "..")
            return ToolResult(false, "文件名不对，未执行")
        val dir = File(ctx.filesDir,
            "code-plugins/" + CodePluginStore.toolNameEn(plugin.id))
        val file = File(dir, safeName)
        return try {
            if (action == "write_file") {
                val raw = args.optString("content")
                if (raw.length > 100_000) return ToolResult(false,
                    "内容太长（超 10 万字），未写入")
                dir.mkdirs(); file.writeText(raw)
                ToolResult(true, "已写入脚本文件 " + safeName)
            } else {
                if (!file.exists()) ToolResult(false, "脚本文件 " + safeName + " 不存在")
                else {
                    val text = file.readText()
                    ToolResult(true, text.take(20_000) +
                        if (text.length > 20_000)
                            "\n（只显示前 2 万字）" else "")
                }
            }
        } catch (_: Exception) {
            ToolResult(false, "脚本文件读写失败，未完成")
        }
    }

    private fun wrapper(plugin: CodePlugin, input: String): String {
        val params = JSONObject().put("text", input).put("input", input).toString()
        return """
            (function () {
              try {
                var exports = {};
                var module = { exports: exports };
                var host = {
                  log: function (m) { AP2Host.log(String(m)); },
                  now: function () { return AP2Host.now(); },
                  openApp: function (n) {
                    return JSON.parse(AP2Host.call('open_app',
                      JSON.stringify({ app: String(n) })));
                  },
                  setReminder: function (t) {
                    return JSON.parse(AP2Host.call('set_reminder',
                      JSON.stringify({ text: String(t) })));
                  },
                  httpGet: function (u) {
                    return JSON.parse(AP2Host.call('http_get',
                      JSON.stringify({ url: String(u) })));
                  },
                  readFile: function (n) {
                    return JSON.parse(AP2Host.call('read_file',
                      JSON.stringify({ name: String(n) })));
                  },
                  writeFile: function (n, c) {
                    return JSON.parse(AP2Host.call('write_file',
                      JSON.stringify({ name: String(n), content: String(c) })));
                  }
                };
                var params = JSON.parse(${JSONObject.quote(params)});
                ${plugin.code}
                var fn = exports.run || module.exports.run ||
                  (typeof run !== 'undefined' ? run : null);
                if (typeof fn !== 'function')
                  throw new Error('代码里没有 exports.run 函数');
                Promise.resolve(fn(params, host)).then(function (r) {
                  AP2Host.done(JSON.stringify(r === undefined ? null : r));
                }).catch(function (e) {
                  AP2Host.fail(String((e && e.message) || e));
                });
              } catch (e) {
                AP2Host.fail(String((e && e.message) || e));
              }
            })();
        """.trimIndent()
    }

    fun run(ctx: Context, plugin: CodePlugin, input: String): ToolResult {
        if (Stop.shouldAbort())
            return ToolResult(false, "已停止，代码插件「" + plugin.name + "」未运行")
        val latch = CountDownLatch(1)
        val result = AtomicReference<ToolResult?>(null)
        val logs = mutableListOf<String>()
        val finished = AtomicBoolean(false)
        var webView: WebView? = null
        val main = Handler(Looper.getMainLooper())
        fun destroy() {
            main.post {
                try { webView?.stopLoading(); webView?.destroy() }
                catch (_: Exception) { }
                webView = null
            }
        }
        val unregisterStop = Stop.addListener {
            result.compareAndSet(null, ToolResult(false,
                "已停止，代码插件「" + plugin.name + "」未完成"))
            destroy(); latch.countDown()
        }
        main.post {
            try {
                val wv = WebView(ctx.applicationContext)
                webView = wv
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = false
                wv.settings.allowFileAccess = false
                wv.settings.allowContentAccess = false
                wv.settings.blockNetworkLoads = true
                wv.addJavascriptInterface(
                    Bridge(ctx.applicationContext, plugin, latch, result, logs),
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
            latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) { false }
        unregisterStop()
        destroy()
        if (!done) return ToolResult(false,
            "代码插件「" + plugin.name + "」运行超过 8 秒，已停掉，未完成")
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
                Regex("""function\s+run\s*\(""").containsMatchIn(code))) {
            done(ToolResult(false,
                "代码里没有 exports.run 入口，未添加；" +
                    "请写 exports.run = function (params, host) { return \"结果\"; }"))
            return
        }
        val main = Handler(Looper.getMainLooper())
        val answered = AtomicBoolean(false)
        var webView: WebView? = null
        fun answer(r: ToolResult) {
            if (answered.compareAndSet(false, true)) {
                main.post {
                    try { webView?.destroy() } catch (_: Exception) { }
                    done(r)
                }
            }
        }
        val bridge = ValidateBridge { message ->
            if (message == null) answer(ToolResult(true, "语法没问题"))
            else answer(ToolResult(false,
                "代码语法错误，未添加：" + message.take(200)))
        }
        main.post {
            try {
                val wv = WebView(ctx.applicationContext)
                webView = wv
                wv.settings.javaScriptEnabled = true
                wv.settings.allowFileAccess = false
                wv.settings.allowContentAccess = false
                wv.settings.blockNetworkLoads = true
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
