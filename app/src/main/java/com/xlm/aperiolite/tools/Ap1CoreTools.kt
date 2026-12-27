package com.xlm.aperiolite.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Environment
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexAp1CoreTools1 by lazy { Regex("\\d{4}-\\d{6}-\\d{3}") }
private val cachedRegexAp1CoreTools2 by lazy { Regex("""rate\s*([0-9.]+)""") }
private val cachedRegexAp1CoreTools3 by lazy { Regex("""pitch\s*([0-9.]+)""") }
private val cachedRegexAp1CoreTools4 by lazy { Regex("""语速\s*([0-9.]+)""") }
private val cachedRegexAp1CoreTools5 by lazy { Regex("""音调\s*([0-9.]+)""") }
private val cachedRegexAp1CoreTools6 by lazy { Regex("""volume\s*([0-9.]+)""") }
private val cachedRegexAp1CoreTools7 by lazy { Regex("""音量\s*([0-9.]+)""") }

/**
 * AP1 核心功能补齐（第二批）：自定义系统提示词 / 工作区绑定目录 /
 * 录音转文字 / 朗读语速音调 / 网页用户脚本 / 会话分支克隆与长图。
 * 状态存 lite 偏好（与 Ap1State 同一文件，经 Store 代理），
 * 失败明说不假装。提示词/工作区/朗读是可丢设置走 apply+
 * 回读；用户脚本是保存的代码库，保留 commit 查结果。
 */

/** 自定义系统提示词：每轮经 Ap1State.hintForModel 注入。 */
private fun customPromptTool() = Ap1Tool(
    "自定义提示词", "custom_prompt",
    "全局系统提示词：例「系统提示词 set 你是简洁的助手」设置（每轮带给模型）、" +
        "「系统提示词 查看」、「系统提示词 清空」恢复默认。",
    listOf("系统提示词", "自定义提示词"), Risk.SAFE
) { ctx, text ->
    val arg = text.trim().removePrefix("请帮我").removePrefix("帮我")
        .trim().removePrefix("系统提示词").removePrefix("自定义提示词")
        .trim().trim('：', ':')
    val cur = Store.liteString(ctx, "ap1_custom_prompt", "").orEmpty()
    when {
        arg.isEmpty() || arg in listOf("show", "查看", "看看") ->
            ToolResult(true, if (cur.isBlank())
                "还没设自定义提示词，说「系统提示词 set 你是…」设置"
            else "当前系统提示词：\n" + cur)
        arg in listOf("clear", "清空", "删除", "恢复默认") -> {
            Store.removeAsync(ctx, "ap1_custom_prompt")
            if (Store.liteString(ctx, "ap1_custom_prompt", "")
                    .isNullOrEmpty())
                ToolResult(true, "已清空，恢复默认提示词")
            else ToolResult(false, "清空后还在，未清掉")
        }
        !(arg.startsWith("set") || arg.startsWith("设置") ||
            arg.startsWith("设定") || arg.startsWith("设为")) ->
            ToolResult(false,
                "没看懂要对系统提示词做什么，没改。" +
                    "告诉我是查看、清空，还是设成什么内容就行")
        else -> {
            val raw = arg.removePrefix("set").removePrefix("设置")
                .removePrefix("设定").removePrefix("设为")
                .trim().trim('：', ':')
            val v = raw.take(4000)
            if (v.isEmpty()) ToolResult(false, "内容是空的，未设置")
            else {
                Store.putStringAsync(ctx, "ap1_custom_prompt", v)
                if (Store.liteString(ctx, "ap1_custom_prompt", "") == v)
                    ToolResult(true, "已设置系统提示词（" + v.length +
                        " 字），下一轮起生效" +
                        truncSaveNote(raw, 4000, "提示词"))
                else ToolResult(false, "保存后读回不一致，未生效")
            }
        }
    }
}

