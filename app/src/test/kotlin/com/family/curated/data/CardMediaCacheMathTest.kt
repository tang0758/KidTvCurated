package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardMediaCacheMathTest {

    @Test
    fun `formatMeta and parseMeta round-trip cleanly and reject corrupt input`() {
        val meta = CardMediaCacheMath.Meta(size = 42_310L, mtimeMs = 1_797_400_000_000L, epoch = 3L)
        val parsed = CardMediaCacheMath.parseMeta(CardMediaCacheMath.formatMeta(meta))
        assertEquals(meta, parsed)

        assertNull(CardMediaCacheMath.parseMeta(null))
        assertNull(CardMediaCacheMath.parseMeta(""))
        assertNull(CardMediaCacheMath.parseMeta("size=0\nmtime=123\nepoch=1\n"))
        assertNull(CardMediaCacheMath.parseMeta("size=100\nmtime=abc\nepoch=1\n"))
        assertNull(CardMediaCacheMath.parseMeta("size=100\nmtime=123\nepoch=0\n"))
    }

    @Test
    fun `needsRevalidate only triggers on legacy cache or newer JSON epoch`() {
        val metaV1 = CardMediaCacheMath.Meta(size = 12_345L, mtimeMs = 900_000L, epoch = 1L)

        // Legacy cache (no meta) must revalidate once
        assertTrue(CardMediaCacheMath.needsRevalidate(null, currentEpoch = 1L))

        // Same JSON epoch -> 0ms local hit forever (even across reboots)
        assertFalse(CardMediaCacheMath.needsRevalidate(metaV1, currentEpoch = 1L))

        // JSON updated (epoch bumped to 2) -> revalidate once
        assertTrue(CardMediaCacheMath.needsRevalidate(metaV1, currentEpoch = 2L))

        // After revalidation updates meta to epoch 2 -> 0ms local hit again
        val metaV2 = metaV1.copy(epoch = 2L)
        assertFalse(CardMediaCacheMath.needsRevalidate(metaV2, currentEpoch = 2L))
    }

    @Test
    fun `isRemoteChanged detects size or mtime changes and legacy cache`() {
        val cached = CardMediaCacheMath.Meta(size = 20_000L, mtimeMs = 500_000L, epoch = 1L)
        assertFalse(CardMediaCacheMath.isRemoteChanged(cached, remoteSize = 20_000L, remoteMtimeMs = 500_000L))
        assertTrue(CardMediaCacheMath.isRemoteChanged(cached, remoteSize = 20_001L, remoteMtimeMs = 500_000L))
        assertTrue(CardMediaCacheMath.isRemoteChanged(cached, remoteSize = 20_000L, remoteMtimeMs = 500_001L))
        assertTrue(CardMediaCacheMath.isRemoteChanged(null, remoteSize = 20_000L, remoteMtimeMs = 500_000L))
        assertFalse(CardMediaCacheMath.isRemoteChanged(cached, remoteSize = 0L, remoteMtimeMs = 600_000L))
    }

    @Test
    fun `resolveSharesAndPath handles explicit smb shares, data prefixes, and fallbacks`() {
        val (s1, p1) = CardMediaCacheMath.resolveSharesAndPath(
            rawPath = "smb:data:curated/audio/pinyin/py_a.mp3",
            primaryShare = "videos",
            dataShare = "data"
        )
        assertEquals(listOf("data"), s1)
        assertEquals("curated/audio/pinyin/py_a.mp3", p1)

        val (s2, p2) = CardMediaCacheMath.resolveSharesAndPath(
            rawPath = "data:data-sync/learning/audio/poem_jue_ju.mp3",
            primaryShare = "videos",
            dataShare = "data"
        )
        assertEquals(listOf("data"), s2)
        assertEquals("data-sync/learning/audio/poem_jue_ju.mp3", p2)

        val (s3, p3) = CardMediaCacheMath.resolveSharesAndPath(
            rawPath = "curated/learning/audio/word_apple.mp3",
            primaryShare = "videos",
            dataShare = "data"
        )
        assertEquals(listOf("data", "videos"), s3)
        assertEquals("curated/learning/audio/word_apple.mp3", p3)

        val (s4, p4) = CardMediaCacheMath.resolveSharesAndPath(
            rawPath = "art/starry.jpg",
            primaryShare = "videos",
            dataShare = "data"
        )
        assertEquals(listOf("videos", "data"), s4)
        assertEquals("art/starry.jpg", p4)
    }
}
