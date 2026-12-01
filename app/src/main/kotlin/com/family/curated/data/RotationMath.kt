package com.family.curated.data

/**
 * 每日自动轮换（auto）纯计算逻辑：按「实际开机使用日」推进，关机没看的天数不跳过。
 * 零 Android / org.json 依赖，便于纯 JVM 单测。
 */
object RotationMath {

    data class State(
        val dayIndex: Int,
        val lastDay: String,
        val folder: String,
        val resetToken: String = "",
        val startEpisode: Int = 1
    )

    /**
     * 计算今天应使用的轮换天序号：
     * - 首次启用、切换了新目录、更改了起始集数，或收到新的 resetToken：从第 0 天（起始集数）开始；
     * - 同一天重复打开/同步：保持原索引不重复推进；
     * - 跨天（无论中间关机 1 天还是 7 天）：仅 +1，确保不跳过未看的集数；
     * - 系统日期倒退（today < lastDay）：保持原索引不回退。
     */
    fun advance(
        prev: State?,
        folder: String,
        today: String,
        resetToken: String = "",
        startEpisode: Int = 1
    ): State {
        val cleanFolder = folder.trim().trim('/')
        val cleanToken = resetToken.trim()
        val cleanStart = startEpisode.coerceAtLeast(1)
        if (prev == null ||
            prev.folder != cleanFolder ||
            prev.resetToken != cleanToken ||
            prev.startEpisode != cleanStart ||
            prev.lastDay.isBlank()
        ) {
            return State(
                dayIndex = 0,
                lastDay = today,
                folder = cleanFolder,
                resetToken = cleanToken,
                startEpisode = cleanStart
            )
        }
        if (today <= prev.lastDay) {
            return prev
        }
        return prev.copy(dayIndex = prev.dayIndex + 1, lastDay = today)
    }

    /**
     * 根据轮换天序号、每天集数、总集数与 1-based 起始集数，计算今天应从哪个 0-based 下标开始取片。
     * - startEpisode = 1（第 1 集）时等价于 `(dayIndex * count) % totalSize`；
     * - startEpisode 超过 totalSize 时自动循环取模，不会越界。
     */
    fun startOffset(dayIndex: Int, count: Int, totalSize: Int, startEpisode: Int = 1): Int {
        if (totalSize <= 0) return 0
        val safeDay = dayIndex.coerceAtLeast(0).toLong()
        val safeCount = count.coerceAtLeast(1).toLong()
        val baseOffset = (startEpisode.coerceAtLeast(1) - 1).toLong()
        return ((baseOffset + safeDay * safeCount) % totalSize.toLong()).toInt()
    }
}
