package com.xlm.aperiolite.ui
import com.xlm.aperiolite.data.*

import com.xlm.aperiolite.ui.FloatingDotService.Mode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.AICore
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.AnthropicNative
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.GeminiNative
import com.xlm.aperiolite.core.InternalIntent
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.RefusalGuard
import com.xlm.aperiolite.data.ZeroActionGuard
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.tools.BuiltinPlugins
import com.xlm.aperiolite.tools.GateDecision
import com.xlm.aperiolite.tools.ToolPipeline
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.gateDecision
import com.xlm.aperiolite.voice.CallBargeIn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.ScrollView
import com.xlm.aperiolite.core.PermissionGuard
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import com.xlm.aperiolite.voice.FollowUpSilenceLogic
import com.xlm.aperiolite.voice.WakeService

// 从 FloatingDot.kt 拆出（2026-12-23 本地攒批，TechPoint12Test
// 棘轮 3850 行）：只吃 Context/dp/参数的通知、按钮、通话胶囊、
// 取消区背景、圈选提示构建，以及唤醒模型请求组装/回答解析
// 纯逻辑。服务状态（mode/字段/companion 常量）不搬：常量与
// 回调由调用处以参数传入，表达式与文案原文未动。

/** 底部窗重试用完：通知点重试底部窗，不拉主界面。 */
internal fun postWakePanelRetryNotification(
        ctx: Context, cmd: String, action: String?,
        wakeFinalAction: String, wakeListenAction: String,
        extraWakeText: String, extraWakeRetryCount: String) {
    runCatching {
        val nm = ctx.getSystemService(
            NotificationManager::class.java) ?: return
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(
                "ap2_wake_call", "Aperio 唤醒界面",
                NotificationManager.IMPORTANCE_HIGH))
        }
        val retryAction = if (cmd.isNotBlank())
            wakeFinalAction else wakeListenAction
        val intent = Intent(ctx,
            FloatingDotService::class.java)
            .setAction(action ?: retryAction)
            .putExtra(extraWakeText, cmd)
            .putExtra(extraWakeRetryCount, 0)
        val pending = if (android.os.Build.VERSION
                .SDK_INT >= 26)
            PendingIntent.getForegroundService(ctx, 77,
                intent, PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
        else PendingIntent.getService(ctx, 77, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val builder = if (android.os.Build.VERSION
                .SDK_INT >= 26)
            Notification.Builder(ctx, "ap2_wake_call")
        else @Suppress("DEPRECATION")
            Notification.Builder(ctx)
        nm.notify(71, builder
            .setSmallIcon(
                android.R.drawable.ic_btn_speak_now)
            .setContentTitle("小欧在听…")
            .setContentText(
                WakeLaunchLogic.panelFailedText())
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build())
    }.onFailure { AppLog.swallowed("FloatingDot", it) }
}

/** 唤醒会话前台通知（渠道+通知本体）；startForeground 仍由服务做。 */
internal fun wakeForegroundNotification(ctx: Context): Notification {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= 26) {
        nm?.createNotificationChannel(NotificationChannel(
            "ap2_wake_session", "Aperio 语音会话",
            NotificationManager.IMPORTANCE_LOW).apply {
            description = "唤醒后听指令/连续对话期间保活"
        })
    }
    val notice = (if (Build.VERSION.SDK_INT >= 26)
        Notification.Builder(ctx, "ap2_wake_session")
    else @Suppress("DEPRECATION") Notification.Builder(ctx))
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle("小欧在听…")
        .setContentText("会话听/答中（待命已让开）；说「没事了」结束回待命")
        .setOngoing(true)
        .build()
    return notice
}

/**
 * 通话小胶囊（切到别的应用时显示）：状态 + 看屏开关 + 挂断。
 * 只占右下角一小条，不挡正在找的页面；点外面不收，挂断才走。
 * 返回（胶囊, 状态字, 看屏钮），服务存字段供 refresh 刷新。
 */
internal fun buildCallSheet(ctx: Context, dp: (Int) -> Int,
        onToggleScreen: () -> Unit,
        onHangup: () -> Unit): Triple<LinearLayout, TextView, TextView> {
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(Color.WHITE)
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
        elevation = dp(10).toFloat()
        visibility = View.GONE
        isClickable = true
    }
    box.addView(GlassOrbView(ctx).apply {
        edgeMode = false
        contentDescription = "通话中"
    }, LinearLayout.LayoutParams(dp(48), dp(48)))
    val status = TextView(ctx).apply {
        text = "通话中 · 听你说…"
        setTextColor(Color.rgb(36, 52, 71))
        textSize = 12f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(6), 0, dp(6), 0)
    }
    box.addView(status, LinearLayout.LayoutParams(
        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    val screenBtn = TextView(ctx).apply {
        gravity = Gravity.CENTER
        textSize = 12f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = dp(96)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(9), dp(7), dp(9), dp(7))
        setOnClickListener { onToggleScreen() }
    }
    box.addView(screenBtn)
    box.addView(TextView(ctx).apply {
        text = "挂断"
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 12f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = dp(72)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.rgb(255, 122, 107))
        }
        setOnClickListener { onHangup() }
    }, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        leftMargin = dp(6)
    })
    return Triple(box, status, screenBtn)
}

internal fun refreshCallSheetViews(
        statusView: TextView?, screenBtn: TextView?,
        status: String, screenOn: Boolean, dp: (Int) -> Int) {
    // 打断监听被停用时明说原因，不静默退回半双工装没事
    val bargeNote = CallBargeIn.statusText()
    statusView?.text =
        status.ifBlank { "通话中 · 听你说…" } +
            if (bargeNote.isBlank()) "" else "\n$bargeNote"
    screenBtn?.apply {
        text = if (screenOn) "👁 看屏开" else "看屏关"
        setTextColor(if (screenOn)
            Color.WHITE else Color.rgb(71, 96, 128))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (screenOn)
                Color.rgb(91, 168, 230)
            else Color.argb(170, 255, 255, 255))
            setStroke(max(1, dp(1)), Color.argb(150, 190, 205, 225))
        }
    }
}

internal fun smallButton(ctx: Context, dp: (Int) -> Int, text: String, onClick: () -> Unit): TextView =
    TextView(ctx).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(47, 120, 190))
        textSize = 13f
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        minHeight = dp(30)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.argb(150, 255, 255, 255))
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
        setOnClickListener { onClick() }
    }

internal fun actionButton(ctx: Context, dp: (Int) -> Int, text: String, onClick: () -> Unit): TextView =
    TextView(ctx).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(55, 65, 81))
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        minHeight = dp(34)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(11).toFloat()
            setColor(Color.rgb(248, 250, 252))
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
        setOnClickListener { onClick() }
    }

