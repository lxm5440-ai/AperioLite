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
        return try {
            val input = proc.javaClass.getMethod("getInputStream")
                .invoke(proc) as? InputStream ?: return false to null
            var bytes: ByteArray? = null
            val reader = Thread {
                bytes = runCatching {
                    readCapped(input, 16 * 1024 * 1024)
                }.getOrNull()
            }.apply { isDaemon = true; start() }
            Thread {
                runCatching {
                    val err = proc.javaClass.getMethod("getErrorStream")
                        .invoke(proc) as? InputStream
                    val buf = ByteArray(8192)
                    while (err != null && err.read(buf) >= 0) { }
                }
            }.apply { isDaemon = true; start() }
            val waitFor = proc.javaClass.methods.firstOrNull {
                it.name == "waitFor" && it.parameterCount == 2
            }
            val finished = if (waitFor != null) {
                waitFor.invoke(proc, timeoutSec, TimeUnit.SECONDS) as? Boolean ?: false
            } else {
                reader.join(timeoutSec * 1000); !reader.isAlive
            }
            if (!finished) {
                runCatching { proc.javaClass.getMethod("destroy").invoke(proc) }
                false to null
            } else {
                reader.join(ShellTimeouts.READER_JOIN_MS)
                val code = runCatching {
                    proc.javaClass.getMethod("exitValue").invoke(proc) as? Int ?: -1
                }.getOrDefault(-1)
                if (code == 0) true to bytes else false to null
            }
        } catch (_: Exception) { false to null }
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
        return try {
            val input = proc.javaClass.getMethod("getInputStream")
                .invoke(proc) as? InputStream
            val err = runCatching {
                proc.javaClass.getMethod("getErrorStream").invoke(proc)
                    as? InputStream
            }.getOrNull()
            val out = StringBuilder()
            // stdout/stderr 各一线程:stderr 塞满管道时不死等超时
            fun drain(stream: InputStream?) = Thread {
                runCatching {
                    stream?.bufferedReader()?.forEachLine {
                        synchronized(out) {
                            if (out.length < 4000) out.append(it).append('\n')
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val reader = drain(input)
            val errReader = drain(err)
            val waitFor = proc.javaClass.methods.firstOrNull {
                it.name == "waitFor" && it.parameterCount == 2
            }
            val finished = if (waitFor != null) {
                waitFor.invoke(proc, timeoutSec, TimeUnit.SECONDS) as? Boolean
                    ?: false
            } else {
                reader.join(timeoutSec * 1000)
                !reader.isAlive
            }
            if (!finished) {
                runCatching { proc.javaClass.getMethod("destroy").invoke(proc) }
                return false to "Shizuku 命令超时，已停"
            }
            reader.join(ShellTimeouts.READER_JOIN_SHORT_MS)
            errReader.join(ShellTimeouts.READER_JOIN_ERR_MS)
            val code = runCatching {
                proc.javaClass.getMethod("exitValue").invoke(proc) as? Int ?: -1
            }.getOrDefault(-1)
            (code == 0) to out.toString().trim().ifBlank {
                if (code == 0) "已执行，无输出" else "执行失败，退出码 $code"
            }
        } catch (_: Exception) {
            false to "Shizuku 执行失败，未完成"
        }
    }
}
