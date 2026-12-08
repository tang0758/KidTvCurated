package com.family.curated.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import com.family.curated.data.ClockGuard
import com.family.curated.data.Extras
import com.family.curated.data.EyeCareMath
import java.util.Calendar
import java.util.WeakHashMap

/**
 * 护眼模式界面控制器（RQ-006）：
 *  - 在非播放页的 content 顶层叠加不可聚焦、不拦截触摸的暖amber防蓝光遮罩；
 *  - 同步调整窗口亮度 screenBrightness（退出或关闭时精确恢复原窗口亮度）；
 *  - 播放页（PlayerActivity）显式调用 [clear]，保证视频画面原色与亮度不被污染。
 */
object EyeCareOverlay {

    private const val TAG_OVERLAY = "kidtv_eye_care_overlay"
    private val originalBrightness = WeakHashMap<Activity, Float>()

    fun apply(act: Activity, nowMs: Long = ClockGuard.now()) {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val level = EyeCareMath.activeLevelNow(
            enabled = Extras.feature("eyeCare"),
            cfg = Extras.eyeCare(),
            cal = cal
        )
        applyLevel(act, level)
    }

    fun clear(act: Activity) {
        applyLevel(act, null)
    }

    private fun applyLevel(act: Activity, level: EyeCareMath.Level?) {
        if (act.isFinishing || act.isDestroyed) return
        val content = act.findViewById<ViewGroup>(android.R.id.content) ?: return
        var overlay = content.findViewWithTag<View>(TAG_OVERLAY)

        if (level != null) {
            val wantColor = EyeCareMath.overlayColor(level)
            if (overlay == null) {
                overlay = View(act).apply {
                    tag = TAG_OVERLAY
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                content.addView(
                    overlay,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            overlay.setBackgroundColor(wantColor)
            if (overlay.visibility != View.VISIBLE) overlay.visibility = View.VISIBLE
            if (content.getChildAt(content.childCount - 1) !== overlay) {
                overlay.bringToFront()
            }
        } else if (overlay != null && overlay.visibility != View.GONE) {
            overlay.visibility = View.GONE
        }

        val lp = act.window.attributes
        val orig = originalBrightness.getOrPut(act) { lp.screenBrightness }
        val target = level?.brightness ?: orig
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            act.window.attributes = lp
        }
    }
}