internal fun cancelBg(dp: (Int) -> Int, active: Boolean) = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(if (active) Color.argb(235, 255, 92, 82)
        else Color.argb(190, 70, 84, 104))
    setStroke(max(1, dp(1)), Color.argb(210, 255, 255, 255))
}

internal fun isInCancelZone(lp: WindowManager.LayoutParams?, rawX: Float, rawY: Float): Boolean {
    if (lp == null) return false
    val cx = lp.x + lp.width / 2f
    val cy = lp.y + lp.height / 2f
    val r = lp.width * 0.72f
    return abs(rawX - cx) < r && abs(rawY - cy) < r
}

/** 圈选提示小窗的视图+布局参数；加窗/藏窗仍由服务管状态。 */
internal fun buildCircleHint(ctx: Context, dp: (Int) -> Int, screenW: Int):
        Pair<TextView, WindowManager.LayoutParams> {
    val view = TextView(ctx).apply {
        text = "◎ 松手圈选"
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 14f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = max(dp(160), screenW - dp(32))
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(18), dp(9), dp(18), dp(9))
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(Color.argb(225, 52, 120, 198))
            setStroke(max(1, dp(1)), Color.argb(210, 255, 255, 255))
        }
    }
    val lp = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = dp(56); DisplayRefresh.applyTo(this, ctx)
    }
    return view to lp
}

internal fun postReopenNotification(ctx: Context, channelId: String,
        notificationId: Int, extraReopenDot: String) {
    val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
    if (Build.VERSION.SDK_INT >= 26) {
        manager.createNotificationChannel(NotificationChannel(
            channelId, "Aperio 悬浮光点",
            NotificationManager.IMPORTANCE_LOW))
    }
    val openIntent = PendingIntent.getActivity(
        ctx, 41,
        InternalIntent.attach(ctx,
            Intent(ctx, MainActivity::class.java))
            .putExtra(extraReopenDot, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val builder = if (Build.VERSION.SDK_INT >= 26) {
        Notification.Builder(ctx, channelId)
    } else {
        @Suppress("DEPRECATION") Notification.Builder(ctx)
    }
    val notification = builder
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("Aperio 光点已隐藏")
        .setContentText("点这里重新开启悬浮光点")
        .setContentIntent(openIntent)
        .setAutoCancel(true)
        .build()
    runCatching { manager.notify(notificationId, notification) }.onFailure { AppLog.swallowed("FloatingDot", it) }
}

internal fun tryWakeLocalDirect(ctx: Context, clean: String): String? {
    if (Stop.stopped) return null
    return runCatching {
        if (PluginRegistry.manifests().isEmpty())
            BuiltinPlugins.registerAll(ctx, 145)
        val allTools = com.xlm.aperiolite.tools.McpDynamicTools.withoutMuse(defaultTools() +
            PluginRegistry.activeTools())
        val tool = DirectRouter.route(clean, allTools)
            ?: return null
        if (gateDecision(tool, clean) !=
            GateDecision.RUN_DIRECT) return null
        val r = ToolPipeline.runSingle(ctx, tool, clean, Stop.token())
        FakeToolCallGuard.directLabel(tool.name, r.ok) + r.text
    }.getOrNull()
}

/** 唤醒窗模型请求组装（纯逻辑）：历史/带屏图/原生两家分流，
 *  与原 wakeChatRequest 内联段逐行一致，只把结果交回。 */
internal class WakeChatRequestParts(val request: Request,
    val nativeGemini: Boolean, val nativeAnthropic: Boolean)

internal fun buildWakeChatRequest(baseUrl: String, model: String,
        apiKey: String, system: String, history: List<Msg>,
        imageDataUri: String,
        toolsJson: org.json.JSONArray? = null):
    WakeChatRequestParts {
    val route = AICore.route(baseUrl, apiKey, model)
    val nativeGemini = route.provider == AICore.Provider.GEMINI_NATIVE
    val nativeAnthropic = route.provider == AICore.Provider.ANTHROPIC_NATIVE
    val arr = JSONArray()
    arr.put(JSONObject().put("role", "system").put("content", system))
    // 带屏图挂最后一句用户话（账本 tool 历史在本句之后，
    // 不能按 lastIndex 判，图会挂丢）
    val lastUserIdx = history.indexOfLast { it.role == "user" }
    history.forEachIndexed { idx, m ->
        if (imageDataUri.isNotBlank() &&
            idx == lastUserIdx && m.role == "user") {
            val parts = JSONArray()
            parts.put(JSONObject().put("type", "text")
                .put("text", m.text))
            parts.put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject()
                    .put("url", imageDataUri)))
            arr.put(JSONObject().put("role", m.role)
                .put("content", parts))
        } else if (m.role == "tool" &&
            !nativeGemini && !nativeAnthropic) {
            // OpenAI 兼容层 role=tool 没 tool_call_id 会
            // 400：降级 user 侧工具结果文字；原生两家
            // convertBody 认 role=tool 并自动降级孤儿
            arr.put(JSONObject().put("role", "user")
                .put("content", "[工具结果] " + m.text))
        } else {
            arr.put(JSONObject().put("role", m.role)
                .put("content", m.text))
        }
    }
    val body = JSONObject().put("model", model)
        .put("messages", arr).put("stream", false)
        .put("max_tokens", 1024)
    // 单模型带工具（底部窗与主聊天同链路）：短名单
    // tools 进请求体，原生两家 convertBody 会转换
    if (toolsJson != null && toolsJson.length() > 0) {
        body.put("tools", toolsJson)
        body.put("tool_choice", "auto")
    }
    val req = AICore.request(baseUrl, apiKey, body)
    return WakeChatRequestParts(req, nativeGemini, nativeAnthropic)
}

/** 唤醒窗模型回答解析（纯逻辑）：失败文案/原生两家/OpenAI
 *  choices/守卫判定与原内联段一致；localDirect 只在拒绝守卫
 *  命中时才调（与原 tryWakeLocalDirect 调用时机相同）。 */
