package com.family.curated.settings

import com.family.curated.BuildConfig
import com.family.curated.R
import com.family.curated.data.ClockGuard
import com.family.curated.data.ExtWatchTracker
import com.family.curated.data.Extras
import com.family.curated.data.EyeCareMath
import com.family.curated.data.FamilyBoardMath
import com.family.curated.data.FamilyBoardStore
import com.family.curated.data.Features
import com.family.curated.data.RemoteControl
import com.family.curated.data.Store
import com.family.curated.data.WindowMath
import org.json.JSONObject

/**
 * 「系统」分组：功能开关 + 时间守卫 + 版本。
 *
 * 开关统一走 [toggleFeature]：写回 NAS 成功才更新电视本机，出问题改一行 JSON
 * 等一个 15 秒轮询就能回滚。版本行是排障入口，点开能一次看全当前所有开关状态。
 */
class SystemGroup(private val h: SettingsHost) : SettingsGroup {

    /** 开关名 → 界面上的叫法，`showAbout` 与各行标题共用，避免两处对不上 */
    private val featureNames: LinkedHashMap<String, Int> = linkedMapOf(
        "kioskPullback" to R.string.set_pullback,
        "extWatchMs" to R.string.set_extwatch,
        "remainingNotice" to R.string.set_notice,
        "remoteControl" to R.string.set_remote,
        "autoNext" to R.string.set_autonext,
        "report" to R.string.set_report,
        "pinyinCheckIn" to R.string.set_pinyin_checkin,
        "eyeCare" to R.string.set_eyecare,
        "familyBoard" to R.string.set_family_board
    )

    override fun rows(): List<Entry> = buildList {
        add(Entry.Group(h.str(R.string.set_group_system)))
        // 后台拉回是「老行为」，默认开；个别电视上会和投屏/系统弹窗打架，可以在这里关掉
        add(
            Entry.Row(
                h.str(R.string.set_pullback),
                if (Extras.feature("kioskPullback")) h.str(R.string.set_pullback_on)
                else h.str(R.string.set_pullback_off),
                onOff("kioskPullback")
            ) { toggleFeature("kioskPullback", h.str(R.string.set_pullback)) }
        )
        // 外部应用计时默认开：2026-11-10 实机确认孩子从应用入口进优酷 2 小时不入账，
        // 等于绕过每日上限。这是修 bug 不是灰度，装上就生效；出问题在这里关掉，15 秒回滚。
        add(
            Entry.Row(
                h.str(R.string.set_extwatch),
                if (Extras.feature("extWatchMs")) ExtWatchTracker.modeText(h.act)
                else h.str(R.string.set_extwatch_off),
                onOff("extWatchMs")
            ) { toggleFeature("extWatchMs", h.str(R.string.set_extwatch)) }
        )
        add(
            Entry.Row(
                h.str(R.string.set_notice),
                if (Extras.feature("remainingNotice")) h.str(R.string.set_notice_on)
                else h.str(R.string.set_notice_off),
                onOff("remainingNotice")
            ) { toggleFeature("remainingNotice", h.str(R.string.set_notice)) }
        )
        add(
            Entry.Row(
                h.str(R.string.set_remote),
                if (Extras.feature("remoteControl")) h.str(R.string.set_remote_on)
                else h.str(R.string.set_remote_off),
                onOff("remoteControl")
            ) { toggleFeature("remoteControl", h.str(R.string.set_remote)) }
        )
        // 默认关：连播会让时长消耗明显变快，家长要自己决定要不要打开
        add(
            Entry.Row(
                h.str(R.string.set_autonext),
                if (Extras.feature("autoNext")) h.str(R.string.set_autonext_on)
                else h.str(R.string.set_autonext_off),
                onOff("autoNext")
            ) { toggleFeature("autoNext", h.str(R.string.set_autonext)) }
        )
        // 周报只读、不改变任何行为，默认开；万一某个电视上渲染出问题，这里一键收起入口
        add(
            Entry.Row(
                h.str(R.string.set_report),
                if (Extras.feature("report")) h.str(R.string.set_report_on)
                else h.str(R.string.set_report_off),
                onOff("report")
            ) { toggleFeature("report", h.str(R.string.set_report)) }
        )
        // RQ-016 每日拼音打卡：默认开，家长可随时在设置页或 8765 关闭
        add(
            Entry.Row(
                h.str(R.string.set_pinyin_checkin),
                if (Extras.feature("pinyinCheckIn")) h.str(R.string.set_pinyin_checkin_on)
                else h.str(R.string.set_pinyin_checkin_off),
                onOff("pinyinCheckIn")
            ) { toggleFeature("pinyinCheckIn", h.str(R.string.set_pinyin_checkin)) }
        )
        // RQ-006 护眼模式：暖色防蓝光遮罩 + 柔暗亮度（播放页除外），支持全天 / 定时与三档强度
        add(
            Entry.Row(
                h.str(R.string.set_eyecare),
                if (Extras.feature("eyeCare")) h.str(R.string.set_eyecare_on)
                else h.str(R.string.set_eyecare_off),
                onOff("eyeCare")
            ) { toggleFeature("eyeCare", h.str(R.string.set_eyecare)) }
        )
        val ec = Extras.eyeCare()
        val modeLabel = if (ec.scheduleMode == EyeCareMath.ScheduleMode.TIMED) {
            h.str(R.string.set_eyecare_mode_timed, ec.window)
        } else {
            h.str(R.string.set_eyecare_mode_all)
        }
        add(
            Entry.Row(
                h.str(R.string.set_eyecare_cfg),
                h.str(R.string.set_eyecare_cfg_sub),
                h.str(R.string.set_eyecare_summary, modeLabel, eyeCareLevelName(ec.level))
            ) { editEyeCareConfig() }
        )
        // RQ-009 家庭公告板与待办（独立公网服务版）
        add(
            Entry.Row(
                h.str(R.string.set_family_board),
                if (Extras.feature("familyBoard")) h.str(R.string.set_family_board_on)
                else h.str(R.string.set_family_board_off),
                onOff("familyBoard")
            ) { toggleFeature("familyBoard", h.str(R.string.set_family_board)) }
        )
        val fb = Extras.familyBoard()
        val fbSummary = if (fb.url.isNotBlank()) {
            fb.url.removePrefix("https://").removePrefix("http://")
        } else {
            h.str(R.string.set_family_board_unset)
        }
        add(
            Entry.Row(
                h.str(R.string.set_family_board_cfg),
                h.str(R.string.set_family_board_cfg_sub),
                fbSummary
            ) { editFamilyBoardConfig() }
        )
        // 改过日期 / 时间被系统校回时才会出现：平时家长不该看到这一行
        val anomalies = ClockGuard.anomalyCount()
        if (anomalies > 0 || ClockGuard.frozen()) {
            add(
                Entry.Row(
                    h.str(R.string.set_clock),
                    h.str(R.string.set_clock_anomaly, anomalies),
                    if (ClockGuard.frozen()) h.str(R.string.set_clock_calibrating)
                    else h.str(R.string.act_calibrate)
                ) {
                    h.act.confirmDialog(
                        h.str(R.string.set_clock_confirm),
                        h.str(R.string.set_clock_confirm_msg)
                    ) {
                        ClockGuard.reset()
                        h.refresh()
                    }
                }
            )
        }
        add(
            Entry.Row(
                h.str(R.string.set_version_row),
                h.str(R.string.set_built_at, BuildConfig.BUILD_TIME),
                "v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
            ) { showAbout() }
        )
    }

