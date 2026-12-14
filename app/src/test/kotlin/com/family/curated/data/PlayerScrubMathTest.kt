package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerScrubMathTest {

    @Test
    fun `short press steps 6s and long press accelerates to 25s`() {
        assertEquals(6_000L, PlayerScrubMath.stepMs(0))
        assertEquals(25_000L, PlayerScrubMath.stepMs(1))
        assertEquals(25_000L, PlayerScrubMath.stepMs(5))
    }

    @Test
    fun `preview scrubbing clamps to bounds and blocks forward seek when seekLocked`() {
        val dur = 120_000L
        assertEquals(16_000L, PlayerScrubMath.nextTargetMs(10_000L, dur, +1, 0, false))
        assertEquals(35_000L, PlayerScrubMath.nextTargetMs(10_000L, dur, +1, 2, false))
        assertEquals(0L, PlayerScrubMath.nextTargetMs(4_000L, dur, -1, 0, false))
        assertEquals(119_000L, PlayerScrubMath.nextTargetMs(115_000L, dur, +1, 1, false))

        // 必看内容禁快进，允许 6s/25s 回看
        assertNull(PlayerScrubMath.nextTargetMs(30_000L, dur, +1, 0, true))
        assertNull(PlayerScrubMath.nextTargetMs(30_000L, dur, +1, 3, true))
        assertEquals(24_000L, PlayerScrubMath.nextTargetMs(30_000L, dur, -1, 0, true))
        assertEquals(5_000L, PlayerScrubMath.nextTargetMs(30_000L, dur, -1, 2, true))
    }
}