internal fun parseWakeChatAnswer(code: Int, successful: Boolean,
        raw: String?, nativeGemini: Boolean, nativeAnthropic: Boolean,
        clean: String, transientRetryDone: Boolean,
        localDirect: () -> String?): String {
    if (!successful) {
        return "模型接口返回失败（${code}），检查密钥、模型名和额度。" +
            if ((code == 429 || code == 408) &&
                transientRetryDone)
                "（已自动重试一次仍失败）" else ""
    }
    // 原生两家整段解析（Anthropic 截断/拒绝
    // 在 parseResponse 里已判 error）；非原生
    // 才落 OpenAI choices 解析
    val nativeJson = runCatching {
        JSONObject(raw.orEmpty()) }.getOrNull()
    val nativeTextError = when {
        nativeAnthropic -> AnthropicNative
            .parseResponse(nativeJson)
            .let { it.text to it.error }
        nativeGemini -> GeminiNative
            .parseResponse(nativeJson)
            .let { it.text to it.error }
        else -> "" to ""
    }
    val content = if (nativeGemini ||
        nativeAnthropic) {
        nativeTextError.first.ifBlank {
            nativeTextError.second }
    } else runCatching {
        val msg = JSONObject(raw.orEmpty())
            .getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message")
        val c0 = msg.opt("content")
        when (c0) {
            is String -> c0
            is JSONArray -> buildString {
                for (i in 0 until c0.length()) {
                    append(c0.optJSONObject(i)
                        ?.optString("text").orEmpty())
                }
            }
            else -> ""
        }
    }.getOrDefault("")
    return when {
        content.isBlank() ->
            "模型没返回内容，稍后再试，或检查模型配置。"
        ZeroActionGuard.verdict(clean, content, 0,
            withTools = false) ==
            ZeroActionGuard.Verdict.HANDOFF ->
            ZeroActionGuard.handoffText(false, false, clean)
        RefusalGuard.verdict(clean, content, 0) !=
            RefusalGuard.Verdict.ALLOW ->
            localDirect() ?:
                RefusalGuard.handoffText(clean)
        FakeToolCallGuard.looksLike(content, clean) ->
            FakeToolCallGuard.replacementFor(content)
        else -> content.trim()
    }
}

/**
 * 兼容忽略 tools 的模型把明确 JSON function-call 写进 content 的情况。
 * 只解析完整 JSON 对象，不从自然语言猜命令；结果仍进入原工具队列，
 * 由工具清单、参数校验、风险确认和权限闸门决定是否执行。
 */
private fun extractTextualWakeToolCalls(content: String): List<Pair<String, String>> {
    val out = mutableListOf<Pair<String, String>>()
    var i = 0
    while (i < content.length && out.size < 8) {
        val start = content.indexOf('{', i)
        if (start < 0) break
        var depth = 0
        var quoted = false
        var escaped = false
        var end = -1
        for (j in start until content.length) {
            val c = content[j]
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) { end = j + 1; break }
                }
            }
        }
        if (end < 0) { i = start + 1; continue }
        i = end
        val obj = runCatching {
            JSONObject(content.substring(start, end))
        }.getOrNull() ?: continue
        val nested = obj.optJSONArray("tool_calls")
        if (nested != null) {
            for (k in 0 until nested.length()) {
                val fn = nested.optJSONObject(k)?.optJSONObject("function")
                    ?: nested.optJSONObject(k) ?: continue
                val name = fn.optString("name").trim()
                val args = fn.opt("arguments")
                val argsJson = when (args) {
                    is JSONObject -> args.toString()
                    is String -> args
                    else -> ""
                }
                if (name.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")) &&
                    argsJson.isNotBlank() &&
                    runCatching { JSONObject(argsJson) }.isSuccess)
                    out += name to argsJson
                if (out.size >= 8) break
            }
        } else {
            // 兼容旧版 OpenAI function_call（非 tool_calls 数组）。
            val fn = obj.optJSONObject("function_call") ?: obj
            val name = fn.optString("name").trim()
            val args = fn.opt("arguments")
            val argsJson = when (args) {
                is JSONObject -> args.toString()
                is String -> args
                else -> ""
            }
            if (name.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")) &&
                argsJson.isNotBlank() &&
                runCatching { JSONObject(argsJson) }.isSuccess)
                out += name to argsJson
        }
    }
    return out.distinct().take(8)
}

/** 唤醒窗模型 tool_calls 解析：OpenAI choices 与原生
 *  两家统一成 (工具名, 参数JSON) 列表，调用方真执行。 */
internal fun parseWakeToolCalls(raw: String?,
        nativeGemini: Boolean,
        nativeAnthropic: Boolean): List<Pair<String, String>> {
    val json = runCatching {
        JSONObject(raw.orEmpty()) }.getOrNull() ?: return emptyList()
    if (nativeGemini) return com.xlm.aperiolite.core
        .GeminiNative.parseResponse(json).calls
        .map { it.name to it.argsJson }
    if (nativeAnthropic) return com.xlm.aperiolite.core
        .AnthropicNative.parseResponse(json).calls
        .map { it.name to it.argsJson }
    val msg = runCatching { json.getJSONArray("choices")
        .getJSONObject(0).getJSONObject("message") }
        .getOrNull() ?: return emptyList()
    val calls = msg.optJSONArray("tool_calls")
    if (calls == null || calls.length() == 0) {
        // Preserve the legacy OpenAI function_call response shape used by older providers.
        val legacy = msg.optJSONObject("function_call")
        if (legacy != null) {
            val name = legacy.optString("name")
            if (name.isNotBlank()) {
                val args = legacy.opt("arguments")
                return listOf(name to when (args) {
                    is String -> args.ifBlank { "{}" }
                    is JSONObject -> args.toString()
                    else -> "{}"
                })
            }
        }
        val content = when (val c = msg.opt("content")) {
            is String -> c
            is JSONArray -> buildString {
                for (i in 0 until c.length())
                    append(c.optJSONObject(i)?.optString("text").orEmpty())
            }
            else -> ""
        }
        return extractTextualWakeToolCalls(content)
    }
    val out = mutableListOf<Pair<String, String>>()
    for (i in 0 until calls.length()) {
        val fn = calls.optJSONObject(i)
            ?.optJSONObject("function") ?: continue
        val name = fn.optString("name")
        if (name.isBlank()) continue
        val args = fn.opt("arguments")
        out += name to when (args) {
            is String -> args.ifBlank { "{}" }
            is JSONObject -> args.toString()
            else -> "{}"
        }
    }
    return out
}

/** 任务停止小窗刷新（2026-12-23 从 FloatingDot.kt 外抽，
 *  巨型文件棘轮 3850 行；逻辑原文未动，只改扩展函数形）。 */
