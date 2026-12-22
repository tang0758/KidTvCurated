package com.family.curated.data

import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 读取清单：优先 NAS 上的 json，失败时退回本地缓存。
 */
object Repo {

    private const val TAG = "Repo"

    /** 上一次扫网段的时间：读清单失败时别每次都扫 254 个地址，电视扛不住 */
    @Volatile private var lastDiscoverAt = 0L
    private const val DISCOVER_COOLDOWN_MS = 10 * 60 * 1000L

    data class LoadResult(
        val playlist: Playlist,
        val fromCache: Boolean,
        val error: String?,
        val tvRawText: String? = null
    )

    /** 首次启动用的默认 NAS；清单里的 nas 段会覆盖它 */
    private val DEFAULT_NAS = Store.DEFAULT_NAS

    fun load(cfgOverride: NasConfig? = null): LoadResult {
        val cfg = cfgOverride ?: Store.nas() ?: DEFAULT_NAS
        if (cfg.host.isBlank() || cfg.share.isBlank()) {
            return LoadResult(Playlist(nas = null, sections = emptyList()), true, "还没有配置 NAS 和清单")
        }
        return tryLoad(cfg, allowDiscover = true)
    }

    private fun tryLoad(cfg: NasConfig, allowDiscover: Boolean): LoadResult {
        var usedShare = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        try {
            val (bytes, foundShare) = readPlaylist(cfg)
            usedShare = foundShare
            val text = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF')
            val pl = PlaylistParser.parse(text)
            return applyFetchedPlaylist(cfg, usedShare, text, pl, syncLearning = true)
        } catch (e: Exception) {
            val where = "${cfg.host}:${cfg.port}/$usedShare/${Store.playlistPath}"
            Log.w(TAG, "从 NAS 读取清单失败 ($where): ${e.message}")

            // NAS 换 IP 很常见（DHCP 重新分配）：扫一遍本网段找 SMB 服务，找到就自动切过去。
            // 但这活儿很重（254 个地址 + 逐个 reset 连接），必须限流：播放中不扫，
            // 10 分钟内只许扫一次。否则编辑器保存瞬间读失败一次，就会把电视网卡打满，
            // 表现成「所有视频突然都播不了」。
            val now = System.currentTimeMillis()
            if (allowDiscover && !SmbPlaybackContext.playing &&
                now - lastDiscoverAt > DISCOVER_COOLDOWN_MS
            ) {
                lastDiscoverAt = now
                val found = discoverSmb(cfg)
                if (found != null && found.host != cfg.host) {
                    Log.i(TAG, "发现 NAS 换了地址：${cfg.host} -> ${found.host}")
                    Store.saveNas(found)
                    val retry = tryLoad(found, allowDiscover = false)
                    if (retry.error == null || Store.cachedPlaylist != null) return retry
                }
            }

            val detail = e.message ?: e.javaClass.simpleName
            val cached = Store.cachedPlaylist
            if (cached != null) {
                val parsed = PlaylistParser.parse(cached)
                Store.migrateLegacyKeys(parsed)
                return LoadResult(
                    expandAuto(parsed), true,
                    "连不上 NAS，正在显示上次的清单\n$where\n$detail"
                )
            }
            return LoadResult(
                Playlist(nas = cfg, sections = emptyList()),
                true,
                "连不上 NAS，也没有缓存清单\n\n目标：$where\n原因：$detail\n\n如果是 445 端口拒绝连接，去 NAS 后台把 SMB 文件服务打开"
            )
        }
    }

