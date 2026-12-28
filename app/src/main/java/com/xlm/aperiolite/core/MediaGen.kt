package com.xlm.aperiolite.core

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.MediaGenSupport
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.normalizeModelBaseUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexMediaGen1 by lazy { Regex("(?:生成|制作|时长|约|做成|来个|来一段)[^\\d]{0,6}(\\d{1,2})\\s*秒") }
private val cachedRegexMediaGen2 by lazy { Regex("(\\d{1,2})\\s*秒") }
private val cachedRegexMediaGen3 by lazy { Regex("\\[生成图片：([^\\]]+)\\]") }
private val cachedRegexMediaGen4 by lazy { Regex("[A-Za-z0-9._~/-]+") }

/**
 * 生成图片/视频：按模型能力检测的结果走，不假装。
 *
 * 路由：扫全部已配配置（有密钥的），按用户现有模型自动选最好：
 * 已配的生成模型按画质分排序（Pro/新代次在前，flash/lite 低档
 * 在后，见 MediaGenSupport.qualityScore），其次供应商默认生成
 * 模型（如智谱密钥调 cogvideox-flash 免费档），最后 Gemini 原生
 * 默认模型兜底。实际用的模型+档位在进度和结果里明示，
 * 不再悄悄落回免费档让用户不知道。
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
 *
 * Gemini 原生（AQ. 密钥 x-goog-api-key，绝不当 Bearer 塞兼容入口）：
 * 生图默认 gemini-2.5-flash-image 走 generateContent
 * （responseModalities 带 IMAGE，成品在 inlineData part）；
 * 用户把模型填成 imagen-* 时走官方 :predict（instances/parameters，
 * 成品 predictions[].bytesBase64Encoded）。生视频走 Veo
 * :predictLongRunning 长任务，operation 名存进待续任务轮询
 * GET /v1beta/{operation}，done 后取
 * response.generateVideoResponse.generatedSamples[0].video.uri
 * 带密钥下载。Imagen/Veo 多半要开计费、免费额度可能为 0，所以
 * 原生默认模型排在免费路由之后兜底；接口拒绝/形状不认识都明说
 * 未生成，不假成功。
 */
object MediaGen {

    data class Route(
        val profileId: String, val profileName: String,
        val base: String, val key: String, val model: String,
        val capsState: String,
        /** Gemini 原生通道：x-goog-api-key + 原生形状，不走 Bearer。 */
        val nativeGemini: Boolean = false,
        /** 模型来源人话：已配模型自动选最优/供应商默认/原生默认，
         *  结果里明示，用户知道这次到底用的什么。 */
        val sourceLabel: String = "",
        /** 画质档人话（免费档/低档/标准档/高画质档）。 */
        val qualityLabel: String = ""
    ) {
        /** 明示实际模型的一句话，进度/结果/确认卡共用。 */
        fun modelLabel(): String =
            "「" + profileName + "」的 " + model +
                (if (qualityLabel.isNotEmpty()) "（" + qualityLabel +
                    (if (sourceLabel.isNotEmpty()) "，" +
                        sourceLabel else "") + "）" else "")
    }

    // Gemini 原生默认生成模型：聊天配置没填生成模型时用它们。
    // 生图用 Flash Image（generateContent，有免费额度机会），
    // 不默认 Imagen（:predict，要开计费）；生视频 Veo 本就要计费，
    // 用当前官方预览模型名，接口不认会明说拒绝、不假成功。
    private const val GEMINI_IMAGE_MODEL = "gemini-2.5-flash-image"
    private const val VEO_MODEL = "veo-3.1-generate-preview"

    /** gemini-*-image / nano-banana 这类原生生图模型（generateContent）。 */
    private fun isGeminiImageModel(model: String): Boolean {
        val m = model.trim().lowercase().removePrefix("models/")
        return "nano-banana" in m ||
            (m.startsWith("gemini") && "image" in m)
    }

    data class Outcome(val ok: Boolean, val text: String)

    /** 提交请求发出后断线/超时：服务端可能已受理扣费，结果未知。 */
    private class SubmitUnknown : Exception()

    private val client: OkHttpClient by lazy {
        SharedHttp.client(SharedHttp.Timeouts.MEDIA)
    }

    private val downloadClient: OkHttpClient by lazy {
        SharedHttp.client(SharedHttp.Timeouts.MEDIA_DOWNLOAD)
    }

    /** 轮询查询专用短超时，不跟提交共用长超时。 */
    private val pollClient: OkHttpClient by lazy {
        SharedHttp.client(SharedHttp.Timeouts.MEDIA_POLL)
    }

    private fun aborted() = Stop.shouldAbort()
    private fun progress(text: String) = ToolProgress.report(text)

    /** 选生成路由；没有可用配置返回 null（调用方明说原因）。 */
    fun pickRoute(store: Store, video: Boolean): Route? {
        val currentId = store.currentProfile().id
        val candidates = store.profiles().mapNotNull { p ->
            val key = store.profileApiKey(p.id)
            if (key.isBlank() || p.baseUrl.isBlank()) return@mapNotNull null
            // 带密钥只走 https（Gemini 原生地址内部强制 https，
            // 其余 http 配置不选作生成路由，密钥不明文出门）
            if (!GeminiNative.isNative(p.baseUrl, key, p.model) &&
                !HostGuard.requireHttpsForKey(p.baseUrl, key)) {
                return@mapNotNull null
            }
            // Gemini 原生走原生生成接口（见文件头），AQ. 密钥只用
            // x-goog-api-key，绝不当 Bearer 塞 OpenAI 式生成入口
            val native = GeminiNative.isNative(p.baseUrl, key, p.model)
            val selfGen = if (video) MediaGenSupport.isVideoModel(p.model)
                else MediaGenSupport.isImageModel(p.model) ||
                    (native && isGeminiImageModel(p.model))
            val model = if (native) {
                // 模型本身就是生成模型（imagen-*/veo-*/gemini-*-image）
                // 就用它；聊天模型则用原生默认生成模型
                if (selfGen) p.model.trim().removePrefix("models/")
                else if (video) VEO_MODEL else GEMINI_IMAGE_MODEL
            } else {
                MediaGenSupport.routeModel(p.baseUrl, p.model, video)
                    ?: return@mapNotNull null
            }
            val state = if (video) p.caps.videoGen else p.caps.imageGen
            // 检测实证不支持的配置不走（除非模型本身就是生成模型，
            // 那多半是旧检测误判，值得再试一次）
            if (state == ModelCapabilities.NO && !selfGen)
                return@mapNotNull null
            // 自动选最好：先分来源组——用户已配的生成模型最优先
            // （那是他现有模型），其次供应商默认生成模型，最后
            // Gemini 原生默认（多半要开计费/免费额度为 0，兜底）。
            // 组内按画质分从高到低：配了 cogvideox-3/可灵/Seedance
            // 非 lite 就自动用它，不再落回 flash/lite；同分时
            // 实证成功过的在前，再当前配置。
            val group = when {
                selfGen -> 0
                native -> 2
                else -> 1
            }
            val quality = MediaGenSupport.qualityScore(model, video)
            val proven = if (state == ModelCapabilities.YES) 0 else 1
            val current = if (p.id == currentId) 0 else 1
            val source = when {
                selfGen -> "已配模型，自动选最优"
                native -> "Gemini 原生默认"
                else -> "供应商默认"
            }
            Triple(group, -quality, proven * 2 + current) to
                Route(p.id, p.name, p.baseUrl, key, model, state,
                    nativeGemini = native, sourceLabel = source,
                    qualityLabel = MediaGenSupport
                        .qualityLabel(model, video))
        }
        return candidates.minWithOrNull(
            compareBy({ it.first.first }, { it.first.second },
                { it.first.third }))?.second
    }

    /** 没路由时的明说原因（不假装能生成）。 */
    fun noRouteText(video: Boolean): String =
        "现在没有能" + (if (video) "生成视频" else "生成图片") +
            "的模型配置，未生成。去设置→模型配置填一家支持生成的供应商密钥" +
            "（智谱 cogview/cogvideo 有免费档，Gemini 原生配置也能生" +
            (if (video) "视频（Veo，多半要开计费）" else "图") +
            "），或把模型改成生成模型（如 cogview-3-flash）再点「测能力」确认。"

    // ---- 描述里的人话参数：竖版/横版/方形、几秒 ----

    enum class Aspect { PORTRAIT, LANDSCAPE, SQUARE }

    fun aspectOf(prompt: String): Aspect? = when {
        listOf("不要竖", "别竖", "不用竖").any { it in prompt } ->
            Aspect.LANDSCAPE
        listOf("不要横", "别横", "不用横").any { it in prompt } ->
            Aspect.PORTRAIT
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
        (cachedRegexMediaGen1
            .find(prompt) ?: cachedRegexMediaGen2
            .findAll(prompt).lastOrNull())
            ?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 60)

    // ---- 提示词优化（v0.53.167）：默认 3D 国漫漫剧风 ----
    // 用户实测：只写「国风美女」出平面动漫/横屏黑边。工具自动
    // 补风格词+真传 size 参数，不靠用户一板一眼写全。
    private val MANJU_STYLE = "3D国漫漫剧风，虚幻引擎渲染，大眼睛长睫毛，" +
        "精致五官，皮肤白皙有光泽，头发丝缕分明，电影光影，" +
        "面部稳定不变形，五官不漂移，镜头稳定，高清细节"
    private val REAL_STYLE = "写实高清，面部稳定不变形，五官不漂移，" +
        "镜头稳定，电影光影，细节丰富"
    private val CHARACTER_WORDS = listOf("美女", "少女", "女孩", "女子",
        "姑娘", "女主", "人物", "角色", "汉服", "古风", "国风", "仙女",
        "公主", "姐姐", "妹妹", "她")
    private val MANJU_WORDS = listOf("国漫", "漫剧", "漫画", "动漫",
        "二次元", "3d", "3D")
    private val REAL_WORDS = listOf("真人", "写实", "实拍", "照片级",
        "真人风", "不要漫画", "不要动漫", "不要国漫")