internal fun FloatingDotService.refreshTaskStopPill() {
    FloatingDotService.setOwnTaskState(this,
        sending && !Stop.stopped)
    val show = TaskStopLogic.shouldShow(
        FloatingTaskNotification.externalTaskRunning,
        sending, Stop.stopped,
        appForeground, mode == FloatingDotService.Mode.WAKE ||
            mode == FloatingDotService.Mode.CALL)
    if (!show) {
        if (lastPillShown) {
            stopPill?.visibility = View.INVISIBLE
            lastPillShown = false
        }
        return
    }
    val pillW = textDp(76)
    val pillH = textDp(38)
    val x = if (sideRight) screenW - pillW - dp(8) else dp(8)
    val belowY = (params?.y ?: anchorY) +
        (params?.height ?: edgeH) + dp(6)
    val y = belowY.coerceIn(dp(36),
        max(dp(36), screenH - pillH - dp(12)))
    val existing = stopPill
    if (existing == null) {
        val manager = wm ?: return
        val view = TextView(this).apply {
            text = "■ 停止"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            typeface = Typeface.DEFAULT_BOLD
            contentDescription = "停止当前任务"
            background = GradientDrawable().apply {
                cornerRadius = dp(19).toFloat()
                setColor(Color.argb(238, 255, 92, 82))
                setStroke(max(1, dp(1)),
                    Color.argb(220, 255, 255, 255))
            }
            elevation = dp(8).toFloat()
            setOnClickListener { stopTaskFromOverlay() }
        }
        val lp = WindowManager.LayoutParams(
            pillW, pillH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x; this.y = y; DisplayRefresh.applyTo(this, this@refreshTaskStopPill)
        }
        stopPill = view
        stopPillParams = lp
        runCatching { manager.addView(view, lp) }
            .onFailure { stopPill = null; stopPillParams = null }
            .onSuccess {
                lastPillShown = true; lastPillX = x; lastPillY = y
            }
        return
    }
    if (!lastPillShown || x != lastPillX || y != lastPillY) {
        stopPillParams?.let { lp ->
            lp.x = x; lp.y = y; lp.width = pillW; lp.height = pillH
            runCatching { wm?.updateViewLayout(existing, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }
        existing.visibility = View.VISIBLE
        lastPillShown = true; lastPillX = x; lastPillY = y
    }
}

// 光点面板构建（2026-12-24 性能攒批从 FloatingDot.kt 拆出，
// 巨型文件棘轮 3850）：扩展函数，字段/回调走 internal，
// 表达式与文案原文未动。
internal fun FloatingDotService.buildPanel(): LinearLayout {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(Color.WHITE)
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
        elevation = dp(10).toFloat()
        visibility = View.GONE
        // 窗内空白处点击自己吃掉，不穿透到下面的应用
        isClickable = true
    }
    // 顶部拉手：上下拖改小窗高度
    val grip = FrameLayout(this).apply {
        contentDescription = "上下拖动调整小窗高度"
        addView(View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(Color.argb(120, 130, 145, 165))
            }
        }, FrameLayout.LayoutParams(dp(46), dp(5), Gravity.CENTER))
    }
    attachPanelResize(grip)
    box.addView(grip, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(24)))
    val header = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    // Aperio AI 光点 + 名字 + 在线状态
    header.addView(GlassOrbView(this).apply {
        edgeMode = false
        contentDescription = "Aperio AI"
    }, LinearLayout.LayoutParams(dp(54), dp(54)))
    val titleBox = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), 0, dp(4), 0)
    }
    titleBox.addView(TextView(this).apply {
        text = "Aperio"
        setTextColor(Color.rgb(36, 52, 71))
        textSize = 16f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        typeface = Typeface.DEFAULT_BOLD
    })
    val status = TextView(this).apply {
        text = "在线 · AI 助手"
        setTextColor(Color.rgb(90, 140, 110))
        textSize = 11f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    statusView = status
    titleBox.addView(status)
    header.addView(titleBox, LinearLayout.LayoutParams(
        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    header.addView(TextView(this).apply {
        text = "收起"
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(55, 105, 155))
        textSize = 12f
        minWidth = dp(56); minHeight = dp(42)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.rgb(248, 250, 252))
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
        setOnClickListener { showEdge(animated = true) }
    }, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).apply {
        rightMargin = dp(12)
    })
    header.addView(TextView(this).apply {
        text = "×"
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(100, 115, 135))
        textSize = 22f
        minWidth = dp(44); minHeight = dp(42)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.rgb(248, 250, 252))
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
        contentDescription = "关闭悬浮助手"
        setOnClickListener {
            PermissionGuard.setFloatingDesired(this@buildPanel, false)
            stopSelf()
        }
    }, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)))
    attachDrag(header, fromPanel = true)
    box.addView(header)

    // 气泡对话：左侧助手回复 + 右侧用户消息
    val chatCol = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(8), 0, dp(4))
    }
    panelChatColumn = chatCol
    val panelHistory = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(6))
    }
    panelHistoryColumn = panelHistory
    chatCol.addView(panelHistory)
    val mine = TextView(this).apply {
        setTextColor(Color.rgb(40, 58, 84))
        textSize = 14f
        setLineSpacing(0f, 1.18f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        val apPrefs = com.xlm.aperiolite.data.Store(this@buildPanel)
        background = floatingBubbleBg(mine = true, dp = ::dp, fillColorHex = apPrefs.userBubbleColor, opacity = apPrefs.bubbleOpacity, style = apPrefs.bubbleStyle)
        visibility = View.GONE
    }
    userBubble = mine
    chatCol.addView(mine, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        gravity = Gravity.END
        leftMargin = dp(36)
    })
    val body = TextView(this).apply {
        text = "你好，我是 Aperio。\n点按说话，或输入消息。"
        setTextColor(Color.rgb(52, 70, 92))
        textSize = 14f
        setLineSpacing(0f, 1.18f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        val apPrefs = com.xlm.aperiolite.data.Store(this@buildPanel)
        background = floatingBubbleBg(mine = false, dp = ::dp, fillColorHex = apPrefs.aiBubbleColor, opacity = apPrefs.bubbleOpacity, style = apPrefs.bubbleStyle)
    }
    bodyView = body
    chatCol.addView(body, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        gravity = Gravity.START
        rightMargin = dp(36)
        topMargin = dp(8)
    })
    val scroll = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(chatCol)
        setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val child = getChildAt(0)
            val distance = (child?.height ?: 0) - height - scrollY
            chatFollowBottom = distance <= dp(96)
        }
    }
    chatScroll = scroll
    chatCol.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (chatFollowBottom) scroll.post {
            if (chatFollowBottom) scroll.fullScroll(View.FOCUS_DOWN)
        }
    }
    scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    box.addView(scroll, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

    // 快捷小胶囊（预览图同款），点一下直接发
    val chips = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(2), 0, dp(8))
    }
    listOf("陪我聊会天", "讲个故事吧", "今天有点累").forEachIndexed { i, t ->
        chips.addView(smallButton(this, ::dp, t) {
            inputView?.setText(t)
            sendFromPanel()
        }, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (i > 0) leftMargin = dp(6)
        })
    }
    box.addView(chips)

    val input = EditText(this).apply {
        hint = "发送消息给 Aperio…"
        setTextColor(Color.rgb(36, 52, 71))
        setHintTextColor(Color.argb(150, 90, 120, 150))
        textSize = 14f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(Color.argb(190, 255, 255, 255))
            setStroke(max(1, dp(1)), Color.rgb(226, 232, 240))
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                scheduleIdle()
                // 预览改字实时同步用户气泡，所见即所发
                if (panelPreviewText.isNotEmpty()) {
                    val t = s?.toString().orEmpty()
                    userBubble?.apply {
                        text = t; visibility = View.VISIBLE
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        setOnFocusChangeListener { _, has ->
            setOverlayImeFocus(has)
            if (has) {
                scheduleIdle()
                chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
            } else handler.postDelayed({
                if (inputView?.hasFocus() != true &&
                    wakeInput?.hasFocus() != true) setOverlayImeFocus(false)
            }, 250L)
        }
    }
    inputView = input
    box.addView(input, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT))

    val actions = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(9), 0, 0)
    }
    actions.addView(actionButton(this, ::dp, "共享屏") {
        runCatching {
            if (ScreenShareSession.active) {
                startService(Intent(this, ScreenShareService::class.java)
                    .setAction(ScreenShareService.ACTION_STOP))
            } else {
                startActivity(Intent(this, ScreenShareActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }.onFailure { AppLog.swallowed("FloatingDot", it) }
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f))
    val callBtn = actionButton(this, ::dp, if (liveCallMode) "挂断" else "通话") {
        toggleLiveCall()
    }
    liveCallBtn = callBtn
    actions.addView(callBtn, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f).apply {
        leftMargin = dp(6)
    })
    actions.addView(actionButton(this, ::dp, "说话") { startListening() },
        LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
            leftMargin = dp(6)
        })
    actions.addView(actionButton(this, ::dp, "发送") { sendFromPanel() },
        LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
            leftMargin = dp(6)
        })
    actions.addView(actionButton(this, ::dp, "打开") {
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
        leftMargin = dp(6)
    })
    box.addView(actions)
    // 语音预览行：识别完不立刻发，先看/改再发（Mimir 预览态）
    val previewRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(8), 0, 0)
        visibility = View.GONE
    }
    previewRow.addView(actionButton(this, ::dp, "发送这句") {
        val t = PanelVoicePreviewLogic.sendText(
            inputView?.text?.toString().orEmpty(), panelPreviewText)
        clearPanelPreview()
        inputView?.setText(t)
        sendFromPanel()
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f))
    previewRow.addView(actionButton(this, ::dp, "改字") {
        inputView?.apply {
            requestFocus(); setSelection(text.length)
        }
        setBody("直接改输入框里的字，气泡会跟着变，改完点「发送这句」。")
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
        leftMargin = dp(6)
    })
    previewRow.addView(actionButton(this, ::dp, "重说") {
        panelRespeaking = true
        setBody("重新听…没听清会保留刚才这句，不丢字。")
        startListening()
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
        leftMargin = dp(6)
    })
    previewRow.addView(actionButton(this, ::dp, "取消") {
        clearPanelPreview()
        inputView?.setText("")
        userBubble?.visibility = View.GONE
        setBody("已取消这句，没发送。")
        scheduleIdle()
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
        leftMargin = dp(6)
    })
    panelPreviewRow = previewRow
    box.addView(previewRow)
    val circleRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(8), 0, 0)
    }
    circleRow.addView(actionButton(this, ::dp, "◎ 圈选翻译/搜索") {
        // 瞬间贴边+立刻进圈选：旧版等 450ms 动画再等截屏
        // 180ms，点了半秒多没反应；贴边一帧就落位，
        // fastCapture 只等一帧截，不把小窗截进去
        showEdge(animated = false, dock = true)
        val (ok, msg) = CircleTranslateService.start(this,
            fastCapture = true)
        if (!ok) { showPanel(); setBody(msg) }
    }, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT))
    box.addView(circleRow)
    return box
}

