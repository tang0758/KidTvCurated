package com.family.curated.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.family.curated.R
import com.family.curated.data.ClockGuard
import com.family.curated.data.Extras
import com.family.curated.data.Item
import com.family.curated.data.LearningLibrary
import com.family.curated.data.NasConfig
import com.family.curated.data.Playlist
import com.family.curated.data.Section
import com.family.curated.data.Store
import com.family.curated.data.WordCheckInMath

class SectionsAdapter(
    private val ctx: Context,
    private var playlist: Playlist,
    private var cfg: NasConfig?,
    private var skipGate: Boolean = false,
    private val onWordCheckInClick: () -> Unit,
    private val onHanziCheckInClick: () -> Unit,
    private val onPinyinCheckInClick: () -> Unit,
    private val onPoemCheckInClick: () -> Unit,
    private val onItemClick: (Section, Item) -> Unit,
    private val onItemFocus: ((Section, Item) -> Unit)? = null,
    private val onItemLongClick: ((Section, Item) -> Boolean)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_WORD = 0
        private const val TYPE_SECTION = 1
        private const val HEADER_COUNT = 1
    }

    private val scrollMemo = HashMap<String, Int>()

    /** 分区在 Adapter 里的真实下标（含第 0 位打卡入口），找不到返回 -1 */
    fun indexOfSection(key: String): Int {
        val idx = playlist.sections.indexOfFirst { it.key == key }
        return if (idx >= 0) idx + HEADER_COUNT else -1
    }

    /** 条目在某个分区（传入 Adapter 下标）里的下标，找不到返回 -1 */
    fun indexOfItem(adapterPos: Int, itemKey: String): Int {
        val secIdx = adapterPos - HEADER_COUNT
        val sec = playlist.sections.getOrNull(secIdx) ?: return -1
        return sec.items.indexOfFirst { it.key() == itemKey || it.id == itemKey }
    }

    fun update(p: Playlist, newCfg: NasConfig? = cfg) {
        playlist = p
        cfg = newCfg
        notifyDataSetChanged()
    }

    fun setSkipGate(v: Boolean) {
        skipGate = v
        notifyDataSetChanged()
    }

    fun sectionAt(adapterPos: Int): Section = playlist.sections[adapterPos - HEADER_COUNT]

    /** 今日单词打卡进度 (已完成数, 总数) */
    fun wordProgressToday(): Pair<Int, Int> {
        val dayKey = ClockGuard.day()
        val (allWords, dailyCount) = LearningLibrary.loadOnlineWords(Store.cachedLearningJson)
        val queue = Extras.ensureTodayWordQueue(allWords, dailyCount, dayKey)
        val answered = Extras.wordAnswered(dayKey)
        val doneCnt = queue.count { it in answered }
        return doneCnt to queue.size
    }

    /** 今日汉字打卡进度 (已完成数, 总数) */
    fun hanziProgressToday(): Pair<Int, Int> {
        val dayKey = ClockGuard.day()
        val allHanzi = LearningLibrary.loadHanziCards(Extras.learning())
        val queue = Extras.ensureTodayHanziQueue(allHanzi, WordCheckInMath.DEFAULT_DAILY_COUNT, dayKey)
        val answered = Extras.hanziAnswered(dayKey)
        val doneCnt = queue.count { it in answered }
        return doneCnt to queue.size
    }

    /** 今日拼音打卡是否开启（features.pinyinCheckIn） */
    fun pinyinEnabled(): Boolean = Extras.feature("pinyinCheckIn")

    /** 今日拼音打卡进度 (已完成数, 总数) */
    fun pinyinProgressToday(): Pair<Int, Int> {
        if (!pinyinEnabled()) return 0 to 0
        val dayKey = ClockGuard.day()
        val allPinyin = LearningLibrary.loadPinyinCards(Extras.learning())
        val queue = Extras.ensureTodayPinyinQueue(allPinyin, WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT, dayKey)
        val answered = Extras.pinyinAnswered(dayKey)
        val doneCnt = queue.count { it in answered }
        return doneCnt to queue.size
    }

    /** 今日古诗打卡进度 (已完成数, 总数) */
    fun poemProgressToday(): Pair<Int, Int> {
        val dayKey = ClockGuard.day()
        val allPoems = LearningLibrary.loadPoemCards(Extras.learning())
        val queue = Extras.ensureTodayPoemQueue(allPoems, WordCheckInMath.DEFAULT_DAILY_POEM_COUNT, dayKey)
        val answered = Extras.poemAnswered(dayKey)
        val doneCnt = queue.count { it in answered }
        return doneCnt to queue.size
    }

    /** 今日单词打卡是否已完成（FR-35 并列门禁） */
    fun wordDoneToday(): Boolean {
        val (allWords, dailyCount) = LearningLibrary.loadOnlineWords(Store.cachedLearningJson)
        return Extras.isWordDoneToday(allWords, dailyCount, ClockGuard.day())
    }

    /** 今日汉字打卡是否已完成（与英语打卡、每日必看并列门禁） */
    fun hanziDoneToday(): Boolean {
        val allHanzi = LearningLibrary.loadHanziCards(Extras.learning())
        return Extras.isHanziDoneToday(allHanzi, WordCheckInMath.DEFAULT_DAILY_COUNT, ClockGuard.day())
    }

    /** 今日拼音打卡是否已完成（五重并列门禁；关闭开关时默认放行） */
    fun pinyinDoneToday(): Boolean {
        if (!pinyinEnabled()) return true
        val allPinyin = LearningLibrary.loadPinyinCards(Extras.learning())
        return Extras.isPinyinDoneToday(allPinyin, WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT, ClockGuard.day())
    }

    /** 今日古诗打卡是否已完成（并列门禁） */
    fun poemDoneToday(): Boolean {
        val allPoems = LearningLibrary.loadPoemCards(Extras.learning())
        return Extras.isPoemDoneToday(allPoems, WordCheckInMath.DEFAULT_DAILY_POEM_COUNT, ClockGuard.day())
    }

    /** 未解锁时的打卡缺项提示（供分区徽章与点击提示共用） */
    fun missingCheckInHint(): String {
        val missing = ArrayList<String>(4)
        val needWord = !wordDoneToday()
        val needHanzi = !hanziDoneToday()
        val needPinyin = pinyinEnabled() && !pinyinDoneToday()
        val needPoem = !poemDoneToday()
        if (needWord) missing.add(ctx.getString(R.string.checkin_name_word))
        if (needHanzi) missing.add(ctx.getString(R.string.checkin_name_hanzi))
        if (needPinyin) missing.add(ctx.getString(R.string.checkin_name_pinyin))
        if (needPoem) missing.add(ctx.getString(R.string.checkin_name_poem))
        return when {
            missing.isEmpty() -> ctx.getString(R.string.word_need_checkin)
            missing.size == 1 -> when {
                needWord -> ctx.getString(R.string.word_need_checkin)
                needHanzi -> ctx.getString(R.string.hanzi_need_checkin)
                needPinyin -> ctx.getString(R.string.pinyin_need_checkin)
                else -> ctx.getString(R.string.poem_need_checkin)
            }
            else -> ctx.getString(R.string.checkin_need_list, missing.joinToString("、"))
        }
    }

    /** 某个分区是否已解锁（视频必看 + 每日英语 + 每日汉字 + [可选]每日拼音 + 每日古诗 并列门禁） */
    fun isUnlocked(section: Section): Boolean {
        if (skipGate) return true
        val req = section.requires ?: return true
        val gate = playlist.sections.firstOrNull { it.key == req } ?: return true
        val videoDone = gate.items.isNotEmpty() && gate.items.all { Store.isDoneToday(it.key()) }
        val pyOn = pinyinEnabled()
        return WordCheckInMath.canUnlockDailyGate(
            hasVideoGate = true,
            videoGateDone = videoDone,
            wordCheckInEnabled = true,
            wordDoneToday = wordDoneToday(),
            hanziCheckInEnabled = true,
            hanziDoneToday = hanziDoneToday(),
            poemCheckInEnabled = true,
            poemDoneToday = poemDoneToday(),
            pinyinCheckInEnabled = pyOn,
            pinyinDoneToday = if (pyOn) pinyinDoneToday() else true
        )
    }

    fun gateRemaining(): Int {
        return playlist.gateSections.sumOf { sec -> sec.items.count { !Store.isDoneToday(it.key()) } }
    }

    fun gateTotal(): Int = playlist.gateSections.sumOf { it.items.size }

    fun completedGateVideos(): List<com.family.curated.data.DailyLogMath.VideoEntry> {
        val out = ArrayList<com.family.curated.data.DailyLogMath.VideoEntry>()
        for (sec in playlist.gateSections) {
            for (item in sec.items) {
                if (Store.isDoneToday(item.key())) {
                    out.add(com.family.curated.data.DailyLogMath.VideoEntry(item.key(), item.title))
                }
            }
        }
        return out
    }

    override fun getItemCount(): Int = playlist.sections.size + HEADER_COUNT

    override fun getItemViewType(position: Int): Int =
        if (position == 0) TYPE_WORD else TYPE_SECTION

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(ctx)
        return if (viewType == TYPE_WORD) {
            WordVH(inf.inflate(R.layout.item_word_checkin_banner, parent, false))
        } else {
            SectionVH(inf.inflate(R.layout.item_section, parent, false))
        }
    }

    inner class WordVH(v: View) : RecyclerView.ViewHolder(v) {
        val wordCard: View = v.findViewById(R.id.cardWordCheckIn)
        val wordStatus: TextView = v.findViewById(R.id.tvWordEntryStatus)
        val hanziCard: View = v.findViewById(R.id.cardHanziCheckIn)
        val hanziStatus: TextView = v.findViewById(R.id.tvHanziEntryStatus)
        val pinyinCard: View = v.findViewById(R.id.cardPinyinCheckIn)
        val pinyinStatus: TextView = v.findViewById(R.id.tvPinyinEntryStatus)
        val poemCard: View = v.findViewById(R.id.cardPoemCheckIn)
        val poemStatus: TextView = v.findViewById(R.id.tvPoemEntryStatus)
    }

    inner class SectionVH(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.tvSectionTitle)
        val icon: ImageView = v.findViewById(R.id.ivSectionIcon)
        val badge: TextView = v.findViewById(R.id.tvBadge)
        val row: RecyclerView = v.findViewById(R.id.rvRow)
        var boundKey: String? = null
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is WordVH) {
            bindWordHeader(holder)
            return
        }
        val sectionHolder = holder as SectionVH
        val section = playlist.sections[position - HEADER_COUNT]
        sectionHolder.title.text = section.title
        sectionHolder.title.setTextColor(ctx.getColor(R.color.text_primary))

        val iconRes = SectionIcons.resId(section.icon)
        if (iconRes == null) {
            sectionHolder.icon.visibility = View.GONE
            sectionHolder.icon.setImageDrawable(null)
        } else {
            sectionHolder.icon.setImageResource(iconRes)
            sectionHolder.icon.visibility = View.VISIBLE
        }

        val unlocked = isUnlocked(section)
        val doneCount = section.items.count { Store.isDoneToday(it.key()) }
        val total = section.items.size

        sectionHolder.badge.text = when {
            !unlocked -> {
                val req = section.requires?.let { key -> playlist.sections.firstOrNull { it.key == key } }
                val left = req?.items?.count { !Store.isDoneToday(it.key()) } ?: 0
                if (left > 0) "还差 $left 个才解锁"
                else missingCheckInHint()
            }
            section.gate && total > 0 -> "必修 $doneCount/$total"
            total > 0 -> "$total 个"
            else -> ""
        }
        sectionHolder.badge.setTextColor(
            if (unlocked && section.gate && doneCount == total && total > 0)
                ctx.getColor(R.color.done_green)
            else if (!unlocked) ctx.getColor(R.color.text_dim)
            else ctx.getColor(R.color.text_secondary)
        )

        // 记住滚动位置
        val memo = scrollMemo[section.key] ?: 0

        sectionHolder.row.layoutManager = LinearLayoutManager(ctx, RecyclerView.HORIZONTAL, false)
        sectionHolder.row.adapter = PosterAdapter(
            ctx, cfg, section.items, locked = !unlocked,
            showDone = section.gate,
            // 焦点在这一排时把分区标题点亮，家长/孩子一眼知道自己在看哪一行
            onRowFocus = { has ->
                sectionHolder.title.setTextColor(
                    ctx.getColor(if (has) R.color.accent else R.color.text_primary)
                )
            },
            onItemFocus = { item -> onItemFocus?.invoke(section, item) },
            onLongClick = { item -> onItemLongClick?.invoke(section, item) ?: false }
        ) { item ->
            onItemClick(section, item)
        }
        if (memo > 0) (sectionHolder.row.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(memo, 0)

        sectionHolder.row.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                if (rv.hasFocus()) scrollMemo[section.key] = lm.findFirstVisibleItemPosition()
            }
        })

        sectionHolder.boundKey = section.key
    }

    private fun bindWordHeader(holder: WordVH) {
        val dayKey = ClockGuard.day()

        // 左卡：每日英语打卡
        val (allWords, dailyCount) = LearningLibrary.loadOnlineWords(Store.cachedLearningJson)
        val wQueue = Extras.ensureTodayWordQueue(allWords, dailyCount, dayKey)
        val wAnswered = Extras.wordAnswered(dayKey)
        val wDoneCount = wQueue.count { it in wAnswered }
        val wTotal = wQueue.size
        if (wTotal == 0 || wDoneCount >= wTotal) {
            holder.wordStatus.text = ctx.getString(R.string.word_entry_done, Extras.wordStreak())
            holder.wordStatus.setTextColor(ctx.getColor(R.color.done_green))
        } else {
            holder.wordStatus.text = ctx.getString(R.string.word_entry_progress, wDoneCount, wTotal)
            holder.wordStatus.setTextColor(ctx.getColor(R.color.accent))
        }
        holder.wordCard.setOnClickListener { onWordCheckInClick() }
        holder.wordCard.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.03f else 1f)
                .setDuration(120).start()
        }

        // 右卡：每日汉字打卡
        val allHanzi = LearningLibrary.loadHanziCards(Extras.learning())
        val hQueue = Extras.ensureTodayHanziQueue(allHanzi, WordCheckInMath.DEFAULT_DAILY_COUNT, dayKey)
        val hAnswered = Extras.hanziAnswered(dayKey)
        val hDoneCount = hQueue.count { it in hAnswered }
        val hTotal = hQueue.size
        if (hTotal == 0 || hDoneCount >= hTotal) {
            holder.hanziStatus.text = ctx.getString(R.string.hanzi_entry_done, Extras.hanziStreak())
            holder.hanziStatus.setTextColor(ctx.getColor(R.color.done_green))
        } else {
            holder.hanziStatus.text = ctx.getString(R.string.hanzi_entry_progress, hDoneCount, hTotal)
            holder.hanziStatus.setTextColor(ctx.getColor(R.color.accent))
        }
        holder.hanziCard.setOnClickListener { onHanziCheckInClick() }
        holder.hanziCard.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.03f else 1f)
                .setDuration(120).start()
        }

        // 卡 3：每日拼音打卡（受 features.pinyinCheckIn 开关控制）
        if (pinyinEnabled()) {
            holder.pinyinCard.visibility = View.VISIBLE
            val allPinyin = LearningLibrary.loadPinyinCards(Extras.learning())
            val pyQueue = Extras.ensureTodayPinyinQueue(allPinyin, WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT, dayKey)
            val pyAnswered = Extras.pinyinAnswered(dayKey)
            val pyDoneCount = pyQueue.count { it in pyAnswered }
            val pyTotal = pyQueue.size
            if (pyTotal == 0 || pyDoneCount >= pyTotal) {
                holder.pinyinStatus.text = ctx.getString(R.string.pinyin_entry_done, Extras.pinyinStreak())
                holder.pinyinStatus.setTextColor(ctx.getColor(R.color.done_green))
            } else {
                holder.pinyinStatus.text = ctx.getString(R.string.pinyin_entry_progress, pyDoneCount, pyTotal)
                holder.pinyinStatus.setTextColor(ctx.getColor(R.color.accent))
            }
            holder.pinyinCard.setOnClickListener { onPinyinCheckInClick() }
            holder.pinyinCard.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.03f else 1f)
                    .setDuration(120).start()
            }
        } else {
            holder.pinyinCard.visibility = View.GONE
        }

        // 卡 4：每日古诗打卡
        val allPoems = LearningLibrary.loadPoemCards(Extras.learning())
        val pQueue = Extras.ensureTodayPoemQueue(allPoems, WordCheckInMath.DEFAULT_DAILY_POEM_COUNT, dayKey)
        val pAnswered = Extras.poemAnswered(dayKey)
        val pDoneCount = pQueue.count { it in pAnswered }
        val pTotal = pQueue.size
        if (pTotal == 0 || pDoneCount >= pTotal) {
            holder.poemStatus.text = ctx.getString(R.string.poem_entry_done, Extras.poemStreak())
            holder.poemStatus.setTextColor(ctx.getColor(R.color.done_green))
        } else {
            holder.poemStatus.text = ctx.getString(R.string.poem_entry_progress, pDoneCount, pTotal)
            holder.poemStatus.setTextColor(ctx.getColor(R.color.accent))
        }
        holder.poemCard.setOnClickListener { onPoemCheckInClick() }
        holder.poemCard.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.03f else 1f)
                .setDuration(120).start()
        }
    }
}
