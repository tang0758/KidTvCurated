package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinPinyinTest {

    @Test
    fun `内置一年级拼音题库共63项且分类顺序完整唯一`() {
        val list = BuiltinPinyin.all
        assertEquals(63, list.size)

        val ids = list.map { it.id }
        assertEquals("ID 必须全部唯一", 63, ids.distinct().size)
        assertEquals("拼音符号必须全部唯一", 63, list.map { it.title }.distinct().size)

        // 首尾与四大分段边界校验（6单韵母 + 23声母 + 18复/鼻韵母 + 16整体认读）
        assertEquals(listOf("a", "o", "e", "i", "u", "ü"), list.take(6).map { it.title })
        assertEquals("b", list[6].title)
        assertEquals("w", list[28].title)
        assertEquals("ai", list[29].title)
        assertEquals("ong", list[46].title)
        assertEquals("zhi", list[47].title)
        assertEquals("ying", list[62].title)

        val latinRegex = Regex("[a-zA-Zāáǎàōóǒòēéěèīíǐìūúǔùǖǘǚǜ]")
        for (card in list) {
            assertEquals(CardType.PINYIN, card.type)
            assertTrue("ID 应以 py_ 开头: ${card.id}", card.id.startsWith("py_"))
            assertTrue("音频路径应指向 NAS pinyin 目录: ${card.audio}", card.audio == "smb:data:curated/audio/pinyin/${card.id}.mp3")
            assertTrue("副标题不能为空: ${card.title}", card.sub.isNotBlank())
            assertTrue("口诀与例词至少 2 行: ${card.title}", card.lines.size >= 2)
            assertTrue("书写提示不能为空: ${card.title}", card.note.isNotBlank())
            assertTrue("TTS 兜底文案不能为空: ${card.title}", card.ttsText.isNotBlank())
            assertFalse("TTS 兜底文案不应含拉丁字母以防读成英文: ${card.title} -> ${card.ttsText}", latinRegex.containsMatchIn(card.ttsText))
        }
    }

    @Test
    fun `每日拼音打卡按5个抽题并接入五重门禁`() {
        val picked = WordCheckInMath.pickDailyWords(
            allWords = BuiltinPinyin.all,
            memoryMap = emptyMap(),
            todayDay = "2026-12-14",
            count = WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT,
            seed = 123L,
            targetType = CardType.PINYIN
        )
        assertEquals(5, picked.size)
        assertTrue(picked.all { it.type == CardType.PINYIN })
        // 首日从前 5 个单韵母抽取（打乱顺序）
        assertEquals(setOf("a", "o", "e", "i", "u"), picked.map { it.title }.toSet())

        // 五重并列门禁：开启拼音打卡且未完成时拦截；完成或关闭开关时放行
        assertFalse(
            WordCheckInMath.canUnlockDailyGate(
                hasVideoGate = true, videoGateDone = true,
                wordCheckInEnabled = true, wordDoneToday = true,
                hanziCheckInEnabled = true, hanziDoneToday = true,
                poemCheckInEnabled = true, poemDoneToday = true,
                pinyinCheckInEnabled = true, pinyinDoneToday = false
            )
        )
        assertTrue(
            WordCheckInMath.canUnlockDailyGate(
                hasVideoGate = true, videoGateDone = true,
                wordCheckInEnabled = true, wordDoneToday = true,
                hanziCheckInEnabled = true, hanziDoneToday = true,
                poemCheckInEnabled = true, poemDoneToday = true,
                pinyinCheckInEnabled = true, pinyinDoneToday = true
            )
        )
        assertTrue(
            WordCheckInMath.canUnlockDailyGate(
                hasVideoGate = true, videoGateDone = true,
                wordCheckInEnabled = true, wordDoneToday = true,
                hanziCheckInEnabled = true, hanziDoneToday = true,
                poemCheckInEnabled = true, poemDoneToday = true,
                pinyinCheckInEnabled = false, pinyinDoneToday = false
            )
        )
    }

    @Test
    fun `每日记录与学情总览正确统计拼音打卡与薄弱巩固`() {
        val rec4 = DailyLogMath.DayRecord(
            day = "2026-12-14",
            wordDone = true,
            hanziDone = true,
            videoDone = true,
            poemDone = true,
            pinyinDone = false
        )
        // 历史兼容：不强制要求拼音时仍为 COMPLETE；启用拼音要求时为 PARTIAL
        assertEquals(DailyLogMath.DayStatus.COMPLETE, DailyLogMath.statusOf(rec4, pinyinRequired = false))
        assertEquals(DailyLogMath.DayStatus.PARTIAL, DailyLogMath.statusOf(rec4, pinyinRequired = true))
        assertEquals(
            DailyLogMath.DayStatus.COMPLETE,
            DailyLogMath.statusOf(rec4.copy(pinyinDone = true), pinyinRequired = true)
        )

        val todayKey = "2026-12-14"
        val todayNum = WordCheckInMath.dayToNum(todayKey)
        val pyCards = BuiltinPinyin.all.take(3)
        val memories = mapOf(
            "py_a" to WordCheckInMath.MemoryState(stage = 4, dueDayNum = todayNum + 100, mastery = CardMastery.MASTERED),
            "py_o" to WordCheckInMath.MemoryState(stage = 0, dueDayNum = todayNum, mastery = CardMastery.LEARNING)
        )
        val report = StudyReportMath.build(
            words = emptyList(),
            hanzi = emptyList(),
            poems = emptyList(),
            arts = emptyList(),
            memories = memories,
            timestamps = mapOf("py_a" to 1_797_000_000_000L),
            todayDayKey = todayKey,
            nowMs = 1_797_000_100_000L,
            pinyin = pyCards
        )
        val pySum = report.byType.first { it.type == CardType.PINYIN }
        assertEquals(3, pySum.total)
        assertEquals(1, pySum.mastered)
        assertEquals(1, pySum.learning)
        assertEquals(1, pySum.unmarked)

        val weakPinyin = StudyReportMath.groupWeakCardsForReview(report.weakItems, CardType.PINYIN)
        assertEquals(listOf("py_o"), weakPinyin.map { it.id })
    }
}