/** 工作区绑定目录：文件树可看，目录 AGENTS.md 每轮注入。 */
private fun workspaceBindTool() = Ap1Tool(
    "工作区目录", "workspace_bind",
    "绑定工作区目录：例「工作区目录 bind Download/项目」绑定、" +
        "「工作区目录 查看」看文件树、「工作区目录 解绑」。" +
        "绑定后该目录 AGENTS.md 自动带给模型。",
    listOf("工作区目录", "绑定工作区"), Risk.SAFE
) { ctx, text ->
    val arg = text.trim().removePrefix("请帮我").removePrefix("帮我")
        .trim().removePrefix("工作区目录").removePrefix("绑定工作区")
        .trim()
    when {
        arg in listOf("unbind", "解绑") ->
            if (Store.removeAsync(ctx, "ap1_workspace_dir"))
                ToolResult(true, "已解绑工作区目录")
            else ToolResult(false, "解绑保存失败，未解绑")
        arg.isEmpty() || arg in listOf("show", "查看", "看看") -> {
            val dir = Store.liteString(ctx, "ap1_workspace_dir", "")
                .orEmpty()
            if (dir.isBlank()) ToolResult(true,
                "还没绑定，说「工作区目录 bind Download/项目名」绑定")
            else {
                val f = File(dir)
                if (!f.isDirectory) ToolResult(false,
                    "绑定的目录不存在了：" + dir)
                else {
                    val sb = StringBuilder("工作区：" + dir + "\n")
                    var count = 0
                    f.walkTopDown().maxDepth(3)
                        .onEnter { it.name != ".git" && count < 200 }
                        .forEach { item ->
                            if (item != f && count < 200) {
                                count++
                                sb.append(if (item.isDirectory) "📁 "
                                    else "  ")
                                    .append(item.path
                                        .removePrefix(dir + "/"))
                                if (item.isFile) sb.append(" (")
                                    .append(item.length() / 1024)
                                    .append("KB)")
                                sb.append("\n")
                            }
                        }
                    if (count >= 200) sb.append("…只显示前 200 项")
                    ToolResult(true, sb.toString().trim())
                }
            }
        }
        !(arg.startsWith("bind") || arg.startsWith("绑定")) ->
            ToolResult(false,
                "没看懂要对工作区目录做什么，没改。" +
                    "告诉我是绑定哪个目录、查看还是解绑就行")
        else -> {
            val path = arg.removePrefix("bind")
                .removePrefix("绑定").trim()
            val f = ap1StorageFile(path)
            when {
                f == null -> ToolResult(false,
                    "路径不在手机存储里，未绑定：" + path)
                !f.isDirectory -> ToolResult(false,
                    "目录不存在：" + f.path + "（先建好再绑）")
                else -> {
                    if (!Store.putStringAsync(
                            ctx, "ap1_workspace_dir", f.path))
                        ToolResult(false, "绑定保存失败，未绑定")
                    else {
                        val agents = File(f, "AGENTS.md").isFile
                        ToolResult(true, "已绑定工作区 " + f.path +
                            if (agents) "，AGENTS.md 会自动带给模型"
                            else "（目录里没有 AGENTS.md）")
                    }
                }
            }
        }
    }
}

/** 已绑定工作区目录；没绑定/目录没了返回 null 并由调用方明说。 */
internal fun boundWorkspace(ctx: Context): File? {
    val dir = Store.liteString(ctx, "ap1_workspace_dir", "").orEmpty()
    if (dir.isBlank()) return null
    val f = File(dir)
    return if (f.isDirectory) f else null
}

internal const val NO_WORKSPACE =
    "还没绑定工作区目录，没办成，告诉我绑定哪个目录就行"

/**
 * 工作区文件树/读片段/搜索：只在绑定目录内活动，
 * 读带行号分段，密钥类文件不读。改文件走 workspace_edit。
 */