/**
 * 唤醒窗问当前页面：截一次当前屏（藏自家窗/虚拟屏），
 * 屏幕文字+截图（模型能看图才带图）给模型边看边答；
 * 截不到明说卡点，会话不结束接着听。
 */
internal fun FloatingDotService.captureWakeScreen(clean: String, gen: Int) {
    wakeAnswer?.text = "正在看当前屏…"
    com.xlm.aperiolite.core.CallScreenCapture
        .capture(this) { screen ->
            handler.post {
                if (gen != wakeGen || destroyed)
                    return@post
                if (!screen.hasScreen) {
                    finishWake(gen, clean,
                        screen.error.ifBlank {
                            "当前屏没截到，检查根、" +
                                "Shizuku、无障碍授权"
                        } + "。接着说就行。")
                } else {
                    val hint = buildString {
                        append("用户边操作边问，附的是他问")
                        append("这句时当前手机屏幕")
                        append(if (screen.imageDataUri
                                .isNotEmpty()) "截图和文字"
                            else "文字")
                        append("。只根据当前画面回答，指出")
                        append("点哪里、下一步做什么，短句")
                        append("口语化；看不清或画面里没有")
                        append("就明说，不要编。")
                        if (screen.packageName.isNotBlank())
                            append("当前应用包名：")
                                .append(screen.packageName)
                                .append("。")
                        if (screen.screenText.isNotBlank())
                            append("屏幕文字：")
                                .append(screen.screenText
                                    .take(3000))
                    }
                    modelWakeChat(clean, gen, hint,
                        screen.imageDataUri)
                }
            }
        }
}

// 底部胶囊窗构建（2026-12-24 修复批从 FloatingDot.kt 拆出，
// 巨型文件棘轮 3850）：扩展函数，字段/回调走 internal，
// 表达式与文案原文未动。
/**
 * 小 Bixby 底部胶囊窗（用户截图同款）：倾听时只有底部一条胶囊
 * （AI 光点 + 正在倾听…/实时文字 + 键盘键），听完向上展开成气泡窗
 * （右蓝气泡是你说的、左白气泡是回答、底部胶囊变正在响应/打字）。
 * 不再用侧边小窗接唤醒，也不听完就把 AP 拉到前台。
 */
