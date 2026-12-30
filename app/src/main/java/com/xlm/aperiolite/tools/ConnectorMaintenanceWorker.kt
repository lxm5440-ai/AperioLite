package com.xlm.aperiolite.tools

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.data.Store
import java.util.concurrent.TimeUnit

/**
 * Maintains saved external connections without waiting for a user to open a
 * connector or invoke a tool. Only read-only identity/profile endpoints are
 * used; no user content is read or modified.
 */
internal class ConnectorMaintenanceWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        val ctx = applicationContext
        val store = Store(ctx)
        var transientFailure = false

        if (store.accountConfigured("github")) {
            runCatching {
                val status = GithubConnector.verifyConnection(ctx)
                Store.putStringSync(ctx, KEY_GITHUB_OK, status.ok.toString())
                Store.putStringSync(ctx, KEY_GITHUB_CHECKED_AT, status.checkedAtMs.toString())
                Store.putStringSync(ctx, KEY_GITHUB_ERROR, status.error.take(240))
                if (!status.ok && isTransient(status.error)) transientFailure = true
            }.onFailure {
                transientFailure = true
                AppLog.swallowed("ConnectorMaintenanceGitHub", it)
                Store.putStringSync(ctx, KEY_GITHUB_OK, "false")
                Store.putStringSync(ctx, KEY_GITHUB_CHECKED_AT, System.currentTimeMillis().toString())
                Store.putStringSync(ctx, KEY_GITHUB_ERROR, "后台连接检查暂时失败")
            }
        }

        val gmail = MailConnectorFacade.status(ctx, MailConnectorFacade.Provider.GMAIL)
        if (gmail.clientConfigured &&
            gmail.state !in setOf(
                MailConnectorFacade.HealthState.NEEDS_CLIENT_CONFIG,
                MailConnectorFacade.HealthState.NEEDS_SIGN_IN,
                MailConnectorFacade.HealthState.TOKEN_UNREADABLE
            )
        ) {
            runCatching {
                val result = MailConnectorFacade.checkConnection(ctx, MailConnectorFacade.Provider.GMAIL)
                if (!result.ok && isTransient(result.text)) transientFailure = true
            }.onFailure {
                transientFailure = true
                AppLog.swallowed("ConnectorMaintenanceGmail", it)
            }
        }

        // Outlook uses a conventional OAuth refresh token rather than Google's
        // Play-services silent authorization. Renew it before expiry as part of
        // the same background maintenance cycle; do not require opening its page.
        val outlook = MailConnectorFacade.status(ctx, MailConnectorFacade.Provider.OUTLOOK)
        val outlookNeedsRefresh = outlook.clientConfigured &&
            outlook.expiresAtMs > 0L &&
            outlook.expiresAtMs <= System.currentTimeMillis() + 30L * 60L * 1000L
        if (outlookNeedsRefresh || outlook.state == MailConnectorFacade.HealthState.EXPIRED) {
            runCatching {
                val result = MailConnectorFacade.refreshAccessToken(
                    ctx, MailConnectorFacade.Provider.OUTLOOK
                )
                if (!result.first && isTransient(result.second)) transientFailure = true
            }.onFailure {
                transientFailure = true
                AppLog.swallowed("ConnectorMaintenanceOutlook", it)
            }
        } else if (
            outlook.clientConfigured &&
            outlook.state == MailConnectorFacade.HealthState.CONNECTED &&
            (outlook.onlineCheckedAtMs <= 0L ||
                System.currentTimeMillis() - outlook.onlineCheckedAtMs >= 6L * 60L * 60L * 1000L)
        ) {
            // Periodically verify the actual Graph mailbox permission, not just
            // the local token expiry timestamp. The request reads at most one ID.
            runCatching {
                val result = MailConnectorFacade.checkConnection(
                    ctx, MailConnectorFacade.Provider.OUTLOOK
                )
                if (!result.ok && isTransient(result.text)) transientFailure = true
            }.onFailure {
                transientFailure = true
                AppLog.swallowed("ConnectorMaintenanceOutlookHealth", it)
            }
        }

        // A failed check is never recorded as connected. WorkManager retries
        // transient failures with backoff; permanent authorization failures
        // remain visible and are retried on the next periodic maintenance run.
        return if (transientFailure) Result.retry() else Result.success()
    }

    private fun isTransient(message: String): Boolean {
        val value = message.lowercase()
        return listOf(
            "网络", "timeout", "timed out", "连接失败", "http 429",
            "http 500", "http 502", "http 503", "http 504",
            "temporarily", "暂时异常", "请求过于频繁",
            "unable to resolve host", "unknownhost", "failed to connect",
            "connection reset", "connection refused", "network is unreachable",
            "sockettimeout", "socket timed out", "i/o error",
            "unexpected end of stream", "temporarily unavailable"
        ).any { value.contains(it) }
    }

    companion object {
        private const val UNIQUE_PERIODIC = "ap-connector-maintenance-periodic"
        private const val UNIQUE_STARTUP = "ap-connector-maintenance-startup"
        const val KEY_GITHUB_OK = "connector_github_health_ok"
        const val KEY_GITHUB_CHECKED_AT = "connector_github_health_checked_at"
        const val KEY_GITHUB_ERROR = "connector_github_health_error"

        /** Idempotent: one immediate check plus a 30-minute network-aware cadence. */
        fun schedule(context: Context) {
            val app = context.applicationContext
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val immediate = OneTimeWorkRequestBuilder<ConnectorMaintenanceWorker>()
                .setConstraints(constraints)
                .build()
            val periodic = PeriodicWorkRequestBuilder<ConnectorMaintenanceWorker>(
                30, TimeUnit.MINUTES
            ).setConstraints(constraints).build()

            WorkManager.getInstance(app).apply {
                enqueueUniqueWork(UNIQUE_STARTUP, ExistingWorkPolicy.KEEP, immediate)
                enqueueUniquePeriodicWork(
                    UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic
                )
            }
        }
    }
}
