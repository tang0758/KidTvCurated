package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class KioskExitMathTest {

    private val tz: TimeZone = TimeZone.getTimeZone("GMT+8")

    private fun timeMs(year: Int, month: Int, day: Int, hour: Int, min: Int, sec: Int = 0): Long {
        val c = Calendar.getInstance(tz)
        c.set(year, month - 1, day, hour, min, sec)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    @Test
    fun tonightFromEveningTargetsNextMorningFive() {
        val now = timeMs(2026, 12, 12, 21, 30)
        assertEquals(450, KioskExitMath.minutesUntilNextMorning(now, tz))
    }

    @Test
    fun tonightFromLateNightBeforeCutoffTargetsSameMorningFive() {
        val now = timeMs(2026, 12, 13, 1, 20)
        assertEquals(220, KioskExitMath.minutesUntilNextMorning(now, tz))
    }

    @Test
    fun tonightJustBeforeCutoffRoundsUpToOneMinute() {
        val now = timeMs(2026, 12, 13, 4, 59, 30)
        assertEquals(1, KioskExitMath.minutesUntilNextMorning(now, tz))
    }

    @Test
    fun tonightAtExactCutoffTargetsNextDayFive() {
        val now = timeMs(2026, 12, 13, 5, 0, 0)
        assertEquals(24 * 60, KioskExitMath.minutesUntilNextMorning(now, tz))
    }

    @Test
    fun unlimitedValidWhileDeviceNotRebooted() {
        assertTrue(KioskExitMath.isUnlimitedStillValid(true, grantedElapsedMs = 100_000L, nowElapsedMs = 100_000L))
        assertTrue(KioskExitMath.isUnlimitedStillValid(true, grantedElapsedMs = 100_000L, nowElapsedMs = 999_999L))
        assertFalse(KioskExitMath.isUnlimitedStillValid(false, grantedElapsedMs = 100_000L, nowElapsedMs = 200_000L))
        assertFalse(KioskExitMath.isUnlimitedStillValid(true, grantedElapsedMs = 0L, nowElapsedMs = 200_000L))
    }

    @Test
    fun unlimitedInvalidAfterReboot() {
        assertFalse(KioskExitMath.isUnlimitedStillValid(true, grantedElapsedMs = 500_000L, nowElapsedMs = 12_000L))
    }

    @Test
    fun unlimitedAutoRestoreOnResumeRespectsGracePeriod() {
        assertFalse(KioskExitMath.shouldAutoRestoreUnlimitedOnResume(false, 100_000L, 200_000L))
        assertFalse(KioskExitMath.shouldAutoRestoreUnlimitedOnResume(true, 100_000L, 100_000L))
        assertFalse(KioskExitMath.shouldAutoRestoreUnlimitedOnResume(true, 100_000L, 104_999L))
        assertTrue(KioskExitMath.shouldAutoRestoreUnlimitedOnResume(true, 100_000L, 105_000L))
        assertTrue(KioskExitMath.shouldAutoRestoreUnlimitedOnResume(true, 500_000L, 10_000L))
    }
}
