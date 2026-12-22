package com.family.curated.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 每日学习记录持久化与 NAS 同步（data:curated/daily_log.json）。
 *
 * - 本地落盘在 `filesDir/daily_log.json`（原子写），断网可用，最长保留 365 天。
 * - 与 `StateBackup` 隔离，不修改 `state.json` 格式，不干扰计时账本。
 * - 异步复用 `PlaylistSync.submit()` + `Smb.writeIsolated()` 短连接同步到 NAS，
 *   8765 网页后台「学情反馈」可直接读取展示。
 */
object DailyLogStore {

    private const val TAG = "DailyLogStore"
    private const val LOCAL_FILE = "daily_log.json"
    private const val WRITE_TIMEOUT_MS = 18_000L
    private const val READ_TIMEOUT_MS = 10_000L
    /** 普通变更（逐题作答、看片时长等）最少间隔 3 分钟合并上传一次（本地已实时落盘） */
    private const val NORMAL_THROTTLE_MS = 180_000L
    /** 关键节点（打卡完成、必看全部完成）最少间隔 20 秒合并上传一次 */
    private const val URGENT_THROTTLE_MS = 20_000L
    /** 看片时长变化不足 1 分钟不触发同步（页面仅展示整分钟） */
    private const val WATCH_DIFF_THRESHOLD_MS = 60_000L

