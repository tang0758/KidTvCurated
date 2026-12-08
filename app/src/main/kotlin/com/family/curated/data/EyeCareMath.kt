package com.family.curated.data

import java.util.Calendar

/**
 * 护眼模式（RQ-006）纯计算逻辑。
 *
 * 形态：暖色防蓝光半透明遮罩 + 适度调低 App 窗口亮度，不改播放页视频画面，不触碰 WatchClock。
 * 严禁依赖 android.* / org.json.*，保证纯 JVM JUnit 可直接单测。
 */
object EyeCareMath {

    const val DEFAULT_WINDOW = "18:00-07:00"
    private const val WARM_COLOR_RGB = 0xFF9E2C

    enum class Level(val key: String, val overlayAlpha: Int, val brightness: Float) {
        LIGHT("light", 0x16, 0.82f),
        MEDIUM("medium", 0x28, 0.68f),
        NIGHT("night", 0x3D, 0.52f);

        companion object {
            fun of(key: String?): Level =
                values().firstOrNull { it.key == key?.trim()?.lowercase() } ?: MEDIUM
        }
    }

    enum class ScheduleMode(val key: String) {
        ALL_DAY("all"),
        TIMED("timed");

        companion object {
            fun of(key: String?): ScheduleMode =
                if (key?.trim()?.lowercase() == "timed") TIMED else ALL_DAY
        }
    }

    data class Config(
        val scheduleMode: ScheduleMode = ScheduleMode.ALL_DAY,
        val window: String = DEFAULT_WINDOW,
        val level: Level = Level.MEDIUM
    )

    /** 把家长手输的时段字符串规范成 `"18:00-07:00"`；无效格式返回 null */
    fun normalizeWindowText(raw: String): String? {
        val parsed = WindowMath.parse(raw) ?: return null
        if (parsed.isEmpty()) return null
        return WindowMath.toJsonStrings(parsed).joinToString(",")
    }

    fun overlayColor(level: Level): Int = (level.overlayAlpha shl 24) or WARM_COLOR_RGB

    /** 判断在当日 [minuteOfDay]（0..1439）护眼模式是否应当生效 */
    fun isActiveAtMinute(enabled: Boolean, cfg: Config, minuteOfDay: Int): Boolean {
        if (!enabled) return false
        if (cfg.scheduleMode == ScheduleMode.ALL_DAY) return true
        val windows = WindowMath.parse(cfg.window.ifBlank { DEFAULT_WINDOW })
        if (windows == null || windows.isEmpty()) return true
        val min = minuteOfDay.coerceIn(0, 23 * 60 + 59)
        return windows.any { it.contains(min) }
    }

    fun activeLevelAtMinute(enabled: Boolean, cfg: Config, minuteOfDay: Int): Level? =
        if (isActiveAtMinute(enabled, cfg, minuteOfDay)) cfg.level else null

    fun activeLevelNow(
        enabled: Boolean,
        cfg: Config,
        cal: Calendar = Calendar.getInstance()
    ): Level? {
        val min = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return activeLevelAtMinute(enabled, cfg, min)
    }
}
