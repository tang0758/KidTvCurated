package com.family.curated.data

/**
 * 播放器进度条预览拖动与长按加速纯计算逻辑（参考优酷 TV 播放器交互）。
 * 严禁依赖 android.* / org.json.*，保证纯 JVM JUnit 可直接单测。
 */
object PlayerScrubMath {
    const val SHORT_STEP_MS = 6_000L
    const val LONG_STEP_MS = 25_000L
    const val COMMIT_DELAY_MS = 700L

    fun stepMs(repeatCount: Int): Long = if (repeatCount > 0) LONG_STEP_MS else SHORT_STEP_MS

    /**
     * 计算下一次预览目标位置（毫秒）。
     * - [direction] < 0 为快退，> 0 为快进；
     * - [seekLock] 为 true（必看内容）时禁止快进，返回 null 提示调用方拦截；
     * - 结果钳位到 [0, durationMs - 1000]（若 duration 已知且 > 1s）。
     */
    fun nextTargetMs(
        currentMs: Long,
        durationMs: Long,
        direction: Int,
        repeatCount: Int,
        seekLock: Boolean
    ): Long? {
        if (direction == 0) return currentMs.coerceAtLeast(0L)
        if (seekLock && direction > 0) return null
        val step = stepMs(repeatCount)
        val raw = currentMs + (if (direction > 0) step else -step)
        val low = raw.coerceAtLeast(0L)
        return if (durationMs > 1_000L) low.coerceAtMost(durationMs - 1_000L) else low
    }
}
