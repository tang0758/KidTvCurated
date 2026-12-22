package com.family.curated.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 打卡、时长、勋章、防跳看等新玩法的本地存档。
 * 和 Store 分开存，互不影响旧的完成/进度记录。
 */
object Extras {

    private const val PREF = "kid_extras"
    private val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) {
            sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        }
        // 日期键统一由 ClockGuard 提供，两个一起初始化，避免先后顺序出坑
        ClockGuard.init(ctx)
        featureMap = null
    }

    private fun p(): SharedPreferences = sp

    /** 当前日期键（yyyy-MM-dd）。走时钟守卫，改电视日期不会让它跳走 */
    fun day(now: Long = ClockGuard.now()): String = ClockGuard.day(now)

    /** 和日期键同一套校正时间的 Calendar（打卡连击、近 7 天统计都用它） */
    private fun calNow(): Calendar = Calendar.getInstance().apply { timeInMillis = ClockGuard.now() }

    // ---------- 打卡墙 ----------

    fun stamps(): MutableSet<String> =
        HashSet(p().getStringSet("stamps", emptySet()) ?: emptySet())

    fun isCheckedIn(date: String): Boolean = stamps().contains(date)

    fun markCheckIn(now: Long = ClockGuard.now()) {
        val d = day(now)
        val s = stamps()
        if (d in s) return
        s.add(d)
        p().edit().putStringSet("stamps", s).apply()
    }

    /** 连续打卡天数：今天没打但昨天打了，仍按昨天的连击算 */
    fun streak(): Int {
        val s = stamps()
        if (s.isEmpty()) return 0
        val cal = calNow()
        if (day(cal.timeInMillis) !in s) cal.add(Calendar.DAY_OF_YEAR, -1)
        var n = 0
        while (day(cal.timeInMillis) in s) {
            n++
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        return n
    }

    fun bestStreak(): Int {
        val dates = stamps().mapNotNull {
            runCatching { synchronized(fmt) { fmt.parse(it) } }.getOrNull()
        }.sorted()
        if (dates.isEmpty()) return 0
        var best = 1
        var cur = 1
        var prev = dates[0]
        for (i in 1 until dates.size) {
            val d = dates[i]
            val diffMillis = d.time - prev.time
            cur = if (diffMillis in 86_000_000..90_000_000) cur + 1 else 1
            if (cur > best) best = cur
            prev = d
        }
        return best
    }

    // ---------- 播放时长（统一由 WatchClock 记账，这里只读写） ----------

    /** 某天的真实用量。取 max(记录值, 历史最大值)：只增不减，改记录/改日期都不会让它变小 */
    fun watchMsOn(dayKey: String): Long {
        val actual = p().getLong("watch_$dayKey", 0L)
        return maxOf(actual, ClockGuard.dayMaxUsed(dayKey))
    }

    fun watchMsToday(): Long = watchMsOn(day())

    /**
     * 今天**记录本身**的用量（不加 `daymax_` 下限）。
     *
     * 只给「记录是不是被清过」这类判断用 —— 判断「今天还剩多少额度」必须走
     * [watchMsToday]，那个才是防篡改后的真实值。两者混用的后果见 [StateMerge.shouldMergeUsage]。
     */
    fun watchRecordedToday(): Long = p().getLong("watch_" + day(), 0L)

    fun extMsToday(): Long = p().getLong("ext_" + day(), 0L)

    /** 某天里第三方应用那段（周报里画成条形图的第二段） */
    fun extMsOn(dayKey: String): Long = p().getLong("ext_$dayKey", 0L)

    /**
     * 记账。ms 可以是负数（退预扣），结果不会小于 0。
     * [ext] = 这段时长来自外部应用（应用入口），另记一份明细到 `ext_<day>`。
     */
    fun addWatchMs(ms: Long, dayKey: String = day(), ext: Boolean = false, refund: Boolean = false) {
        if (ms == 0L) return
        val k = "watch_$dayKey"
        val cur = p().getLong(k, 0L)
        val next = (cur + ms).coerceAtLeast(0L)
        val e = p().edit().putLong(k, next)
        if (ext) {
            val ek = "ext_$dayKey"
            e.putLong(ek, (p().getLong(ek, 0L) + ms).coerceAtLeast(0L))
        }
        e.apply()
        if (refund && ms < 0) ClockGuard.lowerUsageFloor(dayKey, next)
        else ClockGuard.noteUsage(dayKey, next)
    }

    fun watchMsWeek(): Long {
        val cal = calNow()
        var sum = 0L
        for (i in 0..6) {
            sum += watchMsOn(day(cal.timeInMillis))
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        return sum
    }

    fun watchMsTotal(): Long = p().all
        .filterKeys { it.startsWith("watch_") }
        .values.sumOf { (it as? Long) ?: 0L }

    fun videosToday(): Int = p().getInt("vids_" + day(), 0)

    /** 某天看了几个（周报用） */
    fun videosOn(dayKey: String): Int = p().getInt("vids_$dayKey", 0)

    fun addVideo() {
        val k = "vids_" + day()
        p().edit().putInt(k, p().getInt(k, 0) + 1).apply()
    }

    // ---------- 本周点开过哪些片子（OPT-08 周报「反复看」） ----------
    //
    // 每天一个字符串集合 `wplay_<day>`，元素是条目的路径派生 key。
    // 为什么不直接给每个 key 记次数：次数没有日期，算不出「这周」；
    // 一天一个集合既能算「这周点开了几天」，也天然按天过期。
    // 只保留最近 14 天（周报最多看 7 天，留点余量），不会无限长大。

    fun notePlayedVideo(key: String) {
        if (key.isBlank()) return
        val k = "wplay_" + day()
        val cur = p().getStringSet(k, null)
        val set = HashSet(cur ?: emptySet())
        if (!set.add(key)) return
        val e = p().edit().putStringSet(k, set)
        e.apply()
        if (cur == null) trimPlayDays()
    }

    private fun trimPlayDays(keep: Int = 14) {
        val keys = p().all.keys.filter { it.startsWith("wplay_") }.sorted()
        if (keys.size <= keep) return
        val e = p().edit()
        keys.dropLast(keep).forEach { e.remove(it) }
        e.apply()
    }

    /** 给定几天，统计每个 key 在这几天里被点开过几天（≥2 才算「反复看」） */
    fun playedDaysOn(days: List<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        days.forEach { d ->
            p().getStringSet("wplay_$d", emptySet())?.forEach { k ->
                out[k] = (out[k] ?: 0) + 1
            }
        }
        return out
    }

    fun videosTotal(): Int = p().all
        .filterKeys { it.startsWith("vids_") }
        .values.sumOf { (it as? Int) ?: 0 }

    // ---------- 防跳看：每个视频「真正看到过」的最远位置 ----------

    fun frontier(key: String): Long = p().getLong("front_$key", 0L)

    fun setFrontier(key: String, ms: Long) {
        p().edit().putLong("front_$key", ms).apply()
    }

    // ---------- 时段 / PIN / 通过比例 ----------

    fun schedule(): Schedule? = Schedule.fromJson(p().getString("schedule", null))

    fun saveSchedule(s: Schedule?) {
        p().edit().putString("schedule", s?.toJson()).apply()
    }

    fun pin(): String = p().getString("pin", "1234") ?: "1234"

    fun savePin(v: String) = p().edit().putString("pin", v).apply()

    fun passRatio(): Float = p().getFloat("passRatio", 0.92f)

    fun savePassRatio(v: Float) = p().edit().putFloat("passRatio", v).apply()

    // ---------- 儿童锁 / 家长临时放行 ----------

    fun kiosk(): Kiosk = Kiosk.fromJson(p().getString("kiosk", null))

    fun saveKiosk(v: Kiosk) = p().edit().putString("kiosk", v.toJson()).apply()

    /** 家长临时放行的截止时间；在此之前前台守卫不会把应用拉回来 */
    fun kioskExitUntil(): Long = ClockGuard.now() + kioskExitRemainingMs()

    fun kioskExitRemainingMs(): Long = remaining("kioskExitRt", "kioskExitUntil")

    /** 是否处于「不限时（手动/重启/重开 KidTV 恢复）」家长放行态 */
    fun isKioskExitUnlimited(): Boolean {
        val flag = p().getBoolean("kioskExitUnlimited", false)
        if (!flag) return false
        val grantedRt = p().getLong("kioskExitUnlimitedRt", 0L)
        if (!KioskExitMath.isUnlimitedStillValid(true, grantedRt, SystemClock.elapsedRealtime())) {
            clearKioskExit()
            return false
        }
        return true
    }

    /** 原始的不限时标记与开启时的单调时钟，供 KidApp.onActivityResumed 判定自动恢复 */
    fun kioskExitUnlimitedFlag(): Boolean = p().getBoolean("kioskExitUnlimited", false)

    fun kioskExitUnlimitedGrantedRt(): Long = p().getLong("kioskExitUnlimitedRt", 0L)

    fun kioskExitActive(): Boolean = isKioskExitUnlimited() || kioskExitRemainingMs() > 0L

    fun grantKioskExit(minutes: Int) {
        p().edit().remove("kioskExitUnlimited").remove("kioskExitUnlimitedRt").apply()
        grant("kioskExitRt", "kioskExitUntil", minutes.coerceIn(1, 24 * 60))
    }

    fun grantKioskExitUnlimited() {
        p().edit()
            .remove("kioskExitUntil")
            .remove("kioskExitRt")
            .putBoolean("kioskExitUnlimited", true)
            .putLong("kioskExitUnlimitedRt", SystemClock.elapsedRealtime())
            .apply()
    }

    fun clearKioskExit() = p().edit()
        .remove("kioskExitUntil")
        .remove("kioskExitRt")
        .remove("kioskExitUnlimited")
        .remove("kioskExitUnlimitedRt")
        .apply()

    // ---------- 家长允许的应用入口 ----------

    fun apps(): AppsConfig = AppsConfig.fromJson(p().getString("apps", null))

    fun saveApps(v: AppsConfig) = p().edit().putString("apps", v.toJson()).apply()

    /** 家长在电视上勾选过没？没勾选过就用清单 apps.entries 作为初始显示列表 */
    private fun selectedApps(): Set<String>? =
        if (p().contains("appsSelected")) p().getStringSet("appsSelected", emptySet()) ?: emptySet()
        else null

    fun visibleApps(cfg: AppsConfig = apps()): Set<String> =
        selectedApps() ?: cfg.entries.map { it.spec }.toSet()

    fun saveSelectedApps(v: Set<String>) =
        p().edit().putStringSet("appsSelected", HashSet(v)).apply()

    fun clearSelectedApps() = p().edit().remove("appsSelected").apply()

    /** 孩子点开一个允许的应用后的临时放行窗口 */
    fun grantAppLaunch(pkg: String, minutes: Int) {
        grant("appLaunchRt", "appLaunchUntil", minutes.coerceIn(1, 240))
        p().edit().putString("appLaunchPkg", pkg).apply()
    }

    fun appLaunchPackage(): String = p().getString("appLaunchPkg", "") ?: ""

    fun appLaunchUntil(): Long = ClockGuard.now() + appLaunchRemainingMs()

    fun appLaunchRemainingMs(): Long = remaining("appLaunchRt", "appLaunchUntil")

    fun appLaunchActive(): Boolean =
        appLaunchPackage().isNotBlank() && appLaunchRemainingMs() > 0L

    fun clearAppLaunch() = p().edit()
        .remove("appLaunchUntil").remove("appLaunchRt").remove("appLaunchPkg").apply()

    // ---------- 锁屏学习角 ----------

    /** 没同步过清单时用内置题库，保证第一次装好就能显示 */
    fun learning(): Learning = Learning.fromJson(p().getString("learning", null))

    fun saveLearning(v: Learning) = p().edit().putString("learning", v.toJson()).apply()

    /** 家长临时放行的截止时间（毫秒，墙上时间，给界面显示用） */
    fun tempUntil(): Long = ClockGuard.now() + tempRemainingMs()

    fun tempRemainingMs(): Long = remaining("tempUntilRt", "tempUntil")

    fun grantTemp(minutes: Int) {
        // 0 分钟 = 立刻结束（远程「立即锁屏」用），不能当成"永久放行"
        if (minutes <= 0) { clearTemp(); return }
        grant("tempUntilRt", "tempUntil", minutes)
        // 家长在电视上主动放行，就是明确的「解除远程锁定」动作
        clearRemoteLock()
    }

    fun clearTemp() = p().edit().remove("tempUntil").remove("tempUntilRt").apply()

    // ---------- 远程控制（OPT-06）：家长在手机上点的「立即锁屏」 ----------

    /**
     * 只清 tempUntil 是不够的：如果本来就在允许时段、当日也没超额，
     * `GateKeeper.status()` 仍然是 open，下一秒 KidApp 会把刚弹出的锁屏 finish 掉。
     * 所以「立即锁屏」必须是一个门禁能读到的状态。
     *
     * 最长 1 小时：家长点的锁要一直锁到他自己解除，但不能因为控制文件丢了、
     * 家长忘了，让电视锁太久。和放行倒计时一样存墙上 + 单调两份。
     */
    fun setRemoteLock(on: Boolean) {
        if (on) grant("remoteLockRt", "remoteLockUntil", 60)
        else clearRemoteLock()
    }

    /** 家长在设置页主动触发「强制锁屏 N 分钟」：清掉临时放行并置定时锁定 */
    fun lockForMinutes(minutes: Int) {
        clearTemp()
        grant("remoteLockRt", "remoteLockUntil", minutes.coerceIn(1, 8 * 60))
    }

    fun clearRemoteLock() = p().edit()
        .remove("remoteLockUntil").remove("remoteLockRt").apply()

    fun remoteLockRemainingMs(): Long = remaining("remoteLockRt", "remoteLockUntil")

    fun remoteLockActive(): Boolean = remoteLockRemainingMs() > 0L

    // ---------- 剩余时间预告（OPT-05）：同一天每条阈值只提示一次 ----------

    fun noticeFired(tag: String): Boolean = p().getBoolean("notice_${day()}_$tag", false)

    fun markNoticeFired(tag: String) =
        p().edit().putBoolean("notice_${day()}_$tag", true).apply()

    // ---------- 完成必看奖励加时（OPT-10） ----------
    //
    // 记在「今天的额度」上（bonus_<day>），不是临时放行窗口：
    // 孩子做完任务可能先去吃饭，回来时那 10 分钟还应该在。
    // 键名带日期 → 必须走 ClockGuard.day()，改电视日期骗不到明天的奖励。

    /** 今天因为完成必看而多出来的分钟数 */
    fun bonusMinutes(dayKey: String = day()): Int = p().getInt("bonus_$dayKey", 0)

    /** 今天已经发过奖励了吗（一天只发一次，不随重绘重复弹提示） */
    fun rewardGiven(dayKey: String = day()): Boolean = p().getBoolean("reward_$dayKey", false)

    fun markRewardGiven(dayKey: String = day()) =
        p().edit().putBoolean("reward_$dayKey", true).apply()

    /** 加时只加不退；返回加完之后今天的奖励分钟数 */
    fun grantBonus(minutes: Int, dayKey: String = day()): Int {
        val cur = bonusMinutes(dayKey)
        val next = RewardMath.bonusAfter(cur, minutes)
        if (next > cur) p().edit().putInt("bonus_$dayKey", next).apply()
        return next
    }

    /** 今天实际生效的上限（含奖励）。基础 0 = 不限制，加时无意义 */
    fun limitMinutesToday(baseMinutes: Int): Int =
        RewardMath.limitWith(baseMinutes, bonusMinutes())

    // ---------- 记录备份（OPT-09） ----------

    /** 要备份的打卡记录 */
    fun backupStamps(): Set<String> = stamps()

    /** 要备份的长整数键：时长账本、进度、防跳看、最近点开。过滤规则在 StateMerge */
    fun backupLongs(): Map<String, Long> {
        val all = p().all
        val out = LinkedHashMap<String, Long>()
        all.forEach { (k, v) ->
            if (!StateMerge.isLongKey(k)) return@forEach
            val n = when (v) {
                is Long -> v
                is Int -> v.toLong()
                else -> null
            } ?: return@forEach
            out[k] = n
        }
        return out
    }

    /**
     * 把备份里的记录合回本地。**只升不降**：打卡取并集，长整数取大值。
     *
     * `watch_<day>` 调高之后必须同步 `ClockGuard.noteUsage()` —— 当日用量是
     * `max(watch_, daymax_)`，只改前者也能生效，但补一次 daymax 才不会在
     * 后续某个「记录被改小」的路径上又被放回去。
     */
    fun applyState(stamps: Set<String>, longs: Map<String, Long>) {
        if (stamps.isEmpty() && longs.isEmpty()) return
        val cur = p().all
        val e = p().edit()
        if (stamps.isNotEmpty()) {
            val merged = stamps()
            merged.addAll(stamps)
            e.putStringSet("stamps", merged)
        }
        val raisedWatch = HashMap<String, Long>()
        longs.forEach { (k, v) ->
            if (!StateMerge.isLongKey(k)) return@forEach
            val before = when (val b = cur[k]) {
                is Long -> b
                is Int -> b.toLong()
                else -> 0L
            }
            if (v <= before) return@forEach
            if (k.startsWith("vids_")) e.putInt(k, v.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            else e.putLong(k, v)
            if (k.startsWith("watch_")) raisedWatch[k.removePrefix("watch_")] = v
        }
        e.apply()
        raisedWatch.forEach { (day, ms) -> ClockGuard.noteUsage(day, ms) }
    }

    // ---------- 放行倒计时的实现 ----------
    //
    // 截止时间存两份：墙上时间（给界面显示 / 跨重启还认）+ 单调时间 elapsedRealtime
    // （改电视日期骗不过它）。取两者剩余的最小值 —— 哪个先到就按哪个结束，
    // 既防「改日期续命」，也防「重启后 elapsedRealtime 归零导致放行永不结束」。

    private fun grant(rtKey: String, wallKey: String, minutes: Int) {
        val ms = minutes * 60_000L
        p().edit()
            .putLong(wallKey, System.currentTimeMillis() + ms)
            .putLong(rtKey, SystemClock.elapsedRealtime() + ms)
            .apply()
    }

    private fun remaining(rtKey: String, wallKey: String): Long {
        val byWall = (p().getLong(wallKey, 0L) - System.currentTimeMillis()).coerceAtLeast(0L)
        val rtDeadline = p().getLong(rtKey, 0L)
        if (rtDeadline <= 0L) return byWall
        val byRt = (rtDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        // 刚开机时 elapsedRealtime 很小，rtDeadline 会显得很远 → 取小的那个
        return minOf(byWall, byRt)
    }

    // ---------- 远程功能开关（tv.json 的 features 段） ----------

    @Volatile private var featureMap: Map<String, Boolean>? = null

    fun features(): Features = Features(featureCache())

    fun saveFeatures(v: Features) {
        featureMap = v.on
        p().edit().putString("features", v.toJsonString()).apply()
    }

    // ---------- 配置版本号（tv.json 的 configVersion） ----------

    fun configVersion(): String = p().getString("config_version", "") ?: ""

    fun saveConfigVersion(v: String) {
        p().edit().putString("config_version", v.trim()).apply()
    }

    /**
     * 新功能总开关。缺字段、写错类型都读默认值（新功能默认关闭），绝不抛异常 ——
     * 这是「出问题改一行 JSON、15 秒恢复」的前提，开关本身不能成为新的故障点。
     */
    fun feature(name: String): Boolean = featureCache()[name] ?: Features.defaultOf(name)

    fun eyeCare(): EyeCareMath.Config = EyeCareConfigJson.fromJson(p().getString("eye_care", null))

    fun saveEyeCare(v: EyeCareMath.Config) = p().edit().putString("eye_care", EyeCareConfigJson.toJson(v)).apply()

    fun familyBoard(): FamilyBoardMath.Config =
        FamilyBoardConfigJson.fromJson(p().getString("family_board", null))

    fun saveFamilyBoard(v: FamilyBoardMath.Config) =
        p().edit().putString("family_board", FamilyBoardConfigJson.toJson(v)).apply()

    private fun featureCache(): Map<String, Boolean> =
        featureMap ?: Features.fromJson(p().getString("features", null)).on.also { featureMap = it }

    // ---------- 勋章 ----------

    fun seenBadges(): MutableSet<String> =
        HashSet(p().getStringSet("badges_seen", emptySet()) ?: emptySet())

    fun markBadgesSeen(ids: Collection<String>) {
        val s = seenBadges()
        s.addAll(ids)
        p().edit().putStringSet("badges_seen", s).apply()
    }

    // ---------- 学习角 2.0 掌握度标签 ----------

    fun cardMastery(cardId: String): CardMastery {
        val v = p().getLong("ltag_$cardId", 0L).toInt()
        return CardMastery.of(v)
    }

    fun setCardMastery(cardId: String, mastery: CardMastery) {
        val now = ClockGuard.now()
        p().edit()
            .putLong("ltag_$cardId", mastery.value.toLong())
            .putLong("ltag_ts_$cardId", now)
            .apply()
    }

    fun allCardMasteries(): Map<String, CardMastery> {
        val all = p().all
        val result = HashMap<String, CardMastery>()
        all.forEach { (k, v) ->
            if (k.startsWith("ltag_") && !k.startsWith("ltag_ts_") && v is Long) {
                val cardId = k.removePrefix("ltag_")
                result[cardId] = CardMastery.of(v.toInt())
            }
        }
        return result
    }

    fun allMasteryTimestamps(): Map<String, Long> {
        val all = p().all
        val result = HashMap<String, Long>()
        all.forEach { (k, v) ->
            if (k.startsWith("ltag_ts_") && v is Long) {
                result[k.removePrefix("ltag_ts_")] = v
            }
        }
        return result
    }

    // ---------- 每日单词打卡（FR-35 / OPT-34 · 艾宾浩斯记忆阶段，与 stamps 严格隔离） ----------

    fun wordMemory(cardId: String): WordCheckInMath.MemoryState {
        val sp = p()
        val stage = sp.getLong("lstage_$cardId", 0L).toInt().coerceIn(0, WordCheckInMath.GRADUATE_STAGE)
        val due = sp.getLong("ldue_$cardId", 0L)
        val mastery = cardMastery(cardId)
        return WordCheckInMath.MemoryState(stage = stage, dueDayNum = due, mastery = mastery)
    }

    fun allWordMemories(): Map<String, WordCheckInMath.MemoryState> {
        val all = p().all
        val ids = HashSet<String>()
        all.keys.forEach { k ->
            when {
                k.startsWith("ltag_") && !k.startsWith("ltag_ts_") -> ids.add(k.removePrefix("ltag_"))
                k.startsWith("lstage_") -> ids.add(k.removePrefix("lstage_"))
                k.startsWith("ldue_") -> ids.add(k.removePrefix("ldue_"))
            }
        }
        val res = HashMap<String, WordCheckInMath.MemoryState>(ids.size)
        for (id in ids) res[id] = wordMemory(id)
        return res
    }

    fun recordWordMemory(
        cardId: String,
        action: WordCheckInMath.Action,
        dayKey: String = day()
    ): WordCheckInMath.TransitionResult {
        val cur = wordMemory(cardId)
        val next = WordCheckInMath.nextMemory(cur.stage, action, dayKey)
        val now = ClockGuard.now()
        p().edit()
            .putLong("lstage_$cardId", next.nextStage.toLong())
            .putLong("ldue_$cardId", next.nextDueDayNum)
            .putLong("ltag_$cardId", next.nextMastery.value.toLong())
            .putLong("ltag_ts_$cardId", now)
            .apply()
        return next
    }

    /**
     * 巩固模式（RQ-011）点「这次认识了」的温和记忆更新：
     * 不直接毕业，解除 LEARNING 重点标记，并在次日抽检 1 次确认长期记忆。
     */
    fun recordWordReviewMemory(
        cardId: String,
        dayKey: String = day()
    ): WordCheckInMath.TransitionResult {
        val cur = wordMemory(cardId)
        val next = WordCheckInMath.nextReviewMemory(cur.stage, dayKey)
        val now = ClockGuard.now()
        p().edit()
            .putLong("lstage_$cardId", next.nextStage.toLong())
            .putLong("ldue_$cardId", next.nextDueDayNum)
            .putLong("ltag_$cardId", next.nextMastery.value.toLong())
            .putLong("ltag_ts_$cardId", now)
            .apply()
        return next
    }

    /** 回退改判时恢复该词作答前的记忆快照 */
    fun restoreWordMemory(cardId: String, prev: WordCheckInMath.MemoryState) {
        val now = ClockGuard.now()
        p().edit()
            .putLong("lstage_$cardId", prev.stage.toLong())
            .putLong("ldue_$cardId", prev.dueDayNum)
            .putLong("ltag_$cardId", prev.mastery.value.toLong())
            .putLong("ltag_ts_$cardId", now)
            .apply()
    }

    fun wordStamps(): MutableSet<String> =
        HashSet(p().getStringSet("word_stamps", emptySet()) ?: emptySet())

    fun markWordCheckIn(now: Long = ClockGuard.now()) {
        val d = day(now)
        val set = wordStamps()
        if (set.add(d)) {
            p().edit().putStringSet("word_stamps", set).apply()
        }
    }

    fun wordStreak(now: Long = ClockGuard.now()): Int =
        WordCheckInMath.streak(wordStamps(), day(now))

    fun wordQueue(dayKey: String = day()): List<String> {
        val raw = p().getString("word_queue_$dayKey", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun wordAnswered(dayKey: String = day()): MutableSet<String> =
        HashSet(p().getStringSet("word_done_$dayKey", emptySet()) ?: emptySet())

    fun allWordDoneDays(): Map<String, Set<String>> {
        val out = LinkedHashMap<String, Set<String>>()
        p().all.forEach { (k, v) ->
            if (k.startsWith("word_done_") && v is Set<*>) {
                val d = k.removePrefix("word_done_")
                if (StateMerge.isDayKey(d)) {
                    out[d] = v.filterIsInstance<String>().toSet()
                }
            }
        }
        return out
    }

    fun markWordAnswered(cardId: String, dayKey: String = day()) {
        val set = wordAnswered(dayKey)
        if (set.add(cardId)) {
            p().edit().putStringSet("word_done_$dayKey", set).apply()
        }
    }

    /** 确保今日队列已锁定（同一天不重抽；但若词库从内置切换为在线导致旧 ID 全部失效，则自动重抽） */
    fun ensureTodayWordQueue(
        allWords: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_COUNT,
        dayKey: String = day()
    ): List<String> {
        val validIds = allWords.mapTo(HashSet()) { LearningMath.cardId(it) }
        val existing = wordQueue(dayKey).filter { it in validIds }
        if (existing.isNotEmpty()) return existing
        val seed = dayKey.hashCode().toLong()
        val picked = WordCheckInMath.pickDailyWords(allWords, allWordMemories(), dayKey, dailyCount, seed)
        val ids = picked.map { LearningMath.cardId(it) }
        if (ids.isNotEmpty()) {
            p().edit().putString("word_queue_$dayKey", ids.joinToString(",")).apply()
        }
        return ids
    }

    fun isWordDoneToday(
        allWords: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_COUNT,
        dayKey: String = day()
    ): Boolean {
        val q = ensureTodayWordQueue(allWords, dailyCount, dayKey)
        return WordCheckInMath.isDone(q, wordAnswered(dayKey))
    }

    fun clearTodayWordCheckIn(dayKey: String = day()) {
        val stamps = wordStamps()
        stamps.remove(dayKey)
        p().edit()
            .putStringSet("word_stamps", stamps)
            .remove("word_queue_$dayKey")
            .remove("word_done_$dayKey")
            .apply()
    }

    // ---------- 每日汉字打卡（独立进度键，复用 lstage_/ldue_/ltag_ 记忆状态） ----------

    fun hanziStamps(): MutableSet<String> =
        HashSet(p().getStringSet("hanzi_stamps", emptySet()) ?: emptySet())

    fun markHanziCheckIn(now: Long = ClockGuard.now()) {
        val d = day(now)
        val set = hanziStamps()
        if (set.add(d)) {
            p().edit().putStringSet("hanzi_stamps", set).apply()
        }
    }

    fun hanziStreak(now: Long = ClockGuard.now()): Int =
        WordCheckInMath.streak(hanziStamps(), day(now))

    fun hanziQueue(dayKey: String = day()): List<String> {
        val raw = p().getString("hanzi_queue_$dayKey", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun hanziAnswered(dayKey: String = day()): MutableSet<String> =
        HashSet(p().getStringSet("hanzi_done_$dayKey", emptySet()) ?: emptySet())

    fun allHanziDoneDays(): Map<String, Set<String>> {
        val out = LinkedHashMap<String, Set<String>>()
        p().all.forEach { (k, v) ->
            if (k.startsWith("hanzi_done_") && v is Set<*>) {
                val d = k.removePrefix("hanzi_done_")
                if (StateMerge.isDayKey(d)) {
                    out[d] = v.filterIsInstance<String>().toSet()
                }
            }
        }
        return out
    }

    fun markHanziAnswered(cardId: String, dayKey: String = day()) {
        val set = hanziAnswered(dayKey)
        if (set.add(cardId)) {
            p().edit().putStringSet("hanzi_done_$dayKey", set).apply()
        }
    }

    fun ensureTodayHanziQueue(
        allHanzi: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_COUNT,
        dayKey: String = day()
    ): List<String> {
        val validIds = allHanzi.mapTo(HashSet()) { LearningMath.cardId(it) }
        val existing = hanziQueue(dayKey).filter { it in validIds }
        if (existing.isNotEmpty()) return existing
        val seed = ("hanzi_$dayKey").hashCode().toLong()
        val picked = WordCheckInMath.pickDailyWords(
            allHanzi, allWordMemories(), dayKey, dailyCount, seed, targetType = CardType.TEXT
        )
        val ids = picked.map { LearningMath.cardId(it) }
        if (ids.isNotEmpty()) {
            p().edit().putString("hanzi_queue_$dayKey", ids.joinToString(",")).apply()
        }
        return ids
    }

    fun isHanziDoneToday(
        allHanzi: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_COUNT,
        dayKey: String = day()
    ): Boolean {
        val q = ensureTodayHanziQueue(allHanzi, dailyCount, dayKey)
        return WordCheckInMath.isDone(q, hanziAnswered(dayKey))
    }

    fun clearTodayHanziCheckIn(dayKey: String = day()) {
        val stamps = hanziStamps()
        stamps.remove(dayKey)
        p().edit()
            .putStringSet("hanzi_stamps", stamps)
            .remove("hanzi_queue_$dayKey")
            .remove("hanzi_done_$dayKey")
            .apply()
    }

    // ---------- 每日古诗打卡（独立进度键，复用 lstage_/ldue_/ltag_ 艾宾浩斯记忆状态） ----------

    fun poemStamps(): MutableSet<String> =
        HashSet(p().getStringSet("poem_stamps", emptySet()) ?: emptySet())

    fun markPoemCheckIn(now: Long = ClockGuard.now()) {
        val d = day(now)
        val set = poemStamps()
        if (set.add(d)) {
            p().edit().putStringSet("poem_stamps", set).apply()
        }
    }

    fun poemStreak(now: Long = ClockGuard.now()): Int =
        WordCheckInMath.streak(poemStamps(), day(now))

    fun poemQueue(dayKey: String = day()): List<String> {
        val raw = p().getString("poem_queue_$dayKey", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun poemAnswered(dayKey: String = day()): MutableSet<String> =
        HashSet(p().getStringSet("poem_done_$dayKey", emptySet()) ?: emptySet())

    fun allPoemDoneDays(): Map<String, Set<String>> {
        val out = LinkedHashMap<String, Set<String>>()
        p().all.forEach { (k, v) ->
            if (k.startsWith("poem_done_") && v is Set<*>) {
                val d = k.removePrefix("poem_done_")
                if (StateMerge.isDayKey(d)) {
                    out[d] = v.filterIsInstance<String>().toSet()
                }
            }
        }
        return out
    }

    fun markPoemAnswered(cardId: String, dayKey: String = day()) {
        val set = poemAnswered(dayKey)
        if (set.add(cardId)) {
            p().edit().putStringSet("poem_done_$dayKey", set).apply()
        }
    }

    fun ensureTodayPoemQueue(
        allPoems: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_POEM_COUNT,
        dayKey: String = day()
    ): List<String> {
        val validIds = allPoems.mapTo(HashSet()) { LearningMath.cardId(it) }
        val existing = poemQueue(dayKey).filter { it in validIds }
        if (existing.isNotEmpty()) return existing
        val seed = ("poem_$dayKey").hashCode().toLong()
        val picked = WordCheckInMath.pickDailyWords(
            allPoems, allWordMemories(), dayKey, dailyCount, seed, targetType = CardType.POEM
        )
        val ids = picked.map { LearningMath.cardId(it) }
        if (ids.isNotEmpty()) {
            p().edit().putString("poem_queue_$dayKey", ids.joinToString(",")).apply()
        }
        return ids
    }

    fun isPoemDoneToday(
        allPoems: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_POEM_COUNT,
        dayKey: String = day()
    ): Boolean {
        val q = ensureTodayPoemQueue(allPoems, dailyCount, dayKey)
        return WordCheckInMath.isDone(q, poemAnswered(dayKey))
    }

    fun clearTodayPoemCheckIn(dayKey: String = day()) {
        val stamps = poemStamps()
        stamps.remove(dayKey)
        p().edit()
            .putStringSet("poem_stamps", stamps)
            .remove("poem_queue_$dayKey")
            .remove("poem_done_$dayKey")
            .apply()
    }

    // ---------- 每日拼音打卡（RQ-016 · 独立进度键，复用 lstage_/ldue_/ltag_ 艾宾浩斯记忆状态） ----------

    fun pinyinStamps(): MutableSet<String> =
        HashSet(p().getStringSet("pinyin_stamps", emptySet()) ?: emptySet())

    fun markPinyinCheckIn(now: Long = ClockGuard.now()) {
        val d = day(now)
        val set = pinyinStamps()
        if (set.add(d)) {
            p().edit().putStringSet("pinyin_stamps", set).apply()
        }
    }

    fun pinyinStreak(now: Long = ClockGuard.now()): Int =
        WordCheckInMath.streak(pinyinStamps(), day(now))

    fun pinyinQueue(dayKey: String = day()): List<String> {
        val raw = p().getString("pinyin_queue_$dayKey", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun pinyinAnswered(dayKey: String = day()): MutableSet<String> =
        HashSet(p().getStringSet("pinyin_done_$dayKey", emptySet()) ?: emptySet())

    fun allPinyinDoneDays(): Map<String, Set<String>> {
        val out = LinkedHashMap<String, Set<String>>()
        p().all.forEach { (k, v) ->
            if (k.startsWith("pinyin_done_") && v is Set<*>) {
                val d = k.removePrefix("pinyin_done_")
                if (StateMerge.isDayKey(d)) {
                    out[d] = v.filterIsInstance<String>().toSet()
                }
            }
        }
        return out
    }

    fun markPinyinAnswered(cardId: String, dayKey: String = day()) {
        val set = pinyinAnswered(dayKey)
        if (set.add(cardId)) {
            p().edit().putStringSet("pinyin_done_$dayKey", set).apply()
        }
    }

    fun ensureTodayPinyinQueue(
        allPinyin: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT,
        dayKey: String = day()
    ): List<String> {
        val validIds = allPinyin.mapTo(HashSet()) { LearningMath.cardId(it) }
        val existing = pinyinQueue(dayKey).filter { it in validIds }
        if (existing.isNotEmpty()) return existing
        val seed = ("pinyin_$dayKey").hashCode().toLong()
        val picked = WordCheckInMath.pickDailyWords(
            allPinyin, allWordMemories(), dayKey, dailyCount, seed, targetType = CardType.PINYIN
        )
        val ids = picked.map { LearningMath.cardId(it) }
        if (ids.isNotEmpty()) {
            p().edit().putString("pinyin_queue_$dayKey", ids.joinToString(",")).apply()
        }
        return ids
    }

    fun isPinyinDoneToday(
        allPinyin: List<LearningCard>,
        dailyCount: Int = WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT,
        dayKey: String = day()
    ): Boolean {
        val q = ensureTodayPinyinQueue(allPinyin, dailyCount, dayKey)
        return WordCheckInMath.isDone(q, pinyinAnswered(dayKey))
    }

    fun clearTodayPinyinCheckIn(dayKey: String = day()) {
        val stamps = pinyinStamps()
        stamps.remove(dayKey)
        p().edit()
            .putStringSet("pinyin_stamps", stamps)
            .remove("pinyin_queue_$dayKey")
            .remove("pinyin_done_$dayKey")
            .apply()
    }
}
