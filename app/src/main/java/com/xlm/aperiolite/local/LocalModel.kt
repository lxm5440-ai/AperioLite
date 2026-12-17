package com.xlm.aperiolite.local

import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.SharedHttp

import android.content.Context
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.Msg
import net.ladenthin.llama.LlamaIterable
import net.ladenthin.llama.LlamaModel
import net.ladenthin.llama.parameters.InferenceParameters
import net.ladenthin.llama.parameters.ModelParameters
import net.ladenthin.llama.value.ChatMessage
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 本地模型目录：GGUF 格式，llama.cpp 本机推理，不打包进 APK，按需下载。 */
data class LocalModelInfo(
    val id: String, val name: String, val note: String,
    val sizeBytes: Long, val url: String, val fileName: String
)

object LocalModels {
    val catalog = listOf(
        LocalModelInfo(
            "qwen25-15b", "Qwen2.5 1.5B", "中文好 · 推荐",
            1117320736L,
            "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            "qwen2.5-1.5b-instruct-q4_k_m.gguf"
        ),
        LocalModelInfo(
            "qwen25-05b", "Qwen2.5 0.5B", "中文好 · 快 · 省电",
            491400032L,
            "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
            "qwen2.5-0.5b-instruct-q4_k_m.gguf"
        ),
        LocalModelInfo(
            "deepseek-r1-15b", "DeepSeek R1 蒸馏 1.5B", "推理强 · 中文好",
            1117321312L,
            "https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-1.5B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf",
            "DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf"
        ),
        LocalModelInfo(
            "gemma3-1b", "Gemma 3 1B", "体积适中 · 多语言",
            806058240L,
            "https://huggingface.co/ggml-org/gemma-3-1b-it-GGUF/resolve/main/gemma-3-1b-it-Q4_K_M.gguf",
            "gemma-3-1b-it-Q4_K_M.gguf"
        )
    )

    fun dir(ctx: Context): File = File(ctx.filesDir, "models").apply { mkdirs() }
    fun file(ctx: Context, info: LocalModelInfo): File = File(dir(ctx), info.fileName)
    fun isGguf(f: java.io.File): Boolean = try {
        f.isFile && f.length() > 1024 * 1024 && f.inputStream().use {
            val head = ByteArray(4); it.read(head) == 4 &&
                head.contentEquals("GGUF".toByteArray())
        }
    } catch (_: Exception) { false }

    fun downloaded(ctx: Context, info: LocalModelInfo): Boolean {
        val f = file(ctx, info)
        return f.isFile && f.length() == info.sizeBytes && isGguf(f)
    }
    fun imported(ctx: Context): List<File> =
        dir(ctx).listFiles { f ->
            isGguf(f) && f.name.lowercase().endsWith(".gguf") &&
                catalog.none { it.fileName == f.name }
        }?.sortedBy { it.name } ?: emptyList()

    fun sizeText(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 ->
            String.format(java.util.Locale.US, "%.1f GB", bytes / 1073741824.0)
        else -> String.format(java.util.Locale.US, "%.0f MB", bytes / 1048576.0)
    }

