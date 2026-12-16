package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.data.LogRedact
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃日志核心（界面由上层接：启动时 [pendingCrash] 有内容就提示
 * 用户查看/导出，处理完 [clear]）。
 *
 * [install] 装全局未捕获异常处理：崩溃时把最新一次崩溃写到
 * filesDir/crash/crash-latest.log（只留最新一份，不堆积），
 * 写完再交回原来的处理（系统该弹框/杀进程照旧，不吞崩溃）。
 * 日志限长、密钥形状的字符串先打码再落盘，导出给谁看都不带密钥。
 * 写盘走临时文件 + fsync + 改名，写一半崩了也不毁上一份日志。
 */
object CrashLog {
    private const val DIR_NAME = "crash"
    private const val FILE_NAME = "crash-latest.log"
    private const val MAX_CHARS = 64_000

    @Volatile private var appCtx: Context? = null
    @Volatile private var installed = false
    private var previous: Thread.UncaughtExceptionHandler? = null

    /** 崩溃日志文件位置（可能还不存在）。 */
    fun crashFile(ctx: Context): File =
        File(File(ctx.applicationContext.filesDir, DIR_NAME), FILE_NAME)

    private fun crashFileOrNull(): File? = appCtx?.let { crashFile(it) }

    /**
     * 安装全局崩溃处理，重复调用只更新上下文、不叠装。
     * 原处理保留并在写完日志后照常调用。
     */
    @Synchronized
    fun install(ctx: Context) {
        appCtx = ctx.applicationContext
        if (installed) return
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        previous = prev
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrash(thread, error) }
            val p = previous
            if (p != null && p !== Thread.getDefaultUncaughtExceptionHandler()) {
                p.uncaughtException(thread, error)
            } else if (p == null) {
                // 没有原处理时也要让进程按崩溃退出，不能留僵尸进程
                Process.killProcess(Process.myPid())
            }
        }
        installed = true
    }

    private fun writeCrash(thread: Thread, error: Throwable) {
        val file = crashFileOrNull() ?: return
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date())
        val text = buildString {
            append("Aperio 崩溃日志\n")
            append("时间：").append(time).append('\n')
            append("线程：").append(thread.name).append('\n')
            append("异常：").append(error.javaClass.name)
            error.message?.let { append("：").append(it) }
            append("\n\n").append(sw.toString())
        }
        atomicWrite(file, redact(text).take(MAX_CHARS)
            .toByteArray(Charsets.UTF_8))
    }

    /** 密钥形状打码：与 AppLog/TaskLog 共用 LogRedact 一份规则。 */
    private fun redact(text: String): String = LogRedact.redact(text)

    /** 上次崩溃日志全文；没有返回 null。无参版用 [install] 的上下文。 */
    fun pendingCrash(): String? = crashFileOrNull()?.let { read(it) }

    fun pendingCrash(ctx: Context): String? = read(crashFile(ctx))

    fun hasPendingCrash(): Boolean = pendingCrash() != null

    private fun read(file: File): String? = try {
        if (!file.isFile || file.length() == 0L) null
        else file.readText(Charsets.UTF_8).take(MAX_CHARS)
            .takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    /** 导出文本（给分享/复制用）；没有崩溃日志返回空串。 */
    fun exportText(): String = pendingCrash().orEmpty()

    fun exportText(ctx: Context): String = pendingCrash(ctx).orEmpty()

    /** 清掉崩溃日志（用户看过/导出后调用）。 */
    fun clear(): Boolean = crashFileOrNull()?.let { delete(it) } ?: false

    fun clear(ctx: Context): Boolean = delete(crashFile(ctx))

    private fun delete(file: File): Boolean = try {
        val gone = !file.exists() || file.delete()
        file.parentFile?.listFiles { f ->
            f.name.startsWith(FILE_NAME + ".tmp")
        }?.forEach { it.delete() }
        gone
    } catch (_: Exception) { false }

    /** 临时文件 + fsync + 原子改名：失败不毁旧文件。 */
    private fun atomicWrite(dest: File, bytes: ByteArray): Boolean {
        val dir = dest.parentFile ?: return false
        return try {
            dir.mkdirs()
            val tmp = File(dir, dest.name + ".tmp." +
                System.nanoTime().toString(36))
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                try {
                    Files.move(tmp.toPath(), dest.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Exception) {
                    Files.move(tmp.toPath(), dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING)
                }
                true
            } catch (_: Exception) {
                tmp.delete()
                false
            }
        } catch (_: Exception) { false }
    }
}
