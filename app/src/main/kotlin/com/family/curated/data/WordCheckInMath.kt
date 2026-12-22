package com.family.curated.data

import kotlin.random.Random

/**
 * 每日单词打卡纯计算逻辑（FR-35 / OPT-34 · 艾宾浩斯遗忘曲线）。
 * 严禁依赖 android.* / org.json.*，保证纯 JVM JUnit 可直接单测。
 */
object WordCheckInMath {

    const val DEFAULT_DAILY_COUNT = 10
    const val DEFAULT_DAILY_PINYIN_COUNT = 5
    const val DEFAULT_DAILY_POEM_COUNT = 1
    const val GRADUATE_STAGE = 4

    /** 改良艾宾浩斯间隔天数表：阶段 1..3 分别隔 2, 4, 7 天返场，第 4 次通过毕业（不再显示）；阶段 0（不认识）隔 1 天返场 */
    private val STAGE_INTERVAL_DAYS = intArrayOf(1, 2, 4, 7, 3650)

    enum class Action { KNOW, UNKNOWN, GRADUATE }

    data class MemoryState(
        val stage: Int = 0,       // 0=未熟/遗忘, 1..4=认识阶梯, 5=🉐不再显示
        val dueDayNum: Long = 0L, // yyyyMMdd 整数，0 表示从未学过
        val mastery: CardMastery = CardMastery.UNMARKED
    ) {
        val isGraduated: Boolean get() = stage >= GRADUATE_STAGE
        val isNew: Boolean get() = dueDayNum == 0L && stage == 0 && mastery == CardMastery.UNMARKED
    }

    data class TransitionResult(
        val nextStage: Int,
        val nextDueDayNum: Long,
        val nextMastery: CardMastery
    )

    /** 计算答题后的记忆阶段与下次到期日 */
    fun nextMemory(curStage: Int, action: Action, todayDay: String): TransitionResult {
        val s = curStage.coerceIn(0, GRADUATE_STAGE)
        return when (action) {
            Action.GRADUATE -> TransitionResult(
                nextStage = GRADUATE_STAGE,
                nextDueDayNum = dayToNum(addDays(todayDay, STAGE_INTERVAL_DAYS[GRADUATE_STAGE])),
                nextMastery = CardMastery.MASTERED
            )
            Action.KNOW -> {
                val ns = (s + 1).coerceAtMost(GRADUATE_STAGE)
                val gap = STAGE_INTERVAL_DAYS[ns]
                TransitionResult(
                    nextStage = ns,
                    nextDueDayNum = dayToNum(addDays(todayDay, gap)),
                    nextMastery = if (ns >= GRADUATE_STAGE) CardMastery.MASTERED else CardMastery.UNMARKED
                )
            }
            Action.UNKNOWN -> {
                // 点「💔 不认识」退 2 阶（最低 0），并且明天立刻返场巩固
                val ns = (s - 2).coerceAtLeast(0)
                TransitionResult(
                    nextStage = ns,
                    nextDueDayNum = dayToNum(addDays(todayDay, 1)),
                    nextMastery = CardMastery.LEARNING
                )
            }
        }
    }

    /**
     * 巩固模式（RQ-011）点「这次认识了」的温和记忆更新：
     *  - 不直接毕业（阶段最高升至 [GRADUATE_STAGE] - 1），防短期记忆误毕业；
     *  - 清除 LEARNING 重点标记（转为 UNMARKED），并将下次到期日设为次日（+1 天）抽检确认长期记忆。
     */
    fun nextReviewMemory(curStage: Int, todayDay: String): TransitionResult {
        val s = curStage.coerceIn(0, GRADUATE_STAGE - 1)
        val ns = (s + 1).coerceIn(1, GRADUATE_STAGE - 1)
        return TransitionResult(
            nextStage = ns,
            nextDueDayNum = dayToNum(addDays(todayDay, 1)),
            nextMastery = CardMastery.UNMARKED
        )
    }

    /** 巩固模式错题循环队列状态（纯计算，便于 JVM 单测） */
    data class ReviewQueueState(
        val remainingIds: List<String>,
        val passedIds: Set<String> = emptySet(),
        val retryCounts: Map<String, Int> = emptyMap(),
        val totalCount: Int = remainingIds.size
    ) {
        val currentId: String? get() = remainingIds.firstOrNull()
        val isFinished: Boolean get() = remainingIds.isEmpty()
        val passedCount: Int get() = passedIds.size
        val currentRetryCount: Int get() = currentId?.let { retryCounts[it] ?: 0 } ?: 0
    }

    fun initReviewQueue(cardIds: List<String>): ReviewQueueState {
        val dedup = cardIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        return ReviewQueueState(
            remainingIds = dedup,
            passedIds = emptySet(),
            retryCounts = emptyMap(),
            totalCount = dedup.size
        )
    }

