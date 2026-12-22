package com.family.curated

import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.family.curated.data.CardType
import com.family.curated.data.ClockGuard
import com.family.curated.data.DailyLogMath
import com.family.curated.data.DailyLogStore
import com.family.curated.data.Extras
import com.family.curated.data.KioskKeys
import com.family.curated.data.LearningLibrary
import com.family.curated.data.PlaylistParser
import com.family.curated.data.ReportMath
import com.family.curated.data.Store
import com.family.curated.data.StudyReportMath
import com.family.curated.databinding.ActivityReportHubBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 电视端统一「学习报告」中心（免 PIN，首页与家长控制概览共用）。
 * 顶部 3-Tab（每日记录 / 学情总览 / 看片周报），遥控器左右即时切页，按一次返回直接回首页。
 * 全只读，不启动 WatchClock，不影响观看时长账本。
 */
class ReportHubActivity : AppCompatActivity() {

    companion object {
        const val TAB_DAILY = 0
        const val TAB_STUDY = 1
        const val TAB_WEEK = 2
    }

    private lateinit var b: ActivityReportHubBinding
    private val dateFmt = SimpleDateFormat("MM-dd", Locale.CHINA)

    private var activeTab = TAB_DAILY
    private var days: List<DailyLogMath.DayRecord> = emptyList()
    private var selectedDayIdx = 0
    private var dayAdapter: DayAdapter? = null

    private var dailyBadgeText = ""
    private var studyBadgeText = ""
    private var weekBadgeText = ""
    private var lastWeakItems: List<StudyReportMath.WeakItem> = emptyList()
    private var pausedOnce = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (KioskKeys.systemBlocked(keyCode)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Extras.init(this)
        DailyLogStore.init(this)
        b = ActivityReportHubBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.rvDays.layoutManager = LinearLayoutManager(this)
        setupTabs()
        setupDetailScroll()
        setupReviewButtons()
        renderAll()
        selectTab(TAB_DAILY)
        b.tabDaily.post { b.tabDaily.requestFocus() }
    }

    private fun dailyReviewButtons(): List<TextView> =
        listOf(b.btnReviewWords, b.btnReviewHanzi, b.btnReviewPinyin, b.btnReviewPoems)