    private fun eyeCareLevelName(level: EyeCareMath.Level): String = when (level) {
        EyeCareMath.Level.LIGHT -> h.str(R.string.set_eyecare_level_light)
        EyeCareMath.Level.MEDIUM -> h.str(R.string.set_eyecare_level_medium)
        EyeCareMath.Level.NIGHT -> h.str(R.string.set_eyecare_level_night)
    }

    private fun saveEyeCareConfig(next: EyeCareMath.Config) {
        h.save({ root: JSONObject ->
            val o = root.optJSONObject("eyeCare") ?: JSONObject().also { root.put("eyeCare", it) }
            o.put("scheduleMode", next.scheduleMode.key)
            o.put("window", next.window.ifBlank { EyeCareMath.DEFAULT_WINDOW })
            o.put("level", next.level.key)
        }, {
            Extras.saveEyeCare(next)
        }, h.str(R.string.set_eyecare_cfg))
    }

    private fun editEyeCareConfig() {
        val cur = Extras.eyeCare()
        val opts = listOf(
            h.str(R.string.set_eyecare_opt_level, eyeCareLevelName(cur.level)),
            h.str(R.string.set_eyecare_opt_all),
            h.str(R.string.set_eyecare_opt_timed_default),
            h.str(R.string.set_eyecare_opt_timed_custom, cur.window)
        )
        h.act.darkDialog()
            .setTitle(h.str(R.string.set_eyecare_cfg))
            .setItems(opts.toTypedArray()) { _, which ->
                when (which) {
                    0 -> pickEyeCareLevel(cur)
                    1 -> saveEyeCareConfig(cur.copy(scheduleMode = EyeCareMath.ScheduleMode.ALL_DAY))
                    2 -> saveEyeCareConfig(
                        cur.copy(
                            scheduleMode = EyeCareMath.ScheduleMode.TIMED,
                            window = EyeCareMath.DEFAULT_WINDOW
                        )
                    )
                    3 -> editEyeCareWindow(cur)
                }
            }
            .setNegativeButton(h.str(R.string.common_cancel), null)
            .show()
    }

