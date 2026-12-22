package com.xlm.aperiolite

import com.xlm.aperiolite.device.BluetoothLogic
import com.xlm.aperiolite.device.BtAction
import com.xlm.aperiolite.device.BtConnEvent
import com.xlm.aperiolite.device.BtConnState
import com.xlm.aperiolite.device.BtDeviceInfo
import com.xlm.aperiolite.device.BtFailReason
import com.xlm.aperiolite.device.BtIntent
import com.xlm.aperiolite.device.BtPermissionState
import com.xlm.aperiolite.device.BtTargetMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 蓝牙纯逻辑回归：去重排序/权限判定/状态机/超时/自然说法。
 * 真扫描真连接要真机验，这里只锁逻辑不回归。
 */
class BluetoothHubTest {

    private fun dev(
        addr: String, name: String = "", rssi: Int? = null,
        bonded: Boolean = false, connected: Boolean = false
    ) = BtDeviceInfo(addr, name, rssi, bonded, connected)

    /* ---------- 去重排序 ---------- */

    @Test fun dedupeKeepsStrongestAndMergesFlags() {
        val out = BluetoothLogic.dedupeAndSort(listOf(
            dev("aa:bb:cc:dd:ee:01", "", -90),
            dev("AA:BB:CC:DD:EE:01", "小米耳机", -50, bonded = true),
            dev("AA:BB:CC:DD:EE:01", "", -70)))
        assertEquals(1, out.size)
        assertEquals("AA:BB:CC:DD:EE:01", out[0].address)
        assertEquals("小米耳机", out[0].name)
        assertEquals(-50, out[0].rssi)
        assertTrue(out[0].bonded)
    }

    @Test fun dedupeDropsBlankAddress() {
        val out = BluetoothLogic.dedupeAndSort(listOf(
            dev("", "无地址", -40), dev("  ", "空地址", -40),
            dev("AA:BB:CC:DD:EE:02", "手表", -60)))
        assertEquals(1, out.size)
        assertEquals("手表", out[0].name)
    }

    @Test fun sortBondedFirstThenSignalStrongFirst() {
        val out = BluetoothLogic.dedupeAndSort(listOf(
            dev("AA:00:00:00:00:01", "未配对强", -40),
            dev("AA:00:00:00:00:02", "已配对弱", -80, bonded = true),
            dev("AA:00:00:00:00:03", "未配对中", -60),
            dev("AA:00:00:00:00:04", "已配对强", -50, bonded = true)))
        assertEquals(
            listOf("已配对强", "已配对弱", "未配对强", "未配对中"),
            out.map { it.name })
    }

    @Test fun sortNoSignalLast() {
        val out = BluetoothLogic.dedupeAndSort(listOf(
            dev("AA:00:00:00:00:01", "没信号", null),
            dev("AA:00:00:00:00:02", "弱信号", -95)))
        assertEquals(listOf("弱信号", "没信号"), out.map { it.name })
    }

    /* ---------- 权限判定 ---------- */

    @Test fun scanOnAndroid12NeedsScanAndConnect() {
        assertEquals(
            listOf(BluetoothLogic.PERM_SCAN, BluetoothLogic.PERM_CONNECT),
            BluetoothLogic.requiredPermissions(31, BtAction.SCAN))
        val missing = BluetoothLogic.permissionState(
            34, setOf(BluetoothLogic.PERM_CONNECT), BtAction.SCAN)
        assertEquals(
            BtPermissionState.Missing(listOf(BluetoothLogic.PERM_SCAN)),
            missing)
        assertEquals(BtPermissionState.Granted,
            BluetoothLogic.permissionState(34,
                setOf(BluetoothLogic.PERM_SCAN,
                    BluetoothLogic.PERM_CONNECT), BtAction.SCAN))
    }

