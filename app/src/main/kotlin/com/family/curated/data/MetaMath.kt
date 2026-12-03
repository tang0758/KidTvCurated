package com.family.curated.data

/**
 * 方案 B + C 按需拉取预检清单纯计算逻辑（`meta.json` / `/api/meta`）。
 *
 * 零 `android.*` / `org.json` 依赖，便于纯 JVM 单测。
 * 电视轮询时优先通过极轻量的版本号 + SHA-256 指纹判定是否有变更，
 * 有变更才去 SMB 全量读取对应的 `tv.json` / `learning.json` / `control.json`。
 */
object MetaMath {

    data class Entry(
        val ver: String = "",
        val sha256: String = "",
        val bytes: Long = 0L,
        val updatedAt: String = ""
    )

    data class AutoDirEntry(
        val count: Int = 0,
        val sha256: String = ""
    )

    data class Manifest(
        val schema: Int = 1,
        val updatedAtMs: Long = 0L,
        val tv: Entry? = null,
        val learning: Entry? = null,
        val control: Entry? = null,
        val autoDirs: Map<String, AutoDirEntry> = emptyMap()
    )

    /** 自动轮换目录的脱敏键：与 console.py `_auto_dir_key()` 一致（UTF-8 SHA-256 前 16 位） */
    fun folderKey(folder: String): String =
        RemoteCommand.sha256Hex(folder.trim().trim('/').toByteArray(Charsets.UTF_8)).take(16)

    /** 判断本地缓存的自动轮换集数列表是否可跳过 SMB 扫目录直接复用 */
    fun canReuseCachedAutoDir(
        cachedCount: Int,
        cachedHash: String,
        remoteEntry: AutoDirEntry?
    ): Boolean {
        if (cachedCount <= 0 || cachedHash.isBlank() || remoteEntry == null) return false
        if (remoteEntry.sha256.isBlank()) return false
        return remoteEntry.sha256.equals(cachedHash, ignoreCase = true) &&
            (remoteEntry.count <= 0 || remoteEntry.count == cachedCount)
    }

    /** 统一元信息清单路径（与 tv.json 同目录，例如 curated/meta.json） */
    fun metaPath(playlistPath: String): String {
        val dir = playlistPath.substringBeforeLast('/', "")
        return if (dir.isEmpty()) "meta.json" else "$dir/meta.json"
    }

    /** 对比远端 SHA-256 与本地缓存指纹，不同或缺失时返回 true（需拉取全文） */
    fun needsFileSync(localSha256: String, remote: Entry?): Boolean {
        if (remote == null || remote.sha256.isBlank() || localSha256.isBlank()) return true
        return !remote.sha256.equals(localSha256, ignoreCase = true)
    }

    /**
     * 判断是否需要去 SMB 读取 `control.json`：
     * - 远端 manifest 有效但未记录 `control`（说明从未下发过控制卡），常规轮询可直接跳过；
     * - 记录过 `updatedAt` 或 `sha256` 时，任一不一致就需要读一次 SMB 执行并写回执。
     */
    fun needsControlSync(
        lastControlKey: String,
        lastControlSha256: String,
        remoteControl: Entry?
    ): Boolean {
        if (remoteControl == null) return false
        val remoteUpd = remoteControl.updatedAt.trim()
        val remoteHash = remoteControl.sha256.trim()
        if (remoteUpd.isBlank() && remoteHash.isBlank()) return false
        if (remoteUpd.isNotBlank() && lastControlKey != remoteUpd) return true
        if (remoteHash.isNotBlank() && !remoteHash.equals(lastControlSha256, ignoreCase = true)) {
            return true
        }
        return false
    }

    /** 兜底全检节流判定（防止跳过 8765 直接在电脑手改 NAS 文件时长期漏同步） */
    fun shouldFallbackVerify(
        nowMs: Long,
        lastVerifyMs: Long,
        intervalMs: Long = 300_000L
    ): Boolean {
        if (lastVerifyMs <= 0L) return true
        return nowMs - lastVerifyMs >= intervalMs
    }
}