    private fun pickEyeCareLevel(cur: EyeCareMath.Config) {
        val levels = listOf(EyeCareMath.Level.LIGHT, EyeCareMath.Level.MEDIUM, EyeCareMath.Level.NIGHT)
        val labels = listOf(
            h.str(R.string.set_eyecare_level_light_desc),
            h.str(R.string.set_eyecare_level_medium_desc),
            h.str(R.string.set_eyecare_level_night_desc)
        )
        h.act.pickDialog(h.str(R.string.set_eyecare_level_title), labels, levels.indexOf(cur.level)) { i ->
            saveEyeCareConfig(cur.copy(level = levels[i]))
        }
    }

    private fun editEyeCareWindow(cur: EyeCareMath.Config) {
        val initial = WindowMath.parse(cur.window)?.let { WindowMath.compact(it) }.orEmpty()
        val input = h.act.inputField(h.str(R.string.set_eyecare_window_hint), initial)
        h.act.darkDialog()
            .setTitle(h.str(R.string.set_eyecare_window_title))
            .setView(input)
            .setPositiveButton(h.str(R.string.common_save)) { _, _ ->
                val norm = EyeCareMath.normalizeWindowText(input.text.toString())
                if (norm == null) {
                    h.toast(h.str(R.string.set_eyecare_window_invalid), long = true)
                    return@setPositiveButton
                }
                saveEyeCareConfig(cur.copy(scheduleMode = EyeCareMath.ScheduleMode.TIMED, window = norm))
            }
            .setNegativeButton(h.str(R.string.common_cancel), null)
            .show()
    }

    private fun saveFamilyBoardConfig(next: FamilyBoardMath.Config) {
        val clean = FamilyBoardMath.Config(
            url = FamilyBoardMath.normalizeUrl(next.url),
            token = next.token.trim(),
            pollSeconds = FamilyBoardMath.clampPollSeconds(next.pollSeconds)
        )
        h.save({ root: JSONObject ->
            val o = root.optJSONObject("familyBoard") ?: JSONObject().also { root.put("familyBoard", it) }
            o.put("url", clean.url)
            o.put("token", clean.token)
            o.put("pollSeconds", clean.pollSeconds)
        }, {
            Extras.saveFamilyBoard(clean)
            FamilyBoardStore.resetCache()
            FamilyBoardStore.refreshNowAsync()
        }, h.str(R.string.set_family_board_cfg))
    }

    private fun editFamilyBoardConfig() {
        val cur = Extras.familyBoard()
        val urlLabel = cur.url.ifBlank { h.str(R.string.set_family_board_unset) }
        val tokenLabel = if (cur.token.isNotBlank()) {
            h.str(R.string.set_family_board_token_set)
        } else {
            h.str(R.string.set_family_board_token_unset)
        }
        val opts = listOf(
            h.str(R.string.set_family_board_opt_url, urlLabel),
            h.str(R.string.set_family_board_opt_pair),
            h.str(R.string.set_family_board_opt_token, tokenLabel),
            h.str(R.string.set_family_board_opt_poll, FamilyBoardMath.clampPollSeconds(cur.pollSeconds))
        )
        h.act.darkDialog()
            .setTitle(h.str(R.string.set_family_board_cfg))
            .setItems(opts.toTypedArray()) { _, which ->
                when (which) {
                    0 -> editFamilyBoardUrl(cur)
                    1 -> pairFamilyBoardByCode(cur)
                    2 -> editFamilyBoardToken(cur)
                    3 -> pickFamilyBoardPoll(cur)
                }
            }
            .setNegativeButton(h.str(R.string.common_cancel), null)
            .show()
    }

    private fun pairFamilyBoardByCode(cur: FamilyBoardMath.Config) {
        if (cur.url.isBlank()) {
            h.toast(h.str(R.string.set_family_board_pair_need_url), long = true)
            return
        }
        val input = h.act.inputField(h.str(R.string.set_family_board_pair_hint), "")
        h.act.darkDialog()
            .setTitle(h.str(R.string.set_family_board_pair_title))
            .setView(input)
            .setPositiveButton(h.str(R.string.common_save)) { _, _ ->
                val code = input.text.toString().trim()
                if (code.isBlank()) return@setPositiveButton
                h.toast(h.str(R.string.set_family_board_pair_working))
                FamilyBoardStore.claimPairingCodeAsync(cur.url, code) { tok, err ->
                    if (tok != null) {
                        saveFamilyBoardConfig(cur.copy(token = tok))
                        h.toast(h.str(R.string.set_family_board_pair_ok), long = true)
                    } else {
                        h.toast(h.str(R.string.set_family_board_pair_fail, err ?: ""), long = true)
                    }
                }
            }
            .setNegativeButton(h.str(R.string.common_cancel), null)
            .show()
    }

