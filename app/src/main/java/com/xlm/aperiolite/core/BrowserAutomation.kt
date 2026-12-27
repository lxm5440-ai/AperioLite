package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexBrowserAutomation1 by lazy { Regex(
                "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
                    "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}") }
private val cachedRegexBrowserAutomation2 by lazy { Regex("^[a-z][a-z0-9+.-]*:") }

/**
 * 通用浏览器自动化（模型在网页里点击/填表/滚动，登录后连续操作）。
 *
 * 通用浏览器在独立进程（:browser_general）+ 独立数据目录（general），
 * 主进程的工具摸不到它的 WebView，所以走跨进程命令队列：
 * 工具把命令写成应用私有目录里的文件（临时文件+改名，原子落盘），
 * 仅启动后台浏览器宿主服务，不拉起浏览器 Activity 或可见小窗；浏览器进程轮询
 * 认领命令（改名防重复执行）、在自己的 WebView 里执行、把结果写回
 * 结果文件，工具轮询结果文件等回传，超时明说并写取消标记，
 * 过期/被取消的命令浏览器直接丢弃，不会事后偷偷执行。
 *
 * 登录态就是通用浏览器自己的 Cookie：用户手动登一次（验证码/扫码
 * 也由用户在前台完成），之后模型多步操作共用同一登录态，不用重登。
 *
 * 密码等敏感值不进命令文件：只经 Intent 送进浏览器进程内存，
 * 用完即删；结果/快照永不回显任何输入框的值（只报已填/空），
 * 本文件不打日志。JS 注入时所有用户字符串都经 JSONObject.quote
 * 转义成字符串字面量，不拼裸文本，防注入。
 */
object BrowserAutomation {

    const val EXTRA_CMD_ID = "browser_auto_cmd_id"
    const val EXTRA_SENSITIVE_VALUE = "browser_auto_sensitive_value"
    const val EXTRA_BACKGROUND = "browser_auto_background"
    const val EXTRA_HOST_ACTION = "browser_host_action"
    const val HOST_ACTION_COMMAND = "command"
    const val HOST_ACTION_RESUME = "resume"
    const val HOST_ACTION_STOP = "stop"
    const val ACTION_TASK_STATE_CHANGED = "com.xlm.aperiolite.BROWSER_TASK_STATE_CHANGED"

    private const val DIR = "browser_automation"
    private const val MANUAL_TAKEOVER_FILE = "manual_takeover"
    private const val NEED_USER_FILE = "need_user_notice"
    private const val TASK_STATE_FILE = "task_state.json"

    enum class TaskStatus {
        IDLE, RUNNING, NEED_USER, PAUSED, COMPLETED, FAILED, CANCELLED
    }

    /** 跨进程实时同步的网页任务状态快照（主进程卡片与后台宿主共用）。 */
    data class TaskState(
        val taskId: String = "",
        val currentStep: String = "",
        val taskStatus: TaskStatus = TaskStatus.IDLE,
        val pageUrl: String = "",
        val pageTitle: String = "",
        val screenshotPath: String = "",
        val needUser: Boolean = false,
        val needUserReason: String = "",
        val lastUpdated: Long = 0L
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("taskId", taskId)
            .put("currentStep", currentStep.take(240))
            .put("taskStatus", taskStatus.name)
            .put("pageUrl", redactUrl(pageUrl))
            .put("pageTitle", pageTitle.take(160))
            .put("screenshotPath", screenshotPath)
            .put("needUser", needUser)
            .put("needUserReason", needUserReason.take(240))
            .put("lastUpdated", lastUpdated)

        companion object {
            fun fromJson(raw: String): TaskState? {
                val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
                val status = runCatching {
                    TaskStatus.valueOf(o.optString("taskStatus", TaskStatus.IDLE.name))
                }.getOrDefault(TaskStatus.IDLE)
                return TaskState(
                    taskId = o.optString("taskId"),
                    currentStep = o.optString("currentStep"),
                    taskStatus = status,
                    pageUrl = o.optString("pageUrl"),
                    pageTitle = o.optString("pageTitle"),
                    screenshotPath = o.optString("screenshotPath"),
                    needUser = o.optBoolean("needUser"),
                    needUserReason = o.optString("needUserReason"),
                    lastUpdated = o.optLong("lastUpdated", 0L)
                )
            }
        }
    }
    private const val MAX_VALUE_LEN = 4000
    private const val MAX_TARGET_LEN = 500
    private const val MAX_RESULT_LEN = 10000
    /**
     * 多步防失控顶（不是步数限制）：正常长流程几十步远
     * 够不到；每步最长等 35 秒，500 步理论上能跑数小时，
     * 顶只拦模型把步骤清单写爆的失控情况。用户停止在
     * 每步开始与等待中都查，任一步失败停下逐件明说。
     */
    const val MAX_STEPS = 500
    private const val CLEANUP_AGE_MS = 10 * 60 * 1000L

    val ACTIONS = setOf("open", "read", "click", "fill", "scroll", "back", "reload",
        "eval", "hover", "select", "wait", "press", "console")

    data class Outcome(
        val ok: Boolean, val text: String,
        val url: String = "", val title: String = "",
        /** True only when this result is the fresh page snapshot consumed at handoff. */
        val handoffSnapshot: Boolean = false
    )

    /** A consumed handoff snapshot invalidates the remainder of a pre-handoff batch. */
    internal fun shouldStopStepsAfterHandoff(outcome: Outcome): Boolean =
        outcome.handoffSnapshot

    /** 一条命令。sensitive 时 value 为空，真值只在浏览器进程内存里。 */
    data class Command(
        val id: String, val action: String, val url: String,
        val targetText: String, val selector: String, val value: String,
        val sensitive: Boolean, val submit: Boolean,
        val direction: String, val amount: Int,
        val timeoutMs: Long, val createdAt: Long
    )

    // ---------- 用户接管控制（跨进程文件闸门） ----------

    /**
     * 用户手动接管时暂停后续自动命令派发。使用应用私有文件而非
     * SharedPreferences，避免 :browser_general 与主进程多进程缓存不一致。
     * 已经开始的单条动作不强杀；完成后不会继续派发下一条。
     */
    fun isManualTakeover(ctx: Context): Boolean =
        File(dir(ctx), MANUAL_TAKEOVER_FILE).isFile

