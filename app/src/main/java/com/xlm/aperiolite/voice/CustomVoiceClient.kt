package com.xlm.aperiolite.voice

import android.content.Context
import android.media.MediaPlayer
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.CustomVoiceProfile
import com.xlm.aperiolite.data.CustomVoices
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexCustomVoiceClient1 by lazy { Regex("\\s+") }

/** 自定义声音失败明说通道：主界面注册后弹提示，不静默回退。 */
object CustomVoiceNotice {
    @Volatile private var listener: ((String) -> Unit)? = null
    @Volatile var last: String = ""
        private set

    fun setListener(l: ((String) -> Unit)?) { listener = l }

    /**
     * 界面销毁时注销：静态持有界面 lambda 会拖住已销毁界面。
     * 传 [expected] 只清自己那份，不误清新界面刚注册的。
     */
    fun clearListener(expected: ((String) -> Unit)? = null) {
        if (expected == null || listener === expected) listener = null
    }

    fun show(text: String) {
        last = text
        runCatching { listener?.invoke(text) }.onFailure { AppLog.swallowed("CustomVoiceClient", it) }
    }
}

/**
 * 用户自加在线声音客户端：OpenAI 兼容 POST /audio/speech，
 * 请求体 model/voice/input/response_format/speed，密钥走
 * Authorization Bearer（https 才带，http 局域网无密钥）。
 * 返回音频字节；失败返回人话原因，不带密钥进日志。
 */
object CustomVoiceClient {
    private const val MAX_AUDIO_BYTES = 8L * 1024 * 1024

    data class Result(val audio: ByteArray?, val problem: String) {
        val ok: Boolean get() = audio != null && audio.isNotEmpty()
    }

    /** 当前选中的自定义声音（没选/已删返回 null，走系统声）。 */
    fun selected(ctx: Context): CustomVoiceProfile? =
        runCatching { Store(ctx).selectedCustomVoice() }
            .getOrNull()

    fun synthesizeSelected(
        ctx: Context, profile: CustomVoiceProfile,
        text: String, speed: Float
    ): Result {
        val key = runCatching {
            Store(ctx).customVoiceApiKey(profile.id)
        }.getOrDefault("")
        if (profile.hasKey && key.isEmpty()) return Result(null,
            "自定义声音「" + profile.name +
                "」的密钥解不开（可能换过机），去声音设置重填密钥")
        return synthesize(profile.baseUrl, profile.model,
            profile.voice, key, text, speed)
    }

    fun synthesize(
        baseUrl: String, model: String, voice: String,
        key: String, text: String, speed: Float
    ): Result {
        val problem = CustomVoices.fieldProblem(
            "声音", baseUrl, model, voice, key.isNotBlank())
        if (problem.isNotEmpty()) return Result(null, problem)
        val url = CustomVoices.speechUrl(baseUrl)
        if (!HostGuard.requireHttpsForKey(url, key))
            return Result(null, HostGuard.KEY_NOT_SENT_TEXT)
        val body = CustomVoices.requestJson(model, voice, text, speed)
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url(url).post(body)
            .header("Accept", "audio/mpeg, audio/*")
            .apply {
                if (key.isNotBlank())
                    header("Authorization", "Bearer " + key.trim())
            }.build()
        return try {
            SharedHttp.client(10, 45, 15, 60)
                .newCall(req).execute().use { resp ->
                    val type = resp.header("Content-Type")
                        .orEmpty().lowercase()
                    if (!resp.isSuccessful) {
                        val err = runCatching {
                            SharedHttp.limited(resp, 4_096) ?: ""
                        }.getOrDefault("")
                        return Result(null,
                            CustomVoices.httpProblem(resp.code, err))
                    }
                    if (type.contains("json") ||
                        type.startsWith("text/")) {
                        val err = runCatching {
                            SharedHttp.limited(resp, 4_096) ?: ""
                        }.getOrDefault("")
                        return Result(null,
                            "自定义声音没返回音频，接口回的是文字：" +
                                err.replace(cachedRegexCustomVoiceClient1, " ")
                                    .trim().take(160))
                    }
                    val bytes = resp.body?.let { b ->
                        if (b.contentLength() > MAX_AUDIO_BYTES)
                            null else resp.peekBody(
                                MAX_AUDIO_BYTES + 1).bytes()
                    }
                    when {
                        bytes == null -> Result(null,
                            "自定义声音返回的音频太大，已放弃")
                        bytes.size > MAX_AUDIO_BYTES -> Result(null,
                            "自定义声音返回的音频太大，已放弃")
                        bytes.isEmpty() -> Result(null,
                            "自定义声音返回了空音频")
                        else -> Result(bytes, "")
                    }
                }
        } catch (e: Exception) {
            AppLog.log("语音", "event=custom_voice_failed type=" +
                e.javaClass.simpleName)
            Result(null, "自定义声音连不上：" +
                (e.message ?: e.javaClass.simpleName).take(120))
        }
    }

    /**
     * 试听：真发请求拿音频并播放。blocking 调用，界面层放
     * 后台线程；播放完成/失败都回调人话结果，不假装出声。
     */
    fun preview(
        ctx: Context, baseUrl: String, model: String,
        voice: String, key: String, speed: Float,
        volume: Float, onDone: (String) -> Unit
    ) {
        val r = synthesize(baseUrl, model, voice, key,
            "你好，我是小欧。以后就用这个声音跟你说话。", speed)
        if (!r.ok) {
            onDone(r.problem + "。未试听成功")
            return
        }
        playBytes(ctx, r.audio!!, volume,
            onDone = { onDone("试听完成，听听合不合适") },
            onError = { onDone(it + "。未试听成功") })
    }

    /** 播一段音频字节（写缓存文件给 MediaPlayer，播完删）。 */
    fun playBytes(
        ctx: Context, audio: ByteArray, volume: Float,
        onStart: () -> Unit = {},
        onDone: () -> Unit,
        onError: (String) -> Unit
    ): MediaPlayer? {
        val file = try {
            File.createTempFile("ap-voice-", ".mp3",
                ctx.cacheDir).apply { writeBytes(audio) }
        } catch (e: Exception) {
            onError("音频写缓存失败：" +
                (e.message ?: "").take(80))
            return null
        }
        val player = MediaPlayer()
        var finished = false
        fun finish(error: String?) {
            if (finished) return
            finished = true
            runCatching { player.release() }.onFailure { AppLog.swallowed("CustomVoiceClient", it) }
            runCatching { file.delete() }.onFailure { AppLog.swallowed("CustomVoiceClient", it) }
            if (error == null) onDone() else onError(error)
        }
        return try {
            player.setDataSource(file.absolutePath)
            val v = volume.coerceIn(0.2f, 1f)
            player.setVolume(v, v)
            player.setOnPreparedListener {
                runCatching { onStart() }.onFailure { AppLog.swallowed("CustomVoiceClient", it) }
                it.start()
            }
            player.setOnCompletionListener { finish(null) }
            player.setOnErrorListener { _, what, _ ->
                finish("音频播放失败（代码 " + what +
                    "），接口返回的格式可能不支持")
                true
            }
            player.prepareAsync()
            player
        } catch (e: Exception) {
            finish("音频播放失败：" + (e.message ?: "").take(80))
            null
        }
    }
}