internal fun FloatingDotService.buildWakeSheet(): LinearLayout {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(6), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(26).toFloat()
            setColor(Color.WHITE)
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
        elevation = dp(12).toFloat()
        visibility = View.GONE
        isClickable = true
    }
    // 显式导航：收起只折叠为胶囊，关闭才结束会话。
    val topBar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), 0, 0, dp(8))
    }
    topBar.addView(TextView(this).apply {
        text = "Aperio"
        setTextColor(Color.rgb(36, 52, 71))
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
    }, LinearLayout.LayoutParams(0, dp(38), 1f))
    topBar.addView(smallButton(this, ::dp, "收起") {
        showWakeSheet(expanded = false)
    })
    topBar.addView(smallButton(this, ::dp, "×") {
        closeWakeSheet()
    }, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
    box.addView(topBar)

    // 保留轻量拖拽把手，作为按钮之外的快捷手势。
    var handleDownY = 0f
    val handle = View(this).apply {
        background = GradientDrawable().apply {
            cornerRadius = dp(3).toFloat()
            setColor(Color.argb(120, 130, 145, 165))
        }
        contentDescription = "向下拖动关闭唤醒窗"
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { handleDownY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    if (e.rawY - handleDownY > dp(56)) closeWakeSheet()
                    true
                }
                MotionEvent.ACTION_UP -> false
                else -> false
            }
        }
    }
    box.addView(handle, LinearLayout.LayoutParams(dp(46), dp(5)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        bottomMargin = dp(8)
    })

    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    wakeContent = content
    val history = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(8))
    }
    wakeHistoryColumn = history
    content.addView(history)
    // 右蓝气泡（你说的）+ 暂停键，像截图里那颗 ⏸
    val userRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    userRow.addView(View(this), LinearLayout.LayoutParams(0, dp(1), 1f))
    val mine = TextView(this).apply {
        setTextColor(Color.rgb(36, 52, 71))
        textSize = 15.5f
        setLineSpacing(0f, 1.18f)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        maxWidth = max(dp(160), wakeW - dp(120))
        val apPrefs = com.xlm.aperiolite.data.Store(this@buildWakeSheet)
        background = floatingBubbleBg(mine = true, dp = ::dp, fillColorHex = apPrefs.userBubbleColor, opacity = apPrefs.bubbleOpacity, style = apPrefs.bubbleStyle)
    }
    wakeUserBubble = mine
    userRow.addView(mine, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT))
    val pause = TextView(this).apply {
        text = "⏸"
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(52, 70, 92))
        textSize = 15f
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(235, 255, 255, 255))
            setStroke(max(1, dp(1)), Color.argb(150, 190, 205, 225))
        }
        setOnClickListener { pauseWake() }
    }
    wakePauseBtn = pause
    userRow.addView(pause, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
        leftMargin = dp(10)
    })
    content.addView(userRow)

    val answer = TextView(this).apply {
        setTextColor(Color.rgb(36, 52, 71))
        textSize = 16f
        setLineSpacing(0f, 1.22f)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = floatingBubbleBg(mine = false, dp = ::dp)
    }
    wakeAnswer = answer
    content.addView(answer, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        gravity = Gravity.START
        rightMargin = dp(44)
        topMargin = dp(12)
    })

    val decisionRow = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(dp(4), dp(4), dp(4), 0)
    }
    wakeDecisionRow = decisionRow
    content.addView(decisionRow)

    // 扣费生成确认行：说「确认」或点按钮都行，不拉 AP
    val confirmRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(10), 0, 0)
        visibility = View.GONE
    }
    wakeConfirmRow = confirmRow
    confirmRow.addView(actionButton(this, ::dp, "取消") {
        if (listening) stopListening()
        wakeConfirmListening = false
        val pending = pendingWakeTool
        pendingWakeTool = null
        disarmWakePendingTimeout()
        confirmRow.visibility = View.GONE
        if (pending != null) cancelWakePending(pending)
    }.apply { minHeight = dp(40) }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    confirmRow.addView(actionButton(this, ::dp, "确认执行") {
        if (listening) stopListening()
        wakeConfirmListening = false
        val pending = pendingWakeTool ?: return@actionButton
        pendingWakeTool = null
        disarmWakePendingTimeout()
        confirmRow.visibility = View.GONE
        confirmWakePending(pending)
    }.apply { minHeight = dp(40) }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f).apply {
        leftMargin = dp(8)
    })
    content.addView(confirmRow)

    // 答完的顺手入口：点「再说一句」继续语音输入
    val chips = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(12), 0, dp(2))
        visibility = View.GONE
    }
    wakeChipsRow = chips
    chips.addView(smallButton(this, ::dp, "🎙 再说一句") {
        // 连续对话续听中已经在听了，点它别重开一轮清回答
        if (!listening) startListening(wake = true, retry = 2)
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    chips.addView(smallButton(this, ::dp, "⌨ 输入文字") {
        focusWakeInput()
    }, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        leftMargin = dp(8)
    })
    chips.addView(smallButton(this, ::dp, "打开 Aperio") { openAperioFromWake() },
        LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(8)
        })
    content.addView(chips)

    val scroll = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        addView(content)
    }
    box.addView(scroll, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

    // 底部胶囊：AI 光点 + 倾听/响应/打字 + 键盘（或发送/暂停）键
    val capsule = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(Color.WHITE)
            setStroke(max(1, dp(1)), Color.rgb(230, 236, 244))
        }
    }
    capsule.addView(GlassOrbView(this).apply {
        edgeMode = false
        contentDescription = "Aperio AI"
    }, LinearLayout.LayoutParams(dp(56), dp(56)))
    val input = EditText(this).apply {
        hint = "正在倾听..."
        setTextColor(Color.rgb(36, 52, 71))
        setHintTextColor(Color.argb(170, 90, 120, 150))
        textSize = 16f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(Color.TRANSPARENT)
        }
        imeOptions = EditorInfo.IME_ACTION_SEND
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedFromWake(); true
            } else false
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                // 打字期间取消收窗计时；逐字续期持有令牌
                // （不靠 15 秒租约），打多久待命都让开
                handler.removeCallbacks(idleRunnable)
                if (hasFocus()) holdMicForTyping()
                refreshWakeCapsuleBtn()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        setOnFocusChangeListener { _, has ->
            setOverlayImeFocus(has)
            if (!has) handler.postDelayed({
                if (inputView?.hasFocus() != true &&
                    wakeInput?.hasFocus() != true) setOverlayImeFocus(false)
            }, 250L)
            // 点输入框打字 = 不听了：停听、取消连续对话自动续听，
            // 不让两边抢麦，答完也不再自动开麦
            if (has) {
                // 用户主动点输入框=还要用窗，取消销毁 TTL
                // （闲置收窗带复检仍兜底，不无限挂）
                cancelWakeDestroyTtl()
                handler.removeCallbacks(idleRunnable)
                wakeVoiceSession = false
                wakeContinuous = false
                wakeFollowUpListening = false
                wakeSpeaker?.stop()
                // 打字了就放插话监听（不再录音听插话）；
                // 待命持有+前台服务保留保活底部窗，发送时
                // dispatch 会重新持有插话监听
                releaseBarge()
                if (listening) stopListening()
                wakeInput?.hint = "输入文字…"
                // 打字持有待命让开（令牌）：聚焦不打字也
                // 不让租约到期后待命回来录音占麦
                holdMicForTyping()
                refreshWakeCapsuleBtn()
            } else {
                // 失焦且会话闲着放持有，待命回来能再喊；
                // 排闲置收窗，空白聚焦不无限挂窗
                releaseMicForTyping()
                scheduleIdle()
            }
        }
    }
    wakeInput = input
    capsule.addView(input, LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    val btn = TextView(this).apply {
        text = "⏸"
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(52, 70, 92))
        textSize = 16f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        minWidth = dp(52); minHeight = dp(40)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.argb(170, 255, 255, 255))
            setStroke(max(1, dp(1)), Color.argb(140, 190, 205, 225))
        }
        setOnClickListener {
            when {
                // 打了字优先发送：听/答进行中也能打字插话，
                // 以前按钮被暂停占住、字发不出去
                wakeInput?.text?.toString()?.isNotBlank() == true ->
                    sendTypedFromWake()
                listening || sending -> pauseWake()
                else -> focusWakeInput()
            }
        }
    }
    wakeCapsuleBtn = btn
    capsule.addView(btn, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT))
    box.addView(capsule, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    return box
}


