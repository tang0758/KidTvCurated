package com.family.curated.data

import java.util.Calendar
import java.util.TimeZone

/**
 * 家长「退出到桌面」放行时长与自动恢复纯计算逻辑（无 Android 依赖，可直接 JVM 单测）。
 */
object KioskExitMath {

    /** 「今晚（到明早自动恢复）」默认截止小时：次日凌晨 05:00（防熬夜过 0 点被踢回） */
    const val MORNING_CUTOFF_HOUR = 5

    /** 不限时放行后，至少离开当前窗口多少毫秒再回前台才自动恢复儿童锁（防刚点退出瞬间的误触发） */
    const val UNLIMITED_RESUME_GRACE_MS = 5_000L

    /**
     * 计算距离下一个「凌晨 [cutoffHour]:00」还有多少分钟（向上取整，范围 1..1440）。
     *
     * - 若当前在 `00:00..04:59`（深夜熬夜），目标是**当天** 05:00；
     * - 若当前在 `05:00..23:59`（白天/晚上），目标是**次日** 05:00。
     */
    fun minutesUntilNextMorning(
        nowMs: Long,
        tz: TimeZone = TimeZone.getDefault(),
        cutoffHour: Int = MORNING_CUTOFF_HOUR
    ): Int {
        val hour = cutoffHour.coerceIn(0, 23)
        val cal = Calendar.getInstance(tz)
        cal.timeInMillis = nowMs
        val currentHour = cal.get(Calendar.HOUR_OF_DAY)

        val target = Calendar.getInstance(tz)
        target.timeInMillis = nowMs
        target.set(Calendar.HOUR_OF_DAY, hour)
        target.set(Calendar.MINUTE, 0)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)
        if (currentHour >= hour) {
            target.add(Calendar.DAY_OF_YEAR, 1)
        }

        val diffMs = target.timeInMillis - nowMs
        val mins = ((diffMs + 59_999L) / 60_000L).toInt()
        return mins.coerceIn(1, 24 * 60)
    }

    /**
     * 判断「不限时放行」是否仍然有效。
     *
     * [grantedElapsedMs] 为开启不限时放行时记录的 `SystemClock.elapsedRealtime()`。
     * 若电视发生重启，`nowElapsedMs` 会归零并小于 `grantedElapsedMs`，此时自动失效，
     * 即使 ROM 吞掉了 BOOT_COMPLETED 广播也能兜底恢复儿童锁。
     */
    fun isUnlimitedStillValid(
        unlimitedFlag: Boolean,
        grantedElapsedMs: Long,
        nowElapsedMs: Long
    ): Boolean {
        if (!unlimitedFlag) return false
        if (grantedElapsedMs <= 0L) return false
        if (nowElapsedMs < grantedElapsedMs) return false
        return true
    }

    /**
     * 家长重新打开 KidTV（任意 Activity 回到前台）时，是否应自动结束「不限时放行」并恢复儿童锁。
     */
    fun shouldAutoRestoreUnlimitedOnResume(
        unlimitedFlag: Boolean,
        grantedElapsedMs: Long,
        nowElapsedMs: Long,
        graceMs: Long = UNLIMITED_RESUME_GRACE_MS
    ): Boolean {
        if (!unlimitedFlag) return false
        if (grantedElapsedMs <= 0L) return true
        // 重启过或离开已超过宽限期 → 自动恢复
        return nowElapsedMs < grantedElapsedMs || (nowElapsedMs - grantedElapsedMs) >= graceMs
    }
}