private fun workspaceFilesTool() = Ap1Tool(
    "工作区文件", "workspace_files",
    "看绑定工作区的文件：例「工作区文件」列文件树、" +
        "「工作区文件 src」列子目录、「工作区读 src/Main.kt 第10-40行」" +
        "按行读片段、「工作区搜索 关键词」目录内搜文本。" +
        "改文件用 workspace_edit，先读后改。",
    listOf("工作区文件", "工作区读", "工作区搜索"), Risk.SAFE
) { ctx, text ->
    val root = boundWorkspace(ctx)
    if (root == null) ToolResult(false, NO_WORKSPACE)
    else {
        val t = text.trim()
        val r = when {
            "工作区搜索" in t -> WorkspaceFiles.search(root,
                t.substringAfter("工作区搜索").trim()
                    .trim('「', '」', '：', ':'))
            "工作区读" in t -> WorkspaceFiles.parseReadArgs(t).let { a ->
                if (a.path.isEmpty()) WorkspaceFiles.WsResult(false,
                    "没读：还没说读哪个文件，告诉我文件路径就行")
                else WorkspaceFiles.readSlice(
                    root, a.path, a.startLine, a.maxLines)
            }
            else -> WorkspaceFiles.parseReadArgs(t).let { a ->
                // 列的是目录走文件树，列到文件直接读开头一段
                val target = WorkspaceFiles.resolveIn(root, a.path)
                if (target != null && target.isFile)
                    WorkspaceFiles.readSlice(
                        root, a.path, a.startLine, a.maxLines)
                else WorkspaceFiles.tree(root, a.path)
            }
        }
        ToolResult(r.ok, r.text)
    }
}

/**
 * 工作区改文件带变更审阅：改前自动快照（快照号随结果返回，
 * 可「查看变更 号」看差异、「撤销变更 号」恢复），
 * 精确替换原文须恰好出现一次，对不上不改不猜。
 */
private fun workspaceEditTool() = Ap1Tool(
    "工作区改文件", "workspace_edit",
    "改绑定工作区里的文件（改前自动快照可撤销）。格式：" +
        "第一行「工作区改文件 相对路径」，然后 <<<<<<< 换行原文" +
        "（须恰好出现一次）换行 ======= 换行新文换行 >>>>>>>。" +
        "改前先用 workspace_files 读准原文，不要整文件重写。",
    listOf("工作区改文件", "工作区编辑"),
    Risk.CONFIRM, contentBody = true
) { ctx, text ->
    val root = boundWorkspace(ctx)
    val args = WorkspaceFiles.parseEditArgs(text)
    when {
        root == null -> ToolResult(false, NO_WORKSPACE)
        args == null -> ToolResult(false,
            "没看懂改法，未改。告诉我改哪个文件、" +
                "把哪段原文换成什么就行")
        else -> {
            val target = WorkspaceFiles.resolveIn(root, args.path)
            when {
                target == null -> ToolResult(false,
                    "路径不在工作区内，未改：" + args.path)
                !target.isFile -> ToolResult(false,
                    "工作区里没有这个文件，未改：" + args.path)
                WorkspaceFiles.isSecretFile(target.name) ->
                    ToolResult(false, "「" + target.name +
                        "」是密钥类文件，不改")
                else -> {
                    // 先快照再改：快照失败就不改，审阅/撤销链不断
                    val snap = ChangeReview.snapshot(ctx, target)
                    val snapId = cachedRegexAp1CoreTools1
                        .find(snap.text)?.value
                    if (!snap.ok || snapId == null) ToolResult(false,
                        "改前快照失败，未改文件：" + snap.text)
                    else {
                        val r = WorkspaceFiles.editExact(
                            root, args.path, args.oldText, args.newText)
                        if (r.ok) ToolResult(true, r.text +
                            "\n已留快照 " + snapId +
                            "：说「查看变更 " + snapId + "」看差异，" +
                            "「撤销变更 " + snapId + "」恢复改前")
                        else ToolResult(false, r.text +
                            "（快照 " + snapId + " 已留，文件未改）")
                    }
                }
            }
        }
    }
}