    fun wantsRealStyle(prompt: String): Boolean =
        REAL_WORDS.any { it in prompt }

    fun isCharacterPrompt(prompt: String): Boolean =
        CHARACTER_WORDS.any { it in prompt } ||
            MANJU_WORDS.any { it in prompt }

    /** 先图后视频：人物/漫剧默认开（脸先定型再动），可明说关。 */
    fun wantsImageFirst(prompt: String): Boolean {
        if (listOf("不要先图", "不用先图", "直接文生", "文生视频",
                "不要图生", "不用图片").any { it in prompt }) return false
        if (listOf("先图后视频", "先生成图片再", "图生视频",
                "先出图").any { it in prompt }) return true
        return isCharacterPrompt(prompt)
    }

    /**
     * 优化生成提示词：剥模式词、自动补风格、限长。
     * 人物默认 3D 国漫漫剧风；明说真人/写实才走写实；
     * 风景/动物等非人物只补高清稳定词，不强塞漫剧风。
     * 智谱视频 prompt 上限 512 字，超了截场景保风格尾巴。
     */
    fun enhancePrompt(prompt: String, video: Boolean): String {
        var scene = prompt.trim()
        listOf("先图后视频", "先生成图片再生成视频", "图生视频",
            "先出图再做视频", "不要先图", "不用先图")
            .forEach { scene = scene.replace(it, "") }
        scene = scene.trim('，', ',', ' ', '：', ':')
        val style = when {
            wantsRealStyle(scene) ->
                if ("面部稳定" in scene) "" else REAL_STYLE
            isCharacterPrompt(scene) ->
                if ("3D国漫" in scene && "精致五官" in scene) ""
                else MANJU_STYLE
            else -> if ("高清" in scene) "" else "高清细节，画面稳定"
        }
        val aspectWord = when (aspectOf(scene)) {
            Aspect.LANDSCAPE -> "横屏16:9"
            Aspect.SQUARE -> "方形1:1"
            else -> if (video) "竖屏9:16，满屏无黑边" else "竖版9:16"
        }
        val suffix = listOf(style, aspectWord)
            .filter { it.isNotBlank() }.joinToString("，")
        val full = if (suffix.isBlank()) scene else "$scene，$suffix"
        val cap = if (video) 512 else 1000
        if (full.length <= cap) return full
        val keep = (cap - suffix.length - 1).coerceAtLeast(50)
        return scene.take(keep) + "，" + suffix
    }

    /** 视频尺寸：默认竖屏 720x1280（真传参，不只写提示词）。 */
    fun videoSize(prompt: String): String = when (aspectOf(prompt)) {
        Aspect.LANDSCAPE -> "1280x720"
        Aspect.SQUARE -> "1024x1024"
        else -> "720x1280"
    }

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
        "自动选模型：用" + route.modelLabel() +
            (if (video) " 生成视频" else " 生成图片") +
            aspectText(prompt, video) +
            "（可能扣额度/费用，免费档除外" +
            (if (route.nativeGemini)
                "；Gemini 原生生成多半要开计费，免费额度可能为 0" else "") +
            "）：\n" + prompt.take(300) +
            (if (prompt.length > 300) "…（共 " + prompt.length + " 字）" else "") +
            if (video) "\n视频一般等 1~5 分钟，进度会实时显示；点停止只是停等，" +
                "任务留着，说「继续生成视频」接着等，不重复扣费。"
            else "\n生成后直接显示在对话里，也存相册 Aperio 文件夹。"

    // 生成锁：并发两次生成会重复提交扣费，一次只跑一条
    private val generating = java.util.concurrent.atomic.AtomicBoolean(false)

    fun generate(ctx: Context, video: Boolean, prompt: String): Outcome {
        if (!generating.compareAndSet(false, true))
            return Outcome(false,
                "已有一条生成在进行，这次未提交（防重复扣费）；" +
                    "等它完成或点停止后再试")
        return try {
            generateLocked(ctx, video, prompt)
        } finally {
            generating.set(false)
        }
    }


