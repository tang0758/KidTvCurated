package com.family.curated

import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.family.curated.data.CardType
import com.family.curated.data.DailyLogMath
import com.family.curated.data.DailyLogStore
import com.family.curated.data.Extras
import com.family.curated.data.KioskKeys
import com.family.curated.data.Store
import com.family.curated.databinding.ActivityDailyLogBinding

/**
 * 电视端「每日学习记录」页（设置 → 概览）。
 * 左侧为近 30 天连续日期列表（遥控器上下切换，含未学习天数），右侧实时显示选中日期的完整学习明细。
 */
class DailyLogActivity : AppCompatActivity() {

    private lateinit var b: ActivityDailyLogBinding
    private var days: List<DailyLogMath.DayRecord> = emptyList()
    private var selectedIndex = 0
    private var adapter: DayAdapter? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (KioskKeys.systemBlocked(keyCode)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Extras.init(this)
        DailyLogStore.init(this)
        b = ActivityDailyLogBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.rvDays.layoutManager = LinearLayoutManager(this)
        setupReviewButtons()
        render()
    }

    private fun setupReviewButtons() {
        listOf(b.btnReviewWords, b.btnReviewHanzi).forEach { btn ->
            btn.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.035f else 1f).scaleY(if (has) 1.035f else 1f)
                    .setDuration(100).start()
                if (has) {
                    v.post {
                        val card = v.parent as? View ?: v
                        b.svDetail.smoothScrollTo(0, (card.top - 16).coerceAtLeast(0))
                    }
                }
            }
            btn.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && event?.action == KeyEvent.ACTION_DOWN) {
                    focusSelectedDayRow()
                    true
                } else {
                    false
                }
            }
        }
    }

    private fun focusSelectedDayRow() {
        b.rvDays.scrollToPosition(selectedIndex)
        b.rvDays.post {
            b.rvDays.findViewHolderForAdapterPosition(selectedIndex)?.itemView?.requestFocus()
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        days = DailyLogStore.recentDays(30)
        var completeCnt = 0
        var partialCnt = 0
        var noneCnt = 0
        for (d in days) {
            when (DailyLogMath.statusOf(d)) {
                DailyLogMath.DayStatus.COMPLETE -> completeCnt++
                DailyLogMath.DayStatus.PARTIAL -> partialCnt++
                DailyLogMath.DayStatus.NONE -> noneCnt++
            }
        }
        b.tvDailyLogSummary.text = getString(
            R.string.daily_log_summary_badge,
            completeCnt, partialCnt, noneCnt
        )

        if (selectedIndex >= days.size) selectedIndex = 0
        val ad = DayAdapter(days) { pos ->
            selectedIndex = pos
            renderDetail(days[pos])
        }
        adapter = ad
        b.rvDays.adapter = ad
        if (days.isNotEmpty()) {
            renderDetail(days[selectedIndex])
            focusSelectedDayRow()
        }
    }

    private fun renderDetail(rec: DailyLogMath.DayRecord) {
        b.svDetail.scrollTo(0, 0)
        b.tvDetailDay.text = rec.day
        val st = DailyLogMath.statusOf(rec)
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
            b.cardCorner.visibility = View.GONE
            return
        }

        b.tvEmptyDay.visibility = View.GONE
        b.cardVideos.visibility = View.VISIBLE
        b.cardWords.visibility = View.VISIBLE
        b.cardHanzi.visibility = View.VISIBLE
        b.cardCorner.visibility = View.VISIBLE

        // 必看视频
        b.tvVideoTitle.text = getString(
            if (rec.videoDone) R.string.daily_log_sec_video_done else R.string.daily_log_sec_video,
            rec.videos.size
        )
        b.tvVideoList.text = if (rec.videos.isEmpty()) {
            getString(R.string.daily_log_none_item)
        } else {
            rec.videos.joinToString("\n") { "• ${it.title}" }
        }

        // 英语打卡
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

        // 汉字打卡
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

        // 锁屏学习角（唐诗 + 名画）
        val cornerCount = rec.poems.size + rec.arts.size
        b.tvCornerTitle.text = getString(R.string.daily_log_sec_corner, cornerCount)
        if (cornerCount == 0) {
            b.tvCornerList.text = getString(R.string.daily_log_none_item)
        } else {
            val lines = ArrayList<String>(2)
            if (rec.poems.isNotEmpty()) {
                val joined = rec.poems.joinToString("  ") { formatCornerItem(it) }
                lines.add(getString(R.string.daily_log_corner_poem_row, joined))
            }
            if (rec.arts.isNotEmpty()) {
                val joined = rec.arts.joinToString("  ") { formatCornerItem(it) }
                lines.add(getString(R.string.daily_log_corner_art_row, joined))
            }
            b.tvCornerList.text = lines.joinToString("\n")
        }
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
        reviewBtn: TextView,
        doneTitleRes: Int,
        normalTitleRes: Int,
        reviewTitleRes: Int,
        reviewBtnRes: Int,
        reviewBtnDoneRes: Int
    ) {
        titleTv.text = getString(if (done) doneTitleRes else normalTitleRes, entries.size)
        val knowList = entries.filter {
            it.outcome == DailyLogMath.OUTCOME_KNOW || it.outcome == DailyLogMath.OUTCOME_GRADUATE
        }
        val unknownList = entries.filter { it.outcome == DailyLogMath.OUTCOME_UNKNOWN }

        if (entries.isEmpty()) {
            knowTv.visibility = View.VISIBLE
            knowTv.setTextColor(getColor(R.color.text_secondary))
            knowTv.text = getString(R.string.daily_log_none_item)
            unknownTv.visibility = View.GONE
            reviewBtn.visibility = View.GONE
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

            val allReviewed = unknownList.all { it.id in reviewedIds }
            reviewBtn.visibility = View.VISIBLE
            reviewBtn.text = getString(if (allReviewed) reviewBtnDoneRes else reviewBtnRes, unknownList.size)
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
        } else {
            unknownTv.visibility = View.GONE
            reviewBtn.visibility = View.GONE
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
            val st = DailyLogMath.statusOf(rec)
            holder.tvDate.text = rec.day
            holder.tvStatus.text = statusLabel(st)
            holder.tvStatus.setTextColor(statusColor(st))
            val mins = (rec.watchMs / 60_000L).toInt()
            holder.tvMeta.text = if (st == DailyLogMath.DayStatus.NONE) {
                if (mins > 0) getString(R.string.daily_log_meta_watch_only, mins)
                else getString(R.string.daily_log_meta_none)
            } else {
                getString(
                    R.string.daily_log_meta_counts,
                    rec.words.size, rec.hanzi.size, rec.videos.size, mins
                )
            }

            holder.root.setOnClickListener {
                val p = holder.bindingAdapterPosition
                if (p in items.indices) onSelect(p)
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
            holder.root.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event?.action == KeyEvent.ACTION_DOWN) {
                    when {
                        b.btnReviewWords.visibility == View.VISIBLE -> {
                            b.btnReviewWords.requestFocus()
                            true
                        }
                        b.btnReviewHanzi.visibility == View.VISIBLE -> {
                            b.btnReviewHanzi.requestFocus()
                            true
                        }
                        else -> false
                    }
                } else {
                    false
                }
            }
        }
    }
}
