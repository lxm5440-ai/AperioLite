package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Self-contained Tailscale / tsnet bridge for AP's standalone MCP server (127.0.0.1:18790).
 *
 * Design goals:
 * - Zero dependency on Agent-VScreen code or NodeServer port 8765.
 * - Pluggable [Backend]: drop in a gomobile/JNI `tsnet` .aar and call [registerBackend].
 * - Honest state machine: never reports [Phase.CONNECTED] unless a real public HTTPS URL
 *   is confirmed. Failures record the exact reason and retry with bounded exponential backoff.
 * - Closing stops both retries and the backend listener so public access is revoked immediately.
 */
object MuseMcpTsnetBridge {

    enum class Phase {
        OFF,
        STARTING,
        AUTH_REQUIRED,
        CONNECTED,
        RETRYING,
        FAILED
    }

    data class TunnelState(
        val phase: Phase = Phase.OFF,
        val publicBaseUrl: String = "",
        val authUrl: String = "",
        val reason: String = "",
        val attempt: Int = 0,
        val maxAttempts: Int = MAX_ATTEMPTS
    ) {
        val mcpUrl: String get() = MuseMcpTunnel.mcpUrlFor(publicBaseUrl)
        val isPublicReady: Boolean get() = phase == Phase.CONNECTED && mcpUrl.isNotBlank()
    }

    /** Contract for an embedded Tailscale/tsnet backend (e.g., gomobile AAR or native daemon). */
    interface Backend {
        data class StartResult(
            val ok: Boolean,
            val publicBaseUrl: String = "",
            val authUrl: String = "",
            val error: String = ""
        )

        /** Starts Funnel forwarding ONLY to 127.0.0.1:[localPort]. */
        fun start(localPort: Int, hostname: String, stateDir: File): StartResult

        /** Stops the node and tears down its public Funnel listener immediately. */
        fun stop()
    }

    const val DEFAULT_HOSTNAME = "aperio-mcp"
    const val MAX_RETRIES = 5
    const val MAX_ATTEMPTS = MAX_RETRIES + 1
    private val BACKOFF_SECONDS = longArrayOf(2L, 4L, 8L, 16L, 30L)

    private val lock = Any()
    private val scheduler = AppExecutors.newScheduled("ap-muse-tsnet-retry")
    @Volatile private var backend: Backend? = null
    @Volatile private var state: TunnelState = TunnelState()
    @Volatile private var onStateChanged: ((TunnelState) -> Unit)? = null
    @Volatile private var retryTask: ScheduledFuture<*>? = null
    private val generation = AtomicInteger(0)

    fun registerBackend(impl: Backend?) {
        synchronized(lock) { backend = impl }
    }

    fun hasBackend(): Boolean = backend != null

    fun setStateListener(listener: ((TunnelState) -> Unit)?) {
        onStateChanged = listener
    }

    fun currentState(): TunnelState = state

    internal fun backoffSecondsForAttempt(attemptIndex: Int): Long {
        if (attemptIndex < 0) return BACKOFF_SECONDS.first()
        return BACKOFF_SECONDS[attemptIndex.coerceAtMost(BACKOFF_SECONDS.lastIndex)]
    }

    fun start(ctx: Context, localPort: Int = MuseMcpServer.PORT): TunnelState {
        val app = ctx.applicationContext
        val gen = generation.incrementAndGet()
        cancelRetry()
        val impl = backend
        if (impl == null) {
            val savedBase = MuseMcpTunnel.normalizePublicBaseUrl(MuseMcpTunnel.loadPublicUrl(app))
            val validSaved = savedBase.isNotBlank() && MuseMcpTunnel.validatePublicUrl(savedBase) == null
            val next = if (validSaved && MuseMcpTunnel.probePublicReachability(savedBase)) {
                TunnelState(
                    phase = Phase.CONNECTED,
                    publicBaseUrl = savedBase,
                    reason = "外部 HTTPS 隧道连通正常（未内置 tsnet 内核，使用已配置地址）"
                )
            } else {
                TunnelState(
                    phase = Phase.FAILED,
                    publicBaseUrl = if (validSaved) savedBase else "",
                    reason = "当前安装包未内置 Tailscale/tsnet 二进制，无法自动生成 ts.net 地址；请集成 tsnet 后端或在宿主执行隧道命令后回填 HTTPS 地址"
                )
            }
            return updateState(next)
        }
        updateState(TunnelState(phase = Phase.STARTING, reason = "正在拉起内置 Tailscale Funnel…", attempt = 1))
        AppExecutors.launch("ap-muse-tsnet-start") {
            attemptStart(app, impl, localPort, gen, attempt = 1)
        }
        return state
    }

