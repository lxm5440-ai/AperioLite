package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.tools.MailConnectorFacade
import com.xlm.aperiolite.tools.McpManager

/**
 * 统一连接器注册表：将 GitHub、MCP 服务器、Gmail、Outlook
 * 汇总为一致的只读快照，供「账号与连接器」界面、工具调度与诊断统一读取。
 */
object ConnectorRegistry {

    enum class Kind { GITHUB, MCP, GMAIL, OUTLOOK }

    enum class Health { CONNECTED, NEEDS_CONFIG, NEEDS_AUTH, NEEDS_CHECK, DISABLED, ERROR }

    /** A stored GitHub token is configuration, not proof that GitHub still accepts it. */
    internal fun githubHealth(configured: Boolean): Health =
        if (configured) Health.NEEDS_CHECK else Health.NEEDS_CONFIG


    data class Snapshot(
        val id: String,
        val kind: Kind,
        val displayName: String,
        val health: Health,
        val summary: String,
        val toolCount: Int = 0,
        val lastCheckedAtMs: Long = 0L,
        val error: String = ""
    )

    fun snapshots(ctx: Context): List<Snapshot> {
        val out = ArrayList<Snapshot>()
        val store = Store(ctx)

        // GitHub
        val ghConfigured = store.accountConfigured("github")
        val ghId = store.accountId("github")
        out += Snapshot(
            id = "github",
            kind = Kind.GITHUB,
            displayName = "GitHub",
            health = githubHealth(ghConfigured),
            summary = if (ghConfigured) {
                if (ghId.isNotBlank()) "凭据已保存（$ghId）· 待验证连接"
                else "已保存访问令牌 · 待验证连接"
            } else "未连接",
            toolCount = if (ghConfigured) 4 else 0
        )

        // MCP Servers
        McpManager.listServers(ctx).forEach { server ->
            val health = when {
                !server.enabled -> Health.DISABLED
                !server.tokenReadable -> Health.ERROR
                server.lastError.isNotBlank() -> Health.ERROR
                server.lastCheckedAtMs <= 0L -> Health.NEEDS_CHECK
                else -> Health.CONNECTED
            }
            val summary = when {
                !server.enabled -> "已停用"
                !server.tokenReadable -> "令牌无法解密"
                server.lastError.isNotBlank() -> "连接异常"
                server.lastCheckedAtMs <= 0L -> "已启用 · 待验证连接"
                server.lastToolCount > 0 -> "${server.lastToolCount} 个工具"
                else -> "已验证 · 暂无可用工具"
            }
            out += Snapshot(
                id = "mcp:${server.name}",
                kind = Kind.MCP,
                displayName = "MCP · ${server.name}",
                health = health,
                summary = summary,
                toolCount = server.lastToolCount,
                lastCheckedAtMs = server.lastCheckedAtMs,
                error = if (!server.tokenReadable) "令牌无法解密，请重新填写" else server.lastError
            )
        }

        // Gmail & Outlook
        listOf(
            MailConnectorFacade.Provider.GMAIL to Kind.GMAIL,
            MailConnectorFacade.Provider.OUTLOOK to Kind.OUTLOOK
        ).forEach { (provider, kind) ->
            val st = MailConnectorFacade.status(ctx, provider)
            val health = when (st.state) {
                MailConnectorFacade.HealthState.CONNECTED -> Health.CONNECTED
                MailConnectorFacade.HealthState.NEEDS_CLIENT_CONFIG -> Health.NEEDS_CONFIG
                MailConnectorFacade.HealthState.NEEDS_SIGN_IN,
                MailConnectorFacade.HealthState.EXPIRED -> Health.NEEDS_AUTH
                MailConnectorFacade.HealthState.TOKEN_UNREADABLE,
                MailConnectorFacade.HealthState.ERROR -> Health.ERROR
            }
            out += Snapshot(
                id = provider.id,
                kind = kind,
                displayName = provider.displayName,
                health = health,
                summary = st.summary,
                toolCount = MailConnectorFacade.availableToolCount(ctx, provider),
                error = st.lastError
            )
        }

        return out
    }

    fun healthLabel(health: Health): String = when (health) {
        Health.CONNECTED -> "已连接"
        Health.NEEDS_CONFIG -> "待配置"
        Health.NEEDS_AUTH -> "待授权"
        Health.NEEDS_CHECK -> "待验证"
        Health.DISABLED -> "已停用"
        Health.ERROR -> "异常"
    }
}
