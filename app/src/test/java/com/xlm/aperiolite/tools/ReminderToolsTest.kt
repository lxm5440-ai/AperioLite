package com.xlm.aperiolite.tools

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderToolsTest {
    @Test fun nightHoursStayAfterMidnight() {
        val nightTwo = parseAlarm("夜里2点叫我")
        assertEquals(2, nightTwo?.hour)
        assertEquals(1, nightTwo?.dayOffset)

        val eveningOne = parseAlarm("晚上1点提醒我")
        assertEquals(1, eveningOne?.hour)
        assertEquals(1, eveningOne?.dayOffset)
    }

    @Test fun quarterMinutesAreExact() {
        assertEquals(15, parseAlarm("三点一刻提醒我")?.minute)
        assertEquals(45, parseAlarm("三点三刻提醒我")?.minute)
    }

    @Test fun relativeAndExplicitDatesAreNotCollapsedToToday() {
        assertEquals(3, parseAlarm("大后天9点提醒我")?.dayOffset)

        val nextMonday = parseAlarm("下周一9点提醒我")
        assertTrue((nextMonday?.dayOffset ?: -1) in 1..7)
        val mondayTarget = alarmTarget(nextMonday!!)
        assertEquals(Calendar.MONDAY, mondayTarget.get(Calendar.DAY_OF_WEEK))

        val dec30 = parseAlarm("12月30日9点提醒我")
        assertTrue((dec30?.dayOffset ?: -1) >= 0)
        val dec30Target = alarmTarget(dec30!!)
        assertEquals(Calendar.DECEMBER, dec30Target.get(Calendar.MONTH))
        assertEquals(30, dec30Target.get(Calendar.DAY_OF_MONTH))
    }

    @Test fun unsupportedDatesAreRejectedRatherThanSetForToday() {
        assertNull(parseAlarm("下周9点提醒我"))
        assertNull(parseAlarm("12月99日9点提醒我"))
    }
}