    /** 下载到应用目录，进度回调百分比；失败明说，不留半截文件冒充完成。 */
    fun download(
        ctx: Context, info: LocalModelInfo,
        onProgress: (Int) -> Unit, onDone: (String) -> Unit
    ) {
        synchronized(downloading) {
            if (!downloading.add(info.fileName)) {
                onDone("正在下载这个模型，等它下完"); return
            }
        }
        AppExecutors.launch("local-download") {
          var doneCalled = false
          try {
            val dest = file(ctx, info)
            val part = File(dest.parentFile, dest.name + ".part")
            val result = try {
                // 缓存派生 client：与全应用共享连接池/调度器
                val client = SharedHttp.client(
                    connectSec = 20, readSec = 60)
                // 断点续传：弱网断在 90% 不再从头下数百 MB。
                // 带 Range，服务器回 206 才 append，回 200 就截断重下，
                // 最终仍验大小+GGUF 头，拼坏了绝不改名成正式文件
                val existing = if (part.exists() &&
                    part.length() in 1 until info.sizeBytes) part.length() else 0L
                val reqBuilder = Request.Builder().url(info.url)
                if (existing > 0) reqBuilder.header("Range", "bytes=$existing-")
                client.newCall(reqBuilder.build()).execute().use { r ->
                    if (!r.isSuccessful) return@use "失败：下载源返回 " + r.code
                    val body = r.body ?: return@use "失败：下载源没给文件"
                    val resume = existing > 0 && r.code == 206
                    val total = info.sizeBytes
                    var done = if (resume) existing else 0L
                    var lastPct = -1
                    FileOutputStream(part, resume).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                done += n
                                // 发超模型大小立刻停，不写满磁盘
                                if (done > info.sizeBytes) break
                                out.write(buf, 0, n)
                                val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                            }
                        }
                        // 改名前落盘：断电/被杀也不留半截正式文件
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                    if (done != info.sizeBytes) {
                        // 没下完保留 .part，下次续传；超了/拼坏才删
                        if (done > info.sizeBytes) part.delete()
                        "失败：下载中断，再点一次会接着下"
                    } else if (!isGguf(part)) {
                        part.delete(); "失败：文件不完整，再下一次"
                    } else {
                        // 原子改名替换：失败旧模型文件还在，不先删后改
                        val moved = try {
                            try {
                                Files.move(part.toPath(), dest.toPath(),
                                    StandardCopyOption.ATOMIC_MOVE,
                                    StandardCopyOption.REPLACE_EXISTING)
                            } catch (_: Exception) {
                                Files.move(part.toPath(), dest.toPath(),
                                    StandardCopyOption.REPLACE_EXISTING)
                            }
                            true
                        } catch (_: Exception) { false }
                        if (moved) "成功" else "失败：存不进应用目录"
                    }
                }
            } catch (e: Exception) {
                AppLog.log("本地模型", "下载失败：" +
                    e.javaClass.simpleName)
                // 保留半截 .part 供续传，不删
                "失败：网络中断，再点一次会接着下"
            }
            doneCalled = true
            onDone(result)
          } catch (e: Exception) {
            // 以前这里抛异常走全局崩溃杀进程；现在明说失败，
            // 不让界面一直停在下载中（onDone 只发一次）
            AppLog.log("本地模型", "下载没跑起来：" +
                e.javaClass.simpleName)
            if (!doneCalled) runCatching {
                onDone("失败：下载没跑起来，再点一次") }
          } finally {
            synchronized(downloading) { downloading.remove(info.fileName) }
          }
        }
    }

    private val downloading = mutableSetOf<String>()
}

/**
 * 本机推理：llama.cpp 加载 GGUF，流式出字，停止立即关迭代器。
 * 懒加载：第一次 chat 才加载模型；空闲自动释放：最后一次用完
 * [IDLE_UNLOAD_MS] 没再用就 unload 把内存还给系统，再次 chat
 * 取消待释放并按需重载。释放任务拿推理锁才动手、且代次对不上
 * （期间又聊过）就放弃，绝不打断正在跑的推理。
 */
object LocalEngine {
    /** 空闲多久自动释放模型（5 分钟：连聊不反复重载，闲置不常驻占内存）。 */
    private const val IDLE_UNLOAD_MS = 5L * 60 * 1000
    private val idleScheduler =
        AppExecutors.newScheduled("ap2-local-idle")
    @Volatile private var idleFuture:
        java.util.concurrent.ScheduledFuture<*>? = null
    // 代次：每次 chat 开始/手动 unload 都递增，旧的待释放任务作废
    @Volatile private var idleGen = 0L
    @Volatile private var lastUsedAt = 0L

    /** 取消待释放（又开始聊了/手动释放了）。 */
    private fun cancelIdleUnload() {
        synchronized(this) {
            idleGen++
            idleFuture?.cancel(false)
            idleFuture = null
        }
    }