/** 将最近保存的会话绘制到悬浮小窗；只读历史，不改变主聊天记录。 */
private fun FloatingDotService.renderFloatingHistory(target: LinearLayout?) {
    target ?: return
    target.removeAllViews()
    val history = runCatching { Store(this).loadHistory() }
        .getOrDefault(emptyList())
        .filter { it.text.isNotBlank() }
        .takeLast(30)
    if (history.isEmpty()) {
        val hint = TextView(this).apply {
            text = "这里会显示最近的聊天记录"
            setTextColor(Color.rgb(105, 125, 148))
            textSize = 12f
            setPadding(dp(8), dp(8), dp(8), dp(12))
        }
        target.addView(hint)
        return
    }
    history.forEach { msg ->
        val mine = msg.role == "user"
        val bubble = TextView(this).apply {
            text = (if (mine) msg.text else {
                val audience = com.xlm.aperiolite.core.ResultAudience
                    .forScreen(msg.text)
                val decision = com.xlm.aperiolite.core.AssistantDecision
                    .parse(audience)
                ToolReplySplit.answer(decision?.body ?: audience)
            }).take(1600)
            setTextColor(if (mine) Color.rgb(40, 58, 84)
                else Color.rgb(52, 70, 92))
            textSize = 13.5f
            setLineSpacing(0f, 1.16f)
            setPadding(dp(11), dp(8), dp(11), dp(8))
            maxWidth = (screenW * 0.78f).toInt()
            background = if (mine) GradientDrawable().apply {
                cornerRadius = dp(17).toFloat()
                setColor(Color.rgb(245, 247, 250))
            } else GradientDrawable().apply {
                cornerRadius = dp(17).toFloat()
                setColor(Color.argb(205, 255, 255, 255))
                setStroke(max(1, dp(1)),
                    Color.argb(95, 175, 195, 218))
            }
        }
        target.addView(bubble, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            leftMargin = if (mine) dp(34) else 0
            rightMargin = if (mine) 0 else dp(34)
            topMargin = dp(5)
            bottomMargin = dp(2)
        })
    }
}

/** 最近对话分别显示在普通光点小窗和语音小窗。 */
internal fun FloatingDotService.refreshPanelConversationHistory() =
    renderFloatingHistory(panelHistoryColumn)

internal fun FloatingDotService.refreshWakeConversationHistory() =
    renderFloatingHistory(wakeHistoryColumn)

/** 回复结束 5 秒没下一条自动结束会话（用户定死，
 *  判定见 FollowUpSilenceLogic）：按最后真说话活动算，
 *  刚开口等临时文字不误结束；临时文字卡住满 5 秒也
 *  结束释放，不无限占麦。静默重试轮共用这一条计时，
 *  开麦时刻认第一轮续听的 listenStartedAt 不被重试
 *  刷新拖长——重试 startListening 会刷新它，这里在
 *  排计时时先快照。 */
internal fun FloatingDotService.scheduleFollowUpSilenceCheck(gen: Int) {
    // 链时刻快照：重试轮重排检查时链起点不变（第一轮
    // 续听定死），活动/临时文字读链字段的最新真说话
    // 时刻——重试开麦刷新 listenStartedAt/活动时刻
    // 不许把 5 秒拖长。gen 必须是 startListening 之后
    // 的 wakeGen，旧代次到点直接返回是旧死代码根因
    val listenStart = followUpChainStartAt
    if (listenStart <= 0L) return
    fun check(delayMs: Long) {
        handler.postDelayed({
            if (destroyed || gen != wakeGen ||
                !wakeContinuous || !wakeVoiceSession ||
                sending || pendingWakeTool != null)
                return@postDelayed
            when (val d = FollowUpSilenceLogic.decide(
                System.currentTimeMillis(), listenStart,
                followUpChainPartialAt,
                followUpChainActivityAt)) {
                is FollowUpSilenceLogic.Decision.End ->
                    endWakeContinuous(
                        "5秒没说话，会话结束。再喊「小欧小欧」接着聊。")
                is FollowUpSilenceLogic.Decision.Recheck ->
                    check(d.delayMs)
            }
        }, delayMs)
    }
    check(FollowUpSilenceLogic.SILENCE_MS)
}

