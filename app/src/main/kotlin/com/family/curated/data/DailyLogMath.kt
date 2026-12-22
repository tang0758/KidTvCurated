package com.family.curated.data

/**
 * 每日学习记录纯计算逻辑（纯 JVM，零 android.* / org.json 依赖，便于 JUnit 单测）。
 *
 * 按天记录：
 *  - words: 当天英语打卡（know / unknown / graduate）
 *  - hanzi: 当天汉字打卡（know / unknown / graduate）
 *  - videos: 当天看完的必看视频（key + title）
 *  - poems / arts: 当天在锁屏学习角标为「已认识 / 重点再学」的唐诗与名画
 *  - wordDone / hanziDone / videoDone: 三项每日任务的完成标记
 *  - watchMs: 当天观看总时长（毫秒）
 */
object DailyLogMath {

    const val MAX_DAYS = 365
    const val OUTCOME_KNOW = "know"
    const val OUTCOME_UNKNOWN = "unknown"
    const val OUTCOME_GRADUATE = "graduate"
    const val OUTCOME_MASTERED = "mastered"
    const val OUTCOME_LEARNING = "learning"

    enum class DayStatus(val code: String) {
        COMPLETE("complete"),
        PARTIAL("partial"),
        NONE("none")
    }

    data class CardEntry(
        val id: String,
        val title: String,
        val outcome: String
    )

    data class VideoEntry(
        val key: String,
        val title: String
    )

    data class DayRecord(
        val day: String,
        val words: List<CardEntry> = emptyList(),
        val hanzi: List<CardEntry> = emptyList(),
        val pinyin: List<CardEntry> = emptyList(),
        val videos: List<VideoEntry> = emptyList(),
        val poems: List<CardEntry> = emptyList(),
        val arts: List<CardEntry> = emptyList(),
        val wordDone: Boolean = false,
        val hanziDone: Boolean = false,
        val pinyinDone: Boolean = false,
        val videoDone: Boolean = false,
        val poemDone: Boolean = false,
        val watchMs: Long = 0L,
        val reviewed: Set<String> = emptySet()
    ) {
        val hasStudyActivity: Boolean
            get() = words.isNotEmpty() || hanzi.isNotEmpty() || pinyin.isNotEmpty() || videos.isNotEmpty() ||
                poems.isNotEmpty() || arts.isNotEmpty() || wordDone || hanziDone || pinyinDone || videoDone || poemDone
    }

    /**
     * 每日状态口径：
     *  - 启用必做项（英语打卡 + 汉字打卡 + [可选]拼音打卡 + 古诗打卡 + 必看视频）全部完成 → COMPLETE（✅ 全部完成）
     *  - 有任意学习记录（打过词/字/拼音/诗、看过必看视频、标过诗画或完成其中某项） → PARTIAL（🟡 部分完成）
     *  - 没有任何学习动作 → NONE（⬜ 未学习）
     */
    fun statusOf(rec: DayRecord, pinyinRequired: Boolean = false): DayStatus = when {
        rec.wordDone && rec.hanziDone && rec.videoDone && rec.poemDone && (!pinyinRequired || rec.pinyinDone) ->
            DayStatus.COMPLETE
        rec.hasStudyActivity -> DayStatus.PARTIAL
        else -> DayStatus.NONE
    }

    fun outcomeFromAction(action: WordCheckInMath.Action): String = when (action) {
        WordCheckInMath.Action.KNOW -> OUTCOME_KNOW
        WordCheckInMath.Action.UNKNOWN -> OUTCOME_UNKNOWN
        WordCheckInMath.Action.GRADUATE -> OUTCOME_GRADUATE
    }

    /** 同日同一张卡片重复作答/改判时，保留最新结果并维持原有位置 */
    fun upsertCard(list: List<CardEntry>, entry: CardEntry): List<CardEntry> {
        if (entry.id.isBlank() || entry.title.isBlank()) return list
        val out = ArrayList<CardEntry>(list.size + 1)
        var replaced = false
        for (item in list) {
            if (item.id == entry.id) {
                out.add(entry)
                replaced = true
            } else {
                out.add(item)
            }
        }
        if (!replaced) out.add(entry)
        return out
    }