/** 录音文件转文字：当前供应商 OpenAI 兼容转写接口。 */
private fun transcribeTool() = Ap1Tool(
    "录音转文字", "transcribe_audio",
    "把录音文件转成文字：例「录音转文字 Download/录音.m4a」。" +
        "走当前模型供应商的转写接口，不支持会明说。",
    listOf("录音转文字", "转写录音", "音频转文字"), Risk.SAFE
) { ctx, text ->
    val path = ap1PathInText(text)
    val f = path?.let { ap1StorageFile(it) }
    when {
        f == null || !f.isFile -> ToolResult(false,
            "没找到录音文件，未转写，告诉我录音文件路径就行")
        f.length() > 25L * 1024 * 1024 -> ToolResult(false,
            "录音超过 25MB，接口装不下，先切短再转")
        else -> {
            val store = Store(ctx)
            val base = store.baseUrl.trim().trimEnd('/')
            val key = store.apiKey.trim()
            when {
                base.isBlank() || key.isBlank() -> ToolResult(false,
                    "当前模型没填地址/密钥，没法转写")
                !base.startsWith("https://") -> ToolResult(false,
                    "当前模型地址不是 https，不把录音发过去")
                else -> {
                    val model = when {
                        "siliconflow" in base ->
                            "FunAudioLLM/SenseVoiceSmall"
                        "groq" in base -> "whisper-large-v3-turbo"
                        else -> "whisper-1"
                    }
                    val mime = when (f.extension.lowercase()) {
                        "mp3" -> "audio/mpeg"
                        "m4a" -> "audio/mp4"
                        "wav" -> "audio/wav"
                        "ogg", "opus" -> "audio/ogg"
                        "flac" -> "audio/flac"
                        "aac" -> "audio/aac"
                        "amr" -> "audio/amr"
                        "webm" -> "audio/webm"
                        else -> "application/octet-stream"
                    }
                    val body = MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("model", model)
                        .addFormDataPart("file", f.name,
                            f.asRequestBody(mime.toMediaType()))
                        .build()
                    val req = Request.Builder()
                        .url(base + "/audio/transcriptions")
                        .header("Authorization", "Bearer " + key)
                        .post(body).build()
                    try {
                        SharedHttp.client(
                            SharedHttp.Timeouts.MEDIA)
                            .newCall(req).execute()
                            .use { resp ->
                                val raw = resp.body?.string().orEmpty()
                                if (!resp.isSuccessful)
                                    ToolResult(false,
                                        "转写失败 HTTP " + resp.code +
                                            "：" + raw.take(200) +
                                            "（当前供应商可能没有转写接口，" +
                                            "换硅基/Groq/OpenAI 类配置再试）")
                                else {
                                    val txt = runCatching {
                                        JSONObject(raw)
                                            .optString("text")
                                    }.getOrDefault("").trim()
                                    if (txt.isEmpty()) ToolResult(false,
                                        "接口返回了但没文字：" +
                                            raw.take(200))
                                    else ToolResult(true,
                                        "转写结果（" + f.name + "）：\n" +
                                            txt)
                                }
                            }
                    } catch (e: Exception) {
                        ToolResult(false, "转写没发出去：" +
                            (e.message ?: "网络错误"))
                    }
                }
            }
        }
    }
}