    private fun attemptStart(
        ctx: Context,
        impl: Backend,
        localPort: Int,
        gen: Int,
        attempt: Int
    ) {
        if (gen != generation.get() || !MuseMcpTokenStore.state(ctx).enabled) return
        val stateDir = File(ctx.noBackupFilesDir, "ap_muse_tsnet").apply { mkdirs() }
        val res = try {
            impl.start(localPort, DEFAULT_HOSTNAME, stateDir)
        } catch (e: Exception) {
            AppLog.swallowed("MuseMcpTsnetBridge.start", e)
            Backend.StartResult(false, error = e.message ?: e.javaClass.simpleName)
        }
        if (gen != generation.get()) {
            try {
                impl.stop()
            } catch (e: Exception) {
                AppLog.swallowed("MuseMcpTsnetBridge.stopStaleGeneration", e)
            }
            return
        }
        when {
            res.ok && res.publicBaseUrl.isNotBlank() &&
                MuseMcpTunnel.validatePublicUrl(res.publicBaseUrl) == null -> {
                val base = MuseMcpTunnel.normalizePublicBaseUrl(res.publicBaseUrl)
                MuseMcpTunnel.savePublicUrl(ctx, base)
                updateState(
                    TunnelState(
                        phase = Phase.CONNECTED,
                        publicBaseUrl = base,
                        reason = "内置 Tailscale Funnel 已就绪",
                        attempt = attempt
                    )
                )
            }
            res.authUrl.isNotBlank() -> {
                updateState(
                    TunnelState(
                        phase = Phase.AUTH_REQUIRED,
                        authUrl = res.authUrl.trim(),
                        reason = res.error.ifBlank { "请在浏览器打开授权链接完成 Tailscale 登录" },
                        attempt = attempt
                    )
                )
            }
            else -> {
                val reason = res.error.ifBlank {
                    if (res.publicBaseUrl.isNotBlank()) {
                        MuseMcpTunnel.validatePublicUrl(res.publicBaseUrl).orEmpty()
                    } else {
                        "未能获取公网 HTTPS 地址"
                    }
                }
                if (attempt < MAX_ATTEMPTS) {
                    val delaySec = backoffSecondsForAttempt(attempt - 1)
                    updateState(
                        TunnelState(
                            phase = Phase.RETRYING,
                            reason = "开启失败：$reason（${delaySec} 秒后自动第 ${attempt}/$MAX_RETRIES 次重试）",
                            attempt = attempt
                        )
                    )
                    synchronized(lock) {
                        if (gen == generation.get()) {
                            retryTask = scheduler.schedule(
                                { attemptStart(ctx, impl, localPort, gen, attempt + 1) },
                                delaySec,
                                TimeUnit.SECONDS
                            )
                        }
                    }
                } else {
                    runCatching { impl.stop() }
                        .onFailure { AppLog.swallowed("MuseMcpTsnetBridge.stopAfterFailure", it) }
                    updateState(
                        TunnelState(
                            phase = Phase.FAILED,
                            reason = "初始尝试后已重试 $MAX_RETRIES 次，停止自动重试：$reason",
                            attempt = attempt
                        )
                    )
                }
            }
        }
    }

    fun stop() {
        generation.incrementAndGet()
        cancelRetry()
        val impl = synchronized(lock) { backend }
        if (impl != null) {
            runCatching { impl.stop() }.onFailure { AppLog.swallowed("MuseMcpTsnetBridge.stop", it) }
        }
        updateState(TunnelState(phase = Phase.OFF, reason = "已关闭，公网入口已失效"))
    }

    private fun cancelRetry() {
        synchronized(lock) {
            retryTask?.cancel(true)
            retryTask = null
        }
    }

    private fun updateState(next: TunnelState): TunnelState {
        state = next
        runCatching { onStateChanged?.invoke(next) }
            .onFailure { AppLog.swallowed("MuseMcpTsnetBridge.listener", it) }
        return next
    }
}