    /** 同日同一必看视频去重 */
    fun upsertVideo(list: List<VideoEntry>, entry: VideoEntry): List<VideoEntry> {
        if (entry.key.isBlank() || entry.title.isBlank()) return list
        if (list.any { it.key == entry.key }) return list
        return list + entry
    }

    /** 合并两份每日记录（如本地与 NAS）：同日取并集、完成标记取或、时长取大，并裁剪至最近 [maxDays] 天 */
    fun merge(
        local: Map<String, DayRecord>,
        remote: Map<String, DayRecord>,
        maxDays: Int = MAX_DAYS
    ): Map<String, DayRecord> {
        val allDays = LinkedHashSet<String>()
        local.keys.filter { StateMerge.isDayKey(it) }.forEach { allDays.add(it) }
        remote.keys.filter { StateMerge.isDayKey(it) }.forEach { allDays.add(it) }
        val sortedDays = allDays.sorted()
        val keepDays = if (sortedDays.size > maxDays) sortedDays.subList(sortedDays.size - maxDays, sortedDays.size) else sortedDays

        val out = LinkedHashMap<String, DayRecord>(keepDays.size)
        for (d in keepDays) {
            val l = local[d]
            val r = remote[d]
            out[d] = when {
                l == null && r != null -> r
                r == null && l != null -> l
                l != null && r != null -> mergeDay(l, r)
                else -> continue
            }
        }
        return out
    }

    private fun mergeDay(local: DayRecord, remote: DayRecord): DayRecord {
        fun mergeCards(base: List<CardEntry>, override: List<CardEntry>): List<CardEntry> {
            var acc = base
            for (c in override) acc = upsertCard(acc, c)
            return acc
        }
        fun mergeVideos(base: List<VideoEntry>, extra: List<VideoEntry>): List<VideoEntry> {
            var acc = base
            for (v in extra) acc = upsertVideo(acc, v)
            return acc
        }
        // 以本地最新作答覆盖远端同 ID 卡片结果
        return DayRecord(
            day = local.day,
            words = mergeCards(remote.words, local.words),
            hanzi = mergeCards(remote.hanzi, local.hanzi),
            pinyin = mergeCards(remote.pinyin, local.pinyin),
            videos = mergeVideos(remote.videos, local.videos),
            poems = mergeCards(remote.poems, local.poems),
            arts = mergeCards(remote.arts, local.arts),
            wordDone = local.wordDone || remote.wordDone,
            hanziDone = local.hanziDone || remote.hanziDone,
            pinyinDone = local.pinyinDone || remote.pinyinDone,
            videoDone = local.videoDone || remote.videoDone,
            poemDone = local.poemDone || remote.poemDone,
            watchMs = maxOf(local.watchMs, remote.watchMs),
            reviewed = local.reviewed + remote.reviewed
        )
    }

    /** 生成连续近 [count] 天的倒序列表（包含未学习的天），并补齐本地观看时长 */
    fun buildRecentDays(
        todayDay: String,
        count: Int,
        records: Map<String, DayRecord>,
        watchMsLookup: (String) -> Long = { 0L }
    ): List<DayRecord> {
        if (count <= 0 || !StateMerge.isDayKey(todayDay)) return emptyList()
        val out = ArrayList<DayRecord>(count)
        var cur: String? = todayDay
        repeat(count) {
            val d = cur ?: return@repeat
            val existing = records[d]
            val w = maxOf(existing?.watchMs ?: 0L, watchMsLookup(d).coerceAtLeast(0L))
            out.add(
                existing?.copy(watchMs = w) ?: DayRecord(day = d, watchMs = w)
            )
            cur = WordCheckInMath.prevDay(d)
        }
        return out
    }

    /** 裁剪仅保留最近 [maxDays] 天 */
    fun prune(records: Map<String, DayRecord>, maxDays: Int = MAX_DAYS): Map<String, DayRecord> {
        val valid = records.keys.filter { StateMerge.isDayKey(it) }.sorted()
        val keep = if (valid.size > maxDays) valid.subList(valid.size - maxDays, valid.size) else valid
        val out = LinkedHashMap<String, DayRecord>(keep.size)
        for (d in keep) {
            records[d]?.let { out[d] = it }
        }
        return out
    }
}
