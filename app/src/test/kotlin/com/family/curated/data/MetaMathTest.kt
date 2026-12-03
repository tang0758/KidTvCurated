package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MetaMathTest {

    @Test
    fun `metaPath 与 tv_json 同目录`() {
        assertEquals("curated/meta.json", MetaMath.metaPath("curated/tv.json"))
        assertEquals("meta.json", MetaMath.metaPath("tv.json"))
        assertEquals("a/b/meta.json", MetaMath.metaPath("a/b/tv.json"))
    }

    @Test
    fun `needsFileSync 在指纹相同且忽略大小写时跳过全量读`() {
        val remote = MetaMath.Entry(ver = "2026-12-03 20:00:00", sha256 = "ABC123DEF", bytes = 74038)
        assertFalse(MetaMath.needsFileSync("abc123def", remote))
        assertTrue(MetaMath.needsFileSync("otherhash", remote))
        assertTrue(MetaMath.needsFileSync("", remote))
        assertTrue(MetaMath.needsFileSync("abc123def", null))
        assertTrue(MetaMath.needsFileSync("abc123def", MetaMath.Entry(sha256 = "")))
    }

    @Test
    fun `needsControlSync 准确识别未建控制卡与新指令`() {
        // 远端从未下发控制卡：跳过 SMB 读
        assertFalse(MetaMath.needsControlSync("", "", null))

        val cmd1 = MetaMath.Entry(updatedAt = "2026-12-03T20:00:00+08:00", sha256 = "hash1")
        // 刚执行过同一张卡：跳过
        assertFalse(MetaMath.needsControlSync("2026-12-03T20:00:00+08:00", "hash1", cmd1))
        // updatedAt 变了（例如 1 秒内连点解锁）：必须读
        assertTrue(
            MetaMath.needsControlSync(
                "2026-12-03T19:59:00+08:00",
                "hash1",
                cmd1
            )
        )
        // updatedAt 没变但内容哈希变了（手改文件）：必须读
        assertTrue(
            MetaMath.needsControlSync(
                "2026-12-03T20:00:00+08:00",
                "old_hash",
                cmd1
            )
        )
    }

    @Test
    fun `shouldFallbackVerify 按周期触发兜底校对`() {
        assertTrue(MetaMath.shouldFallbackVerify(nowMs = 10_000L, lastVerifyMs = 0L, intervalMs = 300_000L))
        assertFalse(MetaMath.shouldFallbackVerify(nowMs = 100_000L, lastVerifyMs = 10_000L, intervalMs = 300_000L))
        assertTrue(MetaMath.shouldFallbackVerify(nowMs = 310_000L, lastVerifyMs = 10_000L, intervalMs = 300_000L))
    }

    @Test
    fun `folderKey 与 canReuseCachedAutoDir 按目录哈希决定是否免扫目录`() {
        val k1 = MetaMath.folderKey("儿童视频/01.学习类视频/RAZ/AA级视频（97本）")
        val k2 = MetaMath.folderKey("/儿童视频/01.学习类视频/RAZ/AA级视频（97本）/")
        assertEquals(16, k1.length)
        assertEquals(k1, k2)

        val remote = MetaMath.AutoDirEntry(count = 97, sha256 = "dirhash_abc")
        assertTrue(MetaMath.canReuseCachedAutoDir(97, "DIRHASH_ABC", remote))
        assertFalse(MetaMath.canReuseCachedAutoDir(96, "dirhash_abc", remote))
        assertFalse(MetaMath.canReuseCachedAutoDir(97, "old_hash", remote))
        assertFalse(MetaMath.canReuseCachedAutoDir(0, "dirhash_abc", remote))
        assertFalse(MetaMath.canReuseCachedAutoDir(97, "", remote))
        assertFalse(MetaMath.canReuseCachedAutoDir(97, "dirhash_abc", null))
    }
}
