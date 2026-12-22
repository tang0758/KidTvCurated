package com.family.curated.data

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 统一学习卡片音频（`cacheDir/card_audio`）与图片（`cacheDir/card_images`）磁盘缓存：
 *  - 通过同目录 `.meta` 记录远端文件大小 + 修改时间（mtime）+ 对应的本地 JSON 版本号（`Store.mediaCacheEpoch`）；
 *  - 只要 `tv.json` / `learning.json` 版本未变（包括电视重启后），直接 0ms 命中本机缓存，零网络请求；
 *  - 当后台更新了 JSON 版本号/内容时，`onJsonVersionChanged()` 递增 epoch：
 *    下次播某张卡片时自动校验一次 NAS `size + mtime`——未改则零下载，已覆盖则原子替换新版；
 *  - NAS 离线或短超时（4.5 秒）时静默回退本机旧缓存，绝不影响断网使用。
 */
object CardMediaCache {

    private const val TAG = "CardMediaCache"
    private const val DIR_AUDIO = "card_audio"
    private const val DIR_IMAGES = "card_images"
    private const val MAX_AUDIO_BYTES = 16 * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    private const val REVALIDATE_TIMEOUT_MS = 4_500L
    private const val COLD_FETCH_TIMEOUT_MS = 15_000L

    /** 检测到 tv.json / learning.json 更新时调用：不删离线缓存，递增版本号并在下次访问按需核对 NAS */
    fun onJsonVersionChanged(source: String = "json") {
        val next = Store.bumpMediaCacheEpoch()
        ArtImages.clear()
        Log.i(TAG, "检测到 $source 更新，媒体缓存版本递增至 #$next")
    }

    /** 家长手动「重新读取清单」时调用：清空本机卡片音频与图片缓存并递增版本号 */
    fun clearAll(ctx: Context) {
        val next = Store.bumpMediaCacheEpoch()
        val appCache = ctx.applicationContext.cacheDir
        deleteDirContents(File(appCache, DIR_AUDIO))
        deleteDirContents(File(appCache, DIR_IMAGES))
        ArtImages.clear()
        Log.i(TAG, "已清理学习卡片音频与图片磁盘缓存（版本 #$next）")
    }

    /**
     * 拉取（或在 JSON 版本递增后按需核对更新）音频文件到本机缓存，返回可直接播放的本地文件路径或 HTTP URL。
     * 必须在后台线程调用。
     */
    fun fetchAudioPath(
        ctx: Context,
        rawPath: String,
        cfg: NasConfig? = Store.nas()
    ): String? {
        val cleaned = rawPath.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) return cleaned
        val ext = cleaned.substringAfterLast('.', "mp3")
            .lowercase()
            .takeIf { it.length in 2..5 } ?: "mp3"
        val dir = File(ctx.applicationContext.cacheDir, DIR_AUDIO)
        val hash = RemoteCommand.sha256Hex(cleaned.toByteArray(Charsets.UTF_8)).take(24)
        val file = File(dir, "$hash.$ext")
        val dataShare = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        val ok = ensureFreshFile(
            file = file,
            rawPath = cleaned,
            cfg = cfg,
            primaryShare = dataShare,
            dataShare = dataShare,
            fallbackShare = cfg?.share.orEmpty(),
            maxBytes = MAX_AUDIO_BYTES
        )
        return if (ok && file.exists() && file.length() > 0L) file.absolutePath else null
    }

    /**
     * 拉取（或在 JSON 版本递增后按需核对更新）图片文件到本机缓存，返回图片字节数组。
     * 必须在后台线程调用。
     */
    fun fetchImageBytes(
        ctx: Context,
        rawPath: String,
        cfg: NasConfig? = Store.nas(),
        artShare: String = ""
    ): ByteArray? {
        val cleaned = rawPath.trim()
        if (cleaned.isEmpty()) return null
        val dir = File(ctx.applicationContext.cacheDir, DIR_IMAGES)
        val hash = RemoteCommand.sha256Hex(cleaned.toByteArray(Charsets.UTF_8)).take(24)
        val file = File(dir, "$hash.img")
        val dataShare = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        val primary = artShare.ifBlank { cfg?.share.orEmpty().ifBlank { dataShare } }
        val ok = ensureFreshFile(
            file = file,
            rawPath = cleaned,
            cfg = cfg,
            primaryShare = primary,
            dataShare = dataShare,
            fallbackShare = cfg?.share.orEmpty(),
            maxBytes = MAX_IMAGE_BYTES
        )
        return if (ok && file.exists() && file.length() > 0L) {
            try {
                file.readBytes()
            } catch (_: Exception) {
                null
            }
        } else null
    }

    private fun ensureFreshFile(
        file: File,
        rawPath: String,
        cfg: NasConfig?,
        primaryShare: String,
        dataShare: String,
        fallbackShare: String,
        maxBytes: Int
    ): Boolean {
        val hasLocal = file.exists() && file.length() > 0L
        val metaFile = File(file.parentFile, "${file.name}.meta")
        val meta = if (hasLocal) readMeta(metaFile) else null
        val epoch = Store.mediaCacheEpoch

        if (hasLocal && !CardMediaCacheMath.needsRevalidate(meta, epoch)) {
            return true
        }
        if (cfg == null) {
            return hasLocal
        }

        val (shares, relPath) = CardMediaCacheMath.resolveSharesAndPath(
            rawPath = rawPath,
            primaryShare = primaryShare,
            dataShare = dataShare,
            fallbackShare = fallbackShare
        )
        val timeout = if (hasLocal) REVALIDATE_TIMEOUT_MS else COLD_FETCH_TIMEOUT_MS
        val cachedSize = if (hasLocal) (meta?.size ?: -1L) else -1L
        val cachedMtime = if (hasLocal) (meta?.mtimeMs ?: -1L) else -1L

        for (sh in shares) {
            try {
                when (
                    val res = Smb.readIfChangedIsolated(
                        cfg = cfg,
                        shareName = sh,
                        file = relPath,
                        cachedSize = cachedSize,
                        cachedMtimeMs = cachedMtime,
                        maxBytes = maxBytes,
                        timeoutMs = timeout
                    )
                ) {
                    is Smb.RevalidateResult.NotModified -> {
                        writeMeta(metaFile, CardMediaCacheMath.Meta(res.stat.size, res.stat.mtimeMs, epoch))
                        return true
                    }
                    is Smb.RevalidateResult.Updated -> {
                        if (res.bytes.isNotEmpty()) {
                            writeAtomic(file, res.bytes)
                            writeMeta(metaFile, CardMediaCacheMath.Meta(res.stat.size, res.stat.mtimeMs, epoch))
                            if (hasLocal) {
                                Log.i(TAG, "检测到 NAS 媒体更新，已刷新缓存：$sh:$relPath (${res.bytes.size} 字节)")
                            }
                            return true
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "校验/拉取失败($sh:$relPath): ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        // NAS 离线或临时超时时，保底使用本地旧缓存
        return hasLocal
    }

    private fun readMeta(metaFile: File): CardMediaCacheMath.Meta? = try {
        if (!metaFile.exists()) null else CardMediaCacheMath.parseMeta(metaFile.readText(Charsets.UTF_8))
    } catch (_: Exception) {
        null
    }

    private fun writeMeta(metaFile: File, meta: CardMediaCacheMath.Meta) {
        try {
            metaFile.parentFile?.mkdirs()
            metaFile.writeText(CardMediaCacheMath.formatMeta(meta), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun writeAtomic(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(dest)) {
            dest.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun deleteDirContents(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { f ->
            try {
                f.delete()
            } catch (_: Exception) {
            }
        }
    }
}
