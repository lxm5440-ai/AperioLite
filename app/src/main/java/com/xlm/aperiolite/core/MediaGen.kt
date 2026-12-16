package com.xlm.aperiolite.core

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xlm.aperiolite.data.MediaGenSupport
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.normalizeModelBaseUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 生成图片/视频：按模型能力检测的结果走，不假装。
 *
 * 路由：扫全部已配配置（有密钥的），优先模型本身就是生成模型的，
 * 其次当前配置的供应商默认生成模型（如智谱密钥调 cogview-3-flash），
 * 再其次其他配置的默认生成模型（智谱免费优先）。
 * 检测标 ✕ 的配置不走；没检测过但供应商有默认生成模型的照样能试，
 * 生成成功回写能力 ✓、被接口明确拒绝回写 ✕，下次检测/生成都以实证为准。
 *
 * 好用性（v0.53.68）：全程报进度（提交/轮询已等多久/下载百分比），
 * 点停止真取消网络和轮询（视频任务号留着，说「继续生成视频」接着等，
 * 不重复提交扣费）；下载流式落临时文件再进相册，200MB 视频不进内存；
 * 描述里的竖版/横版/壁纸/头像/几秒会变成尺寸/时长参数（供应商不认
 * 可选参数时去掉重试一次）；结果带相册 URI 标记，气泡里直接看/打开。
 *
 * 接口形状：图片走 OpenAI 式 /images/generations；视频智谱
 * /videos/generations+async-result、方舟 contents/generations/tasks、
 * OpenAI /videos，其余供应商同形状兜底轮询。调用方走确认闸门。
 */
object MediaGen {

    data class Route(
        val profileId: String, val profileName: String,
        val base: String, val key: String, val model: String,
        val capsState: String
    )

    data class Outcome(val ok: Boolean, val text: String)

    private val client: OkHttpClient by lazy {
        SharedHttp.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        SharedHttp.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(600, TimeUnit.SECONDS)
            .build()
    }

    private fun aborted() = Stop.shouldAbort()
    private fun progress(text: String) = ToolProgress.report(text)

    /** 选生成路由；没有可用配置返回 null（调用方明说原因）。 */
    fun pickRoute(store: Store, video: Boolean): Route? {
        val currentId = store.currentProfile().id
        val candidates = store.profiles().mapNotNull { p ->
            val key = store.profileApiKey(p.id)
            if (key.isBlank() || p.baseUrl.isBlank()) return@mapNotNull null
            // Gemini 原生生图/生视频还没接（Imagen/Veo 是另一套接口），
            // 不能把 AQ. 密钥当 Bearer 塞 OpenAI 式生成入口冒充能用
            if (GeminiNative.isNative(p.baseUrl, key, p.model)) {
                return@mapNotNull null
            }
            val model = MediaGenSupport.routeModel(p.baseUrl, p.model, video)
                ?: return@mapNotNull null
            val state = if (video) p.caps.videoGen else p.caps.imageGen
            // 检测实证不支持的配置不走（除非模型本身就是生成模型，
            // 那多半是旧检测误判，值得再试一次）
            val selfGen = if (video) MediaGenSupport.isVideoModel(p.model)
                else MediaGenSupport.isImageModel(p.model)
            if (state == ModelCapabilities.NO && !selfGen)
                return@mapNotNull null
            val score = when {
                selfGen -> 0
                p.id == currentId -> 1
                "bigmodel.cn" in p.baseUrl -> 2
                else -> 3
            }
            score to Route(p.id, p.name, p.baseUrl, key, model, state)
        }
        return candidates.minByOrNull { it.first }?.second
    }

    /** 没路由时的明说原因（不假装能生成）。 */
    fun noRouteText(video: Boolean): String =
        "现在没有能" + (if (video) "生成视频" else "生成图片") +
            "的模型配置，未生成。去设置→模型配置填一家支持生成的供应商密钥" +
            "（智谱 cogview/cogvideo 有免费档），或把模型改成生成模型" +
            "（如 cogview-3-flash）再点「测能力」确认。"

    // ---- 描述里的人话参数：竖版/横版/方形、几秒 ----

    enum class Aspect { PORTRAIT, LANDSCAPE, SQUARE }