    /**
     * 巩固模式单步推进：
     *  - [recognized] = true（「这次认识了」）：移除队首并计入已过关；
     *  - [recognized] = false（「再练一遍」）：把当前卡移至队尾继续抽考，累计重练次数。
     */
    fun stepReviewQueue(state: ReviewQueueState, recognized: Boolean): ReviewQueueState {
        val cur = state.remainingIds.firstOrNull() ?: return state
        val rest = state.remainingIds.drop(1)
        return if (recognized) {
            ReviewQueueState(
                remainingIds = rest,
                passedIds = state.passedIds + cur,
                retryCounts = state.retryCounts,
                totalCount = state.totalCount
            )
        } else {
            val nextRetries = HashMap(state.retryCounts)
            nextRetries[cur] = (nextRetries[cur] ?: 0) + 1
            ReviewQueueState(
                remainingIds = rest + cur,
                passedIds = state.passedIds,
                retryCounts = nextRetries,
                totalCount = state.totalCount
            )
        }
    }

    /**
     * 按改良艾宾浩斯遗忘曲线挑选当日打卡单词：
     *  1. 💔 不认识 / Stage 0 且已到期（或曾标记 LEARNING）最优先复习
     *  2. 💗 认识阶梯 1..3 已到期词（dueDayNum <= todayDayNum），复习总名额最多占 40%（10 词时最多 4 个，至少留 6 个给新词）
     *  3. 未学过的新词（isNew）
     *  4. 若仍不足 count，再放开复习名额 / 从未到期的 Stage 1..3 按到期日从近到远补齐；只有全库都「🉐 不再显示」时才兜底抽温习，不卡死门禁
     *  5. 最终按当日 seed 确定性打乱穿插出场，避免老词永远固定排在最前面
     */
    fun pickDailyWords(
        allWords: List<LearningCard>,
        memoryMap: Map<String, MemoryState>,
        todayDay: String,
        count: Int = DEFAULT_DAILY_COUNT,
        seed: Long = 0L,
        targetType: CardType = CardType.WORD
    ): List<LearningCard> {
        if (count <= 0 || allWords.isEmpty()) return emptyList()

        val seen = LinkedHashSet<String>()
        val unique = ArrayList<LearningCard>()
        for (c in allWords) {
            if (c.type != targetType || c.title.isBlank()) continue
            val id = LearningMath.cardId(c)
            if (seen.add(id)) unique.add(c)
        }
        if (unique.isEmpty()) return emptyList()

        val todayNum = dayToNum(todayDay)
        val unknownDue = ArrayList<LearningCard>()
        val reviewDue = ArrayList<Pair<LearningCard, Long>>()
        val newWords = ArrayList<LearningCard>()
        val notDueYet = ArrayList<Pair<LearningCard, Long>>()
        val graduated = ArrayList<LearningCard>()

        for (c in unique) {
            val id = LearningMath.cardId(c)
            val mem = memoryMap[id] ?: MemoryState()
            when {
                mem.isGraduated -> graduated.add(c)
                mem.isNew -> newWords.add(c)
                mem.mastery == CardMastery.LEARNING || mem.stage == 0 -> {
                    if (mem.dueDayNum == 0L || mem.dueDayNum <= todayNum) {
                        unknownDue.add(c)
                    } else {
                        notDueYet.add(c to mem.dueDayNum)
                    }
                }
                mem.dueDayNum <= todayNum -> reviewDue.add(c to mem.dueDayNum)
                else -> notDueYet.add(c to mem.dueDayNum)
            }
        }

        // 到期越久越靠前；未到期则到期越近越靠前
        reviewDue.sortBy { it.second }
        notDueYet.sortBy { it.second }

        val rng = Random(seed)
        if (graduated.size > 1) graduated.shuffle(rng)

        val picked = ArrayList<LearningCard>(count)
        val pickedIds = HashSet<String>()
        fun tryAdd(c: LearningCard): Boolean {
            if (picked.size >= count) return false
            val id = LearningMath.cardId(c)
            if (pickedIds.add(id)) {
                picked.add(c)
                return true
            }
            return false
        }

        // 若有新词可用，给复习词设上限以保证每天都有充足新词推进（至少留 60%，10 词时留 6 个新词）
        val reserveForNew = if (newWords.isNotEmpty() && count >= 2) ((count * 6 + 9) / 10).coerceAtMost(count - 1) else 0
        val reviewCap = (count - reserveForNew).coerceAtLeast(1)

        for (c in unknownDue) {
            if (picked.size >= reviewCap) break
            tryAdd(c)
        }
        for ((c, _) in reviewDue) {
            if (picked.size >= reviewCap) break
            tryAdd(c)
        }
        for (c in newWords) {
            if (picked.size >= count) break
            tryAdd(c)
        }
        // 如果新词不够补满，再放开复习名额把剩余已到期但被限流的复习词补进来
        for (c in unknownDue) {
            if (picked.size >= count) break
            tryAdd(c)
        }
        for ((c, _) in reviewDue) {
            if (picked.size >= count) break
            tryAdd(c)
        }
        for ((c, _) in notDueYet) {
            if (picked.size >= count) break
            tryAdd(c)
        }
        // 全库都已「🉐 不再显示」或未到期词仍不足时才兜底，防止卡死门禁
        for (c in graduated) {
            if (picked.size >= count) break
            tryAdd(c)
        }
        // 按当日 seed 确定性打乱，让新词与复习词穿插出场
        if (picked.size > 1) picked.shuffle(rng)
        return picked
    }

