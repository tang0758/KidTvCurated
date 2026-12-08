package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EyeCareMathTest {

    @Test
    fun `disabled always returns inactive regardless of mode or time`() {
        val allDay = EyeCareMath.Config(scheduleMode = EyeCareMath.ScheduleMode.ALL_DAY)
        val timed = EyeCareMath.Config(scheduleMode = EyeCareMath.ScheduleMode.TIMED, window = "18:00-07:00")
        assertFalse(EyeCareMath.isActiveAtMinute(false, allDay, 20 * 60))
        assertFalse(EyeCareMath.isActiveAtMinute(false, timed, 20 * 60))
        assertNull(EyeCareMath.activeLevelAtMinute(false, allDay, 12 * 60))
    }

    @Test
    fun `all-day mode stays active at any minute with configured level`() {
        val cfg = EyeCareMath.Config(
            scheduleMode = EyeCareMath.ScheduleMode.ALL_DAY,
            level = EyeCareMath.Level.NIGHT
        )
        assertEquals(EyeCareMath.Level.NIGHT, EyeCareMath.activeLevelAtMinute(true, cfg, 0))
        assertEquals(EyeCareMath.Level.NIGHT, EyeCareMath.activeLevelAtMinute(true, cfg, 13 * 60 + 30))
        assertEquals(EyeCareMath.Level.NIGHT, EyeCareMath.activeLevelAtMinute(true, cfg, 23 * 60 + 59))
    }

    @Test
    fun `timed mode supports cross-midnight window 18_00 to 07_00`() {
        val cfg = EyeCareMath.Config(
            scheduleMode = EyeCareMath.ScheduleMode.TIMED,
            window = "18:00-07:00",
            level = EyeCareMath.Level.MEDIUM
        )
        // 白天关闭
        assertFalse(EyeCareMath.isActiveAtMinute(true, cfg, 7 * 60))
        assertFalse(EyeCareMath.isActiveAtMinute(true, cfg, 12 * 60))
        assertFalse(EyeCareMath.isActiveAtMinute(true, cfg, 17 * 60 + 59))
        // 傍晚至次日清晨开启
        assertTrue(EyeCareMath.isActiveAtMinute(true, cfg, 18 * 60))
        assertTrue(EyeCareMath.isActiveAtMinute(true, cfg, 23 * 60 + 59))
        assertTrue(EyeCareMath.isActiveAtMinute(true, cfg, 0))
        assertTrue(EyeCareMath.isActiveAtMinute(true, cfg, 6 * 60 + 59))
        assertEquals(EyeCareMath.Level.MEDIUM, EyeCareMath.activeLevelAtMinute(true, cfg, 20 * 60))
    }

    @Test
    fun `normalizeWindowText accepts compact format and rejects invalid text`() {
        assertEquals("19:30-07:00", EyeCareMath.normalizeWindowText("1930-0700"))
        assertEquals("18:00-21:30", EyeCareMath.normalizeWindowText("18：00－21：30"))
        assertNull(EyeCareMath.normalizeWindowText("随便写"))
        assertNull(EyeCareMath.normalizeWindowText(""))
    }

    @Test
    fun `levels have ordered warm alpha and decreasing brightness`() {
        assertTrue(EyeCareMath.Level.LIGHT.overlayAlpha < EyeCareMath.Level.MEDIUM.overlayAlpha)
        assertTrue(EyeCareMath.Level.MEDIUM.overlayAlpha < EyeCareMath.Level.NIGHT.overlayAlpha)
        assertTrue(EyeCareMath.Level.LIGHT.brightness > EyeCareMath.Level.MEDIUM.brightness)
        assertTrue(EyeCareMath.Level.MEDIUM.brightness > EyeCareMath.Level.NIGHT.brightness)
    }
}
