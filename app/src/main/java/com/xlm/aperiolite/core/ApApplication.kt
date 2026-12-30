package com.xlm.aperiolite.core

import android.app.Application
import android.content.Context

/**
 * 应用入口（2026-12-23 崩溃类攒批新增）：以前没有
 * Application 类，CrashLog 只在 MainActivity.onCreate 装——
 * 底部助手窗/唤醒/无障碍/通知监听先把进程拉起来时，
 * 崩溃既没日志留底、系统弹「意外停止」也无从查起。
 * 这里只做一件事：每个进程一启动就装 CrashLog
 * （attachBaseContext 最早，ContentProvider 初始化前），
 * 不在这里做重活，冷启动不添负担。主界面那处 install
 * 保留（幂等），双保险。
 */
class ApApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        ServiceGuard.installCrashLog(base)
    }

    override fun onCreate() {
        super.onCreate()
        ServiceGuard.installCrashLog(this)
        // Schedule connector health/renewal independently of opening the connector screen.
        if (android.app.Application.getProcessName() == packageName) {
            runCatching {
                com.xlm.aperiolite.tools.MuseMcpTsnetBridge.registerBackend(
                    com.xlm.aperiolite.tools.ApTsnetBackend()
                )
            }.onFailure { AppLog.swallowed("ApTsnetBackendRegister", it) }
            runCatching {
                com.xlm.aperiolite.tools.ConnectorMaintenanceWorker.schedule(this)
            }.onFailure { AppLog.swallowed("ConnectorMaintenanceSchedule", it) }
        }
        runCatching {
            ContextFactEngine.attachPersistence(
                java.io.File(filesDir, "context_facts_v1.json")
            )
        }.onFailure { AppLog.swallowed("ContextFactEngine", it) }
    }
}