    /** 兼容旧调用的简化重载 */
    fun pickDailyWords(
        allWords: List<LearningCard>,
        masteryMap: Map<String, CardMastery>,
        count: Int = DEFAULT_DAILY_COUNT,
        seed: Long = 0L
    ): List<LearningCard> {
        val memMap = masteryMap.mapValues { (_, m) ->
            when (m) {
                CardMastery.LEARNING -> MemoryState(stage = 0, dueDayNum = 0L, mastery = m)
                CardMastery.MASTERED -> MemoryState(stage = GRADUATE_STAGE, dueDayNum = 99991231L, mastery = m)
                CardMastery.UNMARKED -> MemoryState(stage = 0, dueDayNum = 0L, mastery = m)
            }
        }
        return pickDailyWords(allWords, memMap, "2026-01-01", count, seed)
    }

    /** 今日队列是否全部作答过一遍（空队列视为无需打卡，避免卡死门禁） */
    fun isDone(queueIds: List<String>, answeredIds: Set<String>): Boolean {
        if (queueIds.isEmpty()) return true
        return queueIds.all { it in answeredIds }
    }

    /** 并列前置门禁判定：视频每日必看、每日英语打卡、每日汉字打卡、每日拼音打卡与每日古诗打卡（启用项）必须同时完成 */
    fun canUnlockDailyGate(
        hasVideoGate: Boolean,
        videoGateDone: Boolean,
        wordCheckInEnabled: Boolean,
        wordDoneToday: Boolean,
        hanziCheckInEnabled: Boolean = false,
        hanziDoneToday: Boolean = true,
        poemCheckInEnabled: Boolean = false,
        poemDoneToday: Boolean = true,
        pinyinCheckInEnabled: Boolean = false,
        pinyinDoneToday: Boolean = true
    ): Boolean {
        val videoOk = !hasVideoGate || videoGateDone
        val wordOk = !wordCheckInEnabled || wordDoneToday
        val hanziOk = !hanziCheckInEnabled || hanziDoneToday
        val poemOk = !poemCheckInEnabled || poemDoneToday
        val pinyinOk = !pinyinCheckInEnabled || pinyinDoneToday
        return videoOk && wordOk && hanziOk && poemOk && pinyinOk
    }

    /** 计算单词打卡连续天数（与 Extras.streak 口径一致，仅使用纯日期字符串 yyyy-MM-dd） */
    fun streak(wordStamps: Set<String>, todayDay: String): Int {
        if (wordStamps.isEmpty() || !StateMerge.isDayKey(todayDay)) return 0
        var cur = if (todayDay in wordStamps) todayDay else prevDay(todayDay) ?: return 0
        var n = 0
        while (cur in wordStamps) {
            n++
            cur = prevDay(cur) ?: break
        }
        return n
    }

    fun dayToNum(day: String): Long {
        if (!StateMerge.isDayKey(day)) return 0L
        return day.replace("-", "").toLongOrNull() ?: 0L
    }

    /** 把 "苹果 · 我吃一个苹果。" 拆成 (单词中文, 例句中文翻译) */
    fun splitZhNote(note: String?): Pair<String, String> {
        val raw = (note ?: "").trim()
        if (raw.isEmpty()) return "" to ""
        for (sep in listOf("·", "|", "\n")) {
            val k = raw.indexOf(sep)
            if (k >= 0) {
                return raw.substring(0, k).trim() to raw.substring(k + 1).trim()
            }
        }
        return raw to ""
    }

    fun addDays(day: String, delta: Int): String {
        if (!StateMerge.isDayKey(day) || delta <= 0) return day
        var y = day.substring(0, 4).toInt()
        var m = day.substring(5, 7).toInt()
        var d = day.substring(8, 10).toInt()
        var left = delta
        while (left > 0) {
            val dim = daysInMonth(y, m)
            if (d + left <= dim) {
                d += left
                break
            }
            left -= (dim - d + 1)
            d = 1
            m += 1
            if (m > 12) {
                m = 1
                y += 1
            }
        }
        return "%04d-%02d-%02d".format(y, m, d)
    }

    internal fun prevDay(day: String): String? {
        if (!StateMerge.isDayKey(day)) return null
        var y = day.substring(0, 4).toInt()
        var m = day.substring(5, 7).toInt()
        var d = day.substring(8, 10).toInt()
        d -= 1
        if (d < 1) {
            m -= 1
            if (m < 1) {
                m = 12
                y -= 1
            }
            d = daysInMonth(y, m)
        }
        return "%04d-%02d-%02d".format(y, m, d)
    }

    private fun daysInMonth(y: Int, m: Int): Int = when (m) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if ((y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)) 29 else 28
        else -> 30
    }
}
