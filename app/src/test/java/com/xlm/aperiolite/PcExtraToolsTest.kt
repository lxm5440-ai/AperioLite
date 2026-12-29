package com.xlm.aperiolite

import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.tools.PcControlTools
import com.xlm.aperiolite.tools.parseAlarm
import com.xlm.aperiolite.tools.alarmTarget
import java.util.Calendar
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 手机电脑相互适配：协议 78 种（含内部控制路由），直达工具路由不抢。 */
class PcExtraToolsTest {
    private val tools = PcControlTools.tools()
    private fun routed(text: String) =
        DirectRouter.route(text, tools)?.nameEn

    @Test fun helpAndCapabilities() {
        assertEquals("pc_help", routed("电脑帮助"))
        assertEquals("pc_help", routed("电脑能力清单"))
    }

    @Test fun downloadAndTransfer() {
        assertEquals("pc_download",
            routed("电脑下载 https://example.com/a.zip"))
        assertEquals("pc_file_transfer",
            routed("取电脑文件 ~/Downloads/a.txt"))
        assertEquals("pc_file_transfer", routed("电脑剪贴板图片"))
    }

    @Test fun netAndService() {
        assertEquals("pc_net", routed("电脑测网络 192.168.1.1"))
        assertEquals("pc_net",
            routed("电脑唤醒设备 aa:bb:cc:dd:ee:ff"))
        assertEquals("pc_service", routed("电脑服务列表"))
        assertEquals("pc_service", routed("启动电脑服务 Spooler"))
        // 重启服务不能被重启电脑抢走
        assertEquals("pc_service", routed("重启电脑服务 Spooler"))
    }

    @Test fun uiAndBrowser() {
        assertEquals("pc_ui", routed("电脑界面元素"))
        assertEquals("pc_ui", routed("点击电脑界面 确定"))
        assertEquals("pc_ui", routed("电脑界面填字 搜索框|天气"))
        assertEquals("pc_ui", routed("读电脑界面"))
        assertEquals("pc_browser", routed("电脑浏览器搜索 天气"))
        assertEquals("pc_browser",
            routed("电脑抓网页 https://example.com"))
    }

    @Test fun voiceAndSync() {
        assertEquals("pc_voice", routed("电脑语音指令 打开记事本"))
        assertEquals("pc_voice", routed("电脑唤醒状态"))
        assertEquals("pc_voice", routed("开始电脑语音通话"))
        assertEquals("pc_voice", routed("让电脑说话 你好"))
        assertEquals("pc_sync", routed("同步记忆到电脑 喜欢简洁"))
        assertEquals("pc_sync", routed("电脑插件列表"))
        // 截屏翻译不能被普通截屏抢走
        assertEquals("pc_sync", routed("电脑截屏翻译"))
    }

    @Test fun batchEntry() {
        // 电脑端 v1.5 batch：合法 JSON 数组直达 pc_help 转发
        assertEquals("pc_help",
            routed("电脑批量 [{\"kind\":\"status\"}]"))
        // 格式不对也命中 pc_help 明说拒绝，不落回模型假装办了
        assertEquals("pc_help", routed("电脑批量 status"))
        // batch 是写操作：疑问/否定句不直达执行。尾巴「可以吗」
        // 让 JSON 不以 ] 结尾走格式拒绝，拒绝分支也受问句闸门管
        assertNull(routed("电脑批量 [{\"kind\":\"status\"}] 可以吗"))
        assertNull(routed("电脑批量 [{\"kind\":\"shutdown\"}] 可以吗"))
        assertNull(routed("电脑批量 status 可以吗"))
        assertNull(routed("不要电脑批量 [{\"kind\":\"shutdown\"}]"))
        // 同类：别的电脑工具格式拒绝+疑问句也不直达，
        // 命令式格式拒绝照常命中明说
        assertNull(routed("电脑唤醒设备 xyz 可以吗"))
        assertEquals("pc_net", routed("电脑唤醒设备 xyz"))
    }

    @Test fun clashEntry() {
        assertEquals("pc_clash", routed("电脑Clash状态"))
        assertEquals("pc_clash", routed("启动电脑Clash"))
        assertEquals("pc_clash", routed("停止电脑Clash"))
        assertEquals("pc_clash", routed("电脑Clash更新订阅"))
        assertEquals("pc_clash", routed("电脑Clash测连通"))
        assertEquals("pc_clash", routed("开电脑系统代理"))
        assertEquals("pc_clash", routed("关电脑系统代理"))
    }

    @Test fun questionsDoNotTrigger() {
        assertNull(routed("电脑下载怎么用"))
        assertNull(routed("不要启动电脑服务 Spooler"))
        assertNull(routed("电脑Clash怎么用"))
        assertNull(routed("不要启动电脑Clash"))
    }
    @Test fun reminderTimeParsingRegression() {
        val nightTwo = parseAlarm("夜里2点叫我")
        assertEquals(2, nightTwo?.hour)
        assertEquals(1, nightTwo?.dayOffset)
        val eveningOne = parseAlarm("晚上1点提醒我")
        assertEquals(1, eveningOne?.hour)
        assertEquals(1, eveningOne?.dayOffset)

        assertEquals(15, parseAlarm("三点一刻提醒我")?.minute)
        assertEquals(45, parseAlarm("三点三刻提醒我")?.minute)
        assertEquals(3, parseAlarm("大后天9点提醒我")?.dayOffset)
        // 时间表达式之后的事项备注不参与日期/时段解析。
        val meeting = parseAlarm("今天9点提醒我准备晚上的会")!!
        assertEquals(9, meeting.hour)
        assertEquals(0, meeting.dayOffset)
        val ticket = parseAlarm("今天9点提醒我买明天的票")!!
        assertEquals(9, ticket.hour)
        assertEquals(0, ticket.dayOffset)

        val currentWeekday = (Calendar.getInstance()
            .get(Calendar.DAY_OF_WEEK) + 5) % 7
        val nextMonday = parseAlarm("下周一9点提醒我")!!
        assertEquals(7 - currentWeekday, nextMonday.dayOffset)
        assertEquals(Calendar.MONDAY,
            alarmTarget(nextMonday).get(Calendar.DAY_OF_WEEK))
        val nextWednesday = parseAlarm("下周三9点提醒我")!!
        assertEquals(7 - currentWeekday + 2, nextWednesday.dayOffset)
        assertEquals(Calendar.WEDNESDAY,
            alarmTarget(nextWednesday).get(Calendar.DAY_OF_WEEK))

        val dec30 = parseAlarm("12月30日9点提醒我")!!
        val dec30Target = alarmTarget(dec30)
        assertEquals(Calendar.DECEMBER, dec30Target.get(Calendar.MONTH))
        assertEquals(30, dec30Target.get(Calendar.DAY_OF_MONTH))

        assertNull(parseAlarm("下周9点提醒我"))
        assertNull(parseAlarm("12月99日9点提醒我"))
    }

}