// applyModeVisuals 已外抽 FloatingDotViews.kt（巨型文件门禁真拆分）。
internal fun FloatingDotService.applyModeVisuals() {
    val svc = this
    val lp = params ?: return
    // 只有小窗需要键盘焦点；光点/贴边不抢焦点。
    // 小窗/完整光点时监听窗外点击（点外面收回贴边），贴边时不监听。
    lp.flags = when (mode) {
        Mode.PANEL, Mode.WAKE ->
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        Mode.DOT -> WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        Mode.EDGE, Mode.CALL ->
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    }
    panel?.visibility = if (mode == Mode.PANEL) View.VISIBLE else View.GONE
    wakeSheet?.visibility = if (mode == Mode.WAKE) View.VISIBLE else View.GONE
    callSheet?.visibility = if (mode == Mode.CALL) View.VISIBLE else View.GONE
    orb?.apply {
        visibility = if (mode == Mode.PANEL || mode == Mode.WAKE ||
            mode == Mode.CALL)
            View.GONE else View.VISIBLE
        edgeMode = mode == Mode.EDGE
        sideRight = svc.sideRight
        layoutParams = FrameLayout.LayoutParams(
            if (mode == Mode.EDGE) edgeW else dotW,
            if (mode == Mode.EDGE) edgeH else dotH
        )
        invalidate()
    }
    root?.let { runCatching { wm?.updateViewLayout(it, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
}

// 唤醒 companion 入口已外抽 FloatingDotViews.kt（巨型文件上限真拆分）。
/** 唤醒命中弹底部胶囊窗。没悬浮窗权限/起不来返回
 *  false，唤醒服务重试底部窗；只有没权限才主界面。 */
internal fun FloatingDotService.Companion.showWakePanel(ctx: Context, partial: String): Boolean {
    if (android.os.Build.VERSION.SDK_INT >= 23 &&
        !android.provider.Settings.canDrawOverlays(ctx)) return false
    pendingWakePartial = partial
    val inst = instance
    if (inst != null && !inst.destroyed && inst.root != null) {
        // AP 在前台也弹：以前这里直接 return false 走兜底拉 AP，
        // 第一次打开 AP 后再喊就没反应
        inst.handler.post {
            ServiceGuard.guardUnit("FloatingDot") {
                inst.root?.visibility = View.VISIBLE
                inst.showWakePanelInternal(partial)
            }
        }
        return true
    }
    return runCatching {
        ctx.startForegroundService(Intent(ctx, FloatingDotService::class.java)
            .setAction(ACTION_WAKE_PANEL))
        true
    }.getOrDefault(false)
}

/** 唤醒同一轮识别的实时文字刷进底部胶囊。 */
internal fun FloatingDotService.Companion.updateWakePartial(ctx: Context, text: String) {
    pendingWakePartial = text
    val inst = instance ?: return
    inst.handler.post { inst.updateWakePartialInternal(text) }
}

/** 唤醒只喊了词、没带指令：底部胶囊接着听一句。 */
internal fun FloatingDotService.Companion.startWakeListening(ctx: Context): Boolean {
    if (android.os.Build.VERSION.SDK_INT >= 23 &&
        !android.provider.Settings.canDrawOverlays(ctx))
        return false
    val inst = instance
    if (inst != null && !inst.destroyed && inst.root != null) {
        // AP 在前台也弹：以前这里直接 return false 走兜底拉 AP，
        // 第一次打开 AP 后再喊就没反应
        inst.handler.post {
            ServiceGuard.guardUnit("FloatingDot") {
                inst.root?.visibility = View.VISIBLE
                inst.ackThenListenInternal()
            }
        }
        return true
    }
    return runCatching {
        ctx.startForegroundService(Intent(ctx, FloatingDotService::class.java)
            .setAction(ACTION_WAKE_LISTEN))
        true
    }.getOrDefault(false)
}

/** 唤醒同一轮已听完指令：交底部窗展开回答，就在窗里办完。 */
internal fun FloatingDotService.Companion.wakeCommandFinal(ctx: Context, text: String): Boolean {
    if (android.os.Build.VERSION.SDK_INT >= 23 &&
        !android.provider.Settings.canDrawOverlays(ctx))
        return false
    pendingWakePartial = text
    val inst = instance
    if (inst != null && !inst.destroyed && inst.root != null) {
        // AP 在前台也弹：以前这里直接 return false 走兜底拉 AP，
        // 第一次打开 AP 后再喊就没反应
        inst.handler.post {
            ServiceGuard.guardUnit("FloatingDot") {
                inst.root?.visibility = View.VISIBLE
                inst.showWakePanelInternal(text)
                inst.dispatchWakeFinalInternal(text)
            }
        }
        return true
    }
    return runCatching {
        ctx.startForegroundService(Intent(ctx, FloatingDotService::class.java)
            .setAction(ACTION_WAKE_FINAL)
            .putExtra(EXTRA_WAKE_TEXT, text))
        true
    }.getOrDefault(false)
}

// 状态刷新已外抽 FloatingDotViews.kt（巨型文件上限真拆分）。
internal fun FloatingDotService.refreshStatus() {
    if (listening || sending) return
    val store = statusStore ?: return
    val inbox = runCatching { store.loadNodeInbox() }.getOrNull()
    var latestStatus = ""
    var latestResult = ""
    if (inbox != null && inbox.length() > 0) {
        val t = inbox.optJSONObject(inbox.length() - 1)
        latestStatus = t?.optString("status").orEmpty()
        latestResult = t?.optString("result").orEmpty()
    }
    val text = when {
        Stop.stopped -> "已停止"
        latestStatus.contains("待") || latestStatus.contains("处理") ->
            "任务处理中…"
        latestResult.isNotEmpty() -> "有回复"
        else -> "在线 · 陪你一起 ☁"
    }
    setStatus(text)
    val nowBusy = text.contains("处理中")
    if (orb?.busy != nowBusy) {
        orb?.busy = nowBusy
        orb?.invalidate()
    }
}

internal fun FloatingDotService.setStatus(text: String) {
    if (statusView?.text?.toString() != text) statusView?.text = text
    orb?.activityState = OrbActivityStateLogic.fromStatus(text)
}

internal fun FloatingDotService.setBody(text: String) {
    // 只写小窗正文，绝不顺手覆盖唤醒窗回答气泡：
    // 以前续听 startListening 的「说吧，文字会实时
    // 显示…」经这里把刚答完的时间盖掉，问现在几点
    // 看着像没回答（2026-12-17 20:01 真机截图）。
    // 唤醒窗文字一律由 wakeAnswer 显式写入。
    bodyView?.text = text
    if (text.isNotBlank()) scrollChatToBottom(force = true)
}

/** 小窗高度拖拽：贴底时底边不动，否则同步挪 y；松手记住高度。 */
private fun FloatingDotService.attachPanelResize(handle: View) {
    var downY = 0f
    var startH = 0
    var startY = 0
    handle.setOnTouchListener { _, e ->
        val lp = params ?: return@setOnTouchListener false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = e.rawY; startH = lp.height; startY = lp.y
                handler.removeCallbacks(idleRunnable)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val bottom = (lp.gravity and Gravity.BOTTOM) == Gravity.BOTTOM
                val room = if (bottom) screenH - lp.y - dp(40)
                    else startY + startH - dp(36)
                val h = (startH - (e.rawY - downY).toInt())
                    .coerceIn(dp(280), max(dp(280), minOf(room, panelMaxH)))
                if (!bottom) lp.y = startY + startH - h
                lp.height = h
                root?.let { runCatching { wm?.updateViewLayout(it, lp) }
                    .onFailure { AppLog.swallowed("FloatingDot", it) } }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                savePanelHeight(lp.height)
                scheduleIdle()
                true
            }
            else -> false
        }
    }
}