    @Test fun connectAndListOnAndroid12NeedConnectOnly() {
        assertEquals(BtPermissionState.Granted,
            BluetoothLogic.permissionState(31,
                setOf(BluetoothLogic.PERM_CONNECT), BtAction.CONNECT))
        assertEquals(
            BtPermissionState.Missing(
                listOf(BluetoothLogic.PERM_CONNECT)),
            BluetoothLogic.permissionState(31,
                setOf(BluetoothLogic.PERM_SCAN), BtAction.LIST_BONDED))
    }

    @Test fun oldAndroidScanNeedsLocationConnectNeedsNothing() {
        assertEquals(
            BtPermissionState.Missing(
                listOf(BluetoothLogic.PERM_FINE_LOCATION)),
            BluetoothLogic.permissionState(30, emptySet(), BtAction.SCAN))
        assertEquals(BtPermissionState.Granted,
            BluetoothLogic.permissionState(30, emptySet(), BtAction.CONNECT))
        assertEquals(BtPermissionState.Granted,
            BluetoothLogic.permissionState(28,
                setOf(BluetoothLogic.PERM_FINE_LOCATION), BtAction.SCAN))
    }

    /* ---------- 超时 ---------- */

    @Test fun scanTimeoutClamped() {
        assertEquals(15_000L, BluetoothLogic.clampScanTimeout(null))
        assertEquals(3_000L, BluetoothLogic.clampScanTimeout(1_000L))
        assertEquals(30_000L, BluetoothLogic.clampScanTimeout(99_999L))
        assertEquals(10_000L, BluetoothLogic.clampScanTimeout(10_000L))
    }

    @Test fun shouldStopScanAtTimeoutOnly() {
        assertFalse(BluetoothLogic.shouldStopScan(0, 14_999, 15_000))
        assertTrue(BluetoothLogic.shouldStopScan(0, 15_000, 15_000))
        assertTrue(BluetoothLogic.shouldStopScan(1_000, 20_000, 15_000))
        // 时钟回拨不误停
        assertFalse(BluetoothLogic.shouldStopScan(10_000, 5_000, 15_000))
        assertEquals(10_000L,
            BluetoothLogic.scanRemainingMs(0, 5_000, 15_000))
        assertEquals(0L, BluetoothLogic.scanRemainingMs(0, 99_000, 15_000))
    }

    /* ---------- 连接状态机 ---------- */

    @Test fun stateMachineHappyPath() {
        val connecting = BluetoothLogic.transition(BtConnState.Idle,
            BtConnEvent.Start("AA:01", "小米耳机", 1_000))
        assertEquals(BtConnState.Connecting("AA:01", "小米耳机", 1_000),
            connecting)
        assertEquals(BtConnState.Connected("AA:01", "小米耳机"),
            BluetoothLogic.transition(connecting, BtConnEvent.Succeeded))
    }

    @Test fun stateMachineIllegalTransitionsStay() {
        // 没在连接就报成功不认，不凭空变已连
        assertEquals(BtConnState.Idle, BluetoothLogic.transition(
            BtConnState.Idle, BtConnEvent.Succeeded))
        assertEquals(BtConnState.Idle, BluetoothLogic.transition(
            BtConnState.Idle,
            BtConnEvent.Failed(BtFailReason.TIMEOUT)))
    }

    @Test fun stateMachineConnectTimeoutByTick() {
        val connecting = BtConnState.Connecting("AA:01", "耳机", 0)
        assertEquals(connecting, BluetoothLogic.transition(
            connecting, BtConnEvent.Tick(19_999)))
        val failed = BluetoothLogic.transition(
            connecting, BtConnEvent.Tick(20_000))
        assertEquals(
            BtConnState.Failed("AA:01", "耳机", BtFailReason.TIMEOUT),
            failed)
        assertTrue(BluetoothLogic.stateText(failed).contains("再连一次"))
    }

    @Test fun stateMachineDisconnected() {
        assertEquals(BtConnState.Idle, BluetoothLogic.transition(
            BtConnState.Connected("AA:01", "耳机"),
            BtConnEvent.Disconnected))
        assertEquals(
            BtConnState.Failed("AA:01", "耳机",
                BtFailReason.DISCONNECTED),
            BluetoothLogic.transition(
                BtConnState.Connecting("AA:01", "耳机", 0),
                BtConnEvent.Disconnected))
    }

