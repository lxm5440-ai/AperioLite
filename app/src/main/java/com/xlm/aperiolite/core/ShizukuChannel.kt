package com.xlm.aperiolite.core

import android.content.Context
import android.content.pm.PackageManager
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Shizuku 真通道：官方 provider 交付 binder，本类用反射调官方 API，
 * 免得某个版本方法签名变化就整包编不过；调不到就明说，不假装可用。
 * 授权弹窗由 Shizuku 自己弹，用户点允许后 checkSelfPermission 才通过。
 */
object ShizukuChannel {
    private const val CLS = "rikka.shizuku.Shizuku"
    private const val REQUEST_CODE = 7311

    /**
     * 真等进程退出：有 waitFor(超时) 就用它；没有就轮询
     * exitValue（还活着会抛 IllegalThreadStateException）。
     * 以前没 waitFor 时拿 stdout EOF 当结束——命令关掉输出
     * 还能继续跑，副作用后到却已报完成/失败。
     * 返回 true=确认已退出。
     */
    private fun waitExit(proc: Any, timeoutSec: Long): Boolean {
        val waitFor = proc.javaClass.methods.firstOrNull {
            it.name == "waitFor" && it.parameterCount == 2
        }
        if (waitFor != null) return runCatching {
            waitFor.invoke(proc, timeoutSec, TimeUnit.SECONDS) as? Boolean
        }.getOrNull() ?: pollExit(proc, timeoutSec)
        return pollExit(proc, timeoutSec)
    }

    private fun pollExit(proc: Any, timeoutSec: Long): Boolean {
        val deadline = System.currentTimeMillis() +
            timeoutSec.coerceAtLeast(0) * 1000
        while (true) {
            val exited = runCatching {
                proc.javaClass.getMethod("exitValue").invoke(proc); true
            }.getOrDefault(false)
            if (exited) return true
            if (System.currentTimeMillis() >= deadline) return false
            try { Thread.sleep(50) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return false
            }
        }
    }

    /** 超时/停止后发 destroy 并验证真停没停，没确认不许说「已停」。 */
    private fun destroyAndVerify(proc: Any): Boolean {
        destroyProc(proc)
        return pollExit(proc, ShellTimeouts.KILL_GRACE_SEC)
    }

    /** destroy + 有 destroyForcibly 就补一刀（子进程靠它收）。 */
    private fun destroyProc(proc: Any) {
        runCatching {
            proc.javaClass.getMethod("destroyForcibly").invoke(proc)
        }.onFailure { AppLog.swallowed("ShizukuChannel", it) }
        runCatching { proc.javaClass.getMethod("destroy").invoke(proc) }.onFailure { AppLog.swallowed("ShizukuChannel", it) }
    }

    private fun cls(): Class<*>? = runCatching { Class.forName(CLS) }.getOrNull()

