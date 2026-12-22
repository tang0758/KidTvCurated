package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckInListenGateMathTest {

    @Test
    fun `word hanzi pinyin cards start locked and unlock after read`() {
        val s0 = CheckInListenGateMath.initialState(isPoem = false, hasStoryAudio = false)
        assertFalse(s0.canAnswer)
        assertTrue(s0.needsRead)
        assertFalse(s0.needsStory)
        assertEquals(CheckInListenGateMath.BlockReason.NEED_WORD_AUDIO, s0.blockReason())
        assertEquals(CheckInListenGateMath.AudioSlot.READ, s0.nextRequiredSlot())

        val s1 = s0.markDone(CheckInListenGateMath.AudioSlot.READ)
        assertTrue(s1.canAnswer)
        assertFalse(s1.needsRead)
        assertEquals(CheckInListenGateMath.BlockReason.NONE, s1.blockReason())
        assertNull(s1.nextRequiredSlot())
    }

    @Test
    fun `poem with story requires both read and story in any order`() {
        val s0 = CheckInListenGateMath.initialState(isPoem = true, hasStoryAudio = true)
        assertFalse(s0.canAnswer)
        assertEquals(CheckInListenGateMath.BlockReason.NEED_POEM_BOTH, s0.blockReason())
        assertEquals(CheckInListenGateMath.AudioSlot.READ, s0.nextRequiredSlot())

        // Order A: read -> story
        val afterRead = s0.markDone(CheckInListenGateMath.AudioSlot.READ)
        assertFalse(afterRead.canAnswer)
        assertEquals(CheckInListenGateMath.BlockReason.NEED_POEM_STORY, afterRead.blockReason())
        assertEquals(CheckInListenGateMath.AudioSlot.STORY, afterRead.nextRequiredSlot())

        val afterBothA = afterRead.markDone(CheckInListenGateMath.AudioSlot.STORY)
        assertTrue(afterBothA.canAnswer)
        assertEquals(CheckInListenGateMath.BlockReason.NONE, afterBothA.blockReason())
        assertNull(afterBothA.nextRequiredSlot())

        // Order B: story -> read
        val afterStory = s0.markDone(CheckInListenGateMath.AudioSlot.STORY)
        assertFalse(afterStory.canAnswer)
        assertEquals(CheckInListenGateMath.BlockReason.NEED_POEM_READ, afterStory.blockReason())
        assertEquals(CheckInListenGateMath.AudioSlot.READ, afterStory.nextRequiredSlot())

        val afterBothB = afterStory.markDone(CheckInListenGateMath.AudioSlot.READ)
        assertTrue(afterBothB.canAnswer)
        assertEquals(CheckInListenGateMath.BlockReason.NONE, afterBothB.blockReason())
        assertNull(afterBothB.nextRequiredSlot())
    }

    @Test
    fun `poem without story only requires read to prevent deadlock`() {
        val s0 = CheckInListenGateMath.initialState(isPoem = true, hasStoryAudio = false)
        assertFalse(s0.canAnswer)
        assertFalse(s0.requireStory)
        assertEquals(CheckInListenGateMath.BlockReason.NEED_POEM_READ, s0.blockReason())

        val s1 = s0.markDone(CheckInListenGateMath.AudioSlot.READ)
        assertTrue(s1.canAnswer)
        assertEquals(CheckInListenGateMath.BlockReason.NONE, s1.blockReason())
    }

    @Test
    fun `already heard state preserves unlock when stepping back`() {
        val wordBack = CheckInListenGateMath.initialState(
            isPoem = false,
            hasStoryAudio = false,
            alreadyRead = true
        )
        assertTrue(wordBack.canAnswer)

        val poemHalfBack = CheckInListenGateMath.initialState(
            isPoem = true,
            hasStoryAudio = true,
            alreadyRead = true,
            alreadyStory = false
        )
        assertFalse(poemHalfBack.canAnswer)
        assertEquals(CheckInListenGateMath.BlockReason.NEED_POEM_STORY, poemHalfBack.blockReason())

        val poemFullBack = CheckInListenGateMath.initialState(
            isPoem = true,
            hasStoryAudio = true,
            alreadyRead = true,
            alreadyStory = true
        )
        assertTrue(poemFullBack.canAnswer)
    }
}