    fun aspectOf(prompt: String): Aspect? = when {
        listOf("竖版", "竖屏", "竖的", "9:16", "9：16", "3:4", "3：4",
            "手机壁纸", "锁屏壁纸").any { it in prompt } -> Aspect.PORTRAIT
        listOf("横版", "横屏", "横的", "16:9", "16：9", "4:3", "4：3",
            "电脑壁纸", "桌面壁纸").any { it in prompt } -> Aspect.LANDSCAPE
        listOf("方形", "正方形", "方图", "1:1", "1：1", "头像")
            .any { it in prompt } -> Aspect.SQUARE
        "壁纸" in prompt -> Aspect.PORTRAIT
        else -> null
    }

    fun durationOf(prompt: String): Int? =
        Regex("(\\d{1,2})\\s*秒").find(prompt)
            ?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 60)

    private fun aspectText(prompt: String, video: Boolean): String {
        val a = aspectOf(prompt)
        val d = if (video) durationOf(prompt) else null
        val parts = mutableListOf<String>()
        if (a != null) parts += when (a) {
            Aspect.PORTRAIT -> "竖版"
            Aspect.LANDSCAPE -> "横版"
            Aspect.SQUARE -> "方形"
        }
        if (d != null) parts += "约 $d 秒"
        return if (parts.isEmpty()) "" else "（" + parts.joinToString(" · ") + "）"
    }

    /** 确认卡文案：用哪家哪个模型、什么版式、可能扣费，先说清再确认。 */
    fun describe(route: Route, video: Boolean, prompt: String): String =
        "用「" + route.profileName + "」的 " + route.model +
            (if (video) " 生成视频" else " 生成图片") +
            aspectText(prompt, video) +
            "（可能扣额度/费用，免费档除外）：\n" + prompt.take(300) +
            (if (prompt.length > 300) "…（共 " + prompt.length + " 字）" else "") +
            if (video) "\n视频一般等 1~5 分钟，进度会实时显示；点停止只是停等，" +
                "任务留着，说「继续生成视频」接着等，不重复扣费。"
            else "\n生成后直接显示在对话里，也存相册 Aperio 文件夹。"

    fun generate(ctx: Context, video: Boolean, prompt: String): Outcome {
        // 已有没等完的视频任务先接着等它，别又提交一条重复扣费
        if (video && loadPending(ctx) != null) return resumePending(ctx)
        val store = Store(ctx)
        val route = pickRoute(store, video)
            ?: return Outcome(false, noRouteText(video))
        val cleanPrompt = prompt.trim().take(2000)
        val outcome = try {
            if (video) generateVideo(ctx, route, cleanPrompt)
            else generateImage(ctx, route, cleanPrompt)
        } catch (_: java.net.SocketTimeoutException) {
            if (aborted()) stoppedOutcome(video)
            else Outcome(false, "生成超时，未完成；稍后再试，或换个说法")
        } catch (_: Exception) {
            if (aborted()) stoppedOutcome(video)
            else Outcome(false, "生成失败，检查网络后重试，未生成")
        }
        recordOutcome(store, route, video, outcome)
        return outcome
    }

    private fun stoppedOutcome(video: Boolean) = Outcome(false,
        if (video) "已停止等待。视频任务可能还在生成，说「继续生成视频」" +
            "接着等，不会重复提交扣费"
        else "已停止生成图片，未保存")

    /** 生成结果回写能力：成功 ✓ 实证；明确拒绝 ✕；限流/网络/停止不误判。 */
    private fun recordOutcome(
        store: Store, route: Route, video: Boolean, outcome: Outcome
    ) {
        val prof = store.profiles().firstOrNull { it.id == route.profileId }
            ?: return
        val old = prof.caps
        val newState = when {
            outcome.ok -> ModelCapabilities.YES
            outcome.text.contains("被接口拒绝") -> ModelCapabilities.NO
            else -> return
        }
        val cur = if (video) old.videoGen else old.imageGen
        if (cur == newState && old.checked) return
        val caps = if (video) old.copy(videoGen = newState)
            else old.copy(imageGen = newState)
        store.recordProfileCapabilities(route.profileId,
            old.chat == ModelCapabilities.YES || outcome.ok,
            prof.testMsg.ifEmpty { "生成实证" },
            caps.copy(checkedAt = if (old.checked) old.checkedAt
                else System.currentTimeMillis()))
    }

    // ---- 图片：/images/generations ----

    private fun generateImage(
        ctx: Context, route: Route, prompt: String
    ): Outcome {
        val base = normalizeModelBaseUrl(route.base)
        val aspect = aspectOf(prompt)
        val body = JSONObject().put("model", route.model)
            .put("prompt", prompt)
        val optional = mutableListOf<String>()
        // 尺寸按供应商认的参数名带；不认会在下面去掉重试，不整单失败
        when {
            "api.openai.com" in base -> {
                body.put("size", when (aspect) {
                    Aspect.PORTRAIT -> "1024x1536"
                    Aspect.LANDSCAPE -> "1536x1024"
                    else -> "1024x1024"
                }); optional += "size"
            }
            "siliconflow" in base -> {
                body.put("image_size", when (aspect) {
                    Aspect.PORTRAIT -> "768x1024"
                    Aspect.LANDSCAPE -> "1024x768"
                    else -> "1024x1024"
                }); optional += "image_size"
            }
            "bigmodel.cn" in base -> {
                if (aspect != null) {
                    body.put("size", when (aspect) {
                        Aspect.PORTRAIT -> "768x1024"
                        Aspect.LANDSCAPE -> "1024x768"
                        Aspect.SQUARE -> "1024x1024"
                    }); optional += "size"
                }
            }
            "volces.com" in base -> Unit // 方舟尺寸形状不一，只靠描述词
            else -> if (aspect != null) {
                body.put("size", when (aspect) {
                    Aspect.PORTRAIT -> "768x1024"
                    Aspect.LANDSCAPE -> "1024x768"
                    Aspect.SQUARE -> "1024x1024"
                }); optional += "size"
            }
        }
        progress("正在生成图片（" + route.model + "）…")
        val (code, text) = postJson(base + "/images/generations",
            route.key, body, optional)
        if (aborted()) return stoppedOutcome(false)
        if (code !in 200..299) return httpFail(code, text, "图片")
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return Outcome(false, "生成失败：接口返回看不懂，未生成")
        val first = json.optJSONArray("data")?.optJSONObject(0)
            ?: json.optJSONArray("images")?.optJSONObject(0)
            ?: json.optJSONArray("output")?.optJSONObject(0)
        val url = first?.optString("url").orEmpty()
            .ifBlank { json.optString("url") }
        val b64 = first?.optString("b64_json").orEmpty()
        val tmp = when {
            url.isNotBlank() -> {
                progress("图片好了，正在下载…")
                downloadToTemp(ctx, url, 25L * 1024 * 1024, "图片")
                    ?: return if (aborted()) stoppedOutcome(false)
                    else Outcome(false,
                        "图片生成了但下载不下来（链接可能过期），未保存")
            }
            b64.isNotBlank() -> {
                val bytes = runCatching {
                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?: return Outcome(false, "生成失败：图片数据解不开，未保存")
                File(ctx.cacheDir, "mediagen-img-" +
                    System.currentTimeMillis() + ".bin")
                    .apply { writeBytes(bytes) }
            }
            else -> return Outcome(false,
                "生成失败：接口没返回图片，未生成")
        }
        try {
            val ext = sniffImageExt(tmp)
            progress("正在存到相册…")
            val saved = saveToGallery(ctx, tmp, video = false, ext = ext)
                ?: return Outcome(false, "图片生成了但没存上，检查存储权限")
            return Outcome(true, "图片已生成，用 " + route.model +
                "，存到相册 Aperio 文件夹：" + saved.first +
                "\n描述：" + prompt.take(120) +
                marker(false, saved.second))
        } finally {
            runCatching { tmp.delete() }
        }
    }

    private fun sniffImageExt(file: File): String {
        val head = ByteArray(12)
        val n = runCatching {
            file.inputStream().use { it.read(head) }
        }.getOrDefault(0)
        return when {
            n > 3 && head[0] == 0xFF.toByte() &&
                head[1] == 0xD8.toByte() -> "jpg"
            n > 12 && String(head, 8, 4) == "WEBP" -> "webp"
            else -> "png"
        }
    }

    // ---- 视频：提交任务 + 轮询（任务号持久化，可停可续） ----

    private data class PendingVideo(
        val profileId: String, val base: String, val model: String,
        val taskId: String, val prompt: String, val createdAt: Long
    )

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("lite", Context.MODE_PRIVATE)

    private fun savePending(ctx: Context, p: PendingVideo) {
        prefs(ctx).edit()
            .putString("mediagen_pending_profile", p.profileId)
            .putString("mediagen_pending_base", p.base)
            .putString("mediagen_pending_model", p.model)
            .putString("mediagen_pending_task", p.taskId)
            .putString("mediagen_pending_prompt", p.prompt)
            .putLong("mediagen_pending_at", p.createdAt)
            .apply()
    }

    private fun loadPending(ctx: Context): PendingVideo? {
        val sp = prefs(ctx)
        val task = sp.getString("mediagen_pending_task", "").orEmpty()
        if (task.isBlank()) return null
        return PendingVideo(
            sp.getString("mediagen_pending_profile", "").orEmpty(),
            sp.getString("mediagen_pending_base", "").orEmpty(),
            sp.getString("mediagen_pending_model", "").orEmpty(),
            task,
            sp.getString("mediagen_pending_prompt", "").orEmpty(),
            sp.getLong("mediagen_pending_at", 0L))
    }

    private fun clearPending(ctx: Context) {
        prefs(ctx).edit()
            .remove("mediagen_pending_profile")
            .remove("mediagen_pending_base")
            .remove("mediagen_pending_model")
            .remove("mediagen_pending_task")
            .remove("mediagen_pending_prompt")
            .remove("mediagen_pending_at")
            .apply()
    }

    /** 有没等完的视频任务时给确认卡/工具说明用；没有返回空。 */
    fun pendingText(ctx: Context): String {
        val p = loadPending(ctx) ?: return ""
        val mins = ((System.currentTimeMillis() - p.createdAt) / 60_000L)
            .coerceAtLeast(0)
        return "有一条视频还在生成（" + p.model + "，任务号 " + p.taskId +
            "，已提交 " + mins + " 分钟）：「" + p.prompt.take(80) +
            "」。接着等它，不重复提交扣费。"
    }

    /** 接着等上次没等完的视频任务；没有任务明说。 */
    fun resumePending(ctx: Context): Outcome {
        val p = loadPending(ctx)
            ?: return Outcome(false,
                "没有正在生成的视频。说「生成视频 海边日落」新建一条")
        val store = Store(ctx)
        val prof = store.profiles().firstOrNull { it.id == p.profileId }
        val key = prof?.let { store.profileApiKey(it.id) }.orEmpty()
        if (key.isBlank()) return Outcome(false,
            "视频任务还在（任务号 " + p.taskId + "），但原来那份配置" +
                "找不到了或没密钥，查不了；去模型配置补回密钥再说继续生成视频")
        val route = Route(p.profileId, prof?.name ?: "原配置",
            p.base, key, p.model, "")
        val outcome = try {
            pollVideo(ctx, route, p.prompt, p.taskId)
        } catch (_: Exception) {
            if (aborted()) stoppedOutcome(true)
            else Outcome(false, "查视频任务失败，检查网络后再说继续生成视频")
        }
        recordOutcome(store, route, true, outcome)
        return outcome
    }

    private fun generateVideo(
        ctx: Context, route: Route, prompt: String
    ): Outcome {
        val base = normalizeModelBaseUrl(route.base)
        val aspect = aspectOf(prompt)
        val duration = durationOf(prompt)
        val submitUrl: String
        val body: JSONObject
        val optional = mutableListOf<String>()
        when {
            "volces.com" in base -> {
                submitUrl = base + "/contents/generations/tasks"
                // 方舟把版式/时长写在文本参数里
                var text = prompt
                if (aspect != null) text += " --ratio " + when (aspect) {
                    Aspect.PORTRAIT -> "9:16"
                    Aspect.LANDSCAPE -> "16:9"
                    Aspect.SQUARE -> "1:1"
                }
                if (duration != null)
                    text += " --duration " + duration.coerceIn(2, 12)
                body = JSONObject().put("model", route.model)
                    .put("content", JSONArray().put(JSONObject()
                        .put("type", "text").put("text", text)))
            }
            "api.openai.com" in base -> {
                submitUrl = base + "/videos"
                body = JSONObject().put("model", route.model)
                    .put("prompt", prompt)
                if (aspect != null) {
                    body.put("size", when (aspect) {
                        Aspect.PORTRAIT -> "720x1280"
                        Aspect.LANDSCAPE -> "1280x720"
                        Aspect.SQUARE -> "1024x1024"
                    }); optional += "size"
                }
                if (duration != null) {
                    body.put("seconds", when {
                        duration <= 6 -> "4"
                        duration <= 10 -> "8"
                        else -> "12"
                    }); optional += "seconds"
                }
            }
            else -> {
                // 智谱及同形状供应商；flash 档参数不全，只给认的模型带
                submitUrl = base + "/videos/generations"
                body = JSONObject().put("model", route.model)
                    .put("prompt", prompt)
                val fullParams = "cogvideox-3" in route.model ||
                    "cogvideox-2" in route.model
                if (fullParams && aspect != null) {
                    body.put("size", when (aspect) {
                        Aspect.PORTRAIT -> "720x1280"
                        Aspect.LANDSCAPE -> "1280x720"
                        Aspect.SQUARE -> "1024x1024"
                    }); optional += "size"
                }
                if (fullParams && duration != null) {
                    body.put("duration",
                        if (duration >= 8) "10" else "5")
                    optional += "duration"
                }
            }
        }
        progress("正在提交视频任务（" + route.model + "）…")
        val (code, text) = postJson(submitUrl, route.key, body, optional)
        if (aborted()) return stoppedOutcome(true)
        if (code !in 200..299) return httpFail(code, text, "视频")
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return Outcome(false, "生成失败：接口返回看不懂，未生成")
        // 有的接口直接给成品链接，不用轮询
        extractVideoUrl(json)?.let { return saveVideo(ctx, route, prompt, it) }
        val taskId = json.optString("id").ifBlank {
            json.optString("task_id")
        }
        if (taskId.isBlank())
            return Outcome(false, "生成失败：接口没给任务号，未生成")
        // 先把任务号存下再轮询：停掉/杀进程/超时都能接着等，不重复扣费
        savePending(ctx, PendingVideo(route.profileId, route.base,
            route.model, taskId, prompt, System.currentTimeMillis()))
        return pollVideo(ctx, route, prompt, taskId)
    }

    private fun pollVideo(
        ctx: Context, route: Route, prompt: String, taskId: String
    ): Outcome {
        val base = normalizeModelBaseUrl(route.base)
        val pollUrl = when {
            "volces.com" in base -> base + "/contents/generations/tasks/" + taskId
            "api.openai.com" in base -> base + "/videos/" + taskId
            else -> base + "/async-result/" + taskId
        }
        val startedAt = loadPending(ctx)?.createdAt
            ?.takeIf { it > 0 } ?: System.currentTimeMillis()
        // 最多等约 10 分钟；查得勤没用，间隔逐步拉长省电省流量
        val deadline = System.currentTimeMillis() + 10 * 60_000L
        var waitMs = 3_000L
        var netFails = 0
        while (System.currentTimeMillis() < deadline) {
            if (aborted()) return stoppedOutcome(true)
            val waitedSec = ((System.currentTimeMillis() - startedAt) / 1000)
                .coerceAtLeast(0)
            progress("生成视频中 · 已等 " + waitedSec +
                " 秒 · 点停止可先停等")
            // 分段睡，点停止 0.5 秒内就停，不等一整轮轮询
            var slept = 0L
            while (slept < waitMs) {
                if (aborted()) return stoppedOutcome(true)
                Thread.sleep(500)
                slept += 500
            }
            waitMs = when {
                waitedSec < 60 -> 5_000L
                waitedSec < 180 -> 8_000L
                else -> 12_000L
            }
            val (pc, pt) = getJson(pollUrl, route.key)
            if (aborted()) return stoppedOutcome(true)
            if (pc == 401 || pc == 403)
                return Outcome(false, "视频任务查不了：密钥不对或没权限")
            if (pc == 0) {
                // 断网连查几次都不通就明说停等，任务留着不傻等满 10 分钟
                if (++netFails >= 6) return Outcome(false,
                    "网络不通，暂时查不了视频任务（任务号 " + taskId +
                        " 还在）；网络好了说「继续生成视频」接着等")
                continue
            }
            netFails = 0
            if (pc !in 200..299) continue // 限流/服务抖动：接着等，不误判失败
            val pj = runCatching { JSONObject(pt) }.getOrNull() ?: continue
            val status = (pj.optString("task_status")
                .ifBlank { pj.optString("status") }
                .ifBlank { pj.optString("state") }).lowercase()
            if (status in setOf("fail", "failed", "error", "cancelled",
                    "canceled")) {
                clearPending(ctx)
                return Outcome(false,
                    "视频生成失败（接口说任务" + status + "），未生成")
            }
            extractVideoUrl(pj)?.let {
                return saveVideo(ctx, route, prompt, it)
            }
            if (status in setOf("success", "succeeded", "completed",
                    "complete", "done")) {
                // OpenAI 形状：成品要去 /content 下
                if ("api.openai.com" in base)
                    return saveVideo(ctx, route, prompt,
                        base + "/videos/" + taskId + "/content", route.key)
                clearPending(ctx)
                return Outcome(false,
                    "视频说生成好了但没给链接，未保存；任务号 " + taskId)
            }
        }
        return Outcome(false, "视频还在生成（等了 10 分钟没好），任务号 " +
            taskId + "；过会儿说「继续生成视频」接着等，不重复扣费")
    }

    private fun extractVideoUrl(json: JSONObject): String? {
        json.optJSONArray("video_result")?.optJSONObject(0)
            ?.optString("url")?.takeIf { it.isNotBlank() }?.let { return it }
        json.optJSONObject("content")?.optString("video_url")
            ?.takeIf { it.isNotBlank() }?.let { return it }
        json.optString("video_url").takeIf { it.isNotBlank() }
            ?.let { return it }
        json.optJSONArray("data")?.optJSONObject(0)?.optString("url")
            ?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    private fun saveVideo(
        ctx: Context, route: Route, prompt: String, url: String,
        authKey: String = ""
    ): Outcome {
        progress("视频好了，正在下载…")
        val tmp = downloadToTemp(ctx, url, 200L * 1024 * 1024, "视频",
            authKey)
            ?: return if (aborted()) stoppedOutcome(true)
            else Outcome(false,
                "视频生成了但下载不下来（太大或链接过期）；" +
                    "说「继续生成视频」可重试下载")
        try {
            progress("正在存到相册…")
            val saved = saveToGallery(ctx, tmp, video = true, ext = "mp4")
                ?: return Outcome(false,
                    "视频生成了但没存上，检查存储权限；" +
                        "说「继续生成视频」可重试")
            clearPending(ctx)
            return Outcome(true, "视频已生成，用 " + route.model +
                "，存到相册 Aperio 文件夹：" + saved.first +
                "\n描述：" + prompt.take(120) +
                marker(true, saved.second))
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /** 气泡认这个标记显示图片/打开视频；喂模型/播报时会剥掉。 */
    private fun marker(video: Boolean, uri: String): String =
        if (uri.isBlank()) ""
        else "\n[生成" + (if (video) "视频" else "图片") + "：" + uri + "]"

    // ---- 基础请求/下载/保存 ----

    private fun httpFail(code: Int, text: String, what: String): Outcome {
        val detail = errorDetail(text)
        val rejected = code in listOf(400, 404, 422) && listOf(
            "not supported", "unsupported", "does not support",
            "model not found", "invalid model", "unknown model",
            "不支持", "模型不存在").any { it in detail.lowercase() }
        return Outcome(false, when {
            code == 401 || code == 403 ->
                what + "生成失败：密钥不对或没权限，去模型配置检查，未生成"
            code == 429 ->
                what + "生成失败：额度用完或太频繁，稍后再试，未生成"
            rejected ->
                what + "生成被接口拒绝（这个模型/账号不支持），未生成" +
                    if (detail.isNotBlank()) "：" + detail.take(120) else ""
            code >= 500 -> what + "生成失败：服务暂时出问题，稍后再试，未生成"
            else -> what + "生成失败（HTTP " + code + "）" +
                if (detail.isNotBlank()) "：" + detail.take(120) else "，未生成"
        })
    }

    private fun errorDetail(text: String): String = runCatching {
        val o = JSONObject(text)
        o.optJSONObject("error")?.optString("message").orEmpty()
            .ifBlank { o.optString("message") }
            .ifBlank { o.optString("msg") }
            .ifBlank { o.optString("error") }
    }.getOrDefault("")

    /**
     * 可取消的 JSON 请求：点停止立刻取消在飞的请求，不等读超时。
     * 可选参数（尺寸/时长）被接口挑刺时去掉重试一次，整单不白失败；
     * 400 说明没受理，重试不会重复扣费。
     */
    private fun postJson(
        url: String, key: String, body: JSONObject,
        optionalKeys: List<String> = emptyList()
    ): Pair<Int, String> {
        fun once(b: JSONObject): Pair<Int, String> {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer " + key.trim())
                .post(b.toString()
                    .toRequestBody("application/json".toMediaType()))
                .build()
            val call = client.newCall(req)
            val unregister = Stop.addListener { runCatching { call.cancel() } }
            return try {
                call.execute().use {
                    it.code to SharedHttp.limitedTruncate(it, 8 * 1024 * 1024)
                }
            } catch (_: Exception) {
                if (aborted()) 0 to "" else throw RuntimeException("network")
            } finally {
                unregister()
            }
        }
        val first = once(body)
        if (first.first in listOf(400, 422) && optionalKeys.isNotEmpty() &&
            !aborted()) {
            val detail = errorDetail(first.second).lowercase()
            val paramIssue = detail.isEmpty() || listOf(
                "parameter", "param", "unknown", "unexpected", "invalid",
                "not supported", "unsupported", "参数", "不支持"
            ).any { it in detail } || optionalKeys.any { it in detail }
            if (paramIssue) {
                val retry = JSONObject(body.toString())
                optionalKeys.forEach { retry.remove(it) }
                progress("供应商不认版式参数，去掉后重试…")
                return once(retry)
            }
        }
        return first
    }

    private fun getJson(url: String, key: String): Pair<Int, String> {
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer " + key.trim()).build()
        val call = client.newCall(req)
        val unregister = Stop.addListener { runCatching { call.cancel() } }
        return try {
            call.execute().use {
                it.code to SharedHttp.limitedTruncate(it, 512 * 1024)
            }
        } catch (_: Exception) { 0 to "" } finally { unregister() }
    }

    /**
     * 流式下载到临时文件并限长、报百分比；超限/失败/停止删半截返回 null，
     * 不把半截文件当成品，也不把大视频整个塞内存。
     */
    private fun downloadToTemp(
        ctx: Context, url: String, maxBytes: Long, what: String,
        authKey: String = ""
    ): File? {
        if (!url.startsWith("https://") && !url.startsWith("http://"))
            return null
        val tmp = File(ctx.cacheDir, "mediagen-dl-" +
            System.currentTimeMillis() + ".bin")
        return try {
            val b = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 Aperio")
            // 密钥只发给接口自家域名，成品链接的第三方域名不带
            if (authKey.isNotBlank() && "api.openai.com" in url)
                b.header("Authorization", "Bearer " + authKey.trim())
            val call = downloadClient.newCall(b.build())
            val unregister = Stop.addListener { runCatching { call.cancel() } }
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) return null
                    val body = r.body ?: return null
                    val total = body.contentLength()
                    if (total > maxBytes) return null
                    var done = 0L
                    var lastReportAt = 0L
                    body.byteStream().use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (aborted()) return null
                                val n = input.read(buf)
                                if (n < 0) break
                                done += n
                                if (done > maxBytes) return null
                                out.write(buf, 0, n)
                                val now = System.currentTimeMillis()
                                if (now - lastReportAt > 600) {
                                    lastReportAt = now
                                    progress(if (total > 0)
                                        "正在下载" + what + " " +
                                            (done * 100 / total) + "%"
                                    else "正在下载" + what + " " +
                                        (done / 1024 / 1024) + "MB")
                                }
                            }
                        }
                    }
                    if (done == 0L) null else tmp
                }
            } finally {
                unregister()
            }
        } catch (_: Exception) {
            null
        }.also { if (it == null) runCatching { tmp.delete() } }
    }

    /** 存相册 Aperio 文件夹，返回 (文件名, content URI)；失败 null。 */
    private fun saveToGallery(
        ctx: Context, file: File, video: Boolean, ext: String
    ): Pair<String, String>? = try {
        val name = "Aperio-" + (if (video) "视频-" else "图片-") +
            SimpleDateFormat("MMdd-HHmmss", Locale.CHINA).format(Date()) +
            "-" + (100..999).random() + "." + ext
        val mime = when (ext) {
            "jpg" -> "image/jpeg"; "webp" -> "image/webp"
            "mp4" -> "video/mp4"; else -> "image/png"
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val collection = if (video)
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val dir = (if (video) Environment.DIRECTORY_MOVIES
                else Environment.DIRECTORY_PICTURES) + "/Aperio"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
                // 先挂起：写完才对相册可见，不留半截文件
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("insert")
            try {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("write")
                ctx.contentResolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
            } catch (e: Exception) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }
                throw e
            }
            name to uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(
                if (video) Environment.DIRECTORY_MOVIES
                else Environment.DIRECTORY_PICTURES), "Aperio")
                .apply { mkdirs() }
            file.copyTo(File(dir, name), overwrite = true)
            name to ""
        }
    } catch (_: Exception) { null }
}