    fun installed(ctx: Context): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(ChannelPolicy.SHIZUKU_PACKAGE, 0); true
    }.getOrDefault(false)

    /** Shizuku 服务是否已启动（binder 活着）。没启动/没装返回 false。 */
    fun ping(): Boolean {
        val c = cls() ?: return false
        return runCatching {
            c.getMethod("pingBinder").invoke(null) as? Boolean ?: false
        }.getOrDefault(false)
    }

    fun authorized(): Boolean {
        if (!ping()) return false
        val c = cls() ?: return false
        return runCatching {
            val r = c.getMethod("checkSelfPermission").invoke(null) as? Int ?: -1
            r == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /** 请求授权：Shizuku 弹系统式授权框。返回是否已发出请求。 */
    fun requestPermission(): Boolean {
        if (!ping()) return false
        val c = cls() ?: return false
        return runCatching {
            c.getMethod("requestPermission", Int::class.javaPrimitiveType)
                .invoke(null, REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    fun status(ctx: Context): ChannelStatus = when {
        !installed(ctx) -> ChannelStatus(Channel.SHIZUKU,
            ChannelState.NOT_INSTALLED, "未装 Shizuku")
        !ping() -> ChannelStatus(Channel.SHIZUKU,
            ChannelState.INSTALLED_NEED_ENABLE,
            "已装 Shizuku 但没启动：打开 Shizuku 启动服务后再请求授权")
        authorized() -> ChannelStatus(Channel.SHIZUKU, ChannelState.READY,
            "已启动并授权，可真执行命令")
        else -> ChannelStatus(Channel.SHIZUKU,
            ChannelState.INSTALLED_NEED_ENABLE,
            "已启动未授权：点「请求授权」，在 Shizuku 弹窗里允许 Aperio")
    }

    fun runShellBytes(cmd: String,
                      timeoutSec: Long = ShellTimeouts.SHELL_BYTES_SEC): ByteArray? =
        runShellBytesResult(cmd, timeoutSec).second

    /** (是否真执行成功, 输出字节)；成功但输出超限时字节为 null，调用方不许换通道重跑。 */
    fun runShellBytesResult(
        cmd: String,
        timeoutSec: Long = ShellTimeouts.SHELL_BYTES_SEC): Pair<Boolean, ByteArray?> {
        if (!authorized()) return false to null
        val c = cls() ?: return false to null
        val proc = runCatching {
            val m = c.methods.firstOrNull { it.name == "newProcess" } ?: return false to null
            m.invoke(null, arrayOf("sh", "-c", cmd), null, null)
        }.getOrNull() ?: return false to null
        val unregisterStop = Stop.addListener { destroyProc(proc) }
        return try {
            val input = proc.javaClass.getMethod("getInputStream")
                .invoke(proc) as? InputStream ?: return false to null
            var bytes: ByteArray? = null
            val reader = AppExecutors.newDaemonThread(
                "ap2-shizuku-reader") {
                bytes = runCatching {
                    readCapped(input, 16 * 1024 * 1024)
                }.getOrNull()
            }.apply { start() }
            AppExecutors.newDaemonThread("ap2-shizuku-stderr") {
                runCatching {
                    val err = proc.javaClass.getMethod("getErrorStream")
                        .invoke(proc) as? InputStream
                    val buf = ByteArray(8192)
                    while (err != null && err.read(buf) >= 0) { }
                }.onFailure { AppLog.swallowed("ShizukuChannel", it) }
            }.apply { start() }
            val finished = waitExit(proc, timeoutSec)
            if (!finished || Stop.shouldAbort()) {
                // 超时/点停止只发停止并验证；没确认停下也只报失败，
                // 调用方（只读才许换通道）不许当它没跑过
                destroyAndVerify(proc)
                false to null
            } else {
                reader.join(ShellTimeouts.READER_JOIN_MS)
                val code = runCatching {
                    proc.javaClass.getMethod("exitValue").invoke(proc) as? Int ?: -1
                }.getOrDefault(-1)
                // 读线程没收尾=字节尾巴没读全，半截数据不算拿到
                if (reader.isAlive) false to null
                else if (code == 0) true to bytes else false to null
            }
        } catch (_: Exception) { false to null }
        finally { unregisterStop() }
    }

    /**
     * 真执行 shell（shell 身份）：优先官方 newProcess，
     * 该版本没有此方法就明说失败，不拿别的通道冒充。
     * 调用方必须先走确认闸门。
     */
    fun runShell(cmd: String,
                 timeoutSec: Long = ShellTimeouts.SHIZUKU_CMD_SEC): Pair<Boolean, String> {
        if (!authorized()) return false to
            "Shizuku 未授权或没启动，未执行：去设置→权限请求授权"
        val c = cls() ?: return false to "Shizuku 接口库缺失，未执行"
        val proc = runCatching {
            val m = c.methods.firstOrNull { it.name == "newProcess" }
                ?: return false to "当前 Shizuku 版本不支持直接执行命令，未执行"
            m.invoke(null, arrayOf("sh", "-c", cmd), null, null)
        }.getOrElse { return false to "Shizuku 执行启动失败，未执行" }
            ?: return false to "Shizuku 执行启动失败，未执行"
        val stopHit = java.util.concurrent.atomic.AtomicBoolean(false)
        val unregisterStop = Stop.addListener {
            stopHit.set(true); destroyProc(proc)
        }
        return try {
            val input = proc.javaClass.getMethod("getInputStream")
                .invoke(proc) as? InputStream
            val err = runCatching {
                proc.javaClass.getMethod("getErrorStream").invoke(proc)
                    as? InputStream
            }.getOrNull()
            // stdout/stderr 各一线程限长排空：无换行无限长行
            // 不进内存，超限丢弃但继续读，管道不塞满
            val sink = CappedTextSink()
            fun drain(stream: InputStream?, label: String) =
                AppExecutors.newDaemonThread(
                    "ap2-shizuku-" + label) {
                    sink.drain(stream)
                }.apply { start() }
            val reader = drain(input, "stdout")
            val errReader = drain(err, "stderr")
            val finished = waitExit(proc, timeoutSec)
            if (stopHit.get()) {
                val stopped = destroyAndVerify(proc)
                return false to if (stopped)
                    "已停止（命令可能已部分执行）"
                else "已发停止但没确认停下，命令可能还在跑或已部分执行"
            }
            if (!finished) {
                val stopped = destroyAndVerify(proc)
                return false to if (stopped)
                    "Shizuku 命令超时，已停（命令可能已部分执行）"
                else "Shizuku 命令超时，已发停止但没确认停下，" +
                    "命令可能还在跑或已部分执行"
            }
            reader.join(ShellTimeouts.READER_JOIN_SHORT_MS)
            errReader.join(ShellTimeouts.READER_JOIN_ERR_MS)
            // 读线程没收尾：输出尾巴可能丢了，明说不完整，
            // 失败字样可能正在尾巴里，不能只看退出码报成功
            val tailLost = reader.isAlive || errReader.isAlive
            val code = runCatching {
                proc.javaClass.getMethod("exitValue").invoke(proc) as? Int ?: -1
            }.getOrDefault(-1)
            // 与根通道同口径头尾保留（formatShellOutput
            // 8000 字头6000尾2000）：原只留前 2000 字，
            // 报错/结论在尾巴全丢，模型只能瞎猜重跑
            var text = formatShellOutput(
                sink.text().trim(), sink.truncated,
                sink.totalBytes)
            if (tailLost) text += (if (text.isEmpty()) "" else "\n") +
                "…（输出没读全，尾巴可能丢失）"
            val result = (code == 0 && !tailLost) to text.ifBlank {
                if (code == 0) "命令已结束（退出码 0），无输出"
                else "执行失败，退出码 $code"
            }
            // am/pm/settings/input 失败也退 0：输出显示失败就改判
            checkedShellResult(cmd, result)
        } catch (_: Exception) {
            false to "Shizuku 执行失败，未完成"
        } finally { unregisterStop() }
    }
}
