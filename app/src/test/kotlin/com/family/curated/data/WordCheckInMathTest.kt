package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordCheckInMathTest {

    private fun w(name: String, id: String = "word_$name") =
        LearningCard(type = CardType.WORD, title = name, id = id)

    @Test
    fun `nextMemory follows Ebbinghaus 2-4-7 and graduates at stage 4`() {
        val today = "2026-11-18"
        val r1 = WordCheckInMath.nextMemory(0, WordCheckInMath.Action.KNOW, today)
        assertEquals(1, r1.nextStage)
        assertEquals(20261120L, r1.nextDueDayNum)
        assertEquals(CardMastery.UNMARKED, r1.nextMastery)

        val r2 = WordCheckInMath.nextMemory(1, WordCheckInMath.Action.KNOW, today)
        assertEquals(2, r2.nextStage)
        assertEquals(20261122L, r2.nextDueDayNum)
        assertEquals(CardMastery.UNMARKED, r2.nextMastery)

        val r3 = WordCheckInMath.nextMemory(2, WordCheckInMath.Action.KNOW, today)
        assertEquals(3, r3.nextStage)
        assertEquals(20261125L, r3.nextDueDayNum)
        assertEquals(CardMastery.UNMARKED, r3.nextMastery)

        val r4 = WordCheckInMath.nextMemory(3, WordCheckInMath.Action.KNOW, today)
        assertEquals(4, r4.nextStage)
        assertEquals(CardMastery.MASTERED, r4.nextMastery)
    }

    @Test
    fun `nextMemory steps back 2 stages on UNKNOWN and marks LEARNING`() {
        val today = "2026-11-18"
        val rFrom3 = WordCheckInMath.nextMemory(3, WordCheckInMath.Action.UNKNOWN, today)
        assertEquals(1, rFrom3.nextStage)
        assertEquals(20261119L, rFrom3.nextDueDayNum)
        assertEquals(CardMastery.LEARNING, rFrom3.nextMastery)

        val rFrom1 = WordCheckInMath.nextMemory(1, WordCheckInMath.Action.UNKNOWN, today)
        assertEquals(0, rFrom1.nextStage)
        assertEquals(20261119L, rFrom1.nextDueDayNum)
        assertEquals(CardMastery.LEARNING, rFrom1.nextMastery)
    }

    @Test
    fun `nextMemory graduates immediately on GRADUATE action`() {
        val r = WordCheckInMath.nextMemory(1, WordCheckInMath.Action.GRADUATE, "2026-11-18")
        assertEquals(WordCheckInMath.GRADUATE_STAGE, r.nextStage)
        assertEquals(CardMastery.MASTERED, r.nextMastery)
    }

    @Test
    fun `pickDailyWords excludes graduated and reserves 60 percent quota for new words`() {
        val today = "2026-11-18"
        val cards = (1..16).map { w("w$it") }
        val mem = mutableMapOf<String, WordCheckInMath.MemoryState>()
        mem["word_w1"] = WordCheckInMath.MemoryState(stage = 4, dueDayNum = 20300101L, mastery = CardMastery.MASTERED)
        mem["word_w2"] = WordCheckInMath.MemoryState(stage = 4, dueDayNum = 20300101L, mastery = CardMastery.MASTERED)
        mem["word_w3"] = WordCheckInMath.MemoryState(stage = 0, dueDayNum = 20261118L, mastery = CardMastery.LEARNING)
        for (i in 4..10) {
            mem["word_w$i"] = WordCheckInMath.MemoryState(stage = 2, dueDayNum = 20261118L, mastery = CardMastery.UNMARKED)
        }

        val picked = WordCheckInMath.pickDailyWords(cards, mem, today, count = 10, seed = 42L)
        assertEquals(10, picked.size)
        val pickedIds = picked.map { it.id }.toSet()
        assertFalse("word_w1" in pickedIds)
        assertFalse("word_w2" in pickedIds)
        assertTrue("word_w3" in pickedIds)
        val newSet = (11..16).map { "word_w$it" }.toSet()
        val newPickedCount = pickedIds.count { it in newSet }
        assertEquals(6, newPickedCount)
    }

    @Test
    fun `day 2 rotates to brand new words when day 1 words are all marked KNOW`() {
        val cards = (1..25).map { w("w$it") }
        val mem = mutableMapOf<String, WordCheckInMath.MemoryState>()
        val day1 = "2026-11-18"
        val day2 = "2026-11-19"

        val picked1 = WordCheckInMath.pickDailyWords(cards, mem, day1, count = 10, seed = 1L)
        assertEquals(10, picked1.size)
        for (c in picked1) {
            val r = WordCheckInMath.nextMemory(0, WordCheckInMath.Action.KNOW, day1)
            mem[c.id] = WordCheckInMath.MemoryState(r.nextStage, r.nextDueDayNum, r.nextMastery)
        }

        val picked2 = WordCheckInMath.pickDailyWords(cards, mem, day2, count = 10, seed = 2L)
        assertEquals(10, picked2.size)
        val overlap = picked1.map { it.id }.toSet().intersect(picked2.map { it.id }.toSet())
        assertTrue("Day 2 should have zero overlap with Day 1 KNOW words, got $overlap", overlap.isEmpty())
    }

    @Test
    fun `pickDailyWords deduplicates and ignores non-word cards`() {
        val cards = listOf(
            LearningCard(type = CardType.POEM, title = "静夜思", id = "poem_1"),
            w("apple"),
            w("apple"),
            w("banana")
        )
        val picked = WordCheckInMath.pickDailyWords(cards, emptyMap(), count = 10)
        assertEquals(setOf("apple", "banana"), picked.map { it.title }.toSet())
        assertEquals(2, picked.size)
    }

    @Test
    fun `pickDailyWords cycles graduated words only when all words graduated`() {
        val cards = (1..15).map { w("w$it") }
        val mastery = cards.associate { it.id to CardMastery.MASTERED }
        val picked = WordCheckInMath.pickDailyWords(cards, mastery, count = 10, seed = 7L)
        assertEquals(10, picked.size)
        assertEquals(10, picked.map { it.id }.distinct().size)
    }

    @Test
    fun `isDone requires every queued id answered and handles empty`() {
        assertTrue(WordCheckInMath.isDone(emptyList(), emptySet()))
        val q = listOf("word_a", "word_b")
        assertFalse(WordCheckInMath.isDone(q, setOf("word_a")))
        assertTrue(WordCheckInMath.isDone(q, setOf("word_a", "word_b")))
    }

    @Test
    fun `canUnlockDailyGate requires video, word, hanzi and poem gates`() {
        assertTrue(WordCheckInMath.canUnlockDailyGate(true, true, true, true))
        assertFalse(WordCheckInMath.canUnlockDailyGate(true, true, true, false))
        assertFalse(WordCheckInMath.canUnlockDailyGate(true, false, true, true))
        assertTrue(WordCheckInMath.canUnlockDailyGate(false, false, true, true))
        assertFalse(WordCheckInMath.canUnlockDailyGate(false, false, true, false))
        assertTrue(WordCheckInMath.canUnlockDailyGate(true, true, true, true, true, true, true, true))
        assertFalse(WordCheckInMath.canUnlockDailyGate(true, true, true, true, true, true, true, false))
        assertFalse(WordCheckInMath.canUnlockDailyGate(true, true, true, true, true, false, true, true))
        assertFalse(WordCheckInMath.canUnlockDailyGate(true, true, true, false, true, true, true, true))
    }

    @Test
    fun `streak counts consecutive days including month and year boundaries`() {
        val stamps = setOf("2026-02-27", "2026-02-28", "2026-03-01", "2026-03-02")
        assertEquals(4, WordCheckInMath.streak(stamps, "2026-03-02"))
        assertEquals(4, WordCheckInMath.streak(stamps, "2026-03-03"))
        assertEquals(0, WordCheckInMath.streak(stamps, "2026-03-04"))
    }

    @Test
    fun `splitZhNote splits word meaning and sentence translation`() {
        assertEquals("苹果" to "我吃一个苹果。", WordCheckInMath.splitZhNote("苹果 · 我吃一个苹果。"))
        assertEquals("香蕉" to "", WordCheckInMath.splitZhNote("香蕉"))
        assertEquals("" to "", WordCheckInMath.splitZhNote(null))
    }

    @Test
    fun `pickDailyWords supports TEXT card type for daily hanzi check-in`() {
        val hanzi = listOf(
            LearningCard(CardType.TEXT, "哭", id = "text_ku"),
            LearningCard(CardType.TEXT, "笑", id = "text_xiao"),
            LearningCard(CardType.WORD, "apple", id = "word_apple")
        )
        val picked = WordCheckInMath.pickDailyWords(
            hanzi, emptyMap(), "2026-11-24", count = 10, seed = 1L, targetType = CardType.TEXT
        )
        assertEquals(setOf("text_ku", "text_xiao"), picked.map { it.id }.toSet())
        assertEquals(2, picked.size)
    }

    @Test
    fun `pickDailyWords supports POEM card type with daily count 1 and Ebbinghaus rotation`() {
        val poems = listOf(
            LearningCard(CardType.POEM, "静夜思", id = "poem_jys"),
            LearningCard(CardType.POEM, "春晓", id = "poem_cx"),
            LearningCard(CardType.WORD, "apple", id = "word_apple")
        )
        val mem = mutableMapOf<String, WordCheckInMath.MemoryState>()
        val day1 = WordCheckInMath.pickDailyWords(
            poems, mem, "2026-11-30", count = 1, seed = 1L, targetType = CardType.POEM
        )
        assertEquals(listOf("poem_jys"), day1.map { it.id })

        val know = WordCheckInMath.nextMemory(0, WordCheckInMath.Action.KNOW, "2026-11-30")
        mem["poem_jys"] = WordCheckInMath.MemoryState(know.nextStage, know.nextDueDayNum, know.nextMastery)
        val day2 = WordCheckInMath.pickDailyWords(
            poems, mem, "2026-12-01", count = 1, seed = 2L, targetType = CardType.POEM
        )
        assertEquals(listOf("poem_cx"), day2.map { it.id })

        val unk = WordCheckInMath.nextMemory(0, WordCheckInMath.Action.UNKNOWN, "2026-12-01")
        mem["poem_cx"] = WordCheckInMath.MemoryState(unk.nextStage, unk.nextDueDayNum, unk.nextMastery)
        val day3 = WordCheckInMath.pickDailyWords(
            poems, mem, "2026-12-02", count = 1, seed = 3L, targetType = CardType.POEM
        )
        assertEquals(listOf("poem_cx"), day3.map { it.id })
    }

    @Test
    fun `nextReviewMemory updates gently without graduating and schedules next-day check`() {
        val today = "2026-12-07"
        val r0 = WordCheckInMath.nextReviewMemory(0, today)
        assertEquals(1, r0.nextStage)
        assertEquals(20261208L, r0.nextDueDayNum)
        assertEquals(CardMastery.UNMARKED, r0.nextMastery)

        // 即使原本已在 stage 3（距毕业一步之遥），巩固过关也绝不直接毕业
        val r3 = WordCheckInMath.nextReviewMemory(3, today)
        assertEquals(WordCheckInMath.GRADUATE_STAGE - 1, r3.nextStage)
        assertEquals(20261208L, r3.nextDueDayNum)
        assertEquals(CardMastery.UNMARKED, r3.nextMastery)
    }

    @Test
    fun `review queue requeues practice-again cards to tail until all recognized`() {
        var st = WordCheckInMath.initReviewQueue(listOf("w1", "w2", "w1", "w3"))
        assertEquals(listOf("w1", "w2", "w3"), st.remainingIds)
        assertEquals(3, st.totalCount)
        assertEquals("w1", st.currentId)
        assertFalse(st.isFinished)

        // w1 点「再练一遍」-> 排回队尾
        st = WordCheckInMath.stepReviewQueue(st, recognized = false)
        assertEquals(listOf("w2", "w3", "w1"), st.remainingIds)
        assertEquals(0, st.passedCount)
        assertEquals(1, st.retryCounts["w1"])

        // w2、w3 点「这次认识了」
        st = WordCheckInMath.stepReviewQueue(st, recognized = true)
        st = WordCheckInMath.stepReviewQueue(st, recognized = true)
        assertEquals(listOf("w1"), st.remainingIds)
        assertEquals(2, st.passedCount)
        assertEquals(1, st.currentRetryCount)

        // 单卡点「再练一遍」仍留队列等待，直到「这次认识了」
        st = WordCheckInMath.stepReviewQueue(st, recognized = false)
        assertEquals(listOf("w1"), st.remainingIds)
        assertEquals(2, st.retryCounts["w1"])
        assertFalse(st.isFinished)

        st = WordCheckInMath.stepReviewQueue(st, recognized = true)
        assertTrue(st.isFinished)
        assertEquals(3, st.passedCount)
        assertEquals(setOf("w1", "w2", "w3"), st.passedIds)
    }
}