    private fun editFamilyBoardUrl(cur: FamilyBoardMath.Config) {
        val input = h.act.inputField(h.str(R.string.set_family_board_url_hint), cur.url)
        h.act.darkDialog()
            .setTitle(h.str(R.string.set_family_board_url_title))
            .setView(input)
            .setPositiveButton(h.str(R.string.common_save)) { _, _ ->
                saveFamilyBoardConfig(cur.copy(url = input.text.toString()))
            }
            .setNegativeButton(h.str(R.string.common_cancel), null)
            .show()
    }

    private fun editFamilyBoardToken(cur: FamilyBoardMath.Config) {
        val input = h.act.inputField(h.str(R.string.set_family_board_token_hint), "")
        h.act.darkDialog()
            .setTitle(h.str(R.string.set_family_board_token_title))
            .setView(input)
            .setPositiveButton(h.str(R.string.common_save)) { _, _ ->
                saveFamilyBoardConfig(cur.copy(token = input.text.toString()))
            }
            .setNegativeButton(h.str(R.string.common_cancel), null)
            .show()
    }

    private fun pickFamilyBoardPoll(cur: FamilyBoardMath.Config) {
        val options = listOf(30, 60, 120, 300)
        val labels = options.map { h.str(R.string.set_family_board_poll_sec, it) }
        val curSec = FamilyBoardMath.clampPollSeconds(cur.pollSeconds)
        val idx = options.indexOf(curSec).let { if (it >= 0) it else 1 }
        h.act.pickDialog(h.str(R.string.set_family_board_poll_title), labels, idx) { i ->
            saveFamilyBoardConfig(cur.copy(pollSeconds = options[i]))
        }
    }

    private fun onOff(name: String): String =
        if (Extras.feature(name)) h.str(R.string.common_on) else h.str(R.string.common_off)

    /**
     * 功能开关统一走这一处：写回 NAS 成功才更新电视本机。
     * 打开远程控制时顺手 nudge 一次，不用等下一个 15 秒轮询。
     */
    private fun toggleFeature(name: String, label: String) {
        val next = !Extras.feature(name)
        h.save({ root: JSONObject ->
            val o = root.optJSONObject("features") ?: JSONObject().also { root.put("features", it) }
            o.put(name, next)
        }, {
            Extras.saveFeatures(Features(Extras.features().on + (name to next)))
            if (name == "remoteControl" && next) RemoteControl.nudge()
            if (name == "familyBoard" && next) FamilyBoardStore.refreshNowAsync()
        }, label)
    }

    /** 排障用：版本、构建时间、功能开关现状一次看全，不用连电脑 */
    private fun showAbout() {
        val switches = featureNames.entries.joinToString("\n") { (k, res) ->
            "${h.str(res)}：${if (Extras.feature(k)) h.str(R.string.word_on) else h.str(R.string.word_off)}"
        }
        val anomalies = ClockGuard.anomalyCount()
        val msg = buildString {
            append(h.str(R.string.set_about_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
            append(h.str(R.string.set_about_built, BuildConfig.BUILD_TIME))
            append(
                h.str(
                    R.string.set_about_config_ver,
                    Extras.configVersion().ifBlank { h.str(R.string.config_version_unset) }
                )
            )
            append(h.str(R.string.set_about_pkg, h.act.packageName))
            append(h.str(R.string.set_about_features))
            append(switches)
            append(h.str(R.string.set_about_ext, Extras.extMsToday() / 60_000L))
            append(h.str(R.string.set_about_mode, ExtWatchTracker.modeText(h.act)))
            append(h.str(R.string.set_about_remote, Store.playlistShare, RemoteControl.controlPath()))
            append(
                h.str(R.string.set_about_last_cmd, Store.lastControlAt.ifBlank { h.str(R.string.word_none) })
            )
            if (Extras.remoteLockActive()) append(
                h.str(R.string.set_about_remote_lock, Extras.remoteLockRemainingMs() / 60_000L + 1)
            )
            if (anomalies > 0) {
                append(h.str(R.string.set_about_anomaly, anomalies))
                if (ClockGuard.frozen()) append(h.str(R.string.set_about_frozen))
            }
        }
        h.act.darkDialog()
            .setTitle(h.str(R.string.set_about_title))
            .setMessage(msg)
            .setPositiveButton(h.str(R.string.common_got_it), null)
            .show()
    }
}
