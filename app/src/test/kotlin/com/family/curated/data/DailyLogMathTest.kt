package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyLogMathTest {

    @Test
    fun `statusOf distinguishes complete, partial and none`() {
        val empty = DailyLogMath.DayRecord(day = "2026-11-26", watchMs = 600_000L)
        assertEquals(DailyLogMath.DayStatus.NONE, DailyLogMath.statusOf(empty))

        val partial = DailyLogMath.DayRecord(
            day = "2026-11-26",
            words = listOf(DailyLogMath.CardEntry("word_apple", "apple", DailyLogMath.OUTCOME_KNOW)),
            wordDone = true
        )
        assertEquals(DailyLogMath.DayStatus.PARTIAL, DailyLogMath.statusOf(partial))

        val partial3 = partial.copy(hanziDone = true, videoDone = true)
        assertEquals(DailyLogMath.DayStatus.PARTIAL, DailyLogMath.statusOf(partial3))

        val complete = partial3.copy(poemDone = true)
        assertEquals(DailyLogMath.DayStatus.COMPLETE, DailyLogMath.statusOf(complete))
    }

    @Test
    fun `upsertCard replaces same id with latest outcome and preserves order`() {
        val list1 = DailyLogMath.upsertCard(
            emptyList(),
            DailyLogMath.CardEntry("word_a", "apple", DailyLogMath.OUTCOME_UNKNOWN)
        )
        val list2 = DailyLogMath.upsertCard(
            list1,
            DailyLogMath.CardEntry("word_b", "ball", DailyLogMath.OUTCOME_KNOW)
        )
        val list3 = DailyLogMath.upsertCard(
            list2,
            DailyLogMath.CardEntry("word_a", "apple", DailyLogMath.OUTCOME_KNOW)
        )
        assertEquals(2, list3.size)
        assertEquals("word_a", list3[0].id)
        assertEquals(DailyLogMath.OUTCOME_KNOW, list3[0].outcome)
        assertEquals("word_b", list3[1].id)
    }

    @Test
    fun `buildRecentDays creates continuous reverse axis including NONE days`() {
        val records = mapOf(
            "2026-11-26" to DailyLogMath.DayRecord(
                day = "2026-11-26",
                wordDone = true,
                hanziDone = true,
                videoDone = true,
                poemDone = true
            )
        )
        val days = DailyLogMath.buildRecentDays("2026-11-26", 3, records) { d ->
            if (d == "2026-11-25") 1_200_000L else 0L
        }
        assertEquals(listOf("2026-11-26", "2026-11-25", "2026-11-24"), days.map { it.day })
        assertEquals(DailyLogMath.DayStatus.COMPLETE, DailyLogMath.statusOf(days[0]))
        assertEquals(DailyLogMath.DayStatus.NONE, DailyLogMath.statusOf(days[1]))
        assertEquals(1_200_000L, days[1].watchMs)
        assertEquals(DailyLogMath.DayStatus.NONE, DailyLogMath.statusOf(days[2]))
    }

    @Test
    fun `merge combines local and remote and prunes to maxDays`() {
        val local = mapOf(
            "2026-11-26" to DailyLogMath.DayRecord(
                day = "2026-11-26",
                words = listOf(DailyLogMath.CardEntry("w1", "apple", DailyLogMath.OUTCOME_KNOW)),
                wordDone = true,
                watchMs = 300_000L
            ),
            "2026-11-25" to DailyLogMath.DayRecord(day = "2026-11-25", videoDone = true)
        )
        val remote = mapOf(
            "2026-11-26" to DailyLogMath.DayRecord(
                day = "2026-11-26",
                words = listOf(
                    DailyLogMath.CardEntry("w1", "apple", DailyLogMath.OUTCOME_UNKNOWN),
                    DailyLogMath.CardEntry("w2", "cat", DailyLogMath.OUTCOME_KNOW)
                ),
                hanziDone = true,
                watchMs = 500_000L
            ),
            "2026-11-24" to DailyLogMath.DayRecord(day = "2026-11-24", hanziDone = true)
        )
        val merged = DailyLogMath.merge(local, remote, maxDays = 2)
        assertEquals(setOf("2026-11-25", "2026-11-26"), merged.keys)
        val d26 = merged["2026-11-26"]!!
        assertTrue(d26.wordDone && d26.hanziDone)
        assertEquals(500_000L, d26.watchMs)
        assertEquals(2, d26.words.size)
        // 本地最新结果优先覆盖远端同 id 卡片
        assertEquals(DailyLogMath.OUTCOME_KNOW, d26.words.first { it.id == "w1" }.outcome)
    }

    @Test
    fun `merge unions reviewed card ids without altering original unknown outcomes`() {
        val local = mapOf(
            "2026-12-06" to DailyLogMath.DayRecord(
                day = "2026-12-06",
                words = listOf(DailyLogMath.CardEntry("word_apple", "apple", DailyLogMath.OUTCOME_UNKNOWN)),
                reviewed = setOf("word_apple")
            )
        )
        val remote = mapOf(
            "2026-12-06" to DailyLogMath.DayRecord(
                day = "2026-12-06",
                words = listOf(DailyLogMath.CardEntry("word_apple", "apple", DailyLogMath.OUTCOME_UNKNOWN)),
                hanzi = listOf(DailyLogMath.CardEntry("text_ku", "哭", DailyLogMath.OUTCOME_UNKNOWN)),
                reviewed = setOf("text_ku")
            )
        )
        val merged = DailyLogMath.merge(local, remote)
        val rec = merged["2026-12-06"]!!
        assertEquals(DailyLogMath.OUTCOME_UNKNOWN, rec.words.first().outcome)
        assertEquals(setOf("word_apple", "text_ku"), rec.reviewed)
    }
}