    fun setManualTakeover(ctx: Context, enabled: Boolean): Boolean {
        val commandDir = dir(ctx)
        val marker = File(commandDir, MANUAL_TAKEOVER_FILE)
        if (!enabled) {
            val ok = !marker.exists() || marker.delete()
            if (ok) {
                clearNeedUser(ctx)
                updateTaskState(ctx) { cur ->
                    cur.copy(
                        taskStatus = if (cur.taskStatus == TaskStatus.PAUSED || cur.taskStatus == TaskStatus.NEED_USER) {
                            TaskStatus.IDLE
                        } else cur.taskStatus,
                        currentStep = if (cur.taskStatus == TaskStatus.PAUSED || cur.taskStatus == TaskStatus.NEED_USER) {
                            "已交回 AP，等待下一步指令"
                        } else cur.currentStep,
                        needUser = false,
                        needUserReason = "",
                        lastUpdated = System.currentTimeMillis()
                    )
                }
            }
            return ok
        }
        if (!writeAtomic(marker, "1")) return false

        // 接管开始时取消尚未认领的旧命令，防止用户交回后重放
        // 接管前排队的步骤。正在执行的 .running 单步不强杀。
        commandDir.listFiles { file ->
            file.name.startsWith("cmd_") && file.name.endsWith(".json")
        }?.forEach { pending ->
            val id = pending.name.removePrefix("cmd_").removeSuffix(".json")
            if (id.matches(cachedRegexBrowserAutomation1))
                writeAtomic(File(commandDir, "cancel_$id"), "1")
        }
        updateTaskState(ctx) { cur ->
            cur.copy(
                taskStatus = TaskStatus.PAUSED,
                currentStep = "手动接管中 · AP 已暂停操作",
                lastUpdated = System.currentTimeMillis()
            )
        }
        return true
    }

    private const val HANDOFF_SNAPSHOT_FILE = "handoff_snapshot.txt"
    private const val PREVIEW_IMAGE_FILE = "preview_thumb.jpg"
    private const val PREVIEW_META_FILE = "preview_meta.txt"
    private const val MAX_PREVIEW_BYTES = 512 * 1024

    data class PreviewMeta(
        val title: String,
        val url: String,
        val updatedAtMs: Long
    )

    fun previewImageFile(ctx: Context): File = File(dir(ctx), PREVIEW_IMAGE_FILE)

    fun taskStateFile(ctx: Context): File = File(dir(ctx), TASK_STATE_FILE)

    fun saveTaskState(ctx: Context, state: TaskState): Boolean {
        val ok = writeAtomic(taskStateFile(ctx), state.toJson().toString())
        if (ok) broadcastTaskState(ctx)
        return ok
    }

    fun loadTaskState(ctx: Context): TaskState {
        val f = taskStateFile(ctx)
        if (f.isFile) {
            val parsed = runCatching { TaskState.fromJson(f.readText()) }.getOrNull()
            if (parsed != null) return parsed
        }
        val meta = loadPreviewMeta(ctx)
        val needReason = loadNeedUser(ctx).orEmpty()
        val takeover = isManualTakeover(ctx)
        return TaskState(
            currentStep = when {
                needReason.isNotBlank() -> needReason
                takeover -> "手动接管中 · AP 已暂停操作"
                !meta?.title.isNullOrBlank() -> meta!!.title
                else -> "等待操作或可随时打开接管"
            },
            taskStatus = when {
                needReason.isNotBlank() -> TaskStatus.NEED_USER
                takeover -> TaskStatus.PAUSED
                else -> TaskStatus.IDLE
            },
            pageUrl = meta?.url.orEmpty(),
            pageTitle = meta?.title.orEmpty(),
            screenshotPath = previewImageFile(ctx).takeIf { it.isFile }?.absolutePath.orEmpty(),
            needUser = needReason.isNotBlank(),
            needUserReason = needReason,
            lastUpdated = meta?.updatedAtMs ?: 0L
        )
    }

    fun updateTaskState(ctx: Context, transform: (TaskState) -> TaskState): TaskState {
        val next = transform(loadTaskState(ctx))
        saveTaskState(ctx, next)
        return next
    }

    fun broadcastTaskState(ctx: Context) {
        runCatching {
            val intent = Intent(ACTION_TASK_STATE_CHANGED).setPackage(ctx.packageName)
            ctx.sendBroadcast(intent)
        }.onFailure { AppLog.swallowed("浏览器状态广播", it) }
    }

    /** 标记当前网页任务需要用户手动处理（登录/验证码/人机校验），不强跳全屏浏览器 */
    fun setNeedUser(ctx: Context, reason: String) {
        val text = reason.trim().ifBlank { "需要你处理登录或验证码" }
        writeAtomic(File(dir(ctx), NEED_USER_FILE), text)
        updateTaskState(ctx) { cur ->
            cur.copy(
                taskStatus = TaskStatus.NEED_USER,
                currentStep = "需要你处理：$text",
                needUser = true,
                needUserReason = text,
                lastUpdated = System.currentTimeMillis()
            )
        }
    }

    fun clearNeedUser(ctx: Context) {
        runCatching { File(dir(ctx), NEED_USER_FILE).delete() }
            .onFailure { AppLog.swallowed("BrowserAutomation.clearNeedUser", it) }
    }

    fun loadNeedUser(ctx: Context): String? {
        val f = File(dir(ctx), NEED_USER_FILE)
        if (!f.isFile || f.length() == 0L) return null
        return runCatching { f.readText().trim().takeIf { it.isNotBlank() } }.getOrNull()
    }

    /**
     * 轻量识别页面是否需要人工介入（登录密码、验证码、短信/二次验证、人机拦截）。
     * 纯函数，方便单元测试验证。返回 null 表示未检测到阻塞。
     */
    fun detectNeedUserReason(snap: JSONObject?): String? {
        if (snap == null) return null
        val url = snap.optString("url").lowercase()
        val title = snap.optString("title").lowercase()
        val text = snap.optString("text").lowercase()
        val combined = "$title\n$text"

        // 1. 验证码 / 人机校验 / 反爬拦截
        val captchaKeywords = listOf(
            "验证码", "人机验证", "滑动验证", "拖动滑块", "安全验证", "请完成验证",
            "click to verify", "verify you are human", "captcha", "recaptcha",
            "hcaptcha", "geetest", "cloudflare", "cf-challenge", "checking your browser",
            "access denied", "访问过于频繁", "请求被拦截", "异常流量"
        )
        if (captchaKeywords.any { it in combined || it in url }) {
            return "页面出现验证码或安全校验，请打开浏览器完成后继续"
        }

        // 2. 短信 / 二次验证
        val twoFactorKeywords = listOf(
            "短信验证", "手机验证", "二次验证", "两步验证", "动态口令", "校验码",
            "请输入验证码", "two-factor", "2fa", "one-time password", "otp"
        )
        if (twoFactorKeywords.any { it in combined }) {
            return "页面要求短信或二次验证，请打开浏览器完成后继续"
        }

        // 3. 登录页要求输入账号密码（检查可见密码框）
        val inputs = snap.optJSONArray("inputs")
        var hasEmptyPassword = false
        if (inputs != null) {
            for (i in 0 until inputs.length()) {
                val item = inputs.optJSONObject(i) ?: continue
                val type = item.optString("type").lowercase()
                val hint = item.optString("hint").lowercase()
                val disabled = item.optBoolean("disabled")
                val filled = item.optBoolean("filled")
                if (!disabled && !filled && (type == "password" || "密码" in hint || "password" in hint)) {
                    hasEmptyPassword = true
                    break
                }
            }
        }
        val loginKeywords = listOf("登录", "登陆", "sign in", "log in", "login", "passport")
        if (hasEmptyPassword && loginKeywords.any { it in combined || it in url }) {
            return "页面需要登录（账号或密码），请打开浏览器完成后继续"
        }
        return null
    }