    @Test fun failReasonTextSaysWayOut() {
        assertTrue(BluetoothLogic.failReasonText(
            BtFailReason.PAIR_REJECTED, "耳机").contains("配对模式"))
        assertTrue(BluetoothLogic.failReasonText(
            BtFailReason.NO_PERMISSION, "耳机").contains("附近的设备"))
        assertTrue(BluetoothLogic.failReasonText(
            BtFailReason.BLUETOOTH_OFF, "耳机").contains("打开蓝牙"))
        assertTrue(BluetoothLogic.failReasonText(
            BtFailReason.NOT_FOUND, "耳机").contains("扫蓝牙"))
    }

    /* ---------- 自然说法 ---------- */

    @Test fun parseScanSayings() {
        for (s in listOf("扫蓝牙", "扫描蓝牙", "扫一下蓝牙",
            "附近有哪些蓝牙设备", "帮我搜蓝牙", "请扫描蓝牙")) {
            assertEquals(s, BtIntent.Scan, BluetoothLogic.parseIntent(s))
        }
    }

    @Test fun parseConnectSayings() {
        assertEquals(BtIntent.Connect("耳机"),
            BluetoothLogic.parseIntent("连接蓝牙耳机"))
        assertEquals(BtIntent.Connect(""),
            BluetoothLogic.parseIntent("连接蓝牙"))
        assertEquals(BtIntent.Connect("小米耳机"),
            BluetoothLogic.parseIntent("连接蓝牙 小米耳机"))
        assertEquals(BtIntent.Connect("耳机"),
            BluetoothLogic.parseIntent("帮我连一下耳机"))
        assertEquals(BtIntent.Connect("耳机"),
            BluetoothLogic.parseIntent("把耳机连上"))
        assertEquals(BtIntent.Connect("耳机"),
            BluetoothLogic.parseIntent("配对蓝牙耳机"))
    }

    @Test fun parseQuerySayings() {
        assertEquals(BtIntent.Status,
            BluetoothLogic.parseIntent("耳机连上了吗"))
        assertEquals(BtIntent.Status,
            BluetoothLogic.parseIntent("蓝牙状态"))
        // 问状态不误认成连接命令（目标只剩语气词）
        assertEquals(BtIntent.Status,
            BluetoothLogic.parseIntent("蓝牙连着吗"))
        assertEquals(BtIntent.Status,
            BluetoothLogic.parseIntent("耳机连接了吗"))
        assertEquals(BtIntent.Status,
            BluetoothLogic.parseIntent("蓝牙连上了没"))
        assertEquals(BtIntent.ListBonded,
            BluetoothLogic.parseIntent("蓝牙配对了哪些"))
        assertEquals(BtIntent.ListBonded,
            BluetoothLogic.parseIntent("蓝牙配对"))
    }

    @Test fun parseQuestionDoesNotTriggerAction() {
        for (s in listOf("连接蓝牙耳机吗", "蓝牙耳机怎么连接",
            "能不能连接蓝牙耳机", "扫蓝牙有什么用",
            "蓝牙耳机连不上", "为什么扫不到蓝牙")) {
            assertEquals(s, BtIntent.None,
                BluetoothLogic.parseIntent(s))
        }
    }

    @Test fun parseRequestQuestionStillWorks() {
        assertEquals(BtIntent.Scan,
            BluetoothLogic.parseIntent("能不能帮我扫蓝牙"))
        assertEquals(BtIntent.Connect("耳机"),
            BluetoothLogic.parseIntent("可以连接蓝牙耳机吗"))
    }

    @Test fun parseNegationAndOtherToolsNotStolen() {
        for (s in listOf("不要扫蓝牙", "别连接蓝牙耳机",
            "打开蓝牙", "关闭蓝牙", "打开蓝牙设置",
            "连接WiFi", "连接电脑")) {
            assertEquals(s, BtIntent.None,
                BluetoothLogic.parseIntent(s))
        }
    }