/** 朗读语速/音调/音量：SentenceSpeaker 每句现读 lite 偏好。 */
private fun ttsSettingsTool() = Ap1Tool(
    "朗读设置", "tts_settings",
    "朗读语速/音调/音量：例「朗读设置 rate 1.2」「朗读设置 pitch 0.9」" +
        "「朗读设置 volume 0.8」、「把语速调到 1.2」、「音调设为 0.9」、「音量改为 0.8」" +
        "也支持稳定设置 ID：speech.rate 1.2 / speech.pitch 0.9 / speech.volume 0.8。" +
        "「朗读设置 查看」、「朗读设置 恢复默认」。" +
        "默认语速 1.15，改完下一句朗读生效；声音选择在设置→通用→说话声音。",
    listOf("朗读设置", "朗读语速", "朗读音调", "朗读音量", "调整语速", "调整音调", "调整音量", "设置语速", "设置音调", "设置音量", "speech.rate", "speech.pitch", "speech.volume"), Risk.SAFE
) { ctx, text ->
    val arg = text.trim().removePrefix("朗读设置")
        .removePrefix("朗读语速").trim()
    fun show() = "语速 " + Store.liteFloat(ctx, "ap1_tts_rate", 1.15f) +
        "，音调 " + Store.liteFloat(ctx, "ap1_tts_pitch", 1f) +
        "，音量 " + Store.liteFloat(ctx, "ap1_tts_volume", 1f)
    when {
        arg.isEmpty() || arg in listOf("show", "查看") ->
            ToolResult(true, show())
        arg in listOf("reset", "恢复默认") -> {
            val previousRate = Store.liteFloat(ctx, "ap1_tts_rate", 1.15f)
            val previousPitch = Store.liteFloat(ctx, "ap1_tts_pitch", 1f)
            val previousVolume = Store.liteFloat(ctx, "ap1_tts_volume", 1f)
            val previousVoice = Store.liteString(ctx, "ap1_tts_voice", null)
            val previousCustomVoice = Store.liteString(ctx, "custom_voice_current", "")
                .orEmpty()
            val saved = Store.editSync(ctx) { ed ->
                ed.remove("ap1_tts_rate")
                    .remove("ap1_tts_pitch")
                    .remove("ap1_tts_volume")
                    .remove("ap1_tts_voice")
                    .remove("custom_voice_current")
            }
            val verified = saved &&
                kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_rate", 1.15f) - 1.15f) < 0.001f &&
                kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_pitch", 1f) - 1f) < 0.001f &&
                kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_volume", 1f) - 1f) < 0.001f &&
                Store.liteString(ctx, "ap1_tts_voice", null) == null &&
                Store.liteString(ctx, "custom_voice_current", "").orEmpty().isEmpty()
            if (verified) ToolResult(true,
                "已恢复默认（语速 1.15，音调 1.0，音量 1.0，系统默认声），回读确认")
            else {
                val rollbackSaved = Store.editSync(ctx) { ed ->
                    ed.putFloat("ap1_tts_rate", previousRate)
                        .putFloat("ap1_tts_pitch", previousPitch)
                        .putFloat("ap1_tts_volume", previousVolume)
                    if (previousVoice == null) ed.remove("ap1_tts_voice")
                    else ed.putString("ap1_tts_voice", previousVoice)
                    if (previousCustomVoice.isEmpty()) ed.remove("custom_voice_current")
                    else ed.putString("custom_voice_current", previousCustomVoice)
                }
                val rollbackVerified = rollbackSaved &&
                    kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_rate", 1.15f) - previousRate) < 0.001f &&
                    kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_pitch", 1f) - previousPitch) < 0.001f &&
                    kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_volume", 1f) - previousVolume) < 0.001f &&
                    Store.liteString(ctx, "ap1_tts_voice", null) == previousVoice &&
                    Store.liteString(ctx, "custom_voice_current", "").orEmpty() == previousCustomVoice
                ToolResult(false, if (rollbackVerified)
                    "恢复默认未通过完整回读，已恢复原语音设置"
                else "恢复默认未通过回读，且原设置恢复也未能确认；请检查朗读设置")
            }
        }
        else -> {
            val rate = cachedRegexAp1CoreTools2.find(arg)
                ?.groupValues?.get(1)?.toFloatOrNull()
            val pitch = cachedRegexAp1CoreTools3.find(arg)
                ?.groupValues?.get(1)?.toFloatOrNull()
            // 中文说法：语速1.2 / 音调0.9
            val rateCn = cachedRegexAp1CoreTools4.find(arg)
                ?.groupValues?.get(1)?.toFloatOrNull()
            val pitchCn = cachedRegexAp1CoreTools5.find(arg)
                ?.groupValues?.get(1)?.toFloatOrNull()
            val volume = cachedRegexAp1CoreTools6.find(arg)
                ?.groupValues?.get(1)?.toFloatOrNull()
            val volumeCn = cachedRegexAp1CoreTools7.find(arg)
                ?.groupValues?.get(1)?.toFloatOrNull()
            val r = rate ?: rateCn
            val p = pitch ?: pitchCn
            val v = volume ?: volumeCn
            if (r == null && p == null && v == null) ToolResult(false,
                "没看懂，给 rate 1.2、pitch 0.9 或 volume 0.8")
            else if (r != null && r !in 0.7f..1.8f) ToolResult(false,
                "语速范围为 0.7–1.8，未修改")
            else if (p != null && p !in 0.7f..1.4f) ToolResult(false,
                "音调范围为 0.7–1.4，未修改")
            else if (v != null && v !in 0.2f..1f) ToolResult(false,
                "音量范围为 0.2–1.0，未修改")
            else {
                val previousRate = Store.liteFloat(ctx, "ap1_tts_rate", 1.15f)
                val previousPitch = Store.liteFloat(ctx, "ap1_tts_pitch", 1f)
                val previousVolume = Store.liteFloat(ctx, "ap1_tts_volume", 1f)
                val saved = Store.editSync(ctx) { ed ->
                    r?.let { ed.putFloat("ap1_tts_rate", it) }
                    p?.let { ed.putFloat("ap1_tts_pitch", it) }
                    v?.let { ed.putFloat("ap1_tts_volume", it) }
                }
                val verified = saved &&
                    (r == null || kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_rate", 1.15f) - r) < 0.001f) &&
                    (p == null || kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_pitch", 1f) - p) < 0.001f) &&
                    (v == null || kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_volume", 1f) - v) < 0.001f)
                if (verified) ToolResult(true,
                    "已设置：" + show() + "，回读确认，下一句朗读生效")
                else {
                    val rollbackSaved = Store.editSync(ctx) { ed ->
                        ed.putFloat("ap1_tts_rate", previousRate)
                            .putFloat("ap1_tts_pitch", previousPitch)
                            .putFloat("ap1_tts_volume", previousVolume)
                    }
                    val rollbackVerified = rollbackSaved &&
                        kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_rate", 1.15f) - previousRate) < 0.001f &&
                        kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_pitch", 1f) - previousPitch) < 0.001f &&
                        kotlin.math.abs(Store.liteFloat(ctx, "ap1_tts_volume", 1f) - previousVolume) < 0.001f
                    ToolResult(false, if (rollbackVerified)
                        "朗读设置写入或回读失败，原值已恢复"
                    else "朗读设置写入或回读失败，且原值恢复未能确认；请检查朗读设置")
                }
            }
        }
    }
}

/** 网页用户脚本：保存 JS，在通用浏览器当前页运行。 */
private fun userScriptTool() = Ap1Tool(
    "网页用户脚本", "userscript_manage",
    "用户脚本：例「用户脚本 add 去广告|document.querySelectorAll('.ad')" +
        ".forEach(e=>e.remove())」保存、「用户脚本 列表」、" +
        "「用户脚本 run 去广告」在通用浏览器当前页运行、「用户脚本 删除 去广告」。",
    listOf("用户脚本"), Risk.CONFIRM, contentBody = true
) { ctx, text ->
    fun load(): JSONObject = runCatching {
        JSONObject(Store.liteString(ctx, "ap1_userscripts", "{}")
            ?: "{}")
    }.getOrDefault(JSONObject())
    val arg = text.trim().removePrefix("用户脚本").trim()
    val all = load()
    when {
        arg.isEmpty() || arg in listOf("list", "列表") -> {
            val names = all.keys().asSequence().toList()
            ToolResult(true, if (names.isEmpty())
                "还没保存用户脚本，说「用户脚本 add 名字|JS代码」保存"
            else "用户脚本 " + names.size + " 个：\n" +
                names.joinToString("\n") { "- " + it })
        }
        arg.startsWith("add") -> {
            val rest = arg.removePrefix("add").trim()
            val rawName = rest.substringBefore("|").trim()
            val name = rawName.take(40)
            val js = rest.substringAfter("|", "").trim()
            // 脚本截断了运行会半截执行：超限直接明说未保存，
            // 不静默 take 掉后半截还报保存成功（审计）
            if (name.isEmpty() || js.isEmpty())
                ToolResult(false, if (name.isEmpty())
                    "没保存：还缺脚本名字，告诉我名字就行"
                else "没保存：还缺 JS 代码，把代码发我就行")
            else if (js.length > 20000)
                ToolResult(false, "脚本共 " + js.length +
                    " 字，超过保存上限 20000 字，未保存；" +
                    "精简或拆开再存")
            else {
                all.put(name, js)
                Store.putStringSync(ctx, "ap1_userscripts",
                    all.toString())
                if (load().optString(name) == js)
                    ToolResult(true, "已保存用户脚本「" + name + "」" +
                        truncSaveNote(rawName, 40, "脚本名"))
                else ToolResult(false, "保存后读回不一致，未保存")
            }
        }
        arg.startsWith("run") || arg.startsWith("运行") -> {
            val name = arg.removePrefix("run").removePrefix("运行")
                .trim()
            val js = all.optString(name)
            if (js.isBlank()) ToolResult(false, "没有这个脚本：" + name)
            else if (js.length > 4000)
                // 只跑前4000字会半截执行，超限明说未运行
                ToolResult(false, "脚本「" + name + "」共 " +
                    js.length + " 字，超过单次运行上限 4000 字，" +
                    "未运行（截断运行会半截执行）；精简到4000字内再跑")
            else {
                val refusal = BrowserAutomationTools
                    .paymentRefusal("browser_eval", js)
                if (refusal != null) refusal
                else {
                    val out = com.xlm.aperiolite.core.BrowserAutomation
                        .execute(ctx, "eval", value = js)
                    ToolResult(out.ok, out.text)
                }
            }
        }
        arg.startsWith("delete") || arg.startsWith("删除") -> {
            val name = arg.removePrefix("delete")
                .removePrefix("删除").trim()
            if (!all.has(name)) ToolResult(false, "没有这个脚本：" + name)
            else {
                all.remove(name)
                Store.putStringSync(ctx, "ap1_userscripts",
                    all.toString())
                if (!load().has(name))
                    ToolResult(true, "已删除用户脚本「" + name + "」")
                else ToolResult(false, "删除后还在，未删掉")
            }
        }
        else -> ToolResult(false,
            "没看懂：add 名字|JS / 列表 / run 名字 / 删除 名字")
    }
}

/** 会话分支克隆 + 分享长图。 */
private fun branchTool() = Ap1Tool(
    "会话分支", "chat_branch",
    "例「会话分支 克隆」把当前对话克隆成新分支页（原对话不动）；" +
        "「对话长图」把当前对话导出成长图存 Download。",
    listOf("会话分支", "对话长图", "克隆对话"), Risk.SAFE
) { ctx, text ->
    val store = Store(ctx)
    val msgs = store.loadHistory()
    if (msgs.isEmpty()) ToolResult(false,
        "当前对话是空的，没什么可克隆/导出")
    else if (listOf("克隆", "长图").none { it in text })
        ToolResult(false,
            "没看懂要克隆还是导长图，没办成，告诉我做哪个就行")
    else if ("长图" in text) {
        runCatching { shareImage(msgs) }.getOrElse {
            ToolResult(false, "长图生成失败：" +
                (it.message ?: "未知错误"))
        }
    } else {
        val before = store.loadChatPages().size
        val page = store.newChatPage()
        store.saveHistory(msgs)
        val after = store.loadChatPages()
        val cloned = after.firstOrNull { it.id == page.id }
        if (after.size == before + 1 && cloned != null &&
            cloned.msgs.size == msgs.size)
            ToolResult(true, "已克隆分支（" + msgs.size +
                " 条），已切到新分支继续聊；原对话在侧边栏里没动")
        else ToolResult(false, "分支克隆后对不上，没确认成功")
    }
}

private fun shareImage(msgs: List<Msg>): ToolResult {
    val width = 1080
    val pad = 48
    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(27, 42, 58); textSize = 40f
    }
    val rolePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(91, 168, 230); textSize = 34f
        isFakeBoldText = true
    }
    val maxW = (width - pad * 2).toFloat()
    data class Block(val role: String, val lines: List<String>)
    val blocks = msgs.takeLast(60).map { m ->
        val lines = mutableListOf<String>()
        m.text.take(4000).split("\n").forEach { para ->
            var rest = para
            if (rest.isEmpty()) lines += ""
            while (rest.isNotEmpty()) {
                val n = textPaint.breakText(rest, true, maxW, null)
                if (n <= 0) break
                lines += rest.substring(0, n)
                rest = rest.substring(n)
            }
        }
        Block(if (m.role == "user") "我" else "Aperio", lines)
    }
    val lineH = 56
    val height = (pad * 2 + blocks.sumOf {
        48 + it.lines.size * lineH + 28 }).coerceAtMost(20000)
    val bmp = Bitmap.createBitmap(width, height,
        Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.rgb(244, 249, 255))
    var y = pad + 40
    blocks.forEach { b ->
        canvas.drawText(b.role, pad.toFloat(), y.toFloat(), rolePaint)
        y += 48
        b.lines.forEach { line ->
            y += lineH
            if (y < height - pad) canvas.drawText(line,
                pad.toFloat(), y.toFloat(), textPaint)
        }
        y += 28
    }
    val dir = Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS)
    val name = "ap2-chat-" + System.currentTimeMillis() + ".png"
    val out = File(dir, name)
    out.outputStream().use { os ->
        bmp.compress(Bitmap.CompressFormat.PNG, 100, os)
    }
    bmp.recycle()
    return if (out.isFile && out.length() > 0)
        ToolResult(true, "长图已存 Download/" + name +
            "（" + out.length() / 1024 + "KB）")
    else ToolResult(false, "长图写完核对不到文件，未生成")
}

object Ap1CoreTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        ap1Pack("ap1_prompt", "自定义提示词",
            listOf(customPromptTool()), "AP1自定义系统提示词"),
        ap1Pack("ap1_workspace", "工作区目录",
            listOf(workspaceBindTool(), workspaceFilesTool(),
                workspaceEditTool(), projectMemoryTool()),
            "AP1工作区绑定目录+文件树/读片段/搜索/改文件审阅+" +
                "项目记忆MEMORY.md写回"),
        ap1Pack("ap1_transcribe", "录音转文字",
            listOf(transcribeTool()), "AP1云端STT：录音文件转写"),
        ap1Pack("ap1_tts", "朗读设置",
            listOf(ttsSettingsTool()), "AP1 TTS语速音调"),
        ap1Pack("ap1_userscript", "网页用户脚本",
            listOf(userScriptTool()), "AP1浏览器用户脚本"),
        ap1Pack("ap1_branch", "会话分支与长图",
            listOf(branchTool()), "AP1会话分支克隆+分享长图")
    )
}