    /** 清单固定放在 data 共享；找不到时再兜底试其它共享 */
    private fun readPlaylist(cfg: NasConfig): Pair<ByteArray, String> {
        val path = Store.playlistPath
        val candidates = listOfNotNull(
            Store.playlistShare,
            Store.DEFAULT_PLAYLIST_SHARE,
            cfg.share,
            "普通数据",
            "迅雷下载"
        ).distinct()

        var last: Exception? = null
        for (s in candidates) {
            try {
                val bytes = Smb.readAllIsolated(cfg, s, path)
                Store.playlistShare = s
                Log.i(TAG, "清单读取自共享 $s / $path (${bytes.size} 字节)")
                return bytes to s
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: Exception("找不到 $path")
    }

    /** 复用已拉取的清单正文完成迁移、缓存落盘、按需同步词库与 auto 展开，避免调用方重复重读 tv.json */
    fun applyFetchedPlaylist(
        cfg: NasConfig,
        usedShare: String,
        text: String,
        parsed: Playlist = PlaylistParser.parse(text),
        syncLearning: Boolean = true,
        allowAutoCacheHit: Boolean = true
    ): LoadResult {
        Store.migrateLegacyKeys(parsed)
        val playlistChanged = Store.cachedPlaylist != null && text != Store.cachedPlaylist
        Store.cachedPlaylist = text
        if (playlistChanged) CardMediaCache.onJsonVersionChanged("tv.json")
        Store.lastSync = System.currentTimeMillis()
        Store.saveNas(cfg)
        if (parsed.nas != null && parsed.nas.host.isNotBlank()) Store.saveNas(parsed.nas)
        if (syncLearning) syncLearningQuietly(cfg, usedShare)
        return LoadResult(expandAuto(parsed, allowAutoCacheHit = allowAutoCacheHit), false, null, text)
    }

    /** 最近一次同步在线词库的时间戳（用于降低轮询频率） */
    @Volatile var lastLearningSyncAt: Long = 0L

    /** 静默同步 NAS 在线词库 curated/learning.json，失败不阻塞片单主流程；返回内容是否有变化 */
    fun syncLearningQuietly(cfg: NasConfig, share: String): Boolean {
        lastLearningSyncAt = System.currentTimeMillis()
        return try {
            val bytes = Smb.readAllIsolated(cfg, share, "curated/learning.json")
            val text = String(bytes, Charsets.UTF_8).trimStart('\uFEFF')
            if (text.isNotBlank() && text != Store.cachedLearningJson) {
                val hadPrev = Store.cachedLearningJson != null
                Store.cachedLearningJson = text
                if (hadPrev) CardMediaCache.onJsonVersionChanged("learning.json")
                true
            } else {
                false
            }
        } catch (_: Exception) {
            // 词库不存在或读取失败时保持已有缓存 / 兜底内置 78 词
            false
        }
    }

    /** 扫本网段 445 端口，再用账号试认证，找到真正能用的 NAS */
    private fun discoverSmb(cfg: NasConfig): NasConfig? {
        val lastDot = cfg.host.lastIndexOf('.')
        if (lastDot < 0) return null
        val prefix = cfg.host.substring(0, lastDot + 1)

        val open = Collections.synchronizedList(ArrayList<String>())
        val pool = Executors.newFixedThreadPool(48)
        try {
            val tasks = (1..254).map { i ->
                pool.submit {
                    val ip = prefix + i
                    if (probePort(ip, 445)) open.add(ip)
                }
            }
            tasks.forEach {
                try { it.get(3, TimeUnit.SECONDS) } catch (e: Exception) { }
            }
        } finally {
            pool.shutdownNow()
        }

        val candidates = open.distinct().sortedBy { it == cfg.host }
        Log.i(TAG, "网段内 SMB 主机: $candidates")
        for (ip in candidates) {
            val test = cfg.copy(host = ip)
            try {
                Smb.reset()
                Smb.ensureConnected(test).list("\\")
                return test
            } catch (e: Exception) {
                // 别的机器也开了 445（比如 Windows 共享），跳过
            }
        }
        return null
    }

    private fun probePort(host: String, port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 350)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /** 最近一次 expandAuto 是否有未能展开的自动轮换分区（例如刚开机 Wi-Fi 未就绪），以及展开日期 */
    @Volatile var lastAutoExpandIncomplete: Boolean = false
    @Volatile var lastAutoExpandDay: String = ""

    /**
     * 把带 auto 的分区展开成今天的实际条目：
     * 从文件夹里按天轮换，每天取 count 个，不会重复（一轮放完再从头开始）。
     * 联网成功时把目录视频列表缓存到本地；冷启动 Wi-Fi 尚未就绪时先用缓存兜底，避免今日必看空白。
     */
    fun expandAuto(pl: Playlist, allowAutoCacheHit: Boolean = true): Playlist {
        if (pl.sections.none { it.autoFolder != null }) {
            lastAutoExpandIncomplete = false
            return pl
        }
        val cfg = Store.nas() ?: pl.nas ?: run {
            lastAutoExpandIncomplete = true
            return pl
        }
        val today = ClockGuard.day()
        var incomplete = false
        val plShare = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        val autoDirs = if (allowAutoCacheHit) {
            RemoteMeta.fetch(cfg, plShare)?.autoDirs.orEmpty()
        } else {
            emptyMap()
        }

        val expanded = pl.sections.map { sec ->
            val folder = sec.autoFolder ?: return@map sec
            val count = sec.autoCount.coerceAtLeast(1)
            val cacheKey = "auto:$folder"
            val cached = Store.getCachedEpisodes(cacheKey)
            val cachedHash = Store.getCachedEpisodesHash(cacheKey)
            val remoteEntry = autoDirs[MetaMath.folderKey(folder)]
            val listed = if (allowAutoCacheHit &&
                MetaMath.canReuseCachedAutoDir(cached?.size ?: 0, cachedHash, remoteEntry)
            ) {
                cached.orEmpty()
            } else {
                try {
                    listVideos(cfg, folder).also {
                        if (it.isNotEmpty()) {
                            Store.putCachedEpisodes(cacheKey, it)
                            Store.putCachedEpisodesHash(cacheKey, remoteEntry?.sha256.orEmpty())
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "自动轮换目录读取失败 ($folder)，尝试本地缓存: ${e.message}")
                    cached.orEmpty()
                }
            }
            if (listed.isEmpty()) {
                incomplete = true
                sec.copy(items = emptyList())
            } else {
                val day = Store.advanceAutoRotationDay(
                    sec.key, folder, today, sec.autoResetToken, sec.autoStartEpisode
                )
                val n = minOf(count, listed.size)
                val from = RotationMath.startOffset(day, count, listed.size, sec.autoStartEpisode)
                val picked = (0 until n).map { listed[(from + it) % listed.size] }
                sec.copy(items = picked)
            }
        }
        lastAutoExpandIncomplete = incomplete
        if (!incomplete) lastAutoExpandDay = today
        return pl.copy(sections = expanded)
    }

    /** 清单里每个条目对应的封面候选（按优先级） */
    fun coverCandidates(item: Item): List<CoverRef> {
        item.cover?.let { c ->
            // "data:curated/covers/x.jpg" = 显式指定共享（视频共享只读时很有用）
            val i = c.indexOf(':')
            if (i > 1 && c.substring(0, i).none { it == '/' || it == '\\' }) {
                return listOf(CoverRef(c.substring(i + 1).trimStart('/'), c.substring(0, i)))
            }
            return listOf(CoverRef(c))
        }
        val out = ArrayList<CoverRef>(6)
        val shadowShare = try {
            Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        } catch (_: Exception) {
            Store.DEFAULT_PLAYLIST_SHARE
        }
        if (item.file != null) {
            val base = item.file.substringBeforeLast('.', item.file)
            out.add(CoverRef("$base.jpg"))
            out.add(CoverRef("$base.png"))
            val dir = item.file.substringBeforeLast('/', "")
            val name = item.file.substringAfterLast('/')
            if (dir.isNotEmpty()) {
                out.add(CoverRef("$dir/${name.substringBeforeLast('.', name)}-poster.jpg"))
            }
            // 影子目录兜底：自动轮换（auto）生成的条目无显式 cover 字段时，自动复用 8765 生成的封面
            out.add(CoverRef("curated/covers/${base.trimStart('/')}.jpg", shadowShare))
        }
        if (item.folder != null) {
            val f = item.folder.trimEnd('/')
            out.add(CoverRef("$f/folder.jpg"))
            out.add(CoverRef("$f/poster.jpg"))
            out.add(CoverRef("$f/cover.jpg"))
            out.add(CoverRef("$f/封面.jpg"))
            out.add(CoverRef("curated/covers/${f.trimStart('/')}/folder.jpg", shadowShare))
        }
        return out
    }

    private val VIDEO_EXT = setOf(
        "mp4", "mkv", "avi", "ts", "m2ts", "mov", "wmv", "flv", "webm", "mpg", "mpeg", "m4v"
    )

    fun isVideo(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXT && !name.startsWith(".")
    }

    /** 把乱糟糟的文件名收拾成电视上能一眼看懂的短标题 */
    fun prettyName(name: String): String {
        var n = name.substringBeforeLast('.', name)
        n = n.replace(Regex("【[^】]*】"), "")           // 站点水印
        n = n.replace(Regex("\\([0-9]+\\)$"), "")        // (1) 副本后缀
        n = n.replace(
            Regex("(?i)\\b(1080p|720p|2160p|4k|web-?dl|webrip|bluray|hdr|h\\.?264|h\\.?265|x264|aac2?\\.?0?|dts|lazy|nick|at008)\\b"),
            " "
        )
        n = n.replace(Regex("[._]+"), " ").replace(Regex("\\s{2,}"), " ").trim()

        val ep = Regex("(?i)S\\d+E\\d+(?:E\\d+)?").find(n)?.value
        if (ep != null) {
            // 「Maisy - S01E01.mp4」这种，剧名在集号前面，去掉集号后会剩一个尾巴的「-」，
            // 前后都要裁干净，否则列表里显示成「S01E01 · Maisy -」
            val rest = n.replace(ep, "")
                .replace(Regex("^[\\s\\-·:]+"), "")
                .trim()
                .trimEnd('-', '·', ':', '_', ' ')
                .trim()
            return if (rest.isBlank()) ep else "$ep · ${rest.take(46)}"
        }
        return n.take(64).ifBlank { name }
    }

    /**
     * 列出文件夹里的所有视频。
     * 绿联 NAS 上很多剧集是「剧名 / 第N季 / 单集.mp4」的多层结构，
     * 所以这里往下钻几层，否则像汪汪队这种会一个都看不到。
     */
    fun listVideos(cfg: NasConfig, folder: String, maxDepth: Int = 3): List<Item> {
        val root = folder.trimEnd('/')
        val out = ArrayList<Item>()

        fun walk(dir: String, depth: Int) {
            if (depth > maxDepth || out.size >= 800) return
            val entries = try {
                Smb.list(cfg, dir)
            } catch (e: Exception) {
                Log.w(TAG, "listVideos 列目录失败: $dir", e)
                return
            }

            val vids = entries
                .filter { !it.second && isVideo(it.first) && !it.first.endsWith(".bak") }
                .map { it.first }
                .sortedWith(NaturalOrder)

            // 文件名里已带 S06E01 这类集号就不用再加季目录前缀了
            val shortDir = dir.removePrefix(root).trimStart('/').replace('/', ' ')
            val epCode = Regex("(?i)S\\d+E\\d+")

            for (name in vids) {
                val path = "$dir/$name"
                val clean = prettyName(name)
                val label = if (dir == root || epCode.containsMatchIn(name)) ""
                else (shortDir.take(16) + " / ")
                out.add(Item(id = path, title = label + clean, file = path))
            }

            entries
                .filter { it.second && !it.first.startsWith(".") && it.first != "@tmp" }
                .sortedBy { it.first }
                .forEach { walk("$dir/${it.first}", depth + 1) }
        }

        walk(root, 0)
        return out
    }
}

/** 自然排序：Maisy 2 在 Maisy 10 之前 */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var si = i
                var sj = j
                while (si < a.length && a[si].isDigit()) si++
                while (sj < b.length && b[sj].isDigit()) sj++
                val na = a.substring(i, si).trimStart('0')
                val nb = b.substring(j, sj).trimStart('0')
                val c = if (na.length != nb.length) na.length - nb.length else na.compareTo(nb)
                if (c != 0) return c
                i = si; j = sj
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return a.length - b.length
    }
}