    private val lock = Any()
    @Volatile private var localFile: File? = null
    @Volatile private var cache: MutableMap<String, DailyLogMath.DayRecord> = LinkedHashMap()
    @Volatile private var loaded = false
    @Volatile private var dirty = false
    @Volatile private var urgentPending = false
    @Volatile private var busy = false
    @Volatile private var lastUploadAt = 0L
    @Volatile private var lastTryAt = 0L
    @Volatile private var failStreak = 0
    @Volatile private var lastUploadedHash = ""

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val f = File(ctx.applicationContext.filesDir, LOCAL_FILE)
            localFile = f
            cache = loadLocalLocked(f)
            loaded = true
        }
    }

    private fun dirOfPlaylist(): String = Store.playlistPath.substringBeforeLast('/', "")

    fun remotePath(): String =
        dirOfPlaylist().let { if (it.isEmpty()) "daily_log.json" else "$it/daily_log.json" }

    private fun share(): String = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE

    private fun nasCfg(): NasConfig = Store.nas() ?: Store.DEFAULT_NAS

    // ---------------- 读取 ----------------

    fun allDays(): Map<String, DailyLogMath.DayRecord> = synchronized(lock) {
        LinkedHashMap(cache)
    }

    fun recentDays(count: Int = 30, todayDay: String = ClockGuard.day()): List<DailyLogMath.DayRecord> {
        backfillFromLocal(todayDay)
        val snap = allDays()
        return DailyLogMath.buildRecentDays(todayDay, count, snap) { d -> Extras.watchMsOn(d) }
    }

    /**
     * 把现有本地打卡进度（word_done_ / hanzi_done_ / stamps / word_stamps / hanzi_stamps）
     * 幂等补齐到每日学习记录，确保升级前后或历史已有记录与首页四格状态 100% 对齐。
     */
    fun backfillFromLocal(todayDay: String = ClockGuard.day()) {
        val (allWords, dailyCount) = LearningLibrary.loadOnlineWords(Store.cachedLearningJson)
        val learning = Extras.learning()
        val allHanzi = LearningLibrary.loadHanziCards(learning)
        val allPinyin = LearningLibrary.loadPinyinCards(learning)
        val allPoems = LearningLibrary.loadPoemCards(learning)
        val wordById = allWords.associateBy { LearningMath.cardId(it) }
        val hanziById = allHanzi.associateBy { LearningMath.cardId(it) }
        val pinyinById = allPinyin.associateBy { LearningMath.cardId(it) }
        val poemById = allPoems.associateBy { LearningMath.cardId(it) }

        fun inferOutcome(cid: String): String {
            val mem = Extras.wordMemory(cid)
            return when {
                mem.mastery == CardMastery.LEARNING -> DailyLogMath.OUTCOME_UNKNOWN
                mem.isGraduated || mem.mastery == CardMastery.MASTERED -> DailyLogMath.OUTCOME_GRADUATE
                else -> DailyLogMath.OUTCOME_KNOW
            }
        }

        val wordDoneDays = Extras.allWordDoneDays()
        val hanziDoneDays = Extras.allHanziDoneDays()
        val pinyinDoneDays = Extras.allPinyinDoneDays()
        val poemDoneDays = Extras.allPoemDoneDays()
        val wordStamps = Extras.wordStamps()
        val hanziStamps = Extras.hanziStamps()
        val pinyinStamps = Extras.pinyinStamps()
        val poemStamps = Extras.poemStamps()
        val videoStamps = Extras.stamps()
        val todayWordDone = allWords.isNotEmpty() && Extras.isWordDoneToday(allWords, dailyCount, todayDay)
        val todayHanziDone = allHanzi.isNotEmpty() && Extras.isHanziDoneToday(allHanzi, WordCheckInMath.DEFAULT_DAILY_COUNT, todayDay)
        val todayPinyinDone = allPinyin.isNotEmpty() && Extras.isPinyinDoneToday(allPinyin, WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT, todayDay)
        val todayPoemDone = allPoems.isNotEmpty() && Extras.isPoemDoneToday(allPoems, WordCheckInMath.DEFAULT_DAILY_POEM_COUNT, todayDay)

        val candidateDays = LinkedHashSet<String>()
        candidateDays.addAll(wordDoneDays.keys)
        candidateDays.addAll(hanziDoneDays.keys)
        candidateDays.addAll(pinyinDoneDays.keys)
        candidateDays.addAll(poemDoneDays.keys)
        candidateDays.addAll(wordStamps)
        candidateDays.addAll(hanziStamps)
        candidateDays.addAll(pinyinStamps)
        candidateDays.addAll(poemStamps)
        candidateDays.addAll(videoStamps)
        if (StateMerge.isDayKey(todayDay)) candidateDays.add(todayDay)

        var changed = false
        synchronized(lock) {
            for (d in candidateDays) {
                if (!StateMerge.isDayKey(d)) continue
                val orig = cache[d] ?: DailyLogMath.DayRecord(day = d)
                var cur = orig

                // 补齐英语打卡明细
                val existingWordIds = cur.words.mapTo(HashSet()) { it.id }
                val wIds = wordDoneDays[d].orEmpty()
                if (wIds.isNotEmpty()) {
                    var wList = cur.words
                    for (cid in wIds) {
                        if (cid in existingWordIds) continue
                        val title = wordById[cid]?.title ?: cid.removePrefix("word_")
                        wList = DailyLogMath.upsertCard(wList, DailyLogMath.CardEntry(cid, title, inferOutcome(cid)))
                    }
                    cur = cur.copy(words = wList)
                }

                // 补齐汉字打卡明细
                val existingHanziIds = cur.hanzi.mapTo(HashSet()) { it.id }
                val hIds = hanziDoneDays[d].orEmpty()
                if (hIds.isNotEmpty()) {
                    var hList = cur.hanzi
                    for (cid in hIds) {
                        if (cid in existingHanziIds) continue
                        val title = hanziById[cid]?.title ?: cid.removePrefix("text_")
                        hList = DailyLogMath.upsertCard(hList, DailyLogMath.CardEntry(cid, title, inferOutcome(cid)))
                    }
                    cur = cur.copy(hanzi = hList)
                }

                // 补齐拼音打卡明细
                val existingPinyinIds = cur.pinyin.mapTo(HashSet()) { it.id }
                val pyIds = pinyinDoneDays[d].orEmpty()
                if (pyIds.isNotEmpty()) {
                    var pyList = cur.pinyin
                    for (cid in pyIds) {
                        if (cid in existingPinyinIds) continue
                        val title = pinyinById[cid]?.title ?: cid.removePrefix("py_")
                        pyList = DailyLogMath.upsertCard(pyList, DailyLogMath.CardEntry(cid, title, inferOutcome(cid)))
                    }
                    cur = cur.copy(pinyin = pyList)
                }

                // 补齐古诗打卡明细
                val existingPoemIds = cur.poems.mapTo(HashSet()) { it.id }
                val pIds = poemDoneDays[d].orEmpty()
                if (pIds.isNotEmpty()) {
                    var pList = cur.poems
                    for (cid in pIds) {
                        if (cid in existingPoemIds) continue
                        val title = poemById[cid]?.title ?: cid.removePrefix("poem_")
                        pList = DailyLogMath.upsertCard(pList, DailyLogMath.CardEntry(cid, title, inferOutcome(cid)))
                    }
                    cur = cur.copy(poems = pList)
                }

                val wDone = cur.wordDone || (d in wordStamps) || (d == todayDay && todayWordDone)
                val hDone = cur.hanziDone || (d in hanziStamps) || (d == todayDay && todayHanziDone)
                val pyDone = cur.pinyinDone || (d in pinyinStamps) || (d == todayDay && todayPinyinDone)
                val pDone = cur.poemDone || (d in poemStamps) || (d == todayDay && todayPoemDone)
                val vDone = cur.videoDone || (d in videoStamps)
                val localWatch = Extras.watchMsOn(d)
                val watchMs = if (localWatch - orig.watchMs >= WATCH_DIFF_THRESHOLD_MS) localWatch else orig.watchMs
                cur = cur.copy(
                    wordDone = wDone,
                    hanziDone = hDone,
                    pinyinDone = pyDone,
                    videoDone = vDone,
                    poemDone = pDone,
                    watchMs = watchMs
                )

                if (cur != orig && (cur.hasStudyActivity || cur.watchMs > 0L)) {
                    cache[d] = cur
                    changed = true
                }
            }
            if (changed) {
                if (cache.size > DailyLogMath.MAX_DAYS) {
                    cache = LinkedHashMap(DailyLogMath.prune(cache, DailyLogMath.MAX_DAYS))
                }
                saveLocalLocked()
            }
        }
        if (changed) markDirty(urgent = false)
    }

    /** 同步今日已完成的必看视频列表（含升级前已看完、家长长按标记已看等路径） */
    fun syncTodayGateVideos(
        dayKey: String,
        completedVideos: List<DailyLogMath.VideoEntry>,
        allGateDone: Boolean
    ) {
        if (!StateMerge.isDayKey(dayKey)) return
        if (completedVideos.isEmpty() && !allGateDone) return
        var changed = false
        var becameDone = false
        synchronized(lock) {
            val orig = cache[dayKey] ?: DailyLogMath.DayRecord(day = dayKey)
            var vList = orig.videos
            for (v in completedVideos) {
                vList = DailyLogMath.upsertVideo(vList, v)
            }
            val nextDone = orig.videoDone || allGateDone
            val localWatch = Extras.watchMsOn(dayKey)
            val nextWatch = if (localWatch - orig.watchMs >= WATCH_DIFF_THRESHOLD_MS) localWatch else orig.watchMs
            val next = orig.copy(
                videos = vList,
                videoDone = nextDone,
                watchMs = nextWatch
            )
            if (next != orig) {
                becameDone = !orig.videoDone && nextDone
                cache[dayKey] = next
                saveLocalLocked()
                changed = true
            }
        }
        if (changed) markDirty(urgent = becameDone)
    }

    // ---------------- 记录入口 ----------------

    fun recordWordAnswer(
        dayKey: String,
        cardId: String,
        title: String,
        action: WordCheckInMath.Action
    ) {
        val outcome = DailyLogMath.outcomeFromAction(action)
        mutateDay(dayKey, urgent = false) { cur ->
            val nextReviewed = if (action == WordCheckInMath.Action.UNKNOWN) cur.reviewed - cardId else cur.reviewed
            cur.copy(
                words = DailyLogMath.upsertCard(cur.words, DailyLogMath.CardEntry(cardId, title, outcome)),
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey)),
                reviewed = nextReviewed
            )
        }
    }

    fun recordWordDone(dayKey: String) {
        mutateDay(dayKey, urgent = true) { cur ->
            cur.copy(
                wordDone = true,
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey))
            )
        }
    }

    fun recordHanziAnswer(
        dayKey: String,
        cardId: String,
        title: String,
        action: WordCheckInMath.Action
    ) {
        val outcome = DailyLogMath.outcomeFromAction(action)
        mutateDay(dayKey, urgent = false) { cur ->
            val nextReviewed = if (action == WordCheckInMath.Action.UNKNOWN) cur.reviewed - cardId else cur.reviewed
            cur.copy(
                hanzi = DailyLogMath.upsertCard(cur.hanzi, DailyLogMath.CardEntry(cardId, title, outcome)),
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey)),
                reviewed = nextReviewed
            )
        }
    }

    fun recordHanziDone(dayKey: String) {
        mutateDay(dayKey, urgent = true) { cur ->
            cur.copy(
                hanziDone = true,
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey))
            )
        }
    }

    fun recordPinyinAnswer(
        dayKey: String,
        cardId: String,
        title: String,
        action: WordCheckInMath.Action
    ) {
        val outcome = DailyLogMath.outcomeFromAction(action)
        mutateDay(dayKey, urgent = false) { cur ->
            val nextReviewed = if (action == WordCheckInMath.Action.UNKNOWN) cur.reviewed - cardId else cur.reviewed
            cur.copy(
                pinyin = DailyLogMath.upsertCard(cur.pinyin, DailyLogMath.CardEntry(cardId, title, outcome)),
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey)),
                reviewed = nextReviewed
            )
        }
    }

    fun recordPinyinDone(dayKey: String) {
        mutateDay(dayKey, urgent = true) { cur ->
            cur.copy(
                pinyinDone = true,
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey))
            )
        }
    }

    fun recordPoemAnswer(
        dayKey: String,
        cardId: String,
        title: String,
        action: WordCheckInMath.Action
    ) {
        val outcome = DailyLogMath.outcomeFromAction(action)
        mutateDay(dayKey, urgent = false) { cur ->
            val nextReviewed = if (action == WordCheckInMath.Action.UNKNOWN) cur.reviewed - cardId else cur.reviewed
            cur.copy(
                poems = DailyLogMath.upsertCard(cur.poems, DailyLogMath.CardEntry(cardId, title, outcome)),
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey)),
                reviewed = nextReviewed
            )
        }
    }

    /** 巩固模式标记某天该生词/字「✓ 已巩固」，严守不篡改原始作答记录 */
    fun markCardReviewed(dayKey: String, cardId: String) {
        if (!StateMerge.isDayKey(dayKey) || cardId.isBlank()) return
        mutateDay(dayKey, urgent = false) { cur ->
            if (cardId in cur.reviewed) cur else cur.copy(reviewed = cur.reviewed + cardId)
        }
    }

    /** 从学情总览巩固过关后，同步标亮所有仍处于「不认识」记录的对应日期 */
    fun markWeakCardReviewed(cardId: String) {
        if (cardId.isBlank()) return
        var changed = false
        synchronized(lock) {
            for ((d, cur) in cache) {
                if (cardId in cur.reviewed) continue
                val hasUnknown = cur.words.any { it.id == cardId && it.outcome == DailyLogMath.OUTCOME_UNKNOWN } ||
                    cur.hanzi.any { it.id == cardId && it.outcome == DailyLogMath.OUTCOME_UNKNOWN } ||
                    cur.pinyin.any { it.id == cardId && it.outcome == DailyLogMath.OUTCOME_UNKNOWN } ||
                    cur.poems.any {
                        it.id == cardId && (it.outcome == DailyLogMath.OUTCOME_UNKNOWN || it.outcome == DailyLogMath.OUTCOME_LEARNING)
                    }
                if (hasUnknown) {
                    cache[d] = cur.copy(reviewed = cur.reviewed + cardId)
                    changed = true
                }
            }
            if (changed) saveLocalLocked()
        }
        if (changed) markDirty(urgent = false)
    }

    fun recordPoemDone(dayKey: String) {
        mutateDay(dayKey, urgent = true) { cur ->
            cur.copy(
                poemDone = true,
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey))
            )
        }
    }

    fun recordMustWatchVideo(dayKey: String, key: String, title: String) {
        val cleanTitle = title.trim().ifBlank { key }
        mutateDay(dayKey, urgent = true) { cur ->
            cur.copy(
                videos = DailyLogMath.upsertVideo(cur.videos, DailyLogMath.VideoEntry(key, cleanTitle)),
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey))
            )
        }
    }

    fun recordVideoGateDone(dayKey: String) {
        mutateDay(dayKey, urgent = true) { cur ->
            cur.copy(
                videoDone = true,
                watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey))
            )
        }
    }

    fun recordStudyCornerTag(
        dayKey: String,
        type: CardType,
        cardId: String,
        title: String,
        mastery: CardMastery
    ) {
        if (type != CardType.POEM && type != CardType.ART) return
        val outcome = when (mastery) {
            CardMastery.MASTERED -> DailyLogMath.OUTCOME_MASTERED
            CardMastery.LEARNING -> DailyLogMath.OUTCOME_LEARNING
            CardMastery.UNMARKED -> return
        }
        mutateDay(dayKey, urgent = false) { cur ->
            val entry = DailyLogMath.CardEntry(cardId, title, outcome)
            val nextReviewed = if (mastery == CardMastery.LEARNING) cur.reviewed - cardId else cur.reviewed
            when (type) {
                CardType.POEM -> cur.copy(
                    poems = DailyLogMath.upsertCard(cur.poems, entry),
                    watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey)),
                    reviewed = nextReviewed
                )
                CardType.ART -> cur.copy(
                    arts = DailyLogMath.upsertCard(cur.arts, entry),
                    watchMs = maxOf(cur.watchMs, Extras.watchMsOn(dayKey)),
                    reviewed = nextReviewed
                )
                else -> cur
            }
        }
    }

    /** 刷新今日看片时长（变化满 1 分钟才落盘并排队节流上传，避免暂停/切集频繁写 NAS） */
    fun refreshTodayWatchMs(dayKey: String = ClockGuard.day()) {
        val w = Extras.watchMsOn(dayKey)
        if (w <= 0L) return
        val changed = synchronized(lock) {
            val cur = cache[dayKey] ?: DailyLogMath.DayRecord(day = dayKey)
            if (w - cur.watchMs >= WATCH_DIFF_THRESHOLD_MS) {
                cache[dayKey] = cur.copy(watchMs = w)
                saveLocalLocked()
                true
            } else false
        }
        if (changed) markDirty(urgent = false)
    }

    private fun mutateDay(
        dayKey: String,
        urgent: Boolean = false,
        transform: (DailyLogMath.DayRecord) -> DailyLogMath.DayRecord
    ) {
        if (!StateMerge.isDayKey(dayKey)) return
        var changed = false
        synchronized(lock) {
            val cur = cache[dayKey] ?: DailyLogMath.DayRecord(day = dayKey)
            val next = transform(cur)
            if (next != cur) {
                cache[dayKey] = next
                if (cache.size > DailyLogMath.MAX_DAYS) {
                    cache = LinkedHashMap(DailyLogMath.prune(cache, DailyLogMath.MAX_DAYS))
                }
                saveLocalLocked()
                changed = true
            }
        }
        if (changed) markDirty(urgent = urgent)
    }

    // ---------------- NAS 同步（节流 + 播放避让 + 内容哈希去重 + 失败退避） ----------------

    private fun markDirty(urgent: Boolean) {
        dirty = true
        if (urgent) urgentPending = true
    }

    /** 由 KidApp 1 秒心跳调用：有脏数据、非播放中、过节流/退避窗口时才真正上传一次 */
    fun tick() {
        if (!dirty || busy) return
        if (SmbPlaybackContext.playing) return
        val now = System.currentTimeMillis()
        val backoff = BackoffMath.retryDelayMs(failStreak)
        if (backoff > 0L && now - lastTryAt < backoff) return
        val gap = if (urgentPending) URGENT_THROTTLE_MS else NORMAL_THROTTLE_MS
        if (lastUploadAt > 0L && now - lastUploadAt < gap) return

        dirty = false
        urgentPending = false
        busy = true
        lastTryAt = now
        PlaylistSync.submit {
            try {
                uploadNow()
            } catch (e: Exception) {
                failStreak += 1
                dirty = true
                Log.w(TAG, "每日学习记录上传失败（第 $failStreak 次，稍后退避重试）: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    /** 冷启动从 NAS 合并历史每日学习记录（如重装后恢复） */
    fun pullMergeAsync() {
        PlaylistSync.submit {
            try {
                val remoteBytes = Smb.readAllIsolated(nasCfg(), share(), remotePath(), READ_TIMEOUT_MS)
                val remoteMap = decode(String(remoteBytes, Charsets.UTF_8))
                if (remoteMap.isEmpty()) return@submit
                synchronized(lock) {
                    cache = LinkedHashMap(DailyLogMath.merge(cache, remoteMap, DailyLogMath.MAX_DAYS))
                    saveLocalLocked()
                }
                Log.i(TAG, "已从 NAS 合并每日学习记录：共 ${cache.size} 天")
            } catch (_: Exception) {
                // NAS 尚无 daily_log.json 或离线均静默跳过
            }
        }
    }

    private fun uploadNow() {
        val today = ClockGuard.day()
        val snap = synchronized(lock) {
            val w = Extras.watchMsOn(today)
            val cur = cache[today]
            if (cur != null && w > cur.watchMs) {
                cache[today] = cur.copy(watchMs = w)
                saveLocalLocked()
            }
            LinkedHashMap(cache)
        }
        if (snap.isEmpty()) return
        val bodyHash = RemoteCommand.sha256Hex(encodeDaysJson(snap).toByteArray(Charsets.UTF_8))
        if (bodyHash == lastUploadedHash) return
        val bytes = encode(snap).toByteArray(Charsets.UTF_8)
        Smb.writeIsolated(nasCfg(), share(), remotePath(), bytes, WRITE_TIMEOUT_MS)
        failStreak = 0
        lastUploadAt = System.currentTimeMillis()
        lastUploadedHash = bodyHash
        Log.i(TAG, "每日学习记录已同步到 NAS：${snap.size} 天，${bytes.size} 字节")
    }

    // ---------------- JSON 编解码 ----------------

    private fun loadLocalLocked(f: File): MutableMap<String, DailyLogMath.DayRecord> {
        if (!f.exists() || f.length() <= 0L) return LinkedHashMap()
        return try {
            LinkedHashMap(decode(f.readText(Charsets.UTF_8)))
        } catch (e: Exception) {
            Log.w(TAG, "读取本地 daily_log.json 失败: ${e.message}")
            LinkedHashMap()
        }
    }

    private fun saveLocalLocked() {
        val f = localFile ?: return
        try {
            val tmp = File(f.parentFile, "$LOCAL_FILE.tmp")
            tmp.writeText(encode(cache), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(encode(cache), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "写入本地 daily_log.json 失败: ${e.message}")
        }
    }

    internal fun encode(days: Map<String, DailyLogMath.DayRecord>): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("updatedAt", System.currentTimeMillis())
        root.put("days", buildDaysObject(days))
        return root.toString()
    }

    private fun encodeDaysJson(days: Map<String, DailyLogMath.DayRecord>): String =
        buildDaysObject(days).toString()

    private fun buildDaysObject(days: Map<String, DailyLogMath.DayRecord>): JSONObject {
        val daysObj = JSONObject()
        for ((d, rec) in days) {
            if (!StateMerge.isDayKey(d)) continue
            val obj = JSONObject()
            obj.put("words", encodeCards(rec.words))
            obj.put("hanzi", encodeCards(rec.hanzi))
            obj.put("pinyin", encodeCards(rec.pinyin))
            obj.put("videos", encodeVideos(rec.videos))
            obj.put("poems", encodeCards(rec.poems))
            obj.put("arts", encodeCards(rec.arts))
            obj.put("wordDone", rec.wordDone)
            obj.put("hanziDone", rec.hanziDone)
            obj.put("pinyinDone", rec.pinyinDone)
            obj.put("videoDone", rec.videoDone)
            obj.put("poemDone", rec.poemDone)
            obj.put("watchMs", rec.watchMs)
            if (rec.reviewed.isNotEmpty()) {
                obj.put("reviewed", JSONArray(rec.reviewed.toList()))
            }
            daysObj.put(d, obj)
        }
        return daysObj
    }

    private fun encodeCards(list: List<DailyLogMath.CardEntry>): JSONArray {
        val arr = JSONArray()
        for (c in list) {
            arr.put(JSONObject().put("id", c.id).put("title", c.title).put("outcome", c.outcome))
        }
        return arr
    }

    private fun encodeVideos(list: List<DailyLogMath.VideoEntry>): JSONArray {
        val arr = JSONArray()
        for (v in list) {
            arr.put(JSONObject().put("key", v.key).put("title", v.title))
        }
        return arr
    }

    internal fun decode(raw: String): Map<String, DailyLogMath.DayRecord> {
        if (raw.isBlank()) return emptyMap()
        val root = JSONObject(raw)
        val daysObj = root.optJSONObject("days") ?: return emptyMap()
        val out = LinkedHashMap<String, DailyLogMath.DayRecord>()
        val keys = daysObj.keys()
        while (keys.hasNext()) {
            val d = keys.next()
            if (!StateMerge.isDayKey(d)) continue
            val obj = daysObj.optJSONObject(d) ?: continue
            out[d] = DailyLogMath.DayRecord(
                day = d,
                words = decodeCards(obj.optJSONArray("words")),
                hanzi = decodeCards(obj.optJSONArray("hanzi")),
                pinyin = decodeCards(obj.optJSONArray("pinyin")),
                videos = decodeVideos(obj.optJSONArray("videos")),
                poems = decodeCards(obj.optJSONArray("poems")),
                arts = decodeCards(obj.optJSONArray("arts")),
                wordDone = obj.optBoolean("wordDone", false),
                hanziDone = obj.optBoolean("hanziDone", false),
                pinyinDone = obj.optBoolean("pinyinDone", false),
                videoDone = obj.optBoolean("videoDone", false),
                poemDone = obj.optBoolean("poemDone", false),
                watchMs = obj.optLong("watchMs", 0L).coerceAtLeast(0L),
                reviewed = decodeStringSet(obj.optJSONArray("reviewed"))
            )
        }
        return DailyLogMath.prune(out, DailyLogMath.MAX_DAYS)
    }

    private fun decodeStringSet(arr: JSONArray?): Set<String> {
        if (arr == null || arr.length() == 0) return emptySet()
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val id = arr.optString(i, "").trim()
            if (id.isNotEmpty()) out.add(id)
        }
        return out
    }

    private fun decodeCards(arr: JSONArray?): List<DailyLogMath.CardEntry> {
        if (arr == null) return emptyList()
        val out = ArrayList<DailyLogMath.CardEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            val title = o.optString("title", "").trim()
            val outcome = o.optString("outcome", "").trim()
            if (id.isNotEmpty() && title.isNotEmpty()) {
                out.add(DailyLogMath.CardEntry(id, title, outcome))
            }
        }
        return out
    }

    private fun decodeVideos(arr: JSONArray?): List<DailyLogMath.VideoEntry> {
        if (arr == null) return emptyList()
        val out = ArrayList<DailyLogMath.VideoEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = o.optString("key", "").trim()
            val title = o.optString("title", "").trim()
            if (key.isNotEmpty() && title.isNotEmpty()) {
                out.add(DailyLogMath.VideoEntry(key, title))
            }
        }
        return out
    }
}
