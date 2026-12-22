package com.xlm.aperiolite

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 清单普通权限回归锁：这些 API 漏声明不编译报错、真机才出事。
 * USE_BIOMETRIC 漏了 SecretGate 点「显示」直接 SecurityException
 * 崩（2026-12-21 19:19 实崩）；其余同类被 runCatching 吞成
 * 静默失败（WiFi 读不到/扬声器切不动/提醒不震）。
 */
class ManifestPermissionTest {
    private fun manifest(): String {
        val f = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"))
            .firstOrNull { it.isFile }
            ?: error("AndroidManifest.xml not found from " +
                File(".").absolutePath)
        return f.readText()
    }

    @Test fun normalPermissionsDeclared() {
        val m = manifest()
        for (perm in listOf(
            "android.permission.USE_BIOMETRIC",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "android.permission.VIBRATE",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.WRITE_SETTINGS",
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            "android.permission.ACCESS_NOTIFICATION_POLICY")) {
            assertTrue("清单漏声明 $perm", perm in m)
        }
    }

    @Test fun bluetoothScanNeverForLocation() {
        // 漏 neverForLocation 扫描会被系统按定位用途管，
        // 没定位权限扫不到设备；锁住声明别被顺手删掉
        assertTrue("BLUETOOTH_SCAN 必须带 neverForLocation",
            "neverForLocation" in manifest())
    }
}