    /**
     * 参考图编辑按实际服务能力路由：Gemini 原生 generateContent，
     * 或 OpenAI 官方 gpt-image-1 /images/edits。文生图能力不能
     * 推导为图生图；未知兼容服务不猜端点，也不降级成纯文生图。
     */
    fun generateWithReference(
        ctx: Context, prompt: String, refFile: File
    ): Outcome {
        if (!generating.compareAndSet(false, true))
            return Outcome(false,
                "已有一条生成在进行，这次未提交（防重复扣费）")
        try {
            val store = Store(ctx)
            val currentId = store.currentProfile().id
            val routes = store.profiles().mapNotNull { p ->
                val key = store.profileApiKey(p.id)
                if (key.isBlank() || p.baseUrl.isBlank()) return@mapNotNull null
                if (GeminiNative.isNative(p.baseUrl, key, p.model)) {
                    val model = if (isGeminiImageModel(p.model))
                        p.model.trim().removePrefix("models/")
                    else GEMINI_IMAGE_MODEL
                    Route(p.id, p.name, p.baseUrl, key, model, "",
                        nativeGemini = true)
                } else {
                    val base = normalizeModelBaseUrl(p.baseUrl)
                    val model = MediaGenSupport.routeModel(
                        base, p.model, video = false) ?: return@mapNotNull null
                    if (!MediaGenSupport.supportsReferenceImageEdit(base, model))
                        return@mapNotNull null
                    Route(p.id, p.name, p.baseUrl, key, model, "",
                        nativeGemini = false)
                }
            }.sortedWith(compareBy<Route>(
                { if (it.profileId == currentId) 0 else 1 },
                { -MediaGenSupport.qualityScore(it.model, video = false) }))
            val route = routes.firstOrNull() ?: return Outcome(false,
                "当前没有已配置且支持参考图编辑的服务，未生成。" +
                    "AP 不会把普通文生图冒充图生图。当前已接入的编辑通道包括 " +
                    "Gemini 原生和 OpenAI 官方 gpt-image-1；" +
                    "需配置对应服务并由接口实际支持。去水印、裁剪、" +
                    "去界面/贴纸仍可优先使用本机工具。")
            if (!refFile.isFile || refFile.length() == 0L)
                return Outcome(false, "参考图文件不存在，未生成")
            if (refFile.length() > 10L * 1024 * 1024)
                return Outcome(false, "参考图太大（超过10MB），未生成")
            if (!route.nativeGemini) {
                return generateWithOpenAiReference(ctx, route, prompt, refFile)
            }
            val mime = when (sniffImageExt(refFile)) {
                "jpg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                else -> "image/png"
            }
            val refB64 = android.util.Base64.encodeToString(
                refFile.readBytes(), android.util.Base64.NO_WRAP)
            val nativeBase = GeminiNative.nativeBase(route.base)
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject()
                    .put("role", "user").put("parts", JSONArray()
                        .put(JSONObject().put("text",
                            prompt.take(2000)))
                        .put(JSONObject().put("inlineData",
                            JSONObject().put("mimeType", mime)
                                .put("data", refB64))))))
                .put("generationConfig", JSONObject()
                    .put("responseModalities",
                        JSONArray().put("TEXT").put("IMAGE")))
            progress("正在按参考图生成（" + route.model + "）…")
            val (code, text) = try {
                postNative(nativeBase + "/models/" +
                    encodeSegment(route.model) + ":generateContent",
                    route.key, body)
            } catch (apErr: Exception) { AppLog.swallowed("MediaGen", apErr);
                return if (aborted()) stoppedOutcome(false)
                else Outcome(false,
                    "参考图生成提交结果未知，未自动重提（防重复扣费）")
            }
            if (aborted()) return stoppedOutcome(false)
            if (code !in 200..299) return httpFail(code, text, "图片")
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: return Outcome(false, "生成失败：接口返回看不懂，未生成")
            val parts = json.optJSONArray("candidates")
                ?.optJSONObject(0)?.optJSONObject("content")
                ?.optJSONArray("parts")
            var image = ""
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                        ?: part.optJSONObject("inline_data")
                    val data = inline?.optString("data").orEmpty()
                    if (data.isNotBlank() && image.isEmpty())
                        image = data
                }
            }
            if (image.isBlank()) return Outcome(false,
                "生成失败：Gemini 没返回图片，未生成")
            if (image.length > 36_000_000) return Outcome(false,
                "生成失败：图片数据太大，未保存")
            val bytes = runCatching {
                android.util.Base64.decode(image,
                    android.util.Base64.DEFAULT)
            }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: return Outcome(false, "生成失败：图片数据解不开，未保存")
            val tmp = File(ctx.cacheDir, "mediagen-ref-" +
                java.util.UUID.randomUUID() + ".bin")
                .apply { writeBytes(bytes) }
            return finishImage(ctx, route, prompt, tmp)
        } finally {
            generating.set(false)
        }
    }

    /** OpenAI 官方 gpt-image-1 参考图编辑：multipart /images/edits。 */
    private fun generateWithOpenAiReference(
        ctx: Context, route: Route, prompt: String, refFile: File
    ): Outcome {
        val base = normalizeModelBaseUrl(route.base)
        if (!MediaGenSupport.supportsReferenceImageEdit(base, route.model))
            return Outcome(false, "所选服务未声明支持参考图编辑，未提交")
        val ext = sniffImageExt(refFile)
        val mime = when (ext) {
            "jpg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> return Outcome(false,
                "OpenAI 图生图仅接收 PNG/JPEG/WEBP 参考图；请先转换格式，未提交")
        }
        if (!HostGuard.requireHttpsForKey(base + "/images/edits", route.key))
            return Outcome(false, HostGuard.KEY_NOT_SENT_TEXT)
        progress("正在通过 OpenAI " + route.model + " 编辑参考图…")
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", route.model)
            .addFormDataPart("prompt", prompt.take(2000))
            .addFormDataPart("image", refFile.name,
                refFile.asRequestBody(mime.toMediaType()))
            .build()
        val request = Request.Builder()
            .url(base + "/images/edits")
            .header("Authorization", "Bearer " + route.key.trim())
            .post(multipart)
            .build()
        val call = client.newCall(request)
        val unregister = Stop.addListener {
            runCatching { call.cancel() }
                .onFailure { AppLog.swallowed("MediaGen", it) }
        }
        val response = try {
            call.execute().use {
                it.code to SharedHttp.limitedTruncate(it, 40 * 1024 * 1024)
            }
        } catch (e: Exception) {
            AppLog.swallowed("MediaGen.referenceOpenAI", e)
            return if (aborted()) stoppedOutcome(false) else
                Outcome(false, "参考图编辑提交结果未知，未自动重提（防重复扣费）")
        } finally {
            unregister()
        }
        if (aborted()) return stoppedOutcome(false)
        val (code, text) = response
        if (code !in 200..299) return httpFail(code, text, "参考图编辑")
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return Outcome(false, "参考图编辑失败：接口返回无法解析，未生成")
        val first = json.optJSONArray("data")?.optJSONObject(0)
        val b64 = first?.optString("b64_json").orEmpty()
        if (b64.length > 36_000_000 || text.length >= 40 * 1024 * 1024)
            return Outcome(false, "参考图编辑失败：图片数据超出安全上限，未保存")
        val tmp = when {
            b64.isNotBlank() -> {
                val bytes = runCatching {
                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?: return Outcome(false, "参考图编辑失败：图片数据解不开，未保存")
                File(ctx.cacheDir, "mediagen-ref-openai-" +
                    java.util.UUID.randomUUID() + ".bin").apply { writeBytes(bytes) }
            }
            first?.optString("url").orEmpty().isNotBlank() -> {
                progress("参考图编辑完成，正在下载图片…")
                downloadToTemp(ctx, first?.optString("url").orEmpty(),
                    25L * 1024 * 1024, "参考图编辑")
                    ?: return if (aborted()) stoppedOutcome(false) else
                        Outcome(false, "参考图编辑完成但图片下载失败，未保存")
            }
            else -> return Outcome(false, "参考图编辑失败：接口未返回图片，未生成")
        }
        return finishImage(ctx, route, prompt, tmp)
    }

    private fun generateLocked(
        ctx: Context, video: Boolean, prompt: String
    ): Outcome {
        // 已有没等完的视频任务先接着等它，别又提交一条重复扣费；
        // 但这次是新描述时必须明说新描述未提交，不能拿旧任务
        // 的结果冒充新请求成功
        if (video) loadPending(ctx)?.let { pending ->
            // 过期任务直接放弃走新提交：以前 pending 永远留着，
            // 旧任务查不到了还堵住所有新视频
            if (pendingExpired(pending)) {
                clearPending(ctx)
            } else {
            val resumed = resumePendingLocked(ctx)
            val asked = prompt.trim()
            return if (asked.isNotEmpty() && asked != pending.prompt)
                Outcome(false, "注意：有一条旧视频还在生成，这次的新描述" +
                    "「" + asked.take(80) + "」未提交（防重复扣费）。" +
                    "接着等的是旧任务「" + pending.prompt.take(80) +
                    "」。\n" + resumed.text)
            else resumed
            }
        }
        val store = Store(ctx)
        val route = pickRoute(store, video)
            ?: return Outcome(false, noRouteText(video))
        val trimmed = prompt.trim()
        // 工具自动优化：补 3D 国漫风格词/竖屏词/限长，
        // 用户不用一板一眼写全（v0.53.167）
        val cleanPrompt = enhancePrompt(trimmed, video)
        progress("自动选模型：" + route.modelLabel() + "，正在" +
            (if (video) "生成视频" else "生成图片") + "…")
        val outcome = try {
            if (video) generateVideo(ctx, route, cleanPrompt,
                imageFirst = wantsImageFirst(trimmed))
            else generateImage(ctx, route, cleanPrompt)
        } catch (_: SubmitUnknown) {
            if (aborted()) stoppedOutcome(video)
            else Outcome(false,
                "提交结果未知：请求已发出但没收到回复，服务端" +
                    "可能已受理并扣费。没有自动重提（防重复扣费）；" +
                    if (video) "过会儿说「继续生成视频」看状态，" +
                        "不要立刻重新提交同一条"
                    else "先去供应商后台看有没有生成记录，" +
                        "确认没生成再重试")
        } catch (_: java.net.SocketTimeoutException) {
            if (aborted()) stoppedOutcome(video)
            else Outcome(false,
                "生成超时，结果未知（可能已提交扣费），" +
                    "未自动重提；确认没生成再重试")
        } catch (_: Exception) {
            if (aborted()) stoppedOutcome(video)
            else Outcome(false, "生成失败，检查网络后重试，未生成")
        }
        recordOutcome(store, route, video, outcome)
        return if (trimmed.length > 2000)
            Outcome(outcome.ok, outcome.text +
                "\n（描述超过 2000 字，已截断到前 2000 字提交）")
        else outcome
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
        // 只回写生成能力；聊天能力没实证过不顺带标成功
        store.recordProfileCapabilities(route.profileId,
            old.chat == ModelCapabilities.YES,
            prof.testMsg.ifEmpty { "生成实证" },
            caps.copy(checkedAt = if (old.checked) old.checkedAt
                else System.currentTimeMillis()))
    }

    // ---- 图片：/images/generations ----

    private fun generateImage(
        ctx: Context, route: Route, prompt: String
    ): Outcome {
        if (route.nativeGemini) return generateImageNative(ctx, route, prompt)
        val base = normalizeModelBaseUrl(route.base)
        val aspect = aspectOf(prompt)
        val body = JSONObject().put("model", route.model)
            .put("prompt", prompt)
        val optional = mutableListOf<String>()
        // 尺寸按供应商认的参数名带；不认会在下面去掉重试，不整单失败
        when {
            HostGuard.isOpenAi(base) -> {
                body.put("size", when (aspect) {
                    Aspect.PORTRAIT -> "1024x1536"
                    Aspect.LANDSCAPE -> "1536x1024"
                    else -> "1024x1024"
                }); optional += "size"
            }
            HostGuard.isSiliconFlow(base) -> {
                body.put("image_size", when (aspect) {
                    Aspect.PORTRAIT -> "720x1280"
                    Aspect.LANDSCAPE -> "1280x720"
                    else -> "1024x1024"
                }); optional += "image_size"
            }
            HostGuard.isZhipu(base) -> {
                if (aspect != null) {
                    // 智谱生图尺寸档里 768x1344 最接近 9:16
                    // （原 768x1024 是 3:4，作定型图喂 9:16
                    // 视频会被拉伸/裁切，脸比例变形）
                    body.put("size", when (aspect) {
                        Aspect.PORTRAIT -> "768x1344"
                        Aspect.LANDSCAPE -> "1344x768"
                        Aspect.SQUARE -> "1024x1024"
                    }); optional += "size"
                }
            }
            HostGuard.isArk(base) -> Unit // 方舟尺寸形状不一，只靠描述词
            else -> if (aspect != null) {
                body.put("size", when (aspect) {
                    Aspect.PORTRAIT -> "720x1280"
                    Aspect.LANDSCAPE -> "1280x720"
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
        // base64 限长：超限不解码（响应本身也限长截断过，
        // 截断的 base64 解出半截图不能当成品）
        if (b64.length > 36_000_000) return Outcome(false,
            "生成失败：图片数据太大，未保存")
        if (text.length >= 8 * 1024 * 1024 && b64.isNotBlank())
            return Outcome(false,
                "生成失败：图片数据被响应上限截断，未保存")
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
                    java.util.UUID.randomUUID() + ".bin")
                    .apply { writeBytes(bytes) }
            }
            else -> return Outcome(false,
                "生成失败：接口没返回图片，未生成")
        }
        return finishImage(ctx, route, prompt, tmp)
    }

    /** 图片临时文件 → 相册，成功带标记；临时文件用完必删。 */
    private fun finishImage(
        ctx: Context, route: Route, prompt: String, tmp: File
    ): Outcome = try {
        // 验真：任意字节（错误页/半截文件）不许存相册报成功，
        // 能解出宽高才算图片，扩展名按真实类型
        val bounds = android.graphics.BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(tmp.absolutePath, bounds)
        if (tmp.length() == 0L || bounds.outWidth <= 0 ||
            bounds.outHeight <= 0) {
            Outcome(false,
                "生成内容不是有效图片（解不开），未保存；稍后再试一次")
        } else {
        val ext = when (bounds.outMimeType?.lowercase()) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            else -> sniffImageExt(tmp)
        }
        progress("正在存到相册…")
        val saved = saveToGallery(ctx, tmp, video = false, ext = ext)
        if (saved == null) Outcome(false, "图片生成了但没存上，检查存储权限")
        else Outcome(true, "图片已生成，实际模型 " +
            route.modelLabel() +
            "，存到相册 Aperio 文件夹：" + saved.first +
            "\n描述：" + prompt.take(120) +
            marker(false, saved.second))
        }
    } finally {
        runCatching { tmp.delete() }.onFailure { AppLog.swallowed("MediaGen", it) }
    }

    /**
     * Gemini 原生生图：imagen-* 走 :predict，其余（gemini-*-image
     * 默认模型）走 generateContent。只用 x-goog-api-key；
     * 版式参数被接口挑刺（400）时去掉重试一次，400 说明没受理、
     * 不会重复扣费。没拿到图片数据一律明说未生成。
     */
    private fun generateImageNative(
        ctx: Context, route: Route, prompt: String
    ): Outcome {
        val nativeBase = GeminiNative.nativeBase(route.base)
        val model = route.model.trim().removePrefix("models/")
        val aspect = aspectOf(prompt)
        val aspectRatio = when (aspect) {
            Aspect.PORTRAIT -> "9:16"
            Aspect.LANDSCAPE -> "16:9"
            Aspect.SQUARE -> "1:1"
            null -> null
        }
        progress("正在生成图片（" + model + "）…")
        val b64: String
        if (model.lowercase().startsWith("imagen")) {
            fun body(withAspect: Boolean) = JSONObject()
                .put("instances", JSONArray().put(
                    JSONObject().put("prompt", prompt)))
                .put("parameters", JSONObject().put("sampleCount", 1)
                    .apply {
                        if (withAspect && aspectRatio != null)
                            put("aspectRatio", aspectRatio)
                    })
            var (code, text) = postNative(
                nativeBase + "/models/" + encodeSegment(model) + ":predict",
                route.key, body(true))
            // 只在错误明确指向版式参数时才去参重试：400 也可能
            // 是内容被拒，盲目重试可能重复建任务扣费
            if (code in listOf(400, 422) && aspectRatio != null &&
                !aborted() && errorDetail(text).lowercase().let {
                    "aspectratio" in it || "aspect_ratio" in it ||
                        "unknown parameter" in it ||
                        "unexpected parameter" in it }) {
                progress("接口不认版式参数，去掉后重试…")
                val retry = postNative(
                    nativeBase + "/models/" + encodeSegment(model) + ":predict",
                    route.key, body(false))
                code = retry.first; text = retry.second
            }
            if (aborted()) return stoppedOutcome(false)
            if (code !in 200..299) return httpFail(code, text, "图片")
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: return Outcome(false, "生成失败：接口返回看不懂，未生成")
            val prediction = json.optJSONArray("predictions")
                ?.optJSONObject(0)
            val filtered = prediction?.optString("raiFilteredReason")
                .orEmpty().ifBlank {
                    json.optString("raiFilteredReason") }
            b64 = prediction?.optString("bytesBase64Encoded").orEmpty()
            if (b64.isBlank()) return Outcome(false,
                "生成失败：Imagen 没返回图片，未生成" +
                    if (filtered.isNotBlank())
                        "（被安全过滤：" + filtered.take(120) + "）" else "")
        } else {
            fun body(withAspect: Boolean): JSONObject {
                val config = JSONObject().put("responseModalities",
                    JSONArray().put("TEXT").put("IMAGE"))
                if (withAspect && aspectRatio != null) {
                    config.put("imageConfig", JSONObject()
                        .put("aspectRatio", aspectRatio))
                }
                return JSONObject()
                    .put("contents", JSONArray().put(JSONObject()
                        .put("role", "user").put("parts", JSONArray()
                            .put(JSONObject().put("text", prompt)))))
                    .put("generationConfig", config)
            }
            var (code, text) = postNative(
                nativeBase + "/models/" + encodeSegment(model) + ":generateContent",
                route.key, body(true))
            if (code in listOf(400, 422) && aspectRatio != null &&
                !aborted() && errorDetail(text).lowercase().let {
                    "aspectratio" in it || "imageconfig" in it ||
                        "unknown parameter" in it ||
                        "unexpected parameter" in it }) {
                progress("接口不认版式参数，去掉后重试…")
                val retry = postNative(
                    nativeBase + "/models/" + encodeSegment(model) + ":generateContent",
                    route.key, body(false))
                code = retry.first; text = retry.second
            }
            if (aborted()) return stoppedOutcome(false)
            if (code !in 200..299) return httpFail(code, text, "图片")
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: return Outcome(false, "生成失败：接口返回看不懂，未生成")
            val block = json.optJSONObject("promptFeedback")
                ?.optString("blockReason").orEmpty()
            if (block.isNotBlank() &&
                block != "BLOCK_REASON_UNSPECIFIED") {
                return Outcome(false,
                    "生成失败：Gemini 拦截了这次请求（" + block +
                        "），稍后再试一次，未生成")
            }
            val parts = json.optJSONArray("candidates")
                ?.optJSONObject(0)?.optJSONObject("content")
                ?.optJSONArray("parts")
            var image = ""
            val replyText = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                        ?: part.optJSONObject("inline_data")
                    val data = inline?.optString("data").orEmpty()
                    if (data.isNotBlank() && image.isEmpty()) image = data
                    val t = part.optString("text")
                    if (t.isNotEmpty() &&
                        !part.optBoolean("thought", false))
                        replyText.append(t)
                }
            }
            b64 = image
            if (b64.isBlank()) return Outcome(false,
                "生成失败：Gemini 没返回图片，未生成" +
                    if (replyText.isNotBlank())
                        "。模型回复：" + replyText.toString().take(200)
                    else "")
        }
        if (aborted()) return stoppedOutcome(false)
        // base64 限长：约 25MB 图片封顶，超了不解码不占内存
        if (b64.length > 36_000_000) return Outcome(false,
            "生成失败：图片数据太大，未保存")
        val bytes = runCatching {
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: return Outcome(false, "生成失败：图片数据解不开，未保存")
        val tmp = File(ctx.cacheDir, "mediagen-img-" +
            java.util.UUID.randomUUID() + ".bin")
            .apply { writeBytes(bytes) }
        return finishImage(ctx, route, prompt, tmp)
    }

    /** 路径段编码：模型名/任务号里的 / ? # 不许改变请求路径。 */
    private fun encodeSegment(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")

    private fun sniffImageExt(file: File): String {
        val head = ByteArray(12)
        val n = runCatching {
            file.inputStream().use { it.read(head) }
        }.getOrDefault(0)
        return when {
            n >= 3 && head[0] == 0xFF.toByte() &&
                head[1] == 0xD8.toByte() -> "jpg"
            // 以前写 n > 12 但缓冲只有 12 字节，webp 永远判不出
            n >= 12 && String(head, 0, 4) == "RIFF" &&
                String(head, 8, 4) == "WEBP" -> "webp"
            n >= 6 && String(head, 0, 3) == "GIF" -> "gif"
            n >= 8 && head[0] == 0x89.toByte() &&
                String(head, 1, 3) == "PNG" -> "png"
            else -> "png"
        }
    }

    /** 视频扩展名按魔数，不写死 mp4（webm/mov 套 mp4 壳播放器打不开）。 */
    private fun sniffVideoExt(file: File): String {
        val head = ByteArray(12)
        val n = runCatching {
            file.inputStream().use { it.read(head) }
        }.getOrDefault(0)
        return when {
            n >= 4 && head[0] == 0x1A.toByte() &&
                head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() &&
                head[3] == 0xA3.toByte() -> "webm"
            n >= 12 && String(head, 0, 4) == "RIFF" &&
                String(head, 8, 3) == "AVI" -> "avi"
            n >= 12 && String(head, 4, 4) == "ftyp" &&
                String(head, 8, 4).startsWith("qt") -> "mov"
            else -> "mp4"
        }
    }

    /** 视频验真：能读出时长和视频轨道才算成品，任意字节不报成功。 */
    private fun isValidVideo(file: File): Boolean {
        if (file.length() == 0L) return false
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val duration = retriever.extractMetadata(
                android.media.MediaMetadataRetriever
                    .METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val hasVideo = retriever.extractMetadata(
                android.media.MediaMetadataRetriever
                    .METADATA_KEY_HAS_VIDEO)
            val width = retriever.extractMetadata(
                android.media.MediaMetadataRetriever
                    .METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            duration > 0 && hasVideo == "yes" && width > 0
        } catch (_: Exception) {
            false
        } finally {
            runCatching { retriever.release() }.onFailure { AppLog.swallowed("MediaGen", it) }
        }
    }

    /** 成品实际尺寸文案：竖屏/横屏明说，不假装竖屏成功。 */
    private fun videoDims(file: File): String {
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            val w = r.extractMetadata(android.media
                .MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val h = r.extractMetadata(android.media
                .MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(android.media
                .MediaMetadataRetriever
                .METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) "" else {
                val pw = if (rot == 90 || rot == 270) h else w
                val ph = if (rot == 90 || rot == 270) w else h
                "${pw}x$ph " + if (ph > pw) "竖屏" else "横屏"
            }
        } catch (apErr: Exception) { AppLog.swallowed("MediaGen", apErr); "" } finally {
            runCatching { r.release() }.onFailure { AppLog.swallowed("MediaGen", it) }
        }
    }

    // ---- 视频：提交任务 + 轮询（任务号持久化，可停可续） ----

    private data class PendingVideo(
        val profileId: String, val base: String, val model: String,
        val taskId: String, val prompt: String, val createdAt: Long
    )

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("lite", Context.MODE_PRIVATE)

    /**
     * 存待续任务，返回是否真落盘。提交前存不上就不提交
     * （防杀进程丢任务号重复扣费）；拿到任务号后存不上
     * 重试一次，仍失败明说并靠本轮轮询把结果等回来。
     */
    private fun savePending(ctx: Context, p: PendingVideo): Boolean =
        runCatching {
        prefs(ctx).edit()
            .putString("mediagen_pending_profile", p.profileId)
            .putString("mediagen_pending_base", p.base)
            .putString("mediagen_pending_model", p.model)
            .putString("mediagen_pending_task", p.taskId)
            .putString("mediagen_pending_prompt", p.prompt)
            .putLong("mediagen_pending_at", p.createdAt)
            // 同步落盘：apply 异步时杀进程会丢任务号，
            // 再生成就重复提交扣费
            .commit()
        }.getOrDefault(false)

    /** 存两次还失败返回 false，调用方明说。 */
    private fun savePendingRetried(
        ctx: Context, p: PendingVideo
    ): Boolean = savePending(ctx, p) || savePending(ctx, p)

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

    private fun clearPending(ctx: Context): Boolean =
        runCatching {
        prefs(ctx).edit()
            .remove("mediagen_pending_profile")
            .remove("mediagen_pending_base")
            .remove("mediagen_pending_model")
            .remove("mediagen_pending_task")
            .remove("mediagen_pending_prompt")
            .remove("mediagen_pending_at")
            .commit()
        }.getOrDefault(false)

    private const val PENDING_TTL_MS = 2 * 3600_000L
    private const val UNKNOWN_TTL_MS = 30 * 60_000L
    private const val UNKNOWN_TASK = "__submit_unknown__"

    private fun pendingExpired(p: PendingVideo): Boolean {
        if (p.createdAt <= 0) return true
        val ttl = if (p.taskId == UNKNOWN_TASK) UNKNOWN_TTL_MS
            else PENDING_TTL_MS
        return System.currentTimeMillis() - p.createdAt > ttl
    }

    /** 有没等完的视频任务时给确认卡/工具说明用；没有返回空。 */
    fun pendingText(ctx: Context): String {
        val p = loadPending(ctx) ?: return ""
        if (pendingExpired(p)) {
            clearPending(ctx)
            return ""
        }
        if (p.taskId == UNKNOWN_TASK) return "有一条视频提交" +
            "结果未知（可能已受理扣费）：「" + p.prompt.take(80) +
            "」。先别重复提交，过会儿说「继续生成视频」看状态。"
        val mins = ((System.currentTimeMillis() - p.createdAt) / 60_000L)
            .coerceAtLeast(0)
        return "有一条视频还在生成（" + p.model + "，任务号 " + p.taskId +
            "，已提交 " + mins + " 分钟）：「" + p.prompt.take(80) +
            "」。接着等它，不重复提交扣费。"
    }

    /** 接着等上次没等完的视频任务；没有任务明说。 */
    fun resumePending(ctx: Context): Outcome {
        if (!generating.compareAndSet(false, true))
            return Outcome(false,
                "已有一条生成在进行，未重复查任务；等它完成后再试")
        return try {
            resumePendingLocked(ctx)
        } finally {
            generating.set(false)
        }
    }

    private fun resumePendingLocked(ctx: Context): Outcome {
        val p = loadPending(ctx)
            ?: return Outcome(false,
                "没有正在生成的视频。说「生成视频 海边日落」新建一条")
        if (pendingExpired(p)) {
            clearPending(ctx)
            return Outcome(false,
                "旧视频任务已过期，已放弃（任务号 " + p.taskId +
                    "）；重新说「生成视频…」新建一条")
        }
        if (p.taskId == UNKNOWN_TASK) return Outcome(false,
            "上次提交结果未知：服务端可能已受理扣费，但没拿到" +
                "任务号查不了。先别重复提交同一条；30 分钟后" +
                "自动放弃这条记录，或去供应商后台确认")
        val store = Store(ctx)
        val prof = store.profiles().firstOrNull { it.id == p.profileId }
        val key = prof?.let { store.profileApiKey(it.id) }.orEmpty()
        if (key.isBlank()) return Outcome(false,
            "视频任务还在（任务号 " + p.taskId + "），但原来那份配置" +
                "找不到了或没密钥，查不了；去模型配置补回密钥再说继续生成视频")
        // Veo 待续任务号是 operation 名（带 /operations/），
        // 续等时按原生通道查，不把 AQ. 密钥当 Bearer 发
        val native = GeminiNative.isNative(p.base, key, p.model) ||
            "/operations/" in p.taskId
        val route = Route(p.profileId, prof?.name ?: "原配置",
            p.base, key, p.model, "", nativeGemini = native)
        val outcome = try {
            if (native) pollVideoNative(ctx, route, p.prompt, p.taskId)
            else pollVideo(ctx, route, p.prompt, p.taskId)
        } catch (_: Exception) {
            if (aborted()) stoppedOutcome(true)
            else Outcome(false, "查视频任务失败，检查网络后再说继续生成视频")
        }
        recordOutcome(store, route, true, outcome)
        return outcome
    }

    /** 定型图原样透传上限（与改前口径一致）：超了走采样重编码。 */
    internal const val MAX_FIRST_FRAME_PASSTHROUGH = 4_500_000L

    /**
     * 限长读流：最多读 maxBytes，超限返回 null（只多读一块
     * 就停，不把整个大文件读进内存再判大小）。
     */
    internal fun readLimitedBytes(
        input: java.io.InputStream, maxBytes: Long
    ): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * 定型图采样倍数（2 的幂，BitmapFactory 语义）：裁到
     * 目标比例后的宽度尽量留 ≥1080（后面还要缩到 1080，
     * 采样过头会糊），同时总像素封顶约 1200 万防超大图
     * （如 1 亿像素全景图）整幅解码撑爆内存。宽高无效回 1。
     */
    internal fun firstFrameSampleSize(
        width: Int, height: Int, target: Float
    ): Int {
        if (width <= 0 || height <= 0) return 1
        val cropWidth = minOf(width,
            (height * target).toInt().coerceAtLeast(1))
        var sample = 1
        while (cropWidth / (sample * 2) >= 1080) sample *= 2
        while ((width / sample).toLong() * (height / sample) >
            12_000_000L) sample *= 2
        return sample
    }

    /**
     * 读相册定型图转 base64，喂图生视频前先把比例裁正：
     * 视频默认 9:16，定型图若是 3:4/方形，服务端会拉伸或
     * 补边、脸变形——这里居中裁到目标比例（只裁不拉伸），
     * 裁后 JPEG 质量 92 不压糊；比例已对且不大的原样透传，
     * MIME 按真实字节拼（以前全标 jpeg，PNG 字节标错格式）。
     *
     * 限长/采样（修复批2）：以前 openInputStream.readBytes()
     * 整图进内存再 decodeByteArray 整幅解码，定型图若是
     * 几十 MB/上亿像素会双份撑爆。现在先只读尺寸
     * （inJustDecodeBounds，不解像素）：比例已对的限长读
     * ≤4.5MB 透传、超了不整读；要裁/太大的按
     * [firstFrameSampleSize] 采样解码（最终仍缩到宽 1080，
     * 画质口径不变）；尺寸都读不出的只限长透传小图，
     * 大图返回 null 由调用方明说退回文生视频，不假装处理过。
     */
    private fun readImageB64(
        ctx: Context, uri: String, aspect: Aspect?
    ): String? = runCatching {
        val target = when (aspect) {
            Aspect.LANDSCAPE -> 16f / 9f
            Aspect.SQUARE -> 1f
            else -> 9f / 16f
        }
        val parsed = android.net.Uri.parse(uri)
        fun open() = ctx.contentResolver.openInputStream(parsed)
        fun passthrough(): String? {
            val bytes = open()?.use {
                readLimitedBytes(it, MAX_FIRST_FRAME_PASSTHROUGH)
            } ?: return null
            if (bytes.isEmpty()) return null
            return "data:" + sniffImageMime(bytes) +
                ";base64," + android.util.Base64
                .encodeToString(bytes, android.util.Base64.NO_WRAP)
        }
        val bounds = android.graphics.BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        open()?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            // 解不开就原样透传（小图），不假装处理过
            return@runCatching passthrough()
        }
        val ratio = bounds.outWidth.toFloat() /
            bounds.outHeight.toFloat()
        val needCrop = kotlin.math.abs(ratio - target) / target > 0.02f
        if (!needCrop) {
            passthrough()?.let { return@runCatching it }
            // 比例对但文件太大：落到下面采样重编码，不整读
        }
        val sample = firstFrameSampleSize(
            bounds.outWidth, bounds.outHeight, target)
        val bmp = open()?.use {
            android.graphics.BitmapFactory.decodeStream(it, null,
                android.graphics.BitmapFactory.Options()
                    .apply { inSampleSize = sample })
        } ?: return null
        var out = bmp
        try {
            if (needCrop) {
                val cw: Int
                val ch: Int
                if (ratio > target) {
                    ch = bmp.height
                    cw = (bmp.height * target).toInt()
                        .coerceIn(1, bmp.width)
                } else {
                    cw = bmp.width
                    ch = (bmp.width / target).toInt()
                        .coerceIn(1, bmp.height)
                }
                out = android.graphics.Bitmap.createBitmap(bmp,
                    (bmp.width - cw) / 2, (bmp.height - ch) / 2, cw, ch)
            }
            if (out.width > 1080) {
                val scaled = android.graphics.Bitmap
                    .createScaledBitmap(out, 1080,
                        (out.height * 1080 / out.width)
                            .coerceAtLeast(1), true)
                if (scaled !== out && out !== bmp) out.recycle()
                out = scaled
            }
            val bos = java.io.ByteArrayOutputStream()
            out.compress(android.graphics.Bitmap
                .CompressFormat.JPEG, 92, bos)
            "data:image/jpeg;base64," + android.util.Base64
                .encodeToString(bos.toByteArray(),
                    android.util.Base64.NO_WRAP)
        } finally {
            if (out !== bmp) out.recycle()
            bmp.recycle()
        }
    }.getOrNull()

    /** 按文件头认图片 MIME，不把 PNG 字节标成 jpeg。 */
    private fun sniffImageMime(b: ByteArray): String = when {
        b.size >= 3 && b[0] == 0xFF.toByte() &&
            b[1] == 0xD8.toByte() -> "image/jpeg"
        b.size >= 4 && b[0] == 0x89.toByte() &&
            b[1] == 0x50.toByte() -> "image/png"
        b.size >= 12 && b[8] == 0x57.toByte() &&
            b[9] == 0x45.toByte() -> "image/webp"
        else -> "image/jpeg"
    }

    private fun generateVideo(
        ctx: Context, route: Route, prompt: String,
        imageFirst: Boolean = false
    ): Outcome {
        if (route.nativeGemini) return generateVideoNative(ctx, route, prompt)
        // 先图后视频：先出一张定型图（脸/衣服/风格先定住），
        // 再图生视频。图失败不整单失败，退回文生视频并明说。
        var firstFrameB64: String? = null
        var imageFirstNote = ""
        if (imageFirst && !HostGuard.isArk(normalizeModelBaseUrl(route.base)) &&
            !HostGuard.isOpenAi(normalizeModelBaseUrl(route.base))) {
            val imgRoute = pickRoute(Store(ctx), false)
            progress("先生成定型图（3D国漫风），再让它动起来…" +
                (if (imgRoute != null) "定型图模型：" +
                    imgRoute.modelLabel() else ""))
            if (imgRoute != null) {
                val img = generateImage(ctx, imgRoute, prompt)
                if (aborted()) return stoppedOutcome(true)
                val uri = cachedRegexMediaGen3
                    .find(img.text)?.groupValues?.get(1)
                if (img.ok && uri != null) {
                    firstFrameB64 = readImageB64(ctx, uri,
                        aspectOf(prompt))
                    if (firstFrameB64 == null)
                        imageFirstNote = "（定型图读不出来，已退回文生视频）"
                } else {
                    imageFirstNote = "（定型图没生成，已退回文生视频）"
                }
            } else {
                imageFirstNote = "（没有生图配置，已退回文生视频）"
            }
            if (firstFrameB64 != null) {
                progress("定型图好了，正在图生视频…")
                imageFirstNote = "（定型图：" +
                    (imgRoute?.modelLabel() ?: "未知模型") +
                    "，已按视频比例裁正）"
            }
        }
        val base = normalizeModelBaseUrl(route.base)
        val aspect = aspectOf(prompt)
        val duration = durationOf(prompt)
        val submitUrl: String
        val body: JSONObject
        val optional = mutableListOf<String>()
        when {
            HostGuard.isArk(base) -> {
                submitUrl = base + "/contents/generations/tasks"
                // 方舟把版式/时长写在文本参数里
                var text = prompt
                text += " --ratio " + when (aspect) {
                    Aspect.LANDSCAPE -> "16:9"
                    Aspect.SQUARE -> "1:1"
                    else -> "9:16"
                }
                if (duration != null)
                    text += " --duration " + duration.coerceIn(2, 12)
                body = JSONObject().put("model", route.model)
                    .put("content", JSONArray().put(JSONObject()
                        .put("type", "text").put("text", text)))
            }
            HostGuard.isOpenAi(base) -> {
                submitUrl = base + "/videos"
                body = JSONObject().put("model", route.model)
                    .put("prompt", prompt)
                body.put("size", videoSize(prompt))
                optional += "size"
                if (duration != null) {
                    body.put("seconds", when {
                        duration <= 6 -> "4"
                        duration <= 10 -> "8"
                        else -> "12"
                    }); optional += "seconds"
                }
            }
            else -> {
                // 智谱及同形状供应商：flash 档也真传 size
                // （官方文档 size 含 720x1280 竖屏；以前只给
                // cogvideox-2/3 带，flash 只靠提示词写竖屏，
                // 实测出横屏黑边）。不认的参数去参重试兜底。
                submitUrl = base + "/videos/generations"
                body = JSONObject().put("model", route.model)
                    .put("prompt", prompt.take(512))
                body.put("size", videoSize(prompt)); optional += "size"
                body.put("quality", "quality"); optional += "quality"
                body.put("fps", 30); optional += "fps"
                body.put("watermark_enabled", false)
                optional += "watermark_enabled"
                body.put("duration",
                    if ((duration ?: 5) >= 8) 10 else 5)
                optional += "duration"
                if (firstFrameB64 != null) {
                    body.put("image_url", firstFrameB64)
                    optional += "image_url"
                }
            }
        }
        progress("正在提交视频任务（" + route.model + "）…")
        // 提交前先落「结果未知」标记：提交中杀进程/断线，
        // 下次不会当没提交过又交一条重复扣费。标记存不上
        // 就不提交——没标记提交，丢任务号只能重复扣费重交
        if (!savePendingRetried(ctx, PendingVideo(route.profileId,
                route.base, route.model, UNKNOWN_TASK, prompt,
                System.currentTimeMillis()))) {
            return Outcome(false,
                "视频任务记录保存失败，未提交（没扣费）；" +
                    "检查存储空间后重新说「生成视频…」")
        }
        val (code, text) = try {
            postJson(submitUrl, route.key, body, optional)
        } catch (e: SubmitUnknown) {
            throw e // 保留未知标记
        }
        if (aborted()) return stoppedOutcome(true)
        if (code !in 200..299) {
            clearPending(ctx) // 接口明确拒绝，没受理
            return httpFail(code, text, "视频")
        }
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return Outcome(false,
                "提交结果未知：接口回复看不懂，可能已受理扣费，" +
                    "未自动重提；过会儿说「继续生成视频」")
        // 有的接口直接给成品链接，不用轮询
        extractVideoUrl(json)?.let {
            clearPending(ctx)
            val o = saveVideo(ctx, route, prompt, it)
            return if (imageFirstNote.isEmpty()) o
                else Outcome(o.ok, o.text + imageFirstNote)
        }
        val taskId = json.optString("id").ifBlank {
            json.optString("task_id")
        }
        if (taskId.isBlank() || taskId.length > 500)
            return Outcome(false,
                "提交结果未知：接口没给有效任务号，可能已受理" +
                    "扣费，未自动重提；过会儿说「继续生成视频」")
        // 先把任务号存下再轮询：停掉/杀进程/超时都能接着等，不重复扣费。
        // 存不上重试一次仍失败：任务已提交扣费不能装没事，
        // 本轮照常轮询等结果，结局文案明说任务号没存上
        val saved = savePendingRetried(ctx, PendingVideo(
            route.profileId, route.base, route.model, taskId,
            prompt, System.currentTimeMillis()))
        if (!saved) progress("任务号没能存到本机，本轮接着等结果…")
        val polled = pollVideo(ctx, route, prompt, taskId)
        val outcome = if (imageFirstNote.isEmpty()) polled
            else Outcome(polled.ok, polled.text + imageFirstNote)
        return if (saved) outcome else Outcome(outcome.ok,
            outcome.text + "（提醒：任务号 " + taskId +
                " 没能存到本机，停掉或杀进程后没法说「继续生成视频」" +
                "接着等；检查存储后别重复提交同一条）")
    }

    private fun pollVideo(
        ctx: Context, route: Route, prompt: String, taskId: String
    ): Outcome {
        val base = normalizeModelBaseUrl(route.base)
        val encodedTask = encodeSegment(taskId)
        val pollUrl = when {
            HostGuard.isArk(base) ->
                base + "/contents/generations/tasks/" + encodedTask
            HostGuard.isOpenAi(base) -> base + "/videos/" + encodedTask
            else -> base + "/async-result/" + encodedTask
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
                if (HostGuard.isOpenAi(base))
                    return saveVideo(ctx, route, prompt,
                        base + "/videos/" + encodedTask + "/content",
                        route.key)
                clearPending(ctx)
                return Outcome(false,
                    "视频说生成好了但没给链接，未保存；任务号 " + taskId)
            }
        }
        return Outcome(false, "视频还在生成（等了 10 分钟没好），任务号 " +
            taskId + "；过会儿说「继续生成视频」接着等，不重复扣费")
    }

    /**
     * Veo 生视频：POST :predictLongRunning 提交长任务，
     * operation 名先存待续再轮询（停掉/杀进程/超时都能接着等，
     * 不重复提交扣费）。版式/时长参数被挑刺（400）去掉重试一次。
     */
    private fun generateVideoNative(
        ctx: Context, route: Route, prompt: String
    ): Outcome {
        val nativeBase = GeminiNative.nativeBase(route.base)
        val model = route.model.trim().removePrefix("models/")
        val aspect = aspectOf(prompt)
        val duration = durationOf(prompt)
        fun body(withParams: Boolean): JSONObject {
            val params = JSONObject()
            if (withParams) {
                // Veo 只认 16:9 / 9:16，方形不硬塞参数
                when (aspect) {
                    Aspect.PORTRAIT -> params.put("aspectRatio", "9:16")
                    Aspect.LANDSCAPE -> params.put("aspectRatio", "16:9")
                    else -> Unit
                }
                // Veo 时长档位 4/6/8 秒，就近靠档
                if (duration != null) params.put("durationSeconds",
                    when {
                        duration <= 4 -> 4
                        duration <= 6 -> 6
                        else -> 8
                    })
            }
            return JSONObject()
                .put("instances", JSONArray().put(
                    JSONObject().put("prompt", prompt)))
                .put("parameters", params)
        }
        val hasParams = aspect == Aspect.PORTRAIT ||
            aspect == Aspect.LANDSCAPE || duration != null
        progress("正在提交视频任务（" + model + "）…")
        if (!savePendingRetried(ctx, PendingVideo(route.profileId,
                route.base, route.model, UNKNOWN_TASK, prompt,
                System.currentTimeMillis()))) {
            return Outcome(false,
                "视频任务记录保存失败，未提交（没扣费）；" +
                    "检查存储空间后重新说「生成视频…」")
        }
        var (code, text) = postNative(
            nativeBase + "/models/" + encodeSegment(model) + ":predictLongRunning",
            route.key, body(true))
        if (code in listOf(400, 422) && hasParams && !aborted() &&
            errorDetail(text).lowercase().let {
                "aspectratio" in it || "durationseconds" in it ||
                    "unknown parameter" in it ||
                    "unexpected parameter" in it }) {
            progress("接口不认版式/时长参数，去掉后重试…")
            val retry = postNative(
                nativeBase + "/models/" + encodeSegment(model) + ":predictLongRunning",
                route.key, body(false))
            code = retry.first; text = retry.second
        }
        if (aborted()) return stoppedOutcome(true)
        if (code !in 200..299) {
            clearPending(ctx)
            return httpFail(code, text, "视频")
        }
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return Outcome(false,
                "提交结果未知：接口回复看不懂，可能已受理扣费，" +
                    "未自动重提；过会儿说「继续生成视频」")
        val operation = json.optString("name").trim()
        if (operation.isBlank() || operation.length > 500)
            return Outcome(false,
                "提交结果未知：接口没给有效任务号（operation），" +
                    "可能已受理扣费，未自动重提")
        val saved = savePendingRetried(ctx, PendingVideo(
            route.profileId, route.base, route.model, operation,
            prompt, System.currentTimeMillis()))
        if (!saved) progress("任务号没能存到本机，本轮接着等结果…")
        val outcome = pollVideoNative(ctx, route, prompt, operation)
        return if (saved) outcome else Outcome(outcome.ok,
            outcome.text + "（提醒：任务号没能存到本机，停掉或" +
                "杀进程后没法说「继续生成视频」接着等；检查存储后" +
                "别重复提交同一条）")
    }

    /**
     * 轮询 Veo operation：GET /v1beta/{operation}，done 前接着等，
     * done 带 error 明说失败，done 带视频 uri 带密钥下载。
     * 形状对不上（done 了却没 uri）明说未保存，不假成功。
     */
    private fun pollVideoNative(
        ctx: Context, route: Route, prompt: String, operation: String
    ): Outcome {
        val nativeBase = GeminiNative.nativeBase(route.base)
        // operation 名只许是路径形状，防待续数据被塞成别的地址
        if (!operation.matches(
                cachedRegexMediaGen4) || ".." in operation) {
            clearPending(ctx)
            return Outcome(false,
                "视频任务号形状不对，已作废，未生成；重新说「生成视频…」")
        }
        val pollUrl = nativeBase + "/" + operation.trimStart('/')
        val startedAt = loadPending(ctx)?.createdAt
            ?.takeIf { it > 0 } ?: System.currentTimeMillis()
        val deadline = System.currentTimeMillis() + 10 * 60_000L
        var waitMs = 5_000L
        var netFails = 0
        while (System.currentTimeMillis() < deadline) {
            if (aborted()) return stoppedOutcome(true)
            val waitedSec = ((System.currentTimeMillis() - startedAt) / 1000)
                .coerceAtLeast(0)
            progress("生成视频中 · 已等 " + waitedSec +
                " 秒 · 点停止可先停等")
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
            val (pc, pt) = getNative(pollUrl, route.key)
            if (aborted()) return stoppedOutcome(true)
            if (pc == 401 || pc == 403)
                return Outcome(false, "视频任务查不了：密钥不对或没权限")
            if (pc == 404) {
                clearPending(ctx)
                return Outcome(false,
                    "视频任务找不到了（可能已过期），未生成；重新说「生成视频…」")
            }
            if (pc == 0) {
                if (++netFails >= 6) return Outcome(false,
                    "网络不通，暂时查不了视频任务（任务还在）；" +
                        "网络好了说「继续生成视频」接着等")
                continue
            }
            netFails = 0
            if (pc !in 200..299) continue // 限流/服务抖动：接着等
            val pj = runCatching { JSONObject(pt) }.getOrNull() ?: continue
            val error = pj.optJSONObject("error")
            if (error != null && error.length() > 0) {
                clearPending(ctx)
                val detail = error.optString("message").take(160)
                return Outcome(false, "视频生成失败，未生成" +
                    if (detail.isNotBlank()) "：" + detail else "")
            }
            if (!pj.optBoolean("done", false)) continue
            val videoResponse = pj.optJSONObject("response")
                ?.optJSONObject("generateVideoResponse")
            val uri = videoResponse?.optJSONArray("generatedSamples")
                ?.optJSONObject(0)?.optJSONObject("video")
                ?.optString("uri").orEmpty()
            if (uri.isBlank()) {
                clearPending(ctx)
                val filtered = videoResponse
                    ?.optJSONArray("raiMediaFilteredReasons")
                    ?.optString(0).orEmpty()
                return Outcome(false,
                    "视频说生成完了但没给下载地址，未保存" +
                        if (filtered.isNotBlank())
                            "（被安全过滤：" + filtered.take(120) + "）"
                        else "（接口返回形状不认识）")
            }
            return saveVideo(ctx, route, prompt, uri,
                googleKey = route.key)
        }
        return Outcome(false, "视频还在生成（等了 10 分钟没好）；" +
            "过会儿说「继续生成视频」接着等，不重复扣费")
    }

    private fun extractVideoUrl(json: JSONObject): String? {
        json.optJSONObject("response")
            ?.optJSONObject("generateVideoResponse")
            ?.optJSONArray("generatedSamples")?.optJSONObject(0)
            ?.optJSONObject("video")?.optString("uri")
            ?.takeIf { it.isNotBlank() }?.let { return it }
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
        authKey: String = "", googleKey: String = ""
    ): Outcome {
        progress("视频好了，正在下载…")
        val tmp = downloadToTemp(ctx, url, 200L * 1024 * 1024, "视频",
            authKey, googleKey)
            ?: return if (aborted()) stoppedOutcome(true)
            else Outcome(false,
                "视频生成了但下载不下来（太大或链接过期）；" +
                    "说「继续生成视频」可重试下载")
        try {
            if (!isValidVideo(tmp)) return Outcome(false,
                "下载到的内容不是有效视频（读不出时长/轨道），未保存；" +
                    "说「继续生成视频」可重试下载")
            progress("正在存到相册…")
            val saved = saveToGallery(ctx, tmp, video = true,
                ext = sniffVideoExt(tmp))
                ?: return Outcome(false,
                    "视频生成了但没存上，检查存储权限；" +
                        "说「继续生成视频」可重试")
            clearPending(ctx)
            val dims = videoDims(tmp)
            return Outcome(true, "视频已生成，实际模型 " +
                route.modelLabel() +
                (if (dims.isNotEmpty()) "（$dims）" else "") +
                "，存到相册 Aperio 文件夹：" + saved.first +
                "\n描述：" + prompt.take(120) +
                marker(true, saved.second))
        } finally {
            runCatching { tmp.delete() }.onFailure { AppLog.swallowed("MediaGen", it) }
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
        val lowerDetail = detail.lowercase()
        return Outcome(false, when {
            code == 403 && listOf("billing", "quota", "计费", "额度")
                .any { it in lowerDetail } ->
                // Gemini Imagen/Veo 常见：没开计费免费额度为 0。
                // 不标能力✕（开了计费还能用），明说原因和出路
                what + "生成失败：这个账号可能没开计费或免费额度为 0" +
                    "（Gemini Imagen/Veo 常见），未生成" +
                    if (detail.isNotBlank()) "：" + detail.take(140) else ""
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
        if (!HostGuard.requireHttpsForKey(url, key)) {
            return 0 to JSONObject().put("error", JSONObject()
                .put("message", HostGuard.KEY_NOT_SENT_TEXT)).toString()
        }
        fun once(b: JSONObject): Pair<Int, String> {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer " + key.trim())
                .post(b.toString()
                    .toRequestBody("application/json".toMediaType()))
                .build()
            val call = client.newCall(req)
            val unregister = Stop.addListener { runCatching { call.cancel() }.onFailure { AppLog.swallowed("MediaGen", it) } }
            return try {
                call.execute().use {
                    it.code to SharedHttp.limitedTruncate(it, 8 * 1024 * 1024)
                }
            } catch (_: Exception) {
                // 请求已发出后失败：可能已受理，结果未知，
                // 上层不许自动重提
                if (aborted()) 0 to "" else throw SubmitUnknown()
            } finally {
                unregister()
            }
        }
        val first = once(body)
        if (first.first in listOf(400, 422) && optionalKeys.isNotEmpty() &&
            !aborted()) {
            val detail = errorDetail(first.second).lowercase()
            // 只在错误明确指向可选参数时去参重试：400 也可能
            // 内容被拒/任务已建，盲目重试可能重复建任务扣费。
            // 以前 detail 为空也重试，最危险
            val paramIssue = optionalKeys.any { it.lowercase() in detail } ||
                listOf("unknown parameter", "unexpected parameter",
                    "unrecognized parameter", "未知参数", "参数不认识")
                    .any { it in detail }
            if (paramIssue) {
                val retry = JSONObject(body.toString())
                // 只去掉报错点名的参数，保住 size 竖屏等其他
                // 参数；泛指未知参数才全去
                val named = optionalKeys.filter {
                    it.lowercase() in detail }
                (if (named.isNotEmpty()) named else optionalKeys)
                    .forEach { retry.remove(it) }
                progress("供应商不认某个参数，去掉后重试…")
                return once(retry)
            }
        }
        return first
    }

    private fun getJson(url: String, key: String): Pair<Int, String> {
        if (!HostGuard.requireHttpsForKey(url, key)) return 0 to ""
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer " + key.trim()).build()
        val call = pollClient.newCall(req)
        val unregister = Stop.addListener { runCatching { call.cancel() }.onFailure { AppLog.swallowed("MediaGen", it) } }
        return try {
            call.execute().use {
                it.code to SharedHttp.limitedTruncate(it, 512 * 1024)
            }
        } catch (_: Exception) { 0 to "" } finally { unregister() }
    }

    /**
     * Gemini 原生请求：只用 x-goog-api-key 头，绝不带 Bearer。
     * 生图成品 base64 在响应里，限长放宽到 40MB 仍封顶；
     * 点停止立刻取消在飞请求。
     */
    private fun postNative(
        url: String, key: String, body: JSONObject
    ): Pair<Int, String> {
        // 地址是用户自己配的（官方或自定义代理）就发到那里，
        // 不静默改官方；但必须是 https，密钥不明文出门
        if (!HostGuard.requireHttpsForKey(url, key)) {
            return 0 to JSONObject().put("error", JSONObject()
                .put("message", HostGuard.KEY_NOT_SENT_TEXT)).toString()
        }
        val req = Request.Builder().url(url)
            .header("x-goog-api-key", GeminiNative.cleanKey(key))
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
        val call = client.newCall(req)
        val unregister = Stop.addListener { runCatching { call.cancel() }.onFailure { AppLog.swallowed("MediaGen", it) } }
        return try {
            call.execute().use {
                it.code to SharedHttp.limitedTruncate(it, 40 * 1024 * 1024)
            }
        } catch (_: Exception) {
            if (aborted()) 0 to "" else throw RuntimeException("network")
        } finally {
            unregister()
        }
    }

    private fun getNative(url: String, key: String): Pair<Int, String> {
        if (!HostGuard.requireHttpsForKey(url, key)) return 0 to ""
        val req = Request.Builder().url(url)
            .header("x-goog-api-key", GeminiNative.cleanKey(key)).build()
        val call = pollClient.newCall(req)
        val unregister = Stop.addListener { runCatching { call.cancel() }.onFailure { AppLog.swallowed("MediaGen", it) } }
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
        authKey: String = "", googleKey: String = ""
    ): File? {
        if (!url.startsWith("https://") && !url.startsWith("http://"))
            return null
        val tmp = File(ctx.cacheDir, "mediagen-dl-" +
            java.util.UUID.randomUUID() + ".bin")
        return try {
            // Veo 成品 uri 要带 x-goog-api-key 下载，但它会重定向到
            // 签名存储域名：手动跟重定向，密钥只发给 Google 自家
            // 域名，跳到第三方立刻摘掉，不把密钥漏出去
            // 全部手动跟重定向：每一跳都过私网检查，
            // 密钥也只发给供应商自家域名
            val dlClient = downloadClient.newBuilder()
                .followRedirects(false).followSslRedirects(false)
                .build()
            var currentUrl = url
            var response: okhttp3.Response? = null
            var redirects = 0
            while (response == null) {
                if (aborted()) return null
                // 成品链接是供应商回的：指向本机/内网地址一律
                // 不下（防借下载打局域网设备），重定向每一跳都查
                val host = HostGuard.hostOf(currentUrl)
                if (host.isEmpty() ||
                    HostGuard.resolvesToPrivate(host)) return null
                val b = Request.Builder().url(currentUrl)
                    .header("User-Agent", "Mozilla/5.0 Aperio")
                // 密钥只发给接口自家域名，成品链接的第三方域名不带
                // 密钥只发给供应商自家 https host（精确匹配，
                // 路径里含域名/仿冒子域名都不带）
                if (authKey.isNotBlank() &&
                    HostGuard.isOpenAi(currentUrl) &&
                    HostGuard.requireHttpsForKey(currentUrl, authKey))
                    b.header("Authorization", "Bearer " + authKey.trim())
                if (googleKey.isNotBlank() &&
                    HostGuard.isGemini(currentUrl) &&
                    HostGuard.requireHttpsForKey(currentUrl, googleKey))
                    b.header("x-goog-api-key", GeminiNative.cleanKey(googleKey))
                val call = dlClient.newCall(b.build())
                val unregister =
                    Stop.addListener { runCatching { call.cancel() }.onFailure { AppLog.swallowed("MediaGen", it) } }
                val r = try {
                    call.execute()
                } finally {
                    unregister()
                }
                val location = r.header("Location")
                if (r.code in 300..399 &&
                    !location.isNullOrBlank() && redirects < 5) {
                    r.close()
                    redirects++
                    currentUrl = runCatching {
                        java.net.URI(currentUrl).resolve(location).toString()
                    }.getOrDefault(location)
                    if (!currentUrl.startsWith("https://") &&
                        !currentUrl.startsWith("http://")) return null
                } else {
                    response = r
                }
            }
            val resp = response
            // 点停止直接关响应，卡在读数据也能立刻断
            val unregister = Stop.addListener { runCatching { resp.close() }.onFailure { AppLog.swallowed("MediaGen", it) } }
            try {
                resp.use { r ->
                    if (!r.isSuccessful) return null
                    val body = r.body ?: return null
                    // 错误页（HTML/JSON）不是成品，别存进相册报成功；
                    // octet-stream/无类型放行，靠后面的验真兜底
                    val contentType = body.contentType()?.toString()
                        ?.lowercase().orEmpty()
                    if (contentType.startsWith("text/") ||
                        "application/json" in contentType ||
                        "application/xml" in contentType) return null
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
                    // 声明长度与实收对不上=半截文件，不当成品
                    if (done == 0L || (total > 0 && done != total) ||
                        tmp.length() != done) null else tmp
                }
            } finally {
                unregister()
            }
        } catch (_: Exception) {
            null
        }.also { if (it == null) runCatching { tmp.delete() }.onFailure { AppLog.swallowed("MediaGen", it) } }
    }

    /** 存相册 Aperio 文件夹，返回 (文件名, content URI)；失败 null。 */
    private fun saveToGallery(
        ctx: Context, file: File, video: Boolean, ext: String
    ): Pair<String, String>? = try {
        val name = "Aperio-" + (if (video) "视频-" else "图片-") +
            SimpleDateFormat("MMdd-HHmmss", Locale.CHINA).format(Date()) +
            "-" + java.util.UUID.randomUUID().toString().take(8) +
            "." + ext
        val mime = when (ext) {
            "jpg" -> "image/jpeg"; "webp" -> "image/webp"
            "gif" -> "image/gif"; "bmp" -> "image/bmp"
            "mp4" -> "video/mp4"; "webm" -> "video/webm"
            "mov" -> "video/quicktime"; "avi" -> "video/x-msvideo"
            else -> "image/png"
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
            var actualName = name
            try {
                val copied = ctx.contentResolver.openOutputStream(uri)
                    ?.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    } ?: throw IllegalStateException("write")
                if (copied != file.length())
                    throw IllegalStateException("copy")
                if (ctx.contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }, null, null) != 1)
                    throw IllegalStateException("publish")
                // 回查实际文件名/大小，系统改名/写半截都不假报
                var verified = false
                ctx.contentResolver.query(uri, arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE), null, null, null)
                    ?.use { c ->
                        if (c.moveToFirst()) {
                            actualName = c.getString(0) ?: name
                            verified = c.getLong(1) == file.length()
                        }
                    }
                if (!verified) throw IllegalStateException("verify")
            } catch (e: Exception) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }.onFailure { AppLog.swallowed("MediaGen", it) }
                throw e
            }
            actualName to uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(
                if (video) Environment.DIRECTORY_MOVIES
                else Environment.DIRECTORY_PICTURES), "Aperio")
                .apply { mkdirs() }
            // 旧系统不覆盖同名旧文件，另起名字并回查大小
            var dest = File(dir, name)
            var n = 1
            while (dest.exists()) {
                dest = File(dir, name.substringBeforeLast('.') +
                    " (" + n + ")." + ext)
                n++
            }
            val copied = file.inputStream().use { input ->
                dest.outputStream().use { input.copyTo(it) }
            }
            if (copied != file.length() ||
                dest.length() != file.length()) {
                dest.delete()
                throw IllegalStateException("copy")
            }
            dest.name to ""
        }
    } catch (_: Exception) { null }
}
