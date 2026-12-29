package com.xlm.aperiolite

import com.xlm.aperiolite.core.DeviceDialogController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceDialogControllerTest {
    @Test fun recognizesNaturalLanguageDeviceRequests() {
        val cases = listOf(
            "帮我看看另一台手机现在还剩多少电" to ("battery" to ""),
            "请把平板的当前屏幕截图发过来" to ("screen-capture" to ""),
            "麻烦在另一台设备上打开微信" to ("open-app" to "微信"),
            "把音量调到 35%" to ("volume-set" to "35"),
            "请把最新拍的照片传过来" to ("latest-photo" to ""),
            "读取对方剪贴板内容" to ("clipboard-get" to ""),
            "打开网页 https://example.com/test?q=1" to ("open-url" to "https://example.com/test?q=1"),
            "请在另一台手机打开 https://example.com/a?x=1&y=2#section。" to ("open-url" to "https://example.com/a?x=1&y=2#section"),
            "请把亮度设置为 60%" to ("brightness-set" to "60")
        )
        cases.forEach { (input, expected) ->
            assertEquals(input, expected, DeviceDialogController.parseNaturalCommand(input))
        }
    }

    @Test fun separatesScreenAndInteractionCommandsFromOrdinaryRemoteCommands() {
        listOf("screen-capture", "ui-click", "ui-swipe", "ui-input", "ui-key")
            .forEach { kind ->
                assertEquals(kind, true,
                    DeviceDialogController.requiresScreenControlPermission(kind))
            }
        listOf("battery", "open-app", "volume-set", "latest-photo", "clipboard-get")
            .forEach { kind ->
                assertEquals(kind, false,
                    DeviceDialogController.requiresScreenControlPermission(kind))
            }
    }

    @Test fun preservesOrdinaryChatAndRejectsAmbiguousAppTargets() {
        assertNull(DeviceDialogController.parseNaturalCommand("今天过得怎么样？"))
        assertNull(DeviceDialogController.parseNaturalCommand("帮我打开那个东西"))
        assertNull(DeviceDialogController.parseNaturalCommand("把微信打开后给张三发消息"))
    }
}