    /* ---------- 找目标设备 ---------- */

    @Test fun matchTargetByNameAndAddress() {
        val devices = listOf(
            dev("AA:BB:CC:DD:EE:01", "小米耳机", -50, bonded = true),
            dev("AA:BB:CC:DD:EE:02", "华为手表", -60, bonded = true))
        val byName = BluetoothLogic.matchTarget(devices, "小米")
        assertTrue(byName is BtTargetMatch.Found &&
            byName.device.name == "小米耳机")
        val byAddr = BluetoothLogic.matchTarget(
            devices, "aa:bb:cc:dd:ee:02")
        assertTrue(byAddr is BtTargetMatch.Found &&
            byAddr.device.name == "华为手表")
        assertEquals(BtTargetMatch.NotFound,
            BluetoothLogic.matchTarget(devices, "索尼"))
    }

    @Test fun matchTargetGenericEarphone() {
        val devices = listOf(
            dev("AA:01", "华为手表", -60, bonded = true),
            dev("AA:02", "小米耳机", -50, bonded = true))
        val m = BluetoothLogic.matchTarget(devices, "耳机")
        assertTrue(m is BtTargetMatch.Found && m.device.name == "小米耳机")
    }

    @Test fun matchTargetAmbiguousDoesNotGuess() {
        val two = listOf(
            dev("AA:01", "小米耳机", -50),
            dev("AA:02", "索尼耳机", -55))
        val m = BluetoothLogic.matchTarget(two, "耳机")
        assertTrue(m is BtTargetMatch.Ambiguous &&
            m.candidates.size == 2)
        // 只有一个已配对就连它（已配对优先）
        val oneBonded = listOf(
            dev("AA:01", "小米耳机", -50, bonded = true),
            dev("AA:02", "索尼耳机", -55))
        val m2 = BluetoothLogic.matchTarget(oneBonded, "耳机")
        assertTrue(m2 is BtTargetMatch.Found &&
            m2.device.name == "小米耳机")
    }

    @Test fun matchTargetBlankUsesBonded() {
        assertEquals(BtTargetMatch.NotFound, BluetoothLogic.matchTarget(
            listOf(dev("AA:01", "小米耳机", -50)), ""))
        val one = BluetoothLogic.matchTarget(listOf(
            dev("AA:01", "小米耳机", -50, bonded = true),
            dev("AA:02", "索尼耳机", -55)), "")
        assertTrue(one is BtTargetMatch.Found &&
            one.device.name == "小米耳机")
        val many = BluetoothLogic.matchTarget(listOf(
            dev("AA:01", "小米耳机", -50, bonded = true),
            dev("AA:02", "华为手表", -55, bonded = true)), "")
        assertTrue(many is BtTargetMatch.Ambiguous)
    }

    /* ---------- 文案 ---------- */

    @Test fun guidanceTextsSayWayOut() {
        assertTrue(BluetoothLogic.permissionMissingText(
            listOf(BluetoothLogic.PERM_SCAN)).contains("附近的设备"))
        assertTrue(BluetoothLogic.permissionMissingText(
            listOf(BluetoothLogic.PERM_FINE_LOCATION))
            .contains("位置信息"))
        assertTrue(BluetoothLogic.bluetoothOffText(true)
            .contains("还没执行"))
        assertTrue(BluetoothLogic.scanEmptyText(15_000)
            .contains("配对模式"))
    }

    @Test fun formatDevicesTagsAndSignal() {
        val text = BluetoothLogic.formatDevices(listOf(
            dev("AA:01", "小米耳机", -45, bonded = true),
            dev("AA:02", "", -90)), "扫到附近蓝牙")
        assertTrue(text.contains("共 2 台"))
        assertTrue(text.contains("已配对"))
        assertTrue(text.contains("信号很强"))
        assertTrue(text.contains("未知设备"))
        assertEquals("信号不错", BluetoothLogic.signalText(-65))
        assertEquals("", BluetoothLogic.signalText(null))
    }
}
