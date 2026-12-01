package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Test

class RotationMathTest {

    @Test
    fun `首次启用从第0天开始，同日重复打开不推进`() {
        val s0 = RotationMath.advance(null, "RAZ/AA", "2026-11-24")
        assertEquals(0, s0.dayIndex)
        assertEquals("2026-11-24", s0.lastDay)

        val s0Again = RotationMath.advance(s0, "RAZ/AA", "2026-11-24")
        assertEquals(0, s0Again.dayIndex)
    }

    @Test
    fun `关机多天后再开机只前进1天，不跳过未看集数`() {
        val day1 = RotationMath.State(dayIndex = 2, lastDay = "2026-11-24", folder = "RAZ/AA")
        // 中间关机 5 天，11-29 才开机
        val next = RotationMath.advance(day1, "RAZ/AA", "2026-11-29")
        assertEquals(3, next.dayIndex)
        assertEquals("2026-11-29", next.lastDay)
    }

    @Test
    fun `更换轮换目录自动从第0天重新开始`() {
        val prev = RotationMath.State(dayIndex = 5, lastDay = "2026-11-24", folder = "RAZ/AA")
        val switched = RotationMath.advance(prev, "RAZ/A", "2026-11-25")
        assertEquals(0, switched.dayIndex)
        assertEquals("RAZ/A", switched.folder)
    }

    @Test
    fun `系统日期倒退时不回退进度`() {
        val prev = RotationMath.State(dayIndex = 4, lastDay = "2026-11-24", folder = "RAZ/AA")
        val rolled = RotationMath.advance(prev, "RAZ/AA", "2026-11-20")
        assertEquals(4, rolled.dayIndex)
        assertEquals("2026-11-24", rolled.lastDay)
    }

    @Test
    fun `resetToken变化时同日立即归零且次日正常推进`() {
        val prev = RotationMath.State(dayIndex = 6, lastDay = "2026-12-01", folder = "RAZ/AA")
        val reset = RotationMath.advance(prev, "RAZ/AA", "2026-12-01", resetToken = "2026-12-01T21:05:00Z")
        assertEquals(0, reset.dayIndex)
        assertEquals("2026-12-01T21:05:00Z", reset.resetToken)

        // 同日再次刷新不推进
        val sameDay = RotationMath.advance(reset, "RAZ/AA", "2026-12-01", resetToken = "2026-12-01T21:05:00Z")
        assertEquals(0, sameDay.dayIndex)

        // 次日正常 +1
        val nextDay = RotationMath.advance(sameDay, "RAZ/AA", "2026-12-02", resetToken = "2026-12-01T21:05:00Z")
        assertEquals(1, nextDay.dayIndex)
    }

    @Test
    fun `自选起始集数生效并支持循环取模`() {
        val prev = RotationMath.State(dayIndex = 3, lastDay = "2026-12-01", folder = "RAZ/AA")
        val jumped = RotationMath.advance(prev, "RAZ/AA", "2026-12-01", startEpisode = 5)
        assertEquals(0, jumped.dayIndex)
        assertEquals(5, jumped.startEpisode)

        // 总共 20 集、每天 2 集、从第 5 集（下标 4）开始
        assertEquals(4, RotationMath.startOffset(dayIndex = 0, count = 2, totalSize = 20, startEpisode = 5))
        assertEquals(6, RotationMath.startOffset(dayIndex = 1, count = 2, totalSize = 20, startEpisode = 5))
        // 第 8 天回到下标 0（第 1 集）
        assertEquals(0, RotationMath.startOffset(dayIndex = 8, count = 2, totalSize = 20, startEpisode = 5))
        // 起始集数超过总数时安全取模
        assertEquals(0, RotationMath.startOffset(dayIndex = 0, count = 2, totalSize = 20, startEpisode = 21))
    }
}
