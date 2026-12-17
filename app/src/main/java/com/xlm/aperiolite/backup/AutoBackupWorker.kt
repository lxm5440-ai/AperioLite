package com.xlm.aperiolite.backup

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.xlm.aperiolite.core.MuseRelay
import com.xlm.aperiolite.data.RestoreGate
import com.xlm.aperiolite.data.Store
import java.util.concurrent.TimeUnit

/**
 * 自动备份后台周期任务：以前只在打开应用时检查到期，用户长期不开
 * 应用周期备份就一直不跑。现在 WorkManager 每 12 小时唤醒检查一次，
 * 到期才真备份；打开应用时的检查保留作兜底。本地文件路线要用户
 * 选位置，后台写不了，不自动备份（与界面逻辑一致）。
 */
class AutoBackupWorker(ctx: Context, params: WorkerParameters) :
    Worker(ctx, params) {

    override fun doWork(): Result {
        // 恢复门闩：正在恢复就不自动备份（导出的是半新半旧，
        // 上传还会盖掉云端旧备份）；代次记下，上传前再核对，
        // 期间恢复过就作废这次，下一周期按恢复后的数据再备
        if (RestoreGate.isRestoring) return Result.retry()
        val epoch = RestoreGate.capture()
        val store = Store(applicationContext)
        if (!GithubBackup.isDue(store.cloudLastAt, store.cloudAutoDays))
            return Result.success()
        // 到期但没就绪绝不假成功：状态明说没备、返回 failure
        // （本周期失败，下个周期还会再查），不更新成功时间
        if (store.backupPassword.length < 10) {
            store.cloudLastStatus =
                "自动备份未执行：还没设备份密码（至少 10 位），未备份"
            return Result.failure()
        }
        val route = store.backupTarget.ifEmpty {
            if (MuseRelay.hasPairing(store) ||
                !store.accountConfigured("github")) "muse" else "github"
        }
        val ready = when (route) {
            "muse" -> MuseRelay.isPaired(store)
            "github" -> store.accountConfigured("github")
            else -> false
        }
        if (!ready) {
            store.cloudLastStatus = "自动备份未执行：" + when (route) {
                "muse" -> "Muse 中转还没配对好，未备份"
                "github" -> "GitHub 还没填好令牌，未备份"
                else -> "备份方式是本地文件，后台自动备份不了，未备份"
            }
            return Result.failure()
        }
        if (!RestoreGate.check(epoch)) return Result.retry()
        val r = backupWithFallback(store, route,
            store.exportBackup(), store.backupPassword) {
            RestoreGate.check(epoch)
        }
        // 上传期间恢复过：这次备的是恢复前数据，不记成功时间，
        // 下一周期会按恢复后数据重新备份覆盖
        if (!RestoreGate.check(epoch)) return Result.retry()
        if (r.ok) store.cloudLastAt = System.currentTimeMillis()
        store.cloudLastStatus = "自动备份：" + r.text
        // 失败交给 WorkManager 退避重试，不假装成功
        return if (r.ok) Result.success() else Result.retry()
    }

    companion object {
        private const val NAME = "ap2-auto-backup"

        /**
         * 自动备份三路径降级（后台周期与打开应用检查共用）：
         * 主路线（Muse 中转/GitHub）失败且另一条云路线已配好，
         * 自动改走另一条；本地文件要用户选位置，降级不了不假装。
         * [canContinue] 降级前复查（恢复门闩代次），false 不降级。
         * 结果文案写清主路线失败原因+降级结果。后台线程调用。
         */
        fun backupWithFallback(
            store: Store, route: String, payload: String,
            password: String,
            canContinue: () -> Boolean = { true }
        ): com.xlm.aperiolite.tools.ToolResult {
            fun tryRoute(r: String) = if (r == "muse") {
                MuseRelayBackup(store).backupNow(payload, password)
            } else {
                GithubBackup(
                    { store.accountId("github") },
                    { store.accountSecret("github") },
                    { store.museRelayRepo }
                ).backupNow(payload, password)
            }
            val r = tryRoute(route)
            if (r.ok || !canContinue()) return r
            val alt = if (route == "muse") "github" else "muse"
            val altReady = when (alt) {
                "muse" -> MuseRelay.isPaired(store)
                else -> store.accountConfigured("github")
            }
            if (!altReady) return r
            val r2 = tryRoute(alt)
            return com.xlm.aperiolite.tools.ToolResult(r2.ok,
                (if (route == "muse") "Muse 中转" else "GitHub") +
                    "备份失败（" + r.text + "），已自动改走" +
                    (if (alt == "muse") "Muse 中转" else "GitHub") +
                    "：" + r2.text)
        }

        /** 排期（幂等）：打开应用时调一次，之后系统自己周期唤醒。 */
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<AutoBackupWorker>(
                12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build())
                .build()
            WorkManager.getInstance(ctx.applicationContext)
                .enqueueUniquePeriodicWork(
                    NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }
}
