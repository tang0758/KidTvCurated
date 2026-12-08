package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FamilyBoardMathTest {

    @Test
    fun `normalizeUrl trims trailing slashes and adds default scheme`() {
        assertEquals("", FamilyBoardMath.normalizeUrl("   "))
        assertEquals("https://board.example.com", FamilyBoardMath.normalizeUrl("https://board.example.com///"))
        assertEquals("http://192.168.31.72:8780", FamilyBoardMath.normalizeUrl("192.168.31.72:8780/"))
    }

    @Test
    fun `activeNotices filters expired and puts pinned first`() {
        val now = 1_700_000_000_000L
        val notices = listOf(
            FamilyBoardMath.Notice("n1", "普通旧公告", pinned = false, expireAtMs = 0L, updatedAtMs = 100L),
            FamilyBoardMath.Notice("n2", "已过期置顶", pinned = true, expireAtMs = now - 1L, updatedAtMs = 500L),
            FamilyBoardMath.Notice("n3", "有效置顶", pinned = true, expireAtMs = now + 10_000L, updatedAtMs = 200L),
            FamilyBoardMath.Notice("n4", "普通新公告", pinned = false, expireAtMs = 0L, updatedAtMs = 300L)
        )
        val active = FamilyBoardMath.activeNotices(notices, now)
        assertEquals(listOf("n3", "n4", "n1"), active.map { it.id })
        assertEquals("n3", FamilyBoardMath.topPinnedNotice(notices, now)?.id)
    }

    @Test
    fun `topPinnedNotice returns null when only unpinned notices exist`() {
        val now = 1_700_000_000_000L
        val notices = listOf(
            FamilyBoardMath.Notice("n1", "普通公告", pinned = false, updatedAtMs = 100L)
        )
        assertNull(FamilyBoardMath.topPinnedNotice(notices, now))
        assertEquals("n1", FamilyBoardMath.headlineNotice(notices, now)?.id)
    }

    @Test
    fun `sortedTodos and pendingTodos keep undone items ahead of done`() {
        val todos = listOf(
            FamilyBoardMath.Todo("t1", "已完成1", done = true, updatedAtMs = 400L),
            FamilyBoardMath.Todo("t2", "未完成旧", done = false, updatedAtMs = 100L),
            FamilyBoardMath.Todo("t3", "未完成新", done = false, updatedAtMs = 300L),
            FamilyBoardMath.Todo("t4", "未完成中", done = false, updatedAtMs = 200L)
        )
        assertEquals(listOf("t3", "t4", "t2", "t1"), FamilyBoardMath.sortedTodos(todos).map { it.id })
        assertEquals(listOf("t3", "t4"), FamilyBoardMath.pendingTodos(todos, limit = 2).map { it.id })
    }

    @Test
    fun `clampPollSeconds enforces safe bounds`() {
        assertEquals(FamilyBoardMath.DEFAULT_POLL_SECONDS, FamilyBoardMath.clampPollSeconds(0))
        assertEquals(FamilyBoardMath.MIN_POLL_SECONDS, FamilyBoardMath.clampPollSeconds(3))
        assertEquals(FamilyBoardMath.MAX_POLL_SECONDS, FamilyBoardMath.clampPollSeconds(99999))
        assertEquals(120, FamilyBoardMath.clampPollSeconds(120))
    }
}
