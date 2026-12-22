package com.family.curated.data

/**
 * 学情总览纯计算逻辑（纯 JVM，零 Android / org.json 依赖，便于 JUnit 单测）。
 *
 * 汇总四类卡片（英语单词 / 汉字 / 唐诗 / 名画）的掌握度分布、
 * 薄弱项（重点再学或到期需复习）以及近 7 天新掌握动态。
 */
object StudyReportMath {

    const val RECENT_DAYS_MS = 7L * 24L * 3_600_000L

    data class TypeSummary(
        val type: CardType,
        val total: Int,
        val mastered: Int,
        val learning: Int,
        val unmarked: Int
    ) {
        val percent: Int get() = if (total <= 0) 0 else (mastered * 100 / total).coerceIn(0, 100)
    }

    data class WeakItem(
        val card: LearningCard,
        val isMarkedLearning: Boolean,
        val stage: Int
    )

    data class RecentMastered(
        val card: LearningCard,
        val timestampMs: Long
    )

    data class Report(
        val byType: List<TypeSummary>,
        val weakItems: List<WeakItem>,
        val recentMastered: List<RecentMastered>
    ) {
        val totalCards: Int get() = byType.sumOf { it.total }
        val totalMastered: Int get() = byType.sumOf { it.mastered }
        val totalLearning: Int get() = byType.sumOf { it.learning }
    }

    fun build(
        words: List<LearningCard>,
        hanzi: List<LearningCard>,
        poems: List<LearningCard>,
        arts: List<LearningCard>,
        memories: Map<String, WordCheckInMath.MemoryState>,
        timestamps: Map<String, Long>,
        todayDayKey: String,
        nowMs: Long,
        pinyin: List<LearningCard> = emptyList()
    ): Report {
        val todayNum = WordCheckInMath.dayToNum(todayDayKey)
        val cutoff = nowMs - RECENT_DAYS_MS

        val groups = buildList {
            add(CardType.WORD to words)
            add(CardType.TEXT to hanzi)
            if (pinyin.isNotEmpty()) add(CardType.PINYIN to pinyin)
            add(CardType.POEM to poems)
            add(CardType.ART to arts)
        }

        val summaries = ArrayList<TypeSummary>(groups.size)
        val weak = ArrayList<WeakItem>()
        val recent = ArrayList<RecentMastered>()

        for ((type, list) in groups) {
            var masteredCnt = 0
            var learningCnt = 0
            var unmarkedCnt = 0

            for (c in list) {
                val cid = LearningMath.cardId(c)
                val mem = memories[cid] ?: WordCheckInMath.MemoryState()
                val isMastered = mem.mastery == CardMastery.MASTERED || mem.isGraduated
                val isLearning = !isMastered && mem.mastery == CardMastery.LEARNING

                when {
                    isMastered -> {
                        masteredCnt++
                        val ts = timestamps[cid] ?: 0L
                        if (ts in cutoff..nowMs) {
                            recent.add(RecentMastered(c, ts))
                        }
                    }
                    isLearning -> {
                        learningCnt++
                        weak.add(WeakItem(c, isMarkedLearning = true, stage = mem.stage))
                    }
                    else -> {
                        unmarkedCnt++
                        // 艾宾浩斯已到期且尚未掌握的复习词/字也归入待巩固薄弱项
                        if (mem.stage > 0 && mem.dueDayNum > 0L && mem.dueDayNum <= todayNum) {
                            weak.add(WeakItem(c, isMarkedLearning = false, stage = mem.stage))
                        }
                    }
                }
            }

            summaries.add(
                TypeSummary(
                    type = type,
                    total = list.size,
                    mastered = masteredCnt,
                    learning = learningCnt,
                    unmarked = unmarkedCnt
                )
            )
        }

        // 薄弱项排序：明确标「重点再学」的排最前，再按类别顺序
        val sortedWeak = weak.sortedWith(
            compareByDescending<WeakItem> { it.isMarkedLearning }
                .thenBy { it.stage }
                .thenBy { it.card.type.ordinal }
        )

        val sortedRecent = recent.sortedByDescending { it.timestampMs }

        return Report(
            byType = summaries,
            weakItems = sortedWeak,
            recentMastered = sortedRecent
        )
    }

    private val REVIEW_TYPE_ORDER = listOf(
        CardType.WORD,
        CardType.TEXT,
        CardType.PINYIN,
        CardType.POEM,
        CardType.ART
    )

    /**
     * 按题型分组挑选薄弱项巩固队列（先英语、再汉字、再唐诗与名画；同类型内保持薄弱优先级）。
     * [filterType] 为 null 时合并全部类型并按类分组连续出题，避免英文/中文播音频繁切换。
     */
    fun groupWeakCardsForReview(
        weakItems: List<WeakItem>,
        filterType: CardType? = null
    ): List<LearningCard> {
        if (weakItems.isEmpty()) return emptyList()
        if (filterType != null) {
            return weakItems.asSequence()
                .filter { it.card.type == filterType }
                .map { it.card }
                .distinctBy { LearningMath.cardId(it) }
                .toList()
        }
        val byType = weakItems.groupBy { it.card.type }
        val out = ArrayList<LearningCard>(weakItems.size)
        val seen = HashSet<String>()
        for (t in REVIEW_TYPE_ORDER) {
            for (w in byType[t].orEmpty()) {
                val cid = LearningMath.cardId(w.card)
                if (seen.add(cid)) out.add(w.card)
            }
        }
        return out
    }
}