    /** 一次推理结束（或加载后没聊成）后排空闲释放；没加载不排。 */
    private fun scheduleIdleUnload() {
        synchronized(this) {
            if (model == null) return
            lastUsedAt = System.currentTimeMillis()
            val gen = ++idleGen
            idleFuture?.cancel(false)
            idleFuture = idleScheduler.schedule({
                try {
                    // 代次变了说明期间又用过/已手动释放，这次作废
                    if (gen != idleGen) return@schedule
                    if (System.currentTimeMillis() - lastUsedAt <
                        IDLE_UNLOAD_MS - 1000) return@schedule
                    // 拿推理锁才释放：推理正跑就等它结束，
                    // 结束时它会排新任务并递增代次，这里复查后放弃
                    inferenceLock.lock()
                    try {
                        if (gen == idleGen) {
                            synchronized(this@LocalEngine) {
                                try { model?.close() } catch (_: Throwable) { }
                                model = null; loadedPath = ""
                                idleFuture = null
                            }
                        }
                    } finally { inferenceLock.unlock() }
                } catch (e: Throwable) {
                    if (e is OutOfMemoryError) throw e
                    AppLog.log("本地模型", "空闲释放失败：" +
                        e.javaClass.simpleName)
                }
            }, IDLE_UNLOAD_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }
    // 推理单飞锁：同一 LlamaModel 不许并发 generate/close，
    // 停止后立刻重发、切模型、删模型都排队等旧迭代真退出，
    // 防原生层 use-after-close 崩溃（Java 层 catch 救不回来）
    private val inferenceLock = java.util.concurrent.locks.ReentrantLock()
    @Volatile private var model: LlamaModel? = null
    @Volatile private var loadedPath: String = ""
    @Volatile private var running: LlamaIterable? = null

    fun stop() {
        try { running?.close() } catch (_: Throwable) { }
        running = null
    }

    fun unload() {
        cancelIdleUnload()
        stop()
        inferenceLock.lock()
        try {
            synchronized(this) {
                try { model?.close() } catch (_: Throwable) { }
                model = null; loadedPath = ""
            }
        } finally { inferenceLock.unlock() }
    }

    private fun load(path: String): LlamaModel = synchronized(this) {
        val cur = model
        if (cur != null && loadedPath == path) return cur
        try { cur?.close() } catch (_: Throwable) { }
        val params = ModelParameters()
            .setModel(path)
            .setCtxSize(4096)
            .setThreads((Runtime.getRuntime().availableProcessors() - 2)
                .coerceIn(2, 6))
            .setThreadsBatch(4)
            .setGpuLayers(0)
            .enableJinja()
            .setOffline(true)
            .disableLog()
        val m = LlamaModel(params)
        model = m; loadedPath = path
        m
    }

    fun chat(
        path: String, history: List<Msg>, system: String,
        onChunk: (String) -> Unit, onDone: () -> Unit, onErr: (String) -> Unit
    ) {
        // 又要用：取消待释放，模型还 loaded 就直接接着用
        cancelIdleUnload()
        lastUsedAt = System.currentTimeMillis()
        AppExecutors.launch("local-chat") {
          inferenceLock.lock()
          try {
            try {
                val f = File(path)
                if (!f.isFile || f.length() < 1024 * 1024) {
                    onErr("本地模型文件不在了，去模型配置重新下载或导入"); return@launch
                }
                val m = load(path)
                // 本地上下文小：只带最近几轮，总字数封顶
                val recent = mutableListOf<Msg>()
                var chars = 0
                for (msg in history.asReversed()) {
                    if (recent.size >= 12) break
                    if (chars + msg.text.length > 6000) {
                        // 最新一条再长也要带上（截尾保留），不能只发系统词假装分析
                        if (recent.isEmpty()) {
                            recent += Msg(msg.role, msg.text.takeLast(6000))
                        }
                        break
                    }
                    recent += msg; chars += msg.text.length
                }
                val messages = mutableListOf(ChatMessage("system", system))
                recent.asReversed().forEach {
                    messages += ChatMessage(
                        if (it.role == "assistant") "assistant" else "user", it.text)
                }
                val params = InferenceParameters.empty()
                    .withMessages(messages)
                    .withNPredict(768)
                    .withTemperature(0.7f)
                    .withTopP(0.9f)
                val iterable = m.generateChat(params)
                running = iterable
                try {
                    for (out in iterable) {
                        if (Stop.stopped) break
                        if (out.text.isNotEmpty()) onChunk(out.text)
                    }
                } finally {
                    try { iterable.close() } catch (_: Throwable) { }
                    if (running === iterable) running = null
                }
                onDone()
            } catch (e: OutOfMemoryError) {
                AppLog.log("本地模型", "推理内存不够")
                unload()
                onErr("本地模型内存不够，换小一点的模型")
            } catch (e: Throwable) {
                AppLog.log("本地模型", "推理失败：" +
                    e.javaClass.simpleName)
                if (Stop.stopped) onDone()
                else onErr("本地模型失败：文件可能不对或内存不够")
            }
          } finally {
            inferenceLock.unlock()
            // 用完排空闲释放（OOM 已 unload 时 model 为空、不排）
            scheduleIdleUnload()
          }
        }
    }
}