    private fun setupReviewButtons() {
        val scrollStepPx = (220 * resources.displayMetrics.density).toInt().coerceAtLeast(180)
        val detailBtns = dailyReviewButtons()
        (detailBtns + b.btnReviewWeak).forEach { btn ->
            btn.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.035f else 1f).scaleY(if (has) 1.035f else 1f)
                    .setDuration(100).start()
                if (has && v != b.btnReviewWeak) {
                    v.post {
                        val card = v.parent as? View ?: v
                        b.svDetail.smoothScrollTo(0, (card.top - 12).coerceAtLeast(0))
                    }
                }
            }
        }
        detailBtns.forEachIndexed { idx, btn ->
            btn.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        focusSelectedDayRow()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        val prevBtn = detailBtns.subList(0, idx).lastOrNull { it.visibility == View.VISIBLE }
                        when {
                            prevBtn != null -> prevBtn.requestFocus()
                            b.svDetail.scrollY > 0 -> b.svDetail.smoothScrollBy(0, -scrollStepPx)
                            else -> b.tabDaily.requestFocus()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val nextBtn = detailBtns.subList(idx + 1, detailBtns.size)
                            .firstOrNull { it.visibility == View.VISIBLE }
                        if (nextBtn != null) {
                            nextBtn.requestFocus()
                        } else {
                            b.svDetail.smoothScrollBy(0, scrollStepPx)
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        b.btnReviewWeak.setOnClickListener {
            WordCheckInActivity.launchWeakReview(this, lastWeakItems)
        }
    }

    private fun setupDetailScroll() {
        val scrollStepPx = (220 * resources.displayMetrics.density).toInt().coerceAtLeast(180)
        b.svDetail.setOnFocusChangeListener { _, _ -> updateDetailScrollHint() }
        b.svDetail.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    b.svDetail.smoothScrollBy(0, scrollStepPx)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (b.svDetail.scrollY > 0) {
                        b.svDetail.smoothScrollBy(0, -scrollStepPx)
                    } else {
                        b.tabDaily.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    focusSelectedDayRow()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }

        b.svWeekFindings.setOnFocusChangeListener { _, _ -> updateWeekScrollHint() }
        b.svWeekFindings.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    b.svWeekFindings.smoothScrollBy(0, scrollStepPx)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (b.svWeekFindings.scrollY > 0) {
                        b.svWeekFindings.smoothScrollBy(0, -scrollStepPx)
                    } else {
                        b.tabWeek.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    b.tabWeek.requestFocus()
                    true
                }
                else -> false
            }
        }
    }

    private fun updateWeekScrollHint() {
        b.svWeekFindings.post {
            val child = b.svWeekFindings.getChildAt(0)
            val canScroll = child != null && child.height > (b.svWeekFindings.height - b.svWeekFindings.paddingTop - b.svWeekFindings.paddingBottom)
            when {
                b.svWeekFindings.hasFocus() -> {
                    b.tvWeekScrollHint.visibility = View.VISIBLE
                    b.tvWeekScrollHint.text = getString(R.string.week_hint_scrolling)
                }
                canScroll -> {
                    b.tvWeekScrollHint.visibility = View.VISIBLE
                    b.tvWeekScrollHint.text = getString(R.string.week_hint_enter_scroll)
                }
                else -> {
                    b.tvWeekScrollHint.visibility = View.GONE
                }
            }
        }
    }

    private fun focusSelectedDayRow() {
        val vh = b.rvDays.findViewHolderForAdapterPosition(selectedDayIdx)
        if (vh != null) {
            vh.itemView.requestFocus()
        } else {
            b.rvDays.scrollToPosition(selectedDayIdx)
            b.rvDays.post {
                b.rvDays.findViewHolderForAdapterPosition(selectedDayIdx)?.itemView?.requestFocus()
                    ?: b.tabDaily.requestFocus()
            }
        }
    }

    private fun updateDetailScrollHint() {
        b.svDetail.post {
            val child = b.svDetail.getChildAt(0)
            val canScroll = child != null && child.height > (b.svDetail.height - b.svDetail.paddingTop - b.svDetail.paddingBottom)
            when {
                b.svDetail.hasFocus() -> {
                    b.tvDetailScrollHint.visibility = View.VISIBLE
                    b.tvDetailScrollHint.text = getString(R.string.daily_log_hint_scrolling)
                }
                canScroll -> {
                    b.tvDetailScrollHint.visibility = View.VISIBLE
                    b.tvDetailScrollHint.text = getString(R.string.daily_log_hint_enter_detail)
                }
                else -> {
                    b.tvDetailScrollHint.visibility = View.GONE
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pausedOnce = true
    }

    override fun onResume() {
        super.onResume()
        renderAll()
        updateTabVisuals()
        if (pausedOnce) {
            pausedOnce = false
            when (activeTab) {
                TAB_DAILY -> b.rvDays.post { focusSelectedDayRow() }
                TAB_STUDY -> b.btnReviewWeak.post {
                    if (b.btnReviewWeak.visibility == View.VISIBLE) b.btnReviewWeak.requestFocus()
                    else b.tabStudy.requestFocus()
                }
            }
        }
    }

    private fun setupTabs() {
        val tabs = listOf(b.tabDaily to TAB_DAILY, b.tabStudy to TAB_STUDY, b.tabWeek to TAB_WEEK)
        tabs.forEach { (view, tabIdx) ->
            view.setOnClickListener { selectTab(tabIdx) }
            view.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f)
                    .setDuration(90).start()
                if (has) selectTab(tabIdx)
            }
        }
    }

    private fun selectTab(tabIdx: Int) {
        activeTab = tabIdx
        b.panelDaily.visibility = if (tabIdx == TAB_DAILY) View.VISIBLE else View.GONE
        b.panelStudy.visibility = if (tabIdx == TAB_STUDY) View.VISIBLE else View.GONE
        b.panelWeek.visibility = if (tabIdx == TAB_WEEK) View.VISIBLE else View.GONE
        updateTabVisuals()
        if (tabIdx == TAB_DAILY) updateDetailScrollHint()
        if (tabIdx == TAB_WEEK) updateWeekScrollHint()
    }

    private fun updateTabVisuals() {
        val tabs = listOf(b.tabDaily to TAB_DAILY, b.tabStudy to TAB_STUDY, b.tabWeek to TAB_WEEK)
        tabs.forEach { (tv, idx) ->
            val selected = idx == activeTab
            tv.isSelected = selected
            tv.setTextColor(
                if (selected) Color.parseColor("#6EE7B7") else getColor(R.color.text_secondary)
            )
        }
        b.tvHubBadge.text = when (activeTab) {
            TAB_DAILY -> dailyBadgeText
            TAB_STUDY -> studyBadgeText
            else -> weekBadgeText
        }
    }

    private fun renderAll() {
        renderDailyTab()
        renderStudyTab()
        renderWeekTab()
    }

    // ==================== Tab 0: 每日记录 ====================

    private fun statusOfRecord(rec: DailyLogMath.DayRecord): DailyLogMath.DayStatus {
        val pyOn = Extras.feature("pinyinCheckIn")
        val pyRequired = pyOn && (rec.day == ClockGuard.day() || rec.pinyin.isNotEmpty() || rec.pinyinDone)
        return DailyLogMath.statusOf(rec, pinyinRequired = pyRequired)
    }

    private fun renderDailyTab() {
        days = DailyLogStore.recentDays(30)
        var completeCnt = 0
        var partialCnt = 0
        var noneCnt = 0
        for (d in days) {
            when (statusOfRecord(d)) {
                DailyLogMath.DayStatus.COMPLETE -> completeCnt++
                DailyLogMath.DayStatus.PARTIAL -> partialCnt++
                DailyLogMath.DayStatus.NONE -> noneCnt++
            }
        }
        dailyBadgeText = getString(R.string.daily_log_summary_badge, completeCnt, partialCnt, noneCnt)

        if (selectedDayIdx >= days.size) selectedDayIdx = 0
        val ad = DayAdapter(days) { pos ->
            val prev = selectedDayIdx
            selectedDayIdx = pos
            if (prev != pos) {
                dayAdapter?.notifyItemChanged(prev)
                dayAdapter?.notifyItemChanged(pos)
            }
            renderDayDetail(days[pos])
        }
        dayAdapter = ad
        b.rvDays.adapter = ad
        if (days.isNotEmpty()) {
            renderDayDetail(days[selectedDayIdx])
        }
    }

    private fun renderDayDetail(rec: DailyLogMath.DayRecord) {
        b.svDetail.scrollTo(0, 0)
        b.tvDetailDay.text = rec.day
        val st = statusOfRecord(rec)
        b.tvDetailStatus.text = statusLabel(st)
        b.tvDetailStatus.setTextColor(statusColor(st))
        val mins = (rec.watchMs / 60_000L).toInt()
        b.tvDetailWatch.text = if (mins > 0) {
            getString(R.string.daily_log_watch_min, mins)
        } else {
            getString(R.string.daily_log_watch_none)
        }

        if (st == DailyLogMath.DayStatus.NONE) {
            b.tvEmptyDay.visibility = View.VISIBLE
            b.cardVideos.visibility = View.GONE
            b.cardWords.visibility = View.GONE
            b.cardHanzi.visibility = View.GONE
            b.cardPinyin.visibility = View.GONE
            b.cardPoems.visibility = View.GONE
            b.cardCorner.visibility = View.GONE
            b.btnReviewWords.visibility = View.GONE
            b.btnReviewHanzi.visibility = View.GONE
            b.btnReviewPinyin.visibility = View.GONE
            b.btnReviewPoems.visibility = View.GONE
            updateDetailScrollHint()
            return
        }

        val showPinyinCard = Extras.feature("pinyinCheckIn") || rec.pinyin.isNotEmpty() || rec.pinyinDone
        b.tvEmptyDay.visibility = View.GONE
        b.cardVideos.visibility = View.VISIBLE
        b.cardWords.visibility = View.VISIBLE
        b.cardHanzi.visibility = View.VISIBLE
        b.cardPinyin.visibility = if (showPinyinCard) View.VISIBLE else View.GONE
        b.cardPoems.visibility = View.VISIBLE
        b.cardCorner.visibility = if (rec.arts.isNotEmpty()) View.VISIBLE else View.GONE

        b.tvVideoTitle.text = getString(
            if (rec.videoDone) R.string.daily_log_sec_video_done else R.string.daily_log_sec_video,
            rec.videos.size
        )
        b.tvVideoList.text = if (rec.videos.isEmpty()) {
            getString(R.string.daily_log_none_item)
        } else {
            rec.videos.joinToString("\n") { "• ${it.title}" }
        }

        bindCardGroup(
            dayKey = rec.day,
            cardType = CardType.WORD,
            entries = rec.words,
            done = rec.wordDone,
            reviewedIds = rec.reviewed,
            titleTv = b.tvWordTitle,
            knowTv = b.tvWordKnow,
            unknownTv = b.tvWordUnknown,
            reviewBtn = b.btnReviewWords,
            doneTitleRes = R.string.daily_log_sec_word_done,
            normalTitleRes = R.string.daily_log_sec_word,
            reviewTitleRes = R.string.review_title_word,
            reviewBtnRes = R.string.daily_log_btn_review_words,
            reviewBtnDoneRes = R.string.daily_log_btn_review_words_done
        )
        bindCardGroup(
            dayKey = rec.day,
            cardType = CardType.TEXT,
            entries = rec.hanzi,
            done = rec.hanziDone,
            reviewedIds = rec.reviewed,
            titleTv = b.tvHanziTitle,
            knowTv = b.tvHanziKnow,
            unknownTv = b.tvHanziUnknown,
            reviewBtn = b.btnReviewHanzi,
            doneTitleRes = R.string.daily_log_sec_hanzi_done,
            normalTitleRes = R.string.daily_log_sec_hanzi,
            reviewTitleRes = R.string.review_title_hanzi,
            reviewBtnRes = R.string.daily_log_btn_review_hanzi,
            reviewBtnDoneRes = R.string.daily_log_btn_review_hanzi_done
        )

        if (showPinyinCard) {
            bindCardGroup(
                dayKey = rec.day,
                cardType = CardType.PINYIN,
                entries = rec.pinyin,
                done = rec.pinyinDone,
                reviewedIds = rec.reviewed,
                titleTv = b.tvPinyinLogTitle,
                knowTv = b.tvPinyinLogKnow,
                unknownTv = b.tvPinyinLogUnknown,
                reviewBtn = b.btnReviewPinyin,
                doneTitleRes = R.string.daily_log_sec_pinyin_done,
                normalTitleRes = R.string.daily_log_sec_pinyin,
                reviewTitleRes = R.string.review_title_pinyin,
                reviewBtnRes = R.string.daily_log_btn_review_pinyin,
                reviewBtnDoneRes = R.string.daily_log_btn_review_pinyin_done
            )
        } else {
            b.btnReviewPinyin.visibility = View.GONE
        }

        bindCardGroup(
            dayKey = rec.day,
            cardType = CardType.POEM,
            entries = rec.poems,
            done = rec.poemDone,
            reviewedIds = rec.reviewed,
            titleTv = b.tvPoemLogTitle,
            knowTv = b.tvPoemLogKnow,
            unknownTv = b.tvPoemLogUnknown,
            reviewBtn = b.btnReviewPoems,
            doneTitleRes = R.string.daily_log_sec_poem_done,
            normalTitleRes = R.string.daily_log_sec_poem,
            reviewTitleRes = R.string.review_title_poem,
            reviewBtnRes = R.string.daily_log_btn_review_poems,
            reviewBtnDoneRes = R.string.daily_log_btn_review_poems_done
        )

        if (rec.arts.isNotEmpty()) {
            b.tvCornerTitle.text = getString(R.string.daily_log_sec_art, rec.arts.size)
            val joined = rec.arts.joinToString("  ") { formatCornerItem(it) }
            b.tvCornerList.text = joined
        }
        updateDetailScrollHint()
    }

    private fun bindCardGroup(
        dayKey: String,
        cardType: CardType,
        entries: List<DailyLogMath.CardEntry>,
        done: Boolean,
        reviewedIds: Set<String>,
        titleTv: TextView,
        knowTv: TextView,
        unknownTv: TextView,
        reviewBtn: TextView?,
        doneTitleRes: Int,
        normalTitleRes: Int,
        reviewTitleRes: Int,
        reviewBtnRes: Int,
        reviewBtnDoneRes: Int
    ) {
        titleTv.text = getString(if (done) doneTitleRes else normalTitleRes, entries.size)
        val knowList = entries.filter {
            it.outcome == DailyLogMath.OUTCOME_KNOW ||
                it.outcome == DailyLogMath.OUTCOME_GRADUATE ||
                it.outcome == DailyLogMath.OUTCOME_MASTERED
        }
        val unknownList = entries.filter {
            it.outcome == DailyLogMath.OUTCOME_UNKNOWN ||
                it.outcome == DailyLogMath.OUTCOME_LEARNING
        }

        if (entries.isEmpty()) {
            knowTv.visibility = View.VISIBLE
            knowTv.setTextColor(getColor(R.color.text_secondary))
            knowTv.text = getString(R.string.daily_log_none_item)
            unknownTv.visibility = View.GONE
            reviewBtn?.visibility = View.GONE
            return
        }

        if (knowList.isNotEmpty()) {
            knowTv.visibility = View.VISIBLE
            knowTv.setTextColor(getColor(R.color.done_green))
            val text = knowList.joinToString(" · ") { c ->
                if (c.outcome == DailyLogMath.OUTCOME_GRADUATE) "${c.title}🉐" else c.title
            }
            knowTv.text = getString(R.string.daily_log_know_row, knowList.size, text)
        } else {
            knowTv.visibility = View.GONE
        }

        if (unknownList.isNotEmpty()) {
            unknownTv.visibility = View.VISIBLE
            val text = unknownList.joinToString(" · ") { c ->
                if (c.id in reviewedIds) getString(R.string.daily_log_item_reviewed, c.title)
                else c.title
            }
            unknownTv.text = getString(R.string.daily_log_unknown_row, unknownList.size, text)

            if (reviewBtn != null && reviewBtnRes != 0) {
                val allReviewed = unknownList.all { it.id in reviewedIds }
                reviewBtn.visibility = View.VISIBLE
                reviewBtn.text = getString(
                    if (allReviewed) reviewBtnDoneRes else reviewBtnRes,
                    unknownList.size
                )
                reviewBtn.setOnClickListener {
                    WordCheckInActivity.launchReview(
                        context = this,
                        cardIds = unknownList.map { it.id },
                        title = getString(reviewTitleRes),
                        sourceDay = dayKey,
                        fallbackTitles = unknownList.associate { it.id to it.title },
                        fallbackType = cardType
                    )
                }
            }
        } else {
            unknownTv.visibility = View.GONE
            reviewBtn?.visibility = View.GONE
        }
    }

    private fun formatCornerItem(c: DailyLogMath.CardEntry): String {
        val mark = if (c.outcome == DailyLogMath.OUTCOME_LEARNING) "⭐" else "✓"
        return "$mark${c.title}"
    }

    private fun statusLabel(st: DailyLogMath.DayStatus): String = when (st) {
        DailyLogMath.DayStatus.COMPLETE -> getString(R.string.daily_log_status_complete)
        DailyLogMath.DayStatus.PARTIAL -> getString(R.string.daily_log_status_partial)
        DailyLogMath.DayStatus.NONE -> getString(R.string.daily_log_status_none)
    }

    private fun statusColor(st: DailyLogMath.DayStatus): Int = when (st) {
        DailyLogMath.DayStatus.COMPLETE -> getColor(R.color.done_green)
        DailyLogMath.DayStatus.PARTIAL -> Color.parseColor("#FBBF24")
        DailyLogMath.DayStatus.NONE -> getColor(R.color.text_dim)
    }

    // ==================== Tab 1: 学情总览 ====================

    private fun renderStudyTab() {
        val learning = Extras.learning()
        val (words, _) = LearningLibrary.loadOnlineWords(Store.cachedLearningJson)
        val hanzi = LearningLibrary.loadHanziCards(learning)
        val pinyin = if (Extras.feature("pinyinCheckIn")) LearningLibrary.loadPinyinCards(learning) else emptyList()
        val poems = learning.custom.filter { it.type == CardType.POEM }.ifEmpty { LearningLibrary.poems }
        val arts = learning.custom.filter { it.type == CardType.ART }.ifEmpty { LearningLibrary.arts }

        val report = StudyReportMath.build(
            words = words,
            hanzi = hanzi,
            poems = poems,
            arts = arts,
            memories = Extras.allWordMemories(),
            timestamps = Extras.allMasteryTimestamps(),
            todayDayKey = ClockGuard.day(),
            nowMs = ClockGuard.now(),
            pinyin = pinyin
        )

        val totalPct = if (report.totalCards > 0) report.totalMastered * 100 / report.totalCards else 0
        studyBadgeText = getString(R.string.study_summary_badge, report.totalMastered, report.totalCards, totalPct)

        fun bindStat(type: CardType, statTv: TextView, pb: ProgressBar, subTv: TextView) {
            val s = report.byType.firstOrNull { it.type == type } ?: return
            statTv.text = getString(R.string.study_stat_ratio, s.mastered, s.total, s.percent)
            pb.progress = s.percent
            subTv.text = getString(R.string.study_stat_sub, s.learning, s.unmarked)
        }

        bindStat(CardType.WORD, b.tvWordStat, b.pbWord, b.tvWordSub)
        bindStat(CardType.TEXT, b.tvHanziStat, b.pbHanzi, b.tvHanziSub)
        if (pinyin.isNotEmpty()) {
            b.cardStudyPinyin.visibility = View.VISIBLE
            bindStat(CardType.PINYIN, b.tvPinyinStat, b.pbPinyin, b.tvPinyinSub)
        } else {
            b.cardStudyPinyin.visibility = View.GONE
        }
        bindStat(CardType.POEM, b.tvPoemStat, b.pbPoem, b.tvPoemSub)
        bindStat(CardType.ART, b.tvArtStat, b.pbArt, b.tvArtSub)

        lastWeakItems = report.weakItems
        b.tvWeakTitle.text = getString(R.string.study_weak_title_count, report.weakItems.size)
        if (report.weakItems.isEmpty()) {
            b.btnReviewWeak.visibility = View.GONE
        } else {
            b.btnReviewWeak.visibility = View.VISIBLE
            b.btnReviewWeak.text = getString(R.string.study_btn_review_weak, report.weakItems.size)
        }
        b.tvWeakList.text = if (report.weakItems.isEmpty()) {
            getString(R.string.study_weak_empty)
        } else {
            val shown = report.weakItems.take(18).joinToString("   ") { w ->
                val tag = if (w.isMarkedLearning) "⭐" else "🔄"
                "$tag ${w.card.title}"
            }
            if (report.weakItems.size > 18) {
                shown + "\n" + getString(R.string.study_more_hint, report.weakItems.size - 18)
            } else shown
        }

        b.tvRecentTitle.text = getString(R.string.study_recent_title_count, report.recentMastered.size)
        b.tvRecentList.text = if (report.recentMastered.isEmpty()) {
            getString(R.string.study_recent_empty)
        } else {
            val shown = report.recentMastered.take(12).joinToString("\n") { r ->
                val day = dateFmt.format(Date(r.timestampMs))
                "$day  [${r.card.type.label}]  ${r.card.title}"
            }
            if (report.recentMastered.size > 12) {
                shown + "\n" + getString(R.string.study_more_hint, report.recentMastered.size - 12)
            } else shown
        }
    }

    // ==================== Tab 2: 看片周报 ====================

    private fun renderWeekTab() {
        val today = Extras.day()
        val rows = ReportMath.buildWeek(
            today = today,
            watchMs = { Extras.watchMsOn(it) },
            extMs = { Extras.extMsOn(it) },
            doneOf = { Extras.isCheckedIn(it) }
        )
        val limitMinutes = Extras.schedule()?.dailyLimitMinutes ?: 0
        val limitMs = limitMinutes * 60_000L
        val scale = ReportMath.scaleMax(rows, limitMs)
        val empty = ReportMath.isEmpty(rows)

        val rangeText = ReportMath.weekRangeText(today)
        weekBadgeText = if (empty) {
            getString(R.string.week_badge_empty, rangeText)
        } else {
            getString(R.string.week_badge_total, rangeText, ReportMath.durationText(ReportMath.totalMs(rows)))
        }

        b.chart.setData(if (empty) emptyList() else rows, scale, limitMs)

        val parts = ArrayList<String>(4)
        parts.add(getString(R.string.week_hint_max, ReportMath.durationText(scale)))
        if (limitMs > 0L) parts.add(getString(R.string.week_hint_limit, limitMinutes))
        if (!empty) {
            parts.add(getString(R.string.week_hint_avg, ReportMath.durationText(ReportMath.averageMs(rows))))
            val ext = ReportMath.extMs(rows)
            if (ext > 0L) parts.add(getString(R.string.week_hint_ext, ReportMath.durationText(ext)))
        }
        b.tvChartHint.text = parts.joinToString(" · ")

        b.tvStreak.text = getString(R.string.week_streak_days, Extras.streak())
        val subLines = ArrayList<String>(3)
        subLines.add(getString(R.string.week_streak_line1, Extras.bestStreak(), ReportMath.doneDays(rows)))
        subLines.add(getString(R.string.week_streak_line2, Extras.stamps().size, Extras.videosTotal()))
        if (!empty) {
            subLines.add(getString(R.string.week_streak_line3, rows.sumOf { Extras.videosOn(it.date) }))
        }
        b.tvStreakSub.text = subLines.joinToString("\n")

        val names = playlistTitles()
        fun nameOf(key: String): String = names[key] ?: ReportMath.pathTitle(key)

        val repeat = ReportMath.topRepeated(Extras.playedDaysOn(rows.map { it.date }))
        b.tvRepeat.text = if (repeat.isEmpty()) {
            getString(R.string.week_repeat_empty)
        } else {
            val joined = repeat.joinToString("、") {
                getString(R.string.week_repeat_item, nameOf(it.key), it.value)
            }
            getString(R.string.week_repeat_prefix, joined)
        }

        val half = ReportMath.halfWatched(Store.allProgress())
        b.tvHalf.text = if (half.isEmpty()) {
            getString(R.string.week_half_empty)
        } else {
            val joined = half.joinToString("\n") {
                getString(R.string.week_half_item, nameOf(it.key), it.value)
            }
            getString(R.string.week_half_prefix, joined)
        }
        b.svWeekFindings.scrollTo(0, 0)
        updateWeekScrollHint()
    }

    private fun playlistTitles(): Map<String, String> {
        val raw = Store.cachedPlaylist ?: return emptyMap()
        val pl = runCatching { PlaylistParser.parse(raw) }.getOrNull() ?: return emptyMap()
        return pl.sections.flatMap { it.items }.associate { it.key() to it.title }
    }

    // ==================== 左侧日期列表 Adapter ====================

    private inner class DayAdapter(
        private val items: List<DailyLogMath.DayRecord>,
        private val onSelect: (Int) -> Unit
    ) : RecyclerView.Adapter<DayAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val root: View = v.findViewById(R.id.rowRoot)
            val bar: View = v.findViewById(R.id.focusBar)
            val tvDate: TextView = v.findViewById(R.id.tvDayDate)
            val tvStatus: TextView = v.findViewById(R.id.tvDayStatus)
            val tvMeta: TextView = v.findViewById(R.id.tvDayMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_daily_log_day, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val rec = items[position]
            val st = statusOfRecord(rec)
            holder.tvDate.text = rec.day
            holder.tvStatus.text = statusLabel(st)
            holder.tvStatus.setTextColor(statusColor(st))
            val mins = (rec.watchMs / 60_000L).toInt()
            holder.tvMeta.text = if (st == DailyLogMath.DayStatus.NONE) {
                if (mins > 0) getString(R.string.daily_log_meta_watch_only, mins)
                else getString(R.string.daily_log_meta_none)
            } else if (Extras.feature("pinyinCheckIn") || rec.pinyin.isNotEmpty() || rec.pinyinDone) {
                getString(
                    R.string.daily_log_meta_counts_v3,
                    rec.words.size, rec.hanzi.size, rec.pinyin.size, rec.poems.size, rec.videos.size, mins
                )
            } else {
                getString(
                    R.string.daily_log_meta_counts_v2,
                    rec.words.size, rec.hanzi.size, rec.poems.size, rec.videos.size, mins
                )
            }

            holder.root.isSelected = position == selectedDayIdx
            holder.root.nextFocusUpId = if (position == 0) R.id.tabDaily else View.NO_ID
            holder.root.nextFocusRightId = R.id.svDetail
            holder.root.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event?.action == KeyEvent.ACTION_DOWN) {
                    val firstBtn = dailyReviewButtons().firstOrNull { it.visibility == View.VISIBLE }
                    if (firstBtn != null) {
                        firstBtn.requestFocus()
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
            holder.root.setOnClickListener {
                val p = holder.bindingAdapterPosition
                if (p in items.indices) onSelect(p)
                b.svDetail.requestFocus()
            }
            holder.root.setOnFocusChangeListener { v, has ->
                holder.bar.visibility = if (has) View.VISIBLE else View.INVISIBLE
                v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.02f else 1f)
                    .setDuration(90).start()
                if (has) {
                    val p = holder.bindingAdapterPosition
                    if (p in items.indices) onSelect(p)
                }
            }
        }
    }
}
