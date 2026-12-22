package com.family.curated

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.family.curated.data.AppCatalog
import com.family.curated.data.AppsConfig
import com.family.curated.data.Badges
import com.family.curated.data.ClockGuard
import com.family.curated.data.Extras
import com.family.curated.data.ExtWatchTracker
import com.family.curated.data.FamilyBoardMath
import com.family.curated.data.FamilyBoardStore
import com.family.curated.data.GateKeeper
import com.family.curated.data.Item
import com.family.curated.data.KioskKeys
import com.family.curated.data.LearningLibrary
import com.family.curated.data.Playlist
import com.family.curated.data.PlaylistSync
import com.family.curated.data.Repo
import com.family.curated.data.RewardMath
import com.family.curated.data.Section
import com.family.curated.data.StateBackup
import com.family.curated.data.StateMerge
import com.family.curated.data.Store
import com.family.curated.databinding.ActivityMainBinding
import com.family.curated.settings.actionDialog
import com.family.curated.ui.SectionsAdapter

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val IDLE_LOCK_TIMEOUT_MS = 3L * 60_000L
    }

    private lateinit var b: ActivityMainBinding
    private var playlist: Playlist? = null
    private var adapter: SectionsAdapter? = null
    private var skipGateOnce = false
    private var loading = false
    private var celebratedToday = false

    /**
     * 记住最后获得焦点的条目（分区 key + 条目 key）。
     * 从播放页/剧集页回来时 onResume 会 notifyDataSetChanged，原来那张卡的 View 被回收，
     * 焦点就会掉到「我的奖励」按钮上；有了这两个 key 就能准确复位。
     */
    private var lastFocusSection: String? = null
    private var lastFocusItem: String? = null

    /** 从「家长控制」回来时把焦点还给那个按钮，家长可能要连着调几项 */
    private var focusParentOnResume = false

    private val ui = Handler(Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() {
            updateHeader()
            ui.postDelayed(this, 5000)
        }
    }
    private val idleLock = Runnable {
        if (!isFinishing && !isDestroyed && hasWindowFocus()) {
            openLockScreen()
        }
    }

    private fun resetIdleLock() {
        ui.removeCallbacks(idleLock)
        ui.postDelayed(idleLock, IDLE_LOCK_TIMEOUT_MS)
    }

    private fun cancelIdleLock() {
        ui.removeCallbacks(idleLock)
    }

    private fun openLockScreen() {
        cancelIdleLock()
        // 若当前处于「临时放行」状态，主动进入锁屏即结束本次临时放行：
        // 时长已用完或时段外时锁屏将立即回到不可进入态，避免显示「剩余 0 分钟」却仍可按返回继续播。
        if (Extras.tempRemainingMs() > 0L) {
            Extras.clearTemp()
        }
        startActivity(
            Intent(this, LockActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
    }

    /** 家庭看板增量更新后刷新首页置顶公告条 */
    private val familyBoardListener = FamilyBoardStore.Listener { _ ->
        if (isFinishing || isDestroyed) return@Listener
        updateFamilyBoardHeader()
    }

    /** NAS 清单变了就无感重绘：复用 adapter，滚动位置和已解锁状态都留着 */
    private val syncListener = PlaylistSync.Listener { pl, reason ->
        if (isFinishing || isDestroyed) return@Listener
        val oldVer = playlist?.configVersion ?: Extras.configVersion()
        playlist = pl
        com.family.curated.data.Covers.clearMissing()
        render(null)
        if (reason != "init" && pl.configVersion.isNotBlank() && pl.configVersion != oldVer) {
            Toast.makeText(
                this,
                getString(R.string.main_config_updated_toast, pl.configVersion),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Extras.init(this)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersive()

        b.rvSections.layoutManager = LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
        b.rvSections.itemAnimator = null

        b.btnRewards.setOnClickListener { openRewards() }
        b.btnRewards.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                .setDuration(120).start()
        }

        // 学习报告入口：免 PIN 直接打开 3-Tab 报告中心（每日记录 / 学情总览 / 看片周报）
        b.btnReport.setOnClickListener {
            startActivity(Intent(this, ReportHubActivity::class.java))
        }
        b.btnReport.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                .setDuration(120).start()
        }

        // RQ-009 家庭看板入口 & 置顶公告条：免 PIN 直达
        b.btnFamilyBoard.setOnClickListener {
            startActivity(Intent(this, FamilyBoardActivity::class.java))
        }
        b.btnFamilyBoard.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                .setDuration(120).start()
        }
        b.pinnedNoticeBar.setOnClickListener {
            startActivity(Intent(this, FamilyBoardActivity::class.java))
        }
        b.pinnedNoticeBar.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.02f else 1f)
                .setDuration(120).start()
        }

        // 锁屏入口：进入普通锁屏界面；允许时段内按返回键可随时回到片单
        b.btnStudy.setOnClickListener { openLockScreen() }
        b.btnStudy.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                .setDuration(120).start()
        }

        // 家长控制：先要 PIN，再进设置页（设置页里能改时段、上限、密码等）
        b.btnParent.setOnClickListener {
            ParentTools.askPin(this, "家长控制") { openSettings() }
        }
        b.btnParent.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                .setDuration(120).start()
        }

        PlaylistSync.register(syncListener)
        FamilyBoardStore.register(familyBoardListener)
        // OPT-07：清单同步撞上「电视上有没写回 NAS 的修改」时，别静默下发旧设置
        PlaylistSync.onUnsyncedConflict = {
            if (!isFinishing && !isDestroyed && hasWindowFocus()) {
                ParentTools.showUnsyncedConflict(this) { updateHeader() }
            }
        }
        loadPlaylist()
    }

    private fun enterImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersive()
            resetIdleLock()
        } else {
            cancelIdleLock()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (hasWindowFocus()) resetIdleLock()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (hasWindowFocus()) resetIdleLock()
        return super.dispatchKeyEvent(event)
    }

    private fun loadPlaylist() {
        if (loading) return
        loading = true
        b.pbLoading.visibility = View.VISIBLE
        b.tvEmpty.visibility = View.GONE

        Thread {
            val res = Repo.load()
            runOnUiThread {
                loading = false
                b.pbLoading.visibility = View.GONE
                playlist = res.playlist
                val conflict = !res.fromCache && Store.hasUnsyncedEdit
                // 时段、密码、通过比例都从清单同步到本地，播放页/锁屏页才能独立读到
                PlaylistSync.applyToLocal(res.playlist, skipSettings = conflict)
                render(res.error)
                if (!res.fromCache && !conflict && res.tvRawText != null) {
                    PlaylistSync.writeTvAckAsync(res.playlist, res.tvRawText)
                }
                if (conflict && !isFinishing && !isDestroyed) {
                    ParentTools.showUnsyncedConflict(this) { updateHeader() }
                }
            }
        }.start()
    }

    /** 把家长勾选的应用拼成一个额外的分区，追加在所有片单分区后面 */
    private fun buildAppsSection(pl: Playlist): Section? {
        val cfg: AppsConfig = pl.apps
        if (!cfg.enabled) return null
        val pm = packageManager
        val visible = Extras.visibleApps(cfg)

        val items = visible.mapNotNull { spec ->
            if (AppCatalog.launchIntent(pm, spec) == null) return@mapNotNull null // 只留能启动的
            val custom = cfg.entries.firstOrNull { it.spec == spec }?.label?.takeIf { it.isNotBlank() }
            val label = custom ?: AppCatalog.label(pm, spec) ?: spec.substringBefore('/')
            Item(id = "app:$spec", title = label, app = spec)
        }.toMutableList()
        // 一个都没勾时也留一行占位，家长知道去哪添加；孩子点它只会弹出 PIN
        if (items.isEmpty()) {
            items.add(
                Item(id = "app:__parent__", title = "＋ 家长添加应用", app = AppCatalog.PARENT_ENTRY)
            )
        }

        // 看完今天必看才解锁：复用现有 requires 门禁，卡片上会显示「还差 N 个才解锁」
        val requires = if (cfg.showAfterDaily) pl.gateSections.firstOrNull()?.key else null
        return Section(key = "__apps", title = cfg.title, requires = requires, items = items)
    }

    private fun render(error: String?) {
        val pl = playlist ?: return
        val cfg = pl.nas
        val appSection = buildAppsSection(pl)
        // 分区顺序完全按清单来：清单怎么排就怎么显示，应用分区固定在最后。
        // （2026-11-12 按家长要求去掉首页「继续看」动态分区，首页不再插播记录区。）
        val sections = ArrayList<Section>(pl.sections.size + 1)
        sections.addAll(pl.sections)
        if (appSection != null) sections.add(appSection)
        val shown = pl.copy(sections = sections)

        if (shown.sections.isEmpty()) {
            b.tvEmpty.visibility = View.VISIBLE
            b.tvEmpty.text = buildString {
                append(error ?: "清单是空的")
                append("\n\n")
                append("请在 NAS 的共享文件夹里放一份清单：\n")
                append("data/curated/tv.json\n\n")
                append("（这个 App 只显示清单里写的东西）")
            }
            b.rvSections.adapter = null
            adapter = null
            return
        }

        b.tvEmpty.visibility = if (error != null) View.VISIBLE else View.GONE
        if (error != null) {
            b.tvEmpty.text = error
            b.tvEmpty.postDelayed({ b.tvEmpty.visibility = View.GONE }, 6000)
        }

        // 自动刷新时不重建 adapter：复用后纵向滚动、每个分区的横向位置、
        // 「先跳过必看」状态和焦点都尽量保留，孩子正在浏览时不会被打断。
        val existing = adapter
        if (error == null && existing != null) {
            val hadFocus = b.rvSections.hasFocus()
            existing.update(shown, cfg)
            updateHeader()
            if (hadFocus) b.rvSections.post {
                if (b.rvSections.findFocus() == null) focusFirstCard()
            }
            return
        }

        val a = SectionsAdapter(
            this, shown, cfg, skipGateOnce,
            onWordCheckInClick = {
                startActivity(
                    Intent(this, WordCheckInActivity::class.java)
                        .putExtra(WordCheckInActivity.EXTRA_MODE, WordCheckInActivity.MODE_WORD)
                )
            },
            onHanziCheckInClick = {
                startActivity(
                    Intent(this, WordCheckInActivity::class.java)
                        .putExtra(WordCheckInActivity.EXTRA_MODE, WordCheckInActivity.MODE_HANZI)
                )
            },
            onPinyinCheckInClick = {
                startActivity(
                    Intent(this, WordCheckInActivity::class.java)
                        .putExtra(WordCheckInActivity.EXTRA_MODE, WordCheckInActivity.MODE_PINYIN)
                )
            },
            onPoemCheckInClick = {
                startActivity(Intent(this, PoemCheckInActivity::class.java))
            },
            onItemClick = { section, item -> onItemClick(section, item) },
            onItemFocus = { section, item ->
                lastFocusSection = section.key
                lastFocusItem = item.key()
            },
            onItemLongClick = { section, item ->
                showCardContextMenu(section, item)
                true
            }
        )
        adapter = a
        b.rvSections.adapter = a
        updateHeader()

        b.rvSections.post { focusFirstCard() }
    }

    private fun focusFirstCard() {
        val a = adapter ?: return
        // 如果今日英语或汉字打卡还没打完，焦点先落在第 0 行对应的打卡卡片；否则落到第一张视频海报
        val wordVh = b.rvSections.findViewHolderForAdapterPosition(0) as? SectionsAdapter.WordVH
        if (wordVh != null) {
            if (!a.wordDoneToday() && wordVh.wordCard.requestFocus()) return
            if (!a.hanziDoneToday() && wordVh.hanziCard.requestFocus()) return
            if (a.pinyinEnabled() && !a.pinyinDoneToday() && wordVh.pinyinCard.requestFocus()) return
        }
        for (i in 0 until a.itemCount) {
            val vh = b.rvSections.findViewHolderForAdapterPosition(i) as? SectionsAdapter.SectionVH ?: continue
            val child = vh.row.getChildAt(0)
            if (child != null && child.isFocusable) {
                child.requestFocus()
                return
            }
        }
        val fallback = b.rvSections.findViewHolderForAdapterPosition(0) as? SectionsAdapter.WordVH
        fallback?.itemView?.requestFocus()
    }

    /**
     * 把焦点放回离开前那张卡（从播放页、剧集页回来时用）。
     * 分区/条目已经不在清单里就退回第一张卡。
     */
    private fun restoreFocus() {
        val a = adapter ?: return
        val secKey = lastFocusSection
        val itemKey = lastFocusItem
        if (secKey == null || itemKey == null) {
            focusFirstCard()
            return
        }
        val si = a.indexOfSection(secKey)
        val ii = if (si >= 0) a.indexOfItem(si, itemKey) else -1
        if (si < 0 || ii < 0) {
            focusFirstCard()
            return
        }
        (b.rvSections.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(si, 0)
        b.rvSections.post {
            val vh = b.rvSections.findViewHolderForAdapterPosition(si) as? SectionsAdapter.SectionVH
            val row = vh?.row
            if (row == null) {
                focusFirstCard()
                return@post
            }
            (row.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(ii, 0)
            row.post {
                val target = row.findViewHolderForAdapterPosition(ii)?.itemView
                val ok = target != null && target.isFocusable && target.requestFocus()
                if (!ok) focusFirstCard()
            }
        }
    }

    private fun updateHeader() {
        val a = adapter ?: return
        val total = a.gateTotal()
        val left = a.gateRemaining()
        val videoDoneCount = (total - left).coerceAtLeast(0)
        val (wordDoneCount, wordTotal) = a.wordProgressToday()
        val (hanziDoneCount, hanziTotal) = a.hanziProgressToday()
        val (pinyinDoneCount, pinyinTotal) = a.pinyinProgressToday()
        val (poemDoneCount, poemTotal) = a.poemProgressToday()

        val videoAllDone = total > 0 && left == 0
        val wordAllDone = wordTotal > 0 && wordDoneCount >= wordTotal
        val hanziAllDone = hanziTotal > 0 && hanziDoneCount >= hanziTotal
        val pinyinAllDone = pinyinTotal > 0 && pinyinDoneCount >= pinyinTotal
        val poemAllDone = poemTotal > 0 && poemDoneCount >= poemTotal
        val allDailyDone = (total == 0 || videoAllDone) && (wordTotal == 0 || wordAllDone) &&
            (hanziTotal == 0 || hanziAllDone) && (pinyinTotal == 0 || pinyinAllDone) &&
            (poemTotal == 0 || poemAllDone)

        b.tvGreeting.text = if (allDailyDone && (total > 0 || wordTotal > 0 || hanziTotal > 0 || pinyinTotal > 0 || poemTotal > 0)) {
            listOf(
                "今天的都做完啦", "太棒了，全部完成", "今天也坚持住了",
                "盖章成功，去领勋章", "做得好，可以去挑片啦"
            ).random()
        } else "今天要看的"

        // 今日状态摘要条：必看视频
        if (total > 0) {
            val c = getColor(if (videoAllDone) R.color.done_green else R.color.accent)
            val tint = android.content.res.ColorStateList.valueOf(c)
            b.chipVideo.visibility = View.VISIBLE
            b.icVideoBox.backgroundTintList = tint
            b.icVideo.imageTintList = tint
            b.tvStatVideo.text = getString(
                if (videoAllDone) R.string.home_stat_ratio_done else R.string.home_stat_ratio,
                videoDoneCount, total
            )
            b.tvStatVideo.setTextColor(c)
        } else {
            b.chipVideo.visibility = View.GONE
        }

        // 今日状态摘要条：英文打卡
        if (wordTotal > 0) {
            val c = if (wordAllDone) getColor(R.color.done_green) else android.graphics.Color.parseColor("#7CC4FF")
            b.chipWord.visibility = View.VISIBLE
            b.icWord.setTextColor(c)
            b.icWord.backgroundTintList = android.content.res.ColorStateList.valueOf(c)
            b.tvStatWord.text = getString(
                if (wordAllDone) R.string.home_stat_ratio_done else R.string.home_stat_ratio,
                wordDoneCount, wordTotal
            )
            b.tvStatWord.setTextColor(c)
        } else {
            b.chipWord.visibility = View.GONE
        }

        // 今日状态摘要条：中文打卡
        if (hanziTotal > 0) {
            val c = if (hanziAllDone) getColor(R.color.done_green) else android.graphics.Color.parseColor("#C4A7FF")
            b.chipHanzi.visibility = View.VISIBLE
            b.icHanzi.setTextColor(c)
            b.icHanzi.backgroundTintList = android.content.res.ColorStateList.valueOf(c)
            b.tvStatHanzi.text = getString(
                if (hanziAllDone) R.string.home_stat_ratio_done else R.string.home_stat_ratio,
                hanziDoneCount, hanziTotal
            )
            b.tvStatHanzi.setTextColor(c)
        } else {
            b.chipHanzi.visibility = View.GONE
        }

        // 今日状态摘要条：拼音打卡
        if (pinyinTotal > 0) {
            val c = if (pinyinAllDone) getColor(R.color.done_green) else android.graphics.Color.parseColor("#5EEAD4")
            b.chipPinyin.visibility = View.VISIBLE
            b.icPinyin.setTextColor(c)
            b.icPinyin.backgroundTintList = android.content.res.ColorStateList.valueOf(c)
            b.tvStatPinyin.text = getString(
                if (pinyinAllDone) R.string.home_stat_ratio_done else R.string.home_stat_ratio,
                pinyinDoneCount, pinyinTotal
            )
            b.tvStatPinyin.setTextColor(c)
        } else {
            b.chipPinyin.visibility = View.GONE
        }

        // 今日状态摘要条：古诗打卡
        if (poemTotal > 0) {
            val c = if (poemAllDone) getColor(R.color.done_green) else android.graphics.Color.parseColor("#F4A261")
            b.chipPoem.visibility = View.VISIBLE
            b.icPoem.setTextColor(c)
            b.icPoem.backgroundTintList = android.content.res.ColorStateList.valueOf(c)
            b.tvStatPoem.text = getString(
                if (poemAllDone) R.string.home_stat_ratio_done else R.string.home_stat_ratio,
                poemDoneCount, poemTotal
            )
            b.tvStatPoem.setTextColor(c)
        } else {
            b.chipPoem.visibility = View.GONE
        }

        // 今日状态栏：今日观看时长 / 每日上限
        val st = GateKeeper.status()
        b.tvStatTime.text = when {
            st.limitMinutes > 0 && st.bonusMinutes > 0 ->
                getString(R.string.home_stat_time_limit_bonus, st.usedMinutes, st.limitMinutes, st.bonusMinutes)
            st.limitMinutes > 0 ->
                getString(R.string.home_stat_time_limit, st.usedMinutes, st.limitMinutes)
            else ->
                getString(R.string.home_stat_time_open, st.usedMinutes)
        }
        val nearLimit = st.limitMinutes > 0 && st.usedMinutes * 5 >= st.limitMinutes * 4
        val timeColor = getColor(if (nearLimit) R.color.accent else R.color.text_primary)
        val timeIconTint = android.content.res.ColorStateList.valueOf(
            if (nearLimit) timeColor else getColor(R.color.text_secondary)
        )
        b.icTimeBox.backgroundTintList = timeIconTint
        b.icTime.imageTintList = timeIconTint
        b.tvStatTime.setTextColor(timeColor)

        // 勋章小红点 & 学习报告入口开关
        val n = Badges.newCount()
        b.btnRewards.text = if (n > 0) "我的奖励 · $n 枚新勋章" else "我的奖励"
        b.btnReport.visibility = if (Extras.feature("report")) View.VISIBLE else View.GONE
        updateFamilyBoardHeader()

        // 配置版本号（由编辑器/电视端写入时打上的时间戳）
        val cfgVer = (playlist?.configVersion ?: "").ifBlank { Extras.configVersion() }
        if (cfgVer.isNotBlank()) {
            b.tvConfigVersion.text = getString(R.string.config_version_badge, cfgVer)
            b.tvConfigVersion.visibility = View.VISIBLE
        } else {
            b.tvConfigVersion.visibility = View.GONE
        }

        // 同步今日已完成的必看视频明细到每日学习记录（含升级前已看完、家长长按标已看）
        com.family.curated.data.DailyLogStore.syncTodayGateVideos(
            Extras.day(),
            a.completedGateVideos(),
            total > 0 && left == 0
        )

        // 必看全部完成 → 当天盖章（打卡墙上出现一颗星）
        if (total > 0 && left == 0) {
            val today = Extras.day()
            val first = !Extras.isCheckedIn(today)
            Extras.markCheckIn()
            com.family.curated.data.DailyLogStore.recordVideoGateDone(today)
            // OPT-10：完成必看 → 今天额度加时。奖励记在 bonus_<day> 上（不是临时放行窗口），
            // 孩子先去吃饭、晚上回来看，这 N 分钟还在。一天只发一次。
            val reward = grantRewardIfAny(total, left)
            if (reward > 0) {
                if (!celebratedToday) {
                    celebratedToday = true
                    Toast.makeText(
                        this,
                        "今天全部完成，奖励 $reward 分钟，可以多看一会儿啦",
                        Toast.LENGTH_LONG
                    ).show()
                    StateBackup.nudge("checkin")
                }
            } else if (first && !celebratedToday) {
                celebratedToday = true
                Toast.makeText(this, "太棒了！今天已打卡，去「我的奖励」看看新勋章", Toast.LENGTH_LONG).show()
                // 每日首次打卡立刻存一次档：这是记录最有价值的那一天（OPT-09）
                StateBackup.nudge("checkin")
            }
        }
    }

    /** 发完成奖励，返回今天累计的奖励分钟数；不该发 / 已发过返回 0 */
    private fun grantRewardIfAny(total: Int, left: Int): Int {
        val reward = Extras.schedule()?.rewardMinutes ?: 0
        if (!RewardMath.shouldGrant(reward, total, left, Extras.rewardGiven())) return 0
        Extras.markRewardGiven()
        return Extras.grantBonus(reward)
    }

    private fun openRewards() {
        startActivity(Intent(this, RewardsActivity::class.java))
    }

    private fun openSettings() {
        focusParentOnResume = true
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    /** 打开家长允许的应用，同时开一段「不自动拉回」的窗口并起一段计时会话 */
    private fun launchAllowedApp(spec: String, title: String) {
        // 限额用尽 / 时段外不能靠「点应用入口」绕过去：以前这里没检查，
        // 跳到优酷后自己的界面全在后台，锁屏分支盖不到他（2026-11-10 实机确认）
        val st = GateKeeper.status()
        if (!st.open) {
            Toast.makeText(
                this, st.headline.ifBlank { "现在不能看啦" }, Toast.LENGTH_LONG
            ).show()
            return
        }
        val intent = AppCatalog.launchIntent(packageManager, spec)
        if (intent == null) {
            Toast.makeText(this, "$title 打不开了，可能已经卸载", Toast.LENGTH_SHORT).show()
            return
        }
        val minutes = Extras.apps().maxMinutes
        val pkg = spec.substringBefore('/')
        Extras.grantAppLaunch(pkg, minutes)
        ExtWatchTracker.onLaunch(this, pkg, minutes)
        try {
            startActivity(intent)
            Toast.makeText(this, "$title · 最多 $minutes 分钟，会计入今日时长", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            ExtWatchTracker.onLaunchFailed(this)   // 启动失败要全额退还预扣
            Extras.clearAppLaunch()
            Toast.makeText(this, "打不开 $title：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onItemClick(section: Section, item: Item) {
        val unlocked = skipGateOnce || (adapter?.isUnlocked(section) ?: true)
        if (!unlocked) {
            val left = adapter?.gateRemaining() ?: 0
            val msg = if (left > 0) {
                "先做完上面那 $left 个，就能看了"
            } else {
                adapter?.missingCheckInHint() ?: getString(R.string.word_need_checkin)
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }

        val appSpec = item.app
        if (!appSpec.isNullOrBlank()) {
            if (appSpec == AppCatalog.PARENT_ENTRY) ParentTools.askPin(this, "家长应用") { showAppPicker() }
            else launchAllowedApp(appSpec, item.title)
            return
        }

        // 必看分区里的视频一律禁止快进（家长点「这次先跳过必看」时也仍然禁止快进）
        val seekLock = section.gate

        if (item.isFolder) {
            startActivity(
                Intent(this, EpisodesActivity::class.java)
                    .putExtra(EpisodesActivity.EXTRA_FOLDER, item.folder)
                    .putExtra(EpisodesActivity.EXTRA_TITLE, item.title)
                    .putExtra(EpisodesActivity.EXTRA_GATE, seekLock)
            )
        } else {
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_FILE, item.file)
                    .putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                    .putExtra(PlayerActivity.EXTRA_KEY, item.key())
                    .putExtra(PlayerActivity.EXTRA_GATE_SECTION, if (section.gate) section.key else null)
                    .putExtra(PlayerActivity.EXTRA_SEEK_LOCK, seekLock)
                    .putExtra(PlayerActivity.EXTRA_SKIP_INTRO, item.skipIntroSec)
                    .putExtra(PlayerActivity.EXTRA_SKIP_OUTRO, item.skipOutroSec)
            )
        }
    }

    private fun showCardContextMenu(section: Section, item: Item) {
        ParentTools.askPin(this, getString(R.string.ctx_card_manage)) {
            val key = item.key()
            val isDone = Store.isDoneToday(key)
            val options = arrayOf(
                if (isDone) getString(R.string.ctx_unmark_done) else getString(R.string.ctx_mark_done),
                getString(R.string.ctx_reset_progress)
            )
            AlertDialog.Builder(this)
                .setTitle(item.title)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            if (isDone) Store.unmarkDone(key) else Store.markDone(key)
                            render(null)
                        }
                        1 -> {
                            Store.setProgress(key, 0)
                            render(null)
                        }
                    }
                }
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从播放页回来时「今天看过」标记和进度都可能变了，需要重绘；render 复用同一个
        // adapter，不重建 RecyclerView，焦点与横向滚动位置都留着。
        if (playlist != null) render(null)
        else adapter?.notifyDataSetChanged()
        updateHeader()
        // 从播放页/剧集页回来时，重绘会让焦点掉到「我的奖励」按钮上，
        // 这里把它还给离开前那张卡，孩子不用重新找位置。
        if (focusParentOnResume) {
            focusParentOnResume = false
            b.btnParent.post { b.btnParent.requestFocus() }
        } else {
            b.rvSections.post {
                if (b.rvSections.findFocus() == null) restoreFocus()
            }
        }
        ui.removeCallbacks(clockTick)
        ui.postDelayed(clockTick, 5000)
        resetIdleLock()
        // 回到主界面时也提醒一次，不必等下一次清单变化（内部有 30 秒节流）
        if (Store.hasUnsyncedEdit) {
            b.root.post { ParentTools.showUnsyncedConflict(this) { updateHeader() } }
        }
        // 重装 / 恢复出厂后本地记录是空的，问一次要不要从 NAS 恢复（只问一次，OPT-09）
        maybeOfferRestore()
    }

    /** 进程内只探一次 NAS 备份，别每次回主界面都读一遍 */
    private var restoreChecked = false

    private fun maybeOfferRestore() {
        if (restoreChecked) return
        restoreChecked = true
        if (Extras.stamps().isNotEmpty()) return
        if (Store.stateRestoreAsked) return
        StateBackup.probe { snap ->
            if (isFinishing || isDestroyed) return@probe
            val s = snap ?: return@probe
            if (!StateMerge.shouldPrompt(Extras.stamps().size, s)) return@probe
            AlertDialog.Builder(this)
                .setTitle("发现上次的观看记录")
                .setMessage(
                    "这台电视上的记录是空的，NAS 上有上次的备份：\n\n" +
                        "${StateMerge.summary(s)}\n\n" +
                        "恢复后打卡墙和播放进度会接上，今天已经看过的时间也会算回去。"
                )
                .setPositiveButton("恢复") { _, _ ->
                    Toast.makeText(this, "正在恢复…", Toast.LENGTH_SHORT).show()
                    StateBackup.importAsync { r ->
                        if (isFinishing || isDestroyed) return@importAsync
                        Toast.makeText(this, r.message, Toast.LENGTH_LONG).show()
                        if (playlist != null) render(null)
                        updateHeader()
                    }
                }
                .setNeutralButton("稍后", null)
                .setNegativeButton("不用了") { _, _ -> Store.stateRestoreAsked = true }
                .show()
        }
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(clockTick)
        cancelIdleLock()
    }

    override fun onDestroy() {
        PlaylistSync.unregister(syncListener)
        FamilyBoardStore.unregister(familyBoardListener)
        PlaylistSync.onUnsyncedConflict = null
        ui.removeCallbacks(clockTick)
        cancelIdleLock()
        super.onDestroy()
    }

    private fun updateFamilyBoardHeader() {
        val enabled = Extras.feature("familyBoard")
        b.btnFamilyBoard.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) {
            b.pinnedNoticeBar.visibility = View.GONE
            return
        }
        val top = FamilyBoardMath.topPinnedNotice(FamilyBoardStore.current().notices, System.currentTimeMillis())
        if (top != null) {
            b.pinnedNoticeBar.text = getString(R.string.main_pinned_notice_prefix, top.content)
            b.pinnedNoticeBar.visibility = View.VISIBLE
        } else {
            b.pinnedNoticeBar.visibility = View.GONE
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (KioskKeys.blocked(keyCode)) {
            nudgeKiosk()
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_MENU -> {
                ParentTools.askPin(this) { showParentMenu() }
                return true
            }
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV,
            KeyEvent.KEYCODE_CAPTIONS -> {
                openRewards()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private var lastKioskToastAt = 0L

    private fun nudgeKiosk() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKioskToastAt < 3000) return
        lastKioskToastAt = now
        Toast.makeText(this, "家长选项请按菜单键输入密码", Toast.LENGTH_SHORT).show()
    }

    // 输密码 / 勾应用 / 退出到桌面 这几个动作和「家长控制」页共用 ParentTools，
    // 免得两个入口各写一份、改了一边忘另一边。

    private fun showParentMenu() {
        val actions: List<Pair<String, () -> Unit>> = listOf(
            "家长控制（时段 / 上限 / 密码）" to { openSettings() },
            "重新读取清单" to {
                com.family.curated.data.Smb.reset()
                com.family.curated.data.Covers.clear()
                com.family.curated.data.CardMediaCache.clearAll(this)
                loadPlaylist()
            },
            "选择允许显示的应用" to { showAppPicker() },
            "恢复清单里的应用列表" to {
                Extras.clearSelectedApps()
                render(null)
                Toast.makeText(this, "已恢复清单默认的应用列表", Toast.LENGTH_SHORT).show()
            },
            "今天全部重来（清掉完成记录）" to {
                Store.clearTodayRecursive()
                skipGateOnce = false
                adapter?.setSkipGate(false)
                updateHeader()
                Toast.makeText(this, "已清空今天的记录", Toast.LENGTH_SHORT).show()
            },
            (if (skipGateOnce) "恢复必看限制" else "这次先跳过必看") to {
                skipGateOnce = !skipGateOnce
                adapter?.setSkipGate(skipGateOnce)
                Toast.makeText(
                    this,
                    if (skipGateOnce) "本次已跳过必看" else "已恢复必看限制",
                    Toast.LENGTH_SHORT
                ).show()
            },
            "清空所有播放进度" to {
                Store.resetAllProgress()
                com.family.curated.data.Covers.clear()
                adapter?.notifyDataSetChanged()
                updateHeader()
                Toast.makeText(this, "已清空全部进度", Toast.LENGTH_SHORT).show()
            },
            "打卡墙 · 勋章墙" to { openRewards() },
            "临时放行 15 分钟" to {
                Extras.grantTemp(15)
                Toast.makeText(this, "已临时放行 15 分钟", Toast.LENGTH_SHORT).show()
            },
            (if (Extras.kioskExitActive()) "结束家长放行（恢复儿童锁）" else "退出到桌面（家长维护）") to {
                if (Extras.kioskExitActive()) {
                    Extras.clearKioskExit()
                    Toast.makeText(this, "儿童锁已恢复", Toast.LENGTH_SHORT).show()
                } else {
                    ParentTools.exitToLauncher(this)
                }
            }
        )
        // 别改回 setItems：11 项的 ListView 在这台电视上方向键只能走到第 8 项，
        // 「临时放行」「退出到桌面」够不到（见 SettingsDialogs.actionDialog 的 scrollActions）
        actionDialog("家长选项", "", actions)
    }

    /** 勾选孩子能看到的应用入口 */
    private fun showAppPicker() {
        ParentTools.pickApps(this) { render(null) }
    }
}