    /** 浏览器进程保存当前页面缩略图与元信息，供聊天内浏览器任务卡片实时预览。 */
    fun savePreview(ctx: Context, jpegBytes: ByteArray, url: String, title: String): Boolean {
        if (jpegBytes.isEmpty() || jpegBytes.size > MAX_PREVIEW_BYTES) return false
        val d = dir(ctx)
        val imgFile = File(d, PREVIEW_IMAGE_FILE)
        val tmp = File(d, "$PREVIEW_IMAGE_FILE.tmp")
        val imgOk = runCatching {
            tmp.writeBytes(jpegBytes)
            tmp.renameTo(imgFile) || run { tmp.copyTo(imgFile, overwrite = true); tmp.delete(); true }
        }.getOrDefault(false)
        if (!imgOk) {
            runCatching { tmp.delete() }.onFailure { AppLog.swallowed("浏览器截图清理", it) }
            return false
        }
        val cleanTitle = title.replace("\n", " ").trim().take(160)
        val cleanUrl = redactUrl(url).replace("\n", " ").trim().take(500)
        val metaOk = writeAtomic(File(d, PREVIEW_META_FILE), "$cleanTitle\n$cleanUrl")
        if (metaOk) {
            updateTaskState(ctx) { cur ->
                cur.copy(
                    pageUrl = cleanUrl.ifBlank { cur.pageUrl },
                    pageTitle = cleanTitle.ifBlank { cur.pageTitle },
                    screenshotPath = imgFile.absolutePath,
                    lastUpdated = System.currentTimeMillis()
                )
            }
        }
        return metaOk
    }

    /** 启动后台 WebView 宿主服务（不拉起前台 Activity）。 */
    fun startHostService(ctx: Context, intent: Intent): Boolean =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
            true
        }.getOrElse {
            AppLog.swallowed("启动后台浏览器宿主", it)
            false
        }

    /** 用户处理完登录/验证码后，解除暂停并通知后台宿主继续。 */
    fun resumeTask(ctx: Context): Boolean {
        val cleared = setManualTakeover(ctx, false)
        val intent = Intent(ctx, com.xlm.aperiolite.ui.BrowserHostService::class.java)
            .putExtra(EXTRA_HOST_ACTION, HOST_ACTION_RESUME)
        startHostService(ctx, intent)
        return cleared
    }

    /** 取消/停止当前后台任务，保留 WebView 登录态。 */
    fun stopTask(ctx: Context) {
        setManualTakeover(ctx, true)
        Stop.stop()
        updateTaskState(ctx) { cur ->
            cur.copy(
                taskStatus = TaskStatus.CANCELLED,
                currentStep = "已取消网页任务",
                needUser = false,
                needUserReason = "",
                lastUpdated = System.currentTimeMillis()
            )
        }
        val intent = Intent(ctx, com.xlm.aperiolite.ui.BrowserHostService::class.java)
            .putExtra(EXTRA_HOST_ACTION, HOST_ACTION_STOP)
        startHostService(ctx, intent)
    }

    fun loadPreviewMeta(ctx: Context): PreviewMeta? {
        val file = File(dir(ctx), PREVIEW_META_FILE)
        if (!file.isFile) return null
        return runCatching {
            val lines = file.readText().lines()
            PreviewMeta(
                title = lines.getOrNull(0).orEmpty().trim(),
                url = lines.getOrNull(1).orEmpty().trim(),
                updatedAtMs = file.lastModified()
            )
        }.getOrNull()
    }

    /** 交回 AP 时由浏览器进程保存最新页面快照，供主进程下一次工具调用消费。 */
    fun saveHandoffSnapshot(ctx: Context, snapshot: String): Boolean {
        val safe = snapshot.trim().take(MAX_RESULT_LEN)
        if (safe.isEmpty()) return false
        return writeAtomic(File(dir(ctx), HANDOFF_SNAPSHOT_FILE), safe)
    }

    private fun consumeHandoffSnapshot(ctx: Context): String? {
        val file = File(dir(ctx), HANDOFF_SNAPSHOT_FILE)
        if (!file.isFile) return null
        val content = runCatching { file.readText() }.getOrNull()
        file.delete()
        return content?.take(MAX_RESULT_LEN)
    }

    // ---------- 工具侧（主进程） ----------

    /**
     * 执行一条命令并等结果。run 在后台线程调用，这里阻塞轮询；
     * 用户点停止立刻放弃等待并写取消标记（命令若已被浏览器认领
     * 并正在执行，那一下可能已经生效，结果里明说）。
     */
    fun execute(
        ctx: Context, action: String, url: String = "",
        targetText: String = "", selector: String = "", value: String = "",
        sensitive: Boolean = false, submit: Boolean = false,
        direction: String = "", amount: Int = 0, timeoutMs: Long = 0
    ): Outcome {
        if (isManualTakeover(ctx))
            return Outcome(false,
                "用户正在手动接管浏览器，自动操作已暂停，未派发新命令。" +
                    "交回 AP 后必须先读取当前网页状态，再根据新状态规划；" +
                    "不能重放接管前的旧步骤。")
        val handoffSnapshot = File(dir(ctx), HANDOFF_SNAPSHOT_FILE)
        if (handoffSnapshot.isFile) {
            val fresh = consumeHandoffSnapshot(ctx)
            if (fresh != null) {
                return if (action == "read") Outcome(true, fresh)
                else Outcome(false,
                    "用户刚刚交回浏览器控制权。为避免按旧页面状态误操作，" +
                        "本次动作尚未执行。以下是交回时读取的最新页面快照，" +
                        "请先依据它重新判断目标和步骤，再发起新操作：\n" + fresh)
            }
        }
        if (action !in ACTIONS)
            return Outcome(false, "不认识的网页动作「$action」，未执行")
        val cleanUrl = if (action == "open") {
            normalizeUrl(url) ?: return Outcome(false,
                "网址不合规（只打开 http/https 网址，且不能带账号密码），未打开：" +
                    url.trim().take(120))
        } else ""
        if (value.length > MAX_VALUE_LEN)
            return Outcome(false, "要填的内容太长（超过 $MAX_VALUE_LEN 字），未执行")
        if ((action == "click" || action == "fill") &&
            targetText.isBlank() && selector.isBlank())
            return Outcome(false,
                if (action == "click") "还差要点哪个按钮/链接，告诉我点哪个就行，未点击"
                else "还差要填哪个输入框，告诉我填哪个就行，未填写")
        val timeout = when {
            timeoutMs > 0 -> timeoutMs.coerceIn(5_000, 60_000)
            action == "open" -> 35_000L
            else -> 25_000L
        }
        val id = UUID.randomUUID().toString()
        val cmd = JSONObject()
            .put("id", id).put("action", action).put("url", cleanUrl)
            .put("targetText", targetText.trim().take(MAX_TARGET_LEN))
            .put("selector", selector.trim().take(MAX_TARGET_LEN))
            // 敏感值不落盘：命令文件里只留标记，真值走 Intent 内存
            .put("value", if (sensitive) "" else value)
            .put("sensitive", sensitive).put("submit", submit)
            .put("direction", direction).put("amount", amount)
            .put("timeoutMs", timeout)
            .put("createdAt", System.currentTimeMillis())
        val dir = dir(ctx)
        if (!writeAtomic(File(dir, "cmd_$id.json"), cmd.toString()))
            return Outcome(false, "命令写不进去，未执行，稍后再试")
        // 更新任务状态为执行中，派发到独立后台宿主 BrowserHostService（不拉起全屏浏览器）
        val stepDesc = when (action) {
            "open" -> "正在打开：${redactUrl(cleanUrl)}"
            "click" -> "正在点击：${targetText.ifBlank { selector }.take(40)}"
            "fill" -> if (sensitive) "正在填写敏感字段" else "正在填写：${targetText.ifBlank { selector }.take(40)}"
            "scroll" -> "正在滚动页面"
            "read" -> "正在读取当前页面"
            "back" -> "正在返回上一页"
            "reload" -> "正在刷新页面"
            "wait" -> "正在等待页面元素出现"
            else -> "正在执行网页操作：$action"
        }
        updateTaskState(ctx) { cur ->
            cur.copy(
                taskId = id,
                currentStep = stepDesc,
                taskStatus = TaskStatus.RUNNING,
                pageUrl = if (action == "open") redactUrl(cleanUrl) else cur.pageUrl,
                needUser = false,
                needUserReason = "",
                lastUpdated = System.currentTimeMillis()
            )
        }
        val launch = Intent(ctx,
            com.xlm.aperiolite.ui.BrowserHostService::class.java)
            .putExtra(EXTRA_HOST_ACTION, HOST_ACTION_COMMAND)
            .putExtra(EXTRA_CMD_ID, id)
            .putExtra(EXTRA_BACKGROUND, true)
        if (sensitive) launch.putExtra(EXTRA_SENSITIVE_VALUE, value)
        val launched = if (isManualTakeover(ctx)) {
            true
        } else {
            startHostService(ctx, launch)
        }
        if (!launched) {
            File(dir, "cmd_$id.json").delete()
            return Outcome(false, "后台浏览器宿主启动失败，未执行")
        }
        val resultFile = File(dir, "result_$id.json")
        val deadline = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < deadline) {
            if (Stop.shouldAbort()) {
                cancel(ctx, id)
                return Outcome(false,
                    "已停止等待网页结果。命令若已被浏览器执行，那一下可能已生效，" +
                        "看一眼通用浏览器当前页面确认")
            }
            if (isCancelled(ctx, id)) {
                return Outcome(false,
                    "用户已接管浏览器：这条尚未执行的旧命令已取消。" +
                        "交回 AP 后会基于当前网页状态重新规划，不会重放旧步骤。")
            }
            if (resultFile.isFile) {
                val raw = runCatching { resultFile.readText() }.getOrDefault("")
                resultFile.delete()
                File(dir, "cancel_$id").delete()
                val o = runCatching { JSONObject(raw) }.getOrNull()
                    ?: return Outcome(false, "网页结果读不出来，未确认是否执行成功")
                return Outcome(
                    o.optBoolean("ok"),
                    o.optString("text").take(MAX_RESULT_LEN)
                        .ifBlank { "网页没回内容" },
                    o.optString("url"), o.optString("title"))
            }
            Thread.sleep(150)
        }
        cancel(ctx, id)
        return Outcome(false,
            "网页操作超时（等了 ${timeout / 1000} 秒没回结果）：页面可能没加载完、" +
                "被验证码/登录拦住，或浏览器被切到后台。通用浏览器在前台，" +
                "手动看一眼；登录态保留着，处理完再说「读当前网页」继续")
    }

    /**
     * 连续多步：同一次调用里按顺序执行（打开→填账号→填密码→点登录），
     * 任一步失败就停下明说停在哪一步，不硬闯后面的步骤。
     * steps 每项形状同 execute 参数：action/url/text/selector/field/
     * value/sensitive/submit/direction/amount。步数不设
     * 限制（防失控顶 [MAX_STEPS] 步，超了整批未执行明说，
     * 不偷偷只跑前半截）；逐件进度汇报+逐件回执。
     */
    fun executeSteps(ctx: Context, steps: JSONArray): Outcome {
        if (steps.length() == 0)
            return Outcome(false, "没有要执行的网页步骤")
        if (steps.length() > MAX_STEPS)
            return Outcome(false,
                "网页步骤 " + steps.length() + " 步超过防失控顶 " +
                    MAX_STEPS + " 步，整批未执行；拆成几批" +
                    "接着做即可，登录态保留着")
        val progress = StringBuilder()
        var last: Outcome? = null
        for (i in 0 until steps.length()) {
            if (Stop.shouldAbort())
                return Outcome(false, "已停止，停在第 ${i + 1} 步之前。\n$progress")
            val s = steps.optJSONObject(i)
                ?: return Outcome(false, "第 ${i + 1} 步格式不对，未执行。\n$progress")
            val action = s.optString("action").trim()
            val field = s.optString("field").trim()
            val target = s.optString("text").trim().ifEmpty { field }
            // 字段名带密码字样自动按敏感处理，模型忘了标也不落盘
            val sensitive = s.optBoolean("sensitive") ||
                listOf("密码", "password", "passwd", "pwd")
                    .any { it in field.lowercase() || it in target.lowercase() }
            ToolProgress.report("网页多步第 " + (i + 1) + "/" +
                steps.length() + " 步 " + action + "…")
            val out = execute(
                ctx, action,
                url = s.optString("url"),
                targetText = target,
                selector = s.optString("selector"),
                value = s.optString("value"),
                sensitive = sensitive,
                submit = s.optBoolean("submit"),
                direction = s.optString("direction"),
                amount = s.optInt("amount", 0))
            last = out
            if (shouldStopStepsAfterHandoff(out)) {
                return Outcome(false,
                    "用户刚刚交回浏览器控制权，已读取最新页面快照。" +
                        "接管前剩余的旧步骤队列已全部终止，没有继续执行。" +
                        "请根据下面的当前页面状态重新规划后再操作：\n" +
                        out.text.take(MAX_RESULT_LEN),
                    out.url, out.title)
            }
            val head = out.text.lineSequence().firstOrNull().orEmpty()
            // 步数多时每件回执缩短，保全部件都进汇总
            // 不被尾部截断吞掉（失败件全文另附在下面）
            val headCap = if (steps.length() > 40) 40 else 160
            progress.append("第 ${i + 1} 步 $action：")
                .append(if (out.ok) "成" else "败").append(" - ")
                .append(head.take(headCap)).append("\n")
            if (!out.ok) return Outcome(false,
                "网页多步操作停在第 ${i + 1} 步（$action）：\n$progress\n" +
                    out.text.take(MAX_RESULT_LEN), out.url, out.title)
        }
        val done = last ?: return Outcome(false, "没有要执行的网页步骤")
        return Outcome(true,
            "网页多步操作 ${steps.length()} 步全部完成：\n$progress\n" +
                done.text.take(MAX_RESULT_LEN), done.url, done.title)
    }

    /** 超时/停止：删掉还没被认领的命令 + 写取消标记，防事后偷偷执行。 */
    private fun cancel(ctx: Context, id: String) {
        val dir = dir(ctx)
        File(dir, "cmd_$id.json").delete()
        writeAtomic(File(dir, "cancel_$id"), "1")
    }

    // ---------- 浏览器侧（通用浏览器进程） ----------

    /** 看一眼最旧的待办命令（不认领）：敏感值还没送到时先等一等。 */
    fun peekPending(ctx: Context): Command? {
        val files = dir(ctx).listFiles { f ->
            f.name.startsWith("cmd_") && f.name.endsWith(".json")
        }?.sortedBy { it.lastModified() } ?: return null
        for (f in files) {
            val cmd = parseCommand(runCatching { f.readText() }.getOrDefault(""))
            if (cmd == null) { f.delete(); continue }
            if (isCancelled(ctx, cmd.id) || isExpired(cmd)) {
                f.delete(); File(dir(ctx), "cancel_" + cmd.id).delete()
                continue
            }
            return cmd
        }
        return null
    }

    /** 认领：改名成 .running，别的轮询/重启不会重复执行同一条。 */
    fun claim(ctx: Context, cmd: Command): Boolean {
        val dir = dir(ctx)
        val src = File(dir, "cmd_" + cmd.id + ".json")
        val dst = File(dir, "cmd_" + cmd.id + ".running")
        if (dst.exists()) return false
        return AtomicFileStore.renameNoOverwrite(src, dst)
    }

    fun isCancelled(ctx: Context, id: String): Boolean =
        File(dir(ctx), "cancel_$id").exists()

    /** 执行完收尾：删认领文件和取消标记，敏感值由调用方清内存。 */
    fun finishClaim(ctx: Context, id: String) {
        val dir = dir(ctx)
        File(dir, "cmd_$id.running").delete()
        File(dir, "cmd_$id.json").delete()
        File(dir, "cancel_$id").delete()
    }

    fun writeResult(ctx: Context, id: String, ok: Boolean, text: String,
                    url: String = "", title: String = "") {
        val o = JSONObject().put("ok", ok)
            .put("text", text.take(MAX_RESULT_LEN))
            .put("url", redactUrl(url)).put("title", title.take(200))
            .put("at", System.currentTimeMillis())
        writeAtomic(File(dir(ctx), "result_$id.json"), o.toString())
    }

    /** 手动接管是用户控制权状态，不是临时命令结果，不能按文件年龄清理。 */
    internal fun shouldPreserveDuringCleanup(fileName: String): Boolean =
        fileName == MANUAL_TAKEOVER_FILE ||
            fileName == PREVIEW_IMAGE_FILE ||
            fileName == PREVIEW_META_FILE ||
            fileName == NEED_USER_FILE ||
            fileName == TASK_STATE_FILE

    /** 清掉陈旧文件（进程被杀留下的结果/取消/认领残留），不碰待办命令。 */
    fun cleanup(ctx: Context) {
        val now = System.currentTimeMillis()
        dir(ctx).listFiles()?.forEach { f ->
            if (shouldPreserveDuringCleanup(f.name)) return@forEach
            val stale = now - f.lastModified() > CLEANUP_AGE_MS
            if (stale && !f.name.endsWith(".json")) f.delete()
            else if (stale && f.name.startsWith("result_")) f.delete()
            else if (f.name.contains(".tmp")) f.delete()
        }
    }

    private fun isExpired(cmd: Command): Boolean =
        System.currentTimeMillis() > cmd.createdAt + cmd.timeoutMs + 10_000

    private fun parseCommand(raw: String): Command? {
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val id = o.optString("id")
        val action = o.optString("action")
        // id 会拼进 cmd_/result_/cancel_ 文件名：只认 UUID 形状，
        // 防 ../ 穿越到命令目录外
        if (!id.matches(cachedRegexBrowserAutomation1) ||
            action !in ACTIONS) return null
        return Command(
            id, action, o.optString("url"), o.optString("targetText"),
            o.optString("selector"), o.optString("value"),
            o.optBoolean("sensitive"), o.optBoolean("submit"),
            o.optString("direction"), o.optInt("amount", 0),
            o.optLong("timeoutMs", 25_000).coerceIn(5_000, 60_000),
            o.optLong("createdAt", 0L))
    }

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, DIR).apply { if (!exists()) mkdirs() }

    /**
     * 原子移动顶替（实现见 AtomicFileStore）：失败保留旧
     * 文件原样并报 false，不再退回直写截断旧命令/结果
     * ——直写写一半崩了，旧的没了、新的也是半截。
     */
    private fun writeAtomic(file: File, content: String): Boolean =
        AtomicFileStore.writeText(file, content)

    // ---------- 网址与结果整理 ----------

    /**
     * 网址合规：只 http/https；没写协议但像域名就补 https；
     * javascript:/file:/data:/intent: 等一律拒；带账号密码的网址拒
     * （免得凭据进地址栏/结果/聊天记录）。
     */
    fun normalizeUrl(raw: String): String? {
        var s = raw.trim().trim('「', '」', '"', '\'', '<', '>')
        if (s.isEmpty() || s.length > 2000) return null
        if (s.contains(' ') || s.contains('\n')) return null
        val lower = s.lowercase()
        when {
            lower.startsWith("http://") || lower.startsWith("https://") -> Unit
            cachedRegexBrowserAutomation2.containsMatchIn(lower) -> return null
            s.contains('.') -> s = "https://$s"
            else -> return null
        }
        val uri = runCatching { Uri.parse(s) }.getOrNull() ?: return null
        if (uri.host.isNullOrBlank()) return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        return s
    }

    /** 结果里出现的网址去掉账号密码段，防凭据回显。 */
    fun redactUrl(url: String): String {
        if (url.isEmpty()) return url
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url.take(300)
        if (uri.userInfo.isNullOrEmpty()) return url.take(500)
        return runCatching {
            uri.buildUpon().encodedAuthority(
                (uri.host ?: "") +
                    if (uri.port > 0) ":" + uri.port else "").build().toString()
        }.getOrDefault(url.substringBefore('@').take(120) + "@…")
    }

    /** evaluateJavascript 回调值（JSON 编码的字符串）→ 结果对象。 */
    fun parseJsOutcome(raw: String?): JSONObject? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s == "null") return null
        val inner = if (s.startsWith("{")) s else runCatching {
            JSONArray("[$s]").optString(0)
        }.getOrDefault("")
        if (inner.isBlank()) return null
        return runCatching { JSONObject(inner) }.getOrNull()
    }

    /**
     * 把页面快照整理成模型能接着操作的清单：正文摘录 + 链接 +
     * 输入框（提示词/类型/选择器/已填或空，永不带值）+ 按钮。
     * 全长限 8000 字，超了明说截断。
     */
    fun formatSnapshot(snap: JSONObject?, headline: String): String {
        if (snap == null) return headline
        val sb = StringBuilder(headline)
        val title = snap.optString("title").trim()
        val url = redactUrl(snap.optString("url"))
        if (title.isNotEmpty()) sb.append("\n标题：").append(title.take(160))
        if (url.isNotEmpty()) sb.append("\n网址：").append(url)
        val text = snap.optString("text").trim()
        val totalTextLen = snap.optInt("totalTextLen", text.length)
        val scrollY = snap.optInt("scrollY", 0)
        val maxScroll = snap.optInt("maxScroll", 0)
        if (text.isNotEmpty()) {
            val shown = text.take(6000)
            sb.append("\n正文摘录：\n").append(shown)
            if (totalTextLen > shown.length) {
                sb.append("\n…（正文已截断，显示 ").append(shown.length)
                    .append("/").append(totalTextLen)
                    .append(" 字，滚动 ").append(scrollY).append("/").append(maxScroll)
                    .append("；如需继续看后半段请调用 browser_scroll 向下滚动，不要重复 browser_open）")
            }
        }
        fun section(name: String, key: String, line: (JSONObject) -> String) {
            val arr = snap.optJSONArray(key) ?: return
            if (arr.length() == 0) return
            sb.append("\n").append(name).append("（").append(arr.length())
                .append(" 个）：")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                sb.append("\n- ").append(line(o).take(320))
            }
        }
        section("链接", "links") { o ->
            o.optString("text").ifBlank { "（无文字）" } + " → " +
                redactUrl(o.optString("href"))
        }
        section("输入框", "inputs") { o ->
            val hint = o.optString("hint").ifBlank { "（无提示）" }
            val state = when {
                o.optBoolean("disabled") -> "不可填"
                o.optBoolean("filled") -> "已填"
                else -> "空"
            }
            hint + " [" + o.optString("type").ifBlank { "text" } + "，" +
                state + "] 选择器 " + o.optString("selector")
        }
        section("按钮", "buttons") { o ->
            o.optString("text").ifBlank { "（无文字）" } +
                " 选择器 " + o.optString("selector")
        }
        val out = sb.toString()
        return if (out.length <= MAX_RESULT_LEN) out
        else out.take(MAX_RESULT_LEN) + "\n…（清单太长已截断，滚动或缩小范围再读）"
    }

    // ---------- JS（所有用户字符串经 quote 转义，不拼裸文本） ----------

    /** 只读快照脚本（打开/返回/刷新/点击后复读共用）。 */
    fun snapshotJs(): String = jsWrap("return {ok:true,snapshot:snap()};")

    /**
     * 动作脚本：click/fill/scroll/read。open/back/reload 由浏览器
     * 原生导航后复读快照，这里返回 null。
     * effectiveValue 是敏感命令从内存取到的真值，非敏感用命令里的值。
     */
    fun buildJs(cmd: Command, effectiveValue: String): String? {
        val target = JSONObject.quote(cmd.targetText)
        val selector = JSONObject.quote(cmd.selector)
        return when (cmd.action) {
            "read" -> snapshotJs()
            "click" -> jsWrap(clickBody(target, selector))
            "fill" -> jsWrap(fillBody(target, selector,
                JSONObject.quote(effectiveValue), cmd.submit))
            "scroll" -> jsWrap(scrollBody(
                JSONObject.quote(cmd.direction), cmd.amount))
            "eval" -> jsWrap(evalBody(JSONObject.quote(effectiveValue)))
            "hover" -> jsWrap(hoverBody(target, selector))
            "select" -> jsWrap(selectBody(target, selector,
                JSONObject.quote(effectiveValue)))
            "press" -> jsWrap(pressBody(JSONObject.quote(effectiveValue)))
            "console" -> jsWrap(consoleBody())
            "wait" -> snapshotJs()
            else -> null
        }
    }

    private fun jsWrap(body: String): String = """
        (function(){try{
        var norm=function(s){return String(s==null?'':s).replace(/\s+/g,' ').trim();};
        var vis=function(el){if(!el)return false;var r=el.getBoundingClientRect();
          var st=getComputedStyle(el);
          return r.width>0&&r.height>0&&st.display!=='none'&&st.visibility!=='hidden';};
        var labelOf=function(el){
          var t=norm(el.getAttribute&&el.getAttribute('aria-label'));
          if(t)return t;
          t=norm(el.innerText||el.textContent);
          if(t)return t;
          t=norm(el.value); if(t&&el.tagName==='INPUT')return t;
          return norm(el.getAttribute&&el.getAttribute('title'));};
        var selOf=function(el){
          if(el.id)return '#'+CSS.escape(el.id);
          var tag=el.tagName.toLowerCase();
          if(el.name)return tag+'[name='+JSON.stringify(el.name)+']';
          var parts=[];var n=el;
          while(n&&n.nodeType===1&&parts.length<4){
            var p=n.tagName.toLowerCase();
            if(n.id){parts.unshift('#'+CSS.escape(n.id));break;}
            var par=n.parentElement;
            if(par){var same=Array.prototype.filter.call(par.children,
              function(c){return c.tagName===n.tagName;});
              if(same.length>1)p+=':nth-of-type('+(same.indexOf(n)+1)+')';}
            parts.unshift(p);n=par;}
          return parts.join(' > ');};
        var hintOf=function(el){
          var t='';
          if(el.labels&&el.labels.length)t=norm(el.labels[0].innerText);
          if(!t)t=norm(el.getAttribute&&el.getAttribute('aria-label'));
          if(!t)t=norm(el.placeholder);
          if(!t)t=norm(el.name);
          if(!t)t=norm(el.id);
          return t.slice(0,80);};
        var snap=function(){
          var links=Array.prototype.slice.call(
            document.querySelectorAll('a[href]')).filter(vis).slice(0,40)
            .map(function(a){var h=a.href||'';
              if(/^javascript:/i.test(h))h='';
              return {text:norm(a.innerText||a.textContent).slice(0,80),
                href:h.slice(0,300)};})
            .filter(function(x){return x.text||x.href;});
          var inputs=Array.prototype.slice.call(document.querySelectorAll(
            'input,textarea,select,[contenteditable="true"]'))
            .filter(function(el){return vis(el)&&
              (el.type||'').toLowerCase()!=='hidden';}).slice(0,40)
            .map(function(el){
              var v=(el.value==null?'':String(el.value));
              return {hint:hintOf(el),
                type:(el.type||el.tagName||'text').toLowerCase(),
                selector:selOf(el),filled:v.length>0,
                disabled:!!el.disabled};});
          var buttons=Array.prototype.slice.call(document.querySelectorAll(
            'button,[role="button"],input[type="submit"],input[type="button"]'))
            .filter(vis).slice(0,40)
            .map(function(el){return {text:labelOf(el).slice(0,80),
              selector:selOf(el)};})
            .filter(function(x){return x.text;});
          var rawBody=String(document.body?document.body.innerText:'');
          var normBody=rawBody.replace(/[ \t]+/g,' ').replace(/\n{3,}/g,'\n\n').trim();
          return {title:document.title||'',url:location.href,
            text:normBody.slice(0,6500),
            totalTextLen:normBody.length,
            scrollY:Math.round(window.scrollY||0),
            maxScroll:Math.max(0,document.documentElement.scrollHeight-window.innerHeight),
            links:links,inputs:inputs,buttons:buttons};};
        var fail=function(msg,extra){
          var o={ok:false,error:msg,snapshot:snap()};
          if(extra)for(var k in extra)o[k]=extra[k];
          return o;};
        var done=(function(){
        $body
        })();
        return JSON.stringify(done);
        }catch(e){return JSON.stringify({ok:false,
          error:'页面脚本出错：'+String(e&&e.message||e),
          snapshot:null});}})()
    """.trimIndent()

    private fun clickBody(target: String, selector: String): String = """
        var wantText=$target;var wantSel=$selector;
        var el=null;
        if(wantSel){
          try{el=document.querySelector(wantSel);}
          catch(e){return fail('选择器写错了：'+wantSel);}
          if(!el)return fail('页面上没有这个选择器：'+wantSel);
          if(!vis(el))return fail('选择器指向的元素现在不可见，未点击：'+wantSel);
        }else{
          var cands=Array.prototype.slice.call(document.querySelectorAll(
            'a,button,[role="button"],input[type="submit"],' +
            'input[type="button"],summary,label,[onclick]')).filter(vis);
          var exact=cands.filter(function(c){return labelOf(c)===wantText;});
          var pool=exact.length?exact:cands.filter(function(c){
            return labelOf(c).indexOf(wantText)>=0;});
          if(!pool.length)return fail('页面上没找到写着「'+wantText+'」的可点元素');
          if(pool.length>1)return fail('页面上有 '+pool.length+
            ' 个可点元素都带「'+wantText+'」（'+
            pool.slice(0,5).map(function(c){return labelOf(c);}).join(' / ')+
            '），分不清点哪个，说全名或用快照里的选择器再点，未点击');
          el=pool[0];
        }
        if(el.disabled)return fail('「'+labelOf(el)+'」现在是禁用状态，点不了');
        el.scrollIntoView({block:'center'});
        if(el.focus)el.focus();
        el.click();
        return {ok:true,clicked:labelOf(el).slice(0,80),
          selector:selOf(el),snapshot:snap()};
    """.trimIndent()

    private fun fillBody(target: String, selector: String,
                         value: String, submit: Boolean): String = """
        var wantField=$target;var wantSel=$selector;
        var val=$value;var doSubmit=$submit;
        var el=null;
        if(wantSel){
          try{el=document.querySelector(wantSel);}
          catch(e){return fail('选择器写错了：'+wantSel);}
          if(!el)return fail('页面上没有这个选择器：'+wantSel);
          if(!vis(el)||(el.type||'').toLowerCase()==='hidden')
            return fail('选择器指向的输入框现在不可见，未填写：'+wantSel);
        }else{
          var fields=Array.prototype.slice.call(document.querySelectorAll(
            'input,textarea,select,[contenteditable="true"]'))
            .filter(function(f){return vis(f)&&
              (f.type||'').toLowerCase()!=='hidden';});
          var exact=fields.filter(function(f){return hintOf(f)===wantField;});
          var pool=exact.length?exact:fields.filter(function(f){
            return hintOf(f).indexOf(wantField)>=0;});
          if(!pool.length)return fail('页面上没找到「'+wantField+
            '」这个输入框，看快照里的输入框清单或直接点那个输入框');
          if(pool.length>1)return fail('页面上有 '+pool.length+
            ' 个输入框都带「'+wantField+'」（'+
            pool.slice(0,5).map(function(f){return hintOf(f);}).join(' / ')+
            '），分不清填哪个，说全名或用快照里的选择器再填，未填写');
          el=pool[0];
        }
        var type=(el.type||el.tagName||'text').toLowerCase();
        if(el.disabled)return fail('「'+hintOf(el)+'」现在是禁用状态，填不了');
        if(el.readOnly&&type!=='checkbox'&&type!=='radio')
          return fail('「'+hintOf(el)+'」是只读的，填不了');
        el.scrollIntoView({block:'center'});
        if(el.focus)el.focus();
        var fire=function(name){el.dispatchEvent(
          new Event(name,{bubbles:true}));};
        if(el.tagName==='SELECT'){
          var opts=Array.prototype.slice.call(el.options);
          var exactOpt=opts.filter(function(o){
            return o.value===val||norm(o.text)===val;});
          var partOpt=opts.filter(function(o){
            return norm(o.text).indexOf(val)>=0;});
          var poolOpt=exactOpt.length?exactOpt:partOpt;
          if(!poolOpt.length)return fail('下拉框「'+hintOf(el)+'」里没有「'+val+'」这个选项');
          if(poolOpt.length>1)return fail('下拉框「'+hintOf(el)+'」里有 '+
            poolOpt.length+' 个选项都带「'+val+'」，说全名再选，未填写');
          var hit=poolOpt[0];
          el.selectedIndex=hit.index;fire('input');fire('change');
          if(el.selectedIndex!==hit.index)
            return fail('下拉框「'+hintOf(el)+'」没选上「'+val+'」，页面可能拦了');
        }else if(type==='checkbox'||type==='radio'){
          var want=/^(true|1|yes|勾选|选中|开|是)$/i.test(val.trim());
          if(!!el.checked!==want)el.click();
          if(!!el.checked!==want)
            return fail('「'+hintOf(el)+'」没改成想要的状态，页面可能拦了');
        }else if(el.isContentEditable){
          el.textContent=val;fire('input');
        }else{
          var proto=el.tagName==='TEXTAREA'?
            window.HTMLTextAreaElement.prototype:
            window.HTMLInputElement.prototype;
          var setter=Object.getOwnPropertyDescriptor(proto,'value');
          if(setter&&setter.set)setter.set.call(el,val);
          else el.value=val;
          fire('input');fire('change');
        }
        var now=el.isContentEditable?String(el.textContent||''):
          (el.value==null?'':String(el.value));
        var filled=type==='checkbox'||type==='radio'?true:now.length>0;
        if(val.length>0&&!filled&&el.tagName!=='SELECT')
          return fail('「'+hintOf(el)+'」没填进去，页面可能拦了输入');
        var submitted=false;
        if(doSubmit){
          var form=el.form||(el.closest?el.closest('form'):null);
          if(form&&form.requestSubmit){form.requestSubmit();submitted=true;}
          else if(form){form.submit();submitted=true;}
          else{['keydown','keypress','keyup'].forEach(function(n){
            el.dispatchEvent(new KeyboardEvent(n,
              {key:'Enter',code:'Enter',keyCode:13,bubbles:true}));});
            submitted=true;}
        }
        return {ok:true,field:hintOf(el),fieldType:type,
          sensitiveDetected:type==='password',submitted:submitted,
          formatted:val.length>0&&now.length>0&&now!==val&&
            type!=='password',snapshot:snap()};
    """.trimIndent()

    private fun scrollBody(direction: String, amount: Int): String = """
        var dir=$direction;var amt=$amount;
        var page=Math.round(window.innerHeight*0.85);
        var step=amt>0?amt:page;
        var beforeY=Math.round(window.scrollY);
        if(dir==='top')window.scrollTo(0,0);
        else if(dir==='bottom')window.scrollTo(0,
          document.documentElement.scrollHeight);
        else if(dir==='up')window.scrollBy(0,-step);
        else window.scrollBy(0,step);
        var afterY=Math.round(window.scrollY);
        var maxY=Math.max(0,document.documentElement.scrollHeight-
          window.innerHeight);
        if(afterY===beforeY&&
            !((dir==='top'&&afterY===0)||(dir==='bottom'&&afterY>=maxY)))
          return fail('页面没滚动（可能已到头，或滚动在页面内层容器里），' +
            '当前位置 '+afterY+' / '+maxY);
        return {ok:true,scrollY:afterY,beforeY:beforeY,
          maxScroll:maxY,snapshot:snap()};
    """.trimIndent()

    private fun evalBody(code: String): String = """
        var code=$code;
        var r;
        try{r=eval(code);}catch(e){
          return fail('JS执行出错：'+String(e&&e.message||e));}
        var out;
        try{out=typeof r==='string'?r:JSON.stringify(r);}
        catch(e){out=String(r);}
        if(out===undefined)out='(无返回值)';
        return {ok:true,evalResult:String(out).slice(0,4000),
          snapshot:snap()};
    """.trimIndent()

    private fun hoverBody(target: String, selector: String): String = """
        var wantText=$target;var wantSel=$selector;
        var el=null;
        if(wantSel){
          try{el=document.querySelector(wantSel);}
          catch(e){return fail('选择器写错了：'+wantSel);}
        }else{
          var cands=Array.prototype.slice.call(
            document.querySelectorAll('a,button,[role="button"],li,div,span'))
            .filter(vis);
          var pool=cands.filter(function(c){
            return labelOf(c)===wantText;});
          if(!pool.length)pool=cands.filter(function(c){
            return labelOf(c).indexOf(wantText)>=0;});
          if(pool.length)el=pool[0];
        }
        if(!el)return fail('页面上没找到要悬停的元素');
        el.scrollIntoView({block:'center'});
        ['mouseover','mouseenter','mousemove'].forEach(function(n){
          el.dispatchEvent(new MouseEvent(n,
            {bubbles:true,cancelable:true,view:window}));});
        return {ok:true,clicked:'悬停 '+labelOf(el).slice(0,60),
          snapshot:snap()};
    """.trimIndent()

    private fun selectBody(target: String, selector: String,
                           value: String): String = """
        var wantField=$target;var wantSel=$selector;var val=$value;
        var sels=Array.prototype.slice.call(
          document.querySelectorAll('select')).filter(vis);
        var el=null;
        if(wantSel){
          try{el=document.querySelector(wantSel);}
          catch(e){return fail('选择器写错了：'+wantSel);}
        }else if(wantField){
          var pool=sels.filter(function(f){
            return hintOf(f).indexOf(wantField)>=0;});
          if(pool.length===1)el=pool[0];
          else if(pool.length>1)return fail('有 '+pool.length+
            ' 个下拉框都带「'+wantField+'」，用选择器再选');
        }else if(sels.length===1)el=sels[0];
        if(!el||el.tagName!=='SELECT')
          return fail('页面上没找到下拉框，未选择');
        var opts=Array.prototype.slice.call(el.options);
        var hit=opts.filter(function(o){
          return o.value===val||norm(o.text)===val;})[0]||
          opts.filter(function(o){
            return norm(o.text).indexOf(val)>=0;})[0];
        if(!hit)return fail('下拉框里没有「'+val+'」这个选项（有：'+
          opts.slice(0,10).map(function(o){
            return norm(o.text);}).join(' / ')+'）');
        el.selectedIndex=hit.index;
        el.dispatchEvent(new Event('input',{bubbles:true}));
        el.dispatchEvent(new Event('change',{bubbles:true}));
        if(el.selectedIndex!==hit.index)
          return fail('没选上「'+val+'」，页面可能拦了');
        return {ok:true,field:hintOf(el),submitted:false,
          snapshot:snap()};
    """.trimIndent()

    private fun pressBody(key: String): String = """
        var key=$key;
        var el=document.activeElement||document.body;
        ['keydown','keypress','keyup'].forEach(function(n){
          el.dispatchEvent(new KeyboardEvent(n,
            {key:key,code:key,bubbles:true,cancelable:true}));});
        return {ok:true,clicked:'按键 '+key,snapshot:snap()};
    """.trimIndent()

    private fun consoleBody(): String = """
        var logs=(window.__apConsole||[]).slice(-40);
        var res=[];
        try{res=performance.getEntriesByType('resource')
          .slice(-30).map(function(e){
            return e.initiatorType+' '+String(e.name).slice(0,160)+
              ' '+Math.round(e.duration)+'ms';});}catch(e){}
        return {ok:true,
          evalResult:'控制台最近 '+logs.length+' 条：\n'+
            (logs.join('\n')||'（无，页面加载后才开始记）')+
            '\n\n最近网络请求 '+res.length+' 条：\n'+
            (res.join('\n')||'（无）'),
          snapshot:snap()};
    """.trimIndent()

    /** 控制台捕获钩子：通用浏览器页面加载完注入，只记级别+文字限长。 */
    fun consoleHookJs(): String = """
        (function(){if(window.__apConsole)return;
        window.__apConsole=[];
        ['log','warn','error','info'].forEach(function(lv){
          var orig=console[lv];
          console[lv]=function(){
            try{window.__apConsole.push(lv+': '+
              Array.prototype.map.call(arguments,function(a){
                return String(a);}).join(' ').slice(0,300));
              if(window.__apConsole.length>200)
                window.__apConsole.shift();}catch(e){}
            if(orig)orig.apply(console,arguments);};});
        window.addEventListener('error',function(e){
          try{window.__apConsole.push('error: '+
            String(e.message||'').slice(0,300));}catch(x){}});})()
    """.trimIndent()
}
