package com.family.curated.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.family.curated.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 清单自动同步：让 NAS 上的 tv.json 成为唯一事实来源。
 *
 * 两条通路，互为兜底：
 *  1. 轮询 —— KidApp 的 1 秒 tick 调 tick()，内部按 intervalSeconds 节流，
 *     后台线程读一次 tv.json 全文（约 8KB）与本地缓存逐字比较，内容没变就什么都不做。
 *     不依赖电脑、adb 或任何外部服务，电视自己就能感知。
 *  2. 广播 —— 网页编辑器保存成功后发一条显式广播，收到立即检查，秒级生效。
 *
 * 只有内容真的变了才重绘界面；连不上 NAS 时静默退避，绝不弹错误打扰孩子。
 */
object PlaylistSync {

    private const val TAG = "PlaylistSync"
    const val ACTION_REFRESH = "com.family.curated.PLAYLIST_CHANGED"
    /** 锁屏页驻留时把轮询放慢到至少 60 秒，解锁或亮屏回首页再立即查 */
    private const val LOCKED_INTERVAL_MS = 60_000L
    /** 在线词库 learning.json 体积较大，无 meta 兜底时最多 5 分钟跟拉一次 */
    private const val LEARNING_SYNC_INTERVAL_MS = 300_000L
    /** 方案 B+C 兜底全检周期（30 分钟核对一次 SMB；经 8765 改配置依然在 15 秒内立即生效） */
    private const val FALLBACK_VERIFY_INTERVAL_MS = 1_800_000L

    private val main = Handler(Looper.getMainLooper())
    private val workers = Executors.newSingleThreadExecutor { r ->
        Thread(r, "playlist-sync").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.CHINA)

    @Volatile private var initialized = false
    @Volatile private var lastCheckAt = 0L
    @Volatile private var failStreak = 0
    @Volatile private var appCtx: Context? = null
    @Volatile private var lastConflictNoticeAt = 0L
    @Volatile private var ackWrittenThisSession = false
    @Volatile private var forceLearningSync = false
    @Volatile private var lastFallbackVerifyAt = 0L
    @Volatile private var cachedTvTextRef: String? = null
    @Volatile private var cachedTvHash: String = ""
    @Volatile private var cachedLearningRef: String? = null
    @Volatile private var cachedLearningHash: String = ""
    @Volatile private var ackedStaleTvHash: String = ""
    @Volatile private var ackedStaleLearningHash: String = ""

    private fun localTvSha256(): String {
        val txt = Store.cachedPlaylist ?: return ""
        if (txt != cachedTvTextRef) {
            cachedTvHash = TvAck.textSha256(txt)
            cachedTvTextRef = txt
        }
        return cachedTvHash
    }

    private fun localLearningSha256(): String {
        val txt = Store.cachedLearningJson ?: return ""
        if (txt != cachedLearningRef) {
            cachedLearningHash = TvAck.textSha256(txt)
            cachedLearningRef = txt
        }
        return cachedLearningHash
    }

    /**
     * 电视上还有「没写回 NAS 的设置修改」时，下发 NAS 配置前先问家长（OPT-07）。
     * 由 MainActivity 注册；data 层不碰 UI。
     */
    @Volatile var onUnsyncedConflict: (() -> Unit)? = null

    fun interface Listener {
        fun onPlaylistChanged(pl: Playlist, reason: String)
    }

    /** 清单里 apps 段的确定性指纹，用来判断家长是不是改了应用列表 */
    fun appsSignature(c: AppsConfig): String = buildString {
        append(c.enabled).append('|').append(c.title).append('|')
        append(c.showAfterDaily).append('|').append(c.maxMinutes).append('|')
        append(c.entries.joinToString(",") { "${it.spec}=${it.label}" })
    }

    /**
     * 冷启动时把清单里的时段 / PIN / 应用配置同步到本地，别的界面才能独立读到。
     *
     * [skipSettings] = true 时只更新轮询参数，不下发任何家长设置：
     * 电视上还有一次「写 NAS 失败」的修改没处理完，这时候拿 NAS 的旧值覆盖本地，
     * 会把家长看到的那条红色错误条悄悄抹平（OPT-07）。片单条目照常刷新，不受影响。
     */
    fun applyToLocal(pl: Playlist, skipSettings: Boolean = false) {
        if (!skipSettings) {
            Extras.saveSchedule(pl.schedule)
            GateKeeper.clearTempIfNaturallyOpen()
            Extras.savePin(pl.pin)
            Extras.savePassRatio(pl.passRatio)
            Extras.saveLearning(pl.learning ?: Learning())
            Extras.saveKiosk(pl.kiosk)
            Extras.saveApps(pl.apps)
            Extras.saveFeatures(pl.features)
            Extras.saveEyeCare(pl.eyeCare)
            Extras.saveFamilyBoard(pl.familyBoard)
            Extras.saveConfigVersion(pl.configVersion)
        }
        Store.playlistAppsSignature = appsSignature(pl.apps)
        Store.autoRefreshEnabled = pl.autoRefresh.enabled
        Store.autoRefreshIntervalMs = pl.autoRefresh.intervalSeconds * 1000L
    }

    /** 复用同一个后台单线程池：远程控制卡不额外开线程 / 定时器 */
    fun submit(block: () -> Unit) {
        workers.execute {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "后台任务异常（已忽略）: ${e.message}")
            }
        }
    }

    fun init(ctx: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            // Store / Extras 由 KidApp.onCreate 先初始化；这里再兜一次，广播拉起进程时也安全
            Store.init(ctx)
            Extras.init(ctx)
            appCtx = ctx.applicationContext
            initialized = true

            // 冷启动补下发：applyToLocal 平时只在「清单内容变了」时跑，升级 / 重装（保留数据）
            // 后本地可能根本没有 kiosk、features 这些键 —— 2026-11-10 实机确认电视上
            // kid_extras.xml 无 kiosk，Kiosk.enabled 取默认 false，「被切走后拉回」全程没工作。
            // 用缓存清单幂等重放一次，不读 SMB、不占那一条连接。
            Store.cachedPlaylist?.let { cached ->
                runCatching {
                    applyToLocal(PlaylistParser.parse(cached))
                    Log.i(TAG, "冷启动已用缓存清单补下发本地配置")
                }.onFailure { Log.w(TAG, "缓存清单解析失败，跳过补下发", it) }
            }

            // 升级迁移：旧版本里家长在电视上勾过的应用会永久盖住 apps.entries。
            // 新版改成「清单为准」，升级后清一次陈旧勾选，让网页里加的应用立刻出现。
            if (!Store.autoRefreshMigrated) {
                val cachedCfg = Store.cachedPlaylist?.let {
                    runCatching { PlaylistParser.parse(it).autoRefresh }.getOrNull()
                } ?: AutoRefresh()
                if (cachedCfg.followAppList) {
                    Extras.clearSelectedApps()
                    Log.i(TAG, "升级迁移：已清除电视本地应用勾选，改为以清单 apps.entries 为准")
                }
                Store.autoRefreshMigrated = true
            }
            registerNetworkCallback(appCtx ?: ctx.applicationContext)
        }
    }

    private fun registerNetworkCallback(ctx: Context) {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!initialized) return
                    failStreak = 0
                    if (!SmbPlaybackContext.playing) {
                        lastCheckAt = 0L
                        checkNow("network")
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "注册网络状态监听失败（降级为定时轮询）: ${e.message}")
        }
    }

    fun register(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun unregister(l: Listener) {
        listeners.remove(l)
    }

    /** 把「距上次检查」清零，下一次 1 秒 tick 就会立刻查（从播放页/锁屏/亮屏或收到推送时用） */
    fun nudge() {
        lastCheckAt = 0L
        forceLearningSync = true
    }

    /** 由 KidApp 每秒调用；驱动清单轮询 + 远程控制卡，两者共用这一个节拍 */
    fun tick(locked: Boolean = false) {
        // 控制卡走独立的短连接（readAllIsolated），不会碰供货中的主连接，
        // 所以放在「播放中不轮询」之前：家长点「立即锁屏」不该等孩子退出播放才生效。
        appCtx?.let { RemoteControl.tick(it) }
        if (!Store.autoRefreshEnabled) return
        // 播放期间不碰 NAS：同一条 SMB 连接被轮询抢走会让孩子看着看着卡住。
        // 退出播放时 PlayerActivity 会 nudge()，更新不会丢。
        if (SmbPlaybackContext.playing) return
        val now = System.currentTimeMillis()
        val rawBase = Store.autoRefreshIntervalMs.coerceIn(5_000L, 3_600_000L)
        val base = if (locked) maxOf(rawBase, LOCKED_INTERVAL_MS) else rawBase
        // 连续失败时指数退避，最多 5 分钟，避免 NAS 关机时反复打认证
        val interval = base * (1 shl failStreak.coerceAtMost(3)).toLong()
        if (now - lastCheckAt < interval.coerceAtMost(300_000L)) return
        lastCheckAt = now
        checkNow("poll")
    }

    /** 立即检查一次（广播、家长菜单、页面恢复）。并发时直接丢弃，靠下一次兜底 */
    fun checkNow(reason: String, onDone: (() -> Unit)? = null) {
        // 正在播放就先记着，等退出播放页的 nudge() 再来，别和播放抢 SMB 连接
        if (SmbPlaybackContext.playing) {
            lastCheckAt = 0L
            onDone?.invoke()
            return
        }
        if (!busy.compareAndSet(false, true)) {
            onDone?.invoke()
            return
        }
        workers.execute {
            try {
                doCheck(reason)
            } catch (e: Exception) {
                Log.w(TAG, "自动检查异常: ${e.message}")
            } finally {
                busy.set(false)
                onDone?.invoke()
            }
        }
    }

    private fun doCheck(reason: String) {
        val cfg = Store.nas() ?: Store.DEFAULT_NAS
        val share = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        val now = System.currentTimeMillis()
        val forceFull = reason == "broadcast" || reason == "settings" || reason == "settings-discard"
        if (forceFull) RemoteMeta.invalidate()

        // 方案 B + C：先拉 ~200B 指纹预检（HTTP 内存 /api/meta 优先，SMB meta.json 兜底），有变更才读大文件
        var prefetchedMeta: MetaMath.Manifest? = null
        val fallbackDue = forceFull || Store.cachedPlaylist == null ||
            MetaMath.shouldFallbackVerify(now, lastFallbackVerifyAt, FALLBACK_VERIFY_INTERVAL_MS)
        if (!fallbackDue) {
            prefetchedMeta = RemoteMeta.fetch(cfg, share)
            val meta = prefetchedMeta
            if (meta != null && meta.schema == 1) {
                val tvHash = localTvSha256()
                val learningHash = localLearningSha256()
                val needTv = MetaMath.needsFileSync(tvHash, meta.tv) &&
                    meta.tv?.sha256 != ackedStaleTvHash
                val needLearning = MetaMath.needsFileSync(learningHash, meta.learning) &&
                    meta.learning?.sha256 != ackedStaleLearningHash
                if (!needTv && !needLearning) {
                    failStreak = 0
                    forceLearningSync = false
                    finishUnchanged(cfg, share, Store.cachedPlaylist.orEmpty(), learningChanged = false)
                    return
                }
                if (!needTv && needLearning) {
                    failStreak = 0
                    forceLearningSync = false
                    val learningChanged = Repo.syncLearningQuietly(cfg, share)
                    ackedStaleLearningHash = if (!learningChanged) {
                        meta.learning?.sha256.orEmpty()
                    } else {
                        ""
                    }
                    finishUnchanged(cfg, share, Store.cachedPlaylist.orEmpty(), learningChanged = learningChanged)
                    return
                }
            }
        }

        val text = try {
            // 独立连接读：正在保存中的 tv.json 可能让 Samba 卡住读端，
            // 挂死在这上面会把整条视频连接一起带走（全站无法播放）
            Smb.readAllIsolated(cfg, share, Store.playlistPath, 12_000)
                .toString(Charsets.UTF_8).trimStart('\uFEFF')
        } catch (e: Exception) {
            failStreak++
            Log.w(TAG, "轮询读清单失败（第 $failStreak 次，静默退避）: ${e.javaClass.simpleName}")
            return
        }
        failStreak = 0
        lastFallbackVerifyAt = System.currentTimeMillis()

        // 与本地缓存逐字比较：tv.json 一样时，仅在非定期轮询 / 收到 nudge / meta 指纹变动 / 超过 5 分钟时同步词库
        if (text == Store.cachedPlaylist) {
            val remoteTvHash = prefetchedMeta?.tv?.sha256.orEmpty()
            ackedStaleTvHash = if (remoteTvHash.isNotBlank() && remoteTvHash != localTvSha256()) {
                remoteTvHash
            } else {
                ""
            }
            val metaLearningNeed = prefetchedMeta?.learning?.let {
                MetaMath.needsFileSync(localLearningSha256(), it) && it.sha256 != ackedStaleLearningHash
            }
            val needLearningSync = metaLearningNeed ?: (
                forceLearningSync || reason != "poll" ||
                    Repo.lastLearningSyncAt == 0L ||
                    (System.currentTimeMillis() - Repo.lastLearningSyncAt >= LEARNING_SYNC_INTERVAL_MS)
                )
            val learningChanged = if (needLearningSync) {
                forceLearningSync = false
                Repo.syncLearningQuietly(cfg, share).also { changed ->
                    val rl = prefetchedMeta?.learning?.sha256.orEmpty()
                    ackedStaleLearningHash = if (!changed && rl.isNotBlank()) rl else ""
                }
            } else {
                false
            }
            finishUnchanged(cfg, share, text, learningChanged = learningChanged)
            return
        }
        forceLearningSync = false
        ackedStaleTvHash = ""
        ackedStaleLearningHash = ""

        val fresh = try {
            PlaylistParser.parse(text)
        } catch (e: Exception) {
            Log.w(TAG, "NAS 上的清单不是合法 JSON，忽略本次更新: ${e.message}")
            return
        }

        // 家长在网页里改了应用列表 → 清掉电视本地勾选，让 entries 生效。
        // 只改片单标题/条目时不动本地勾选，避免把家长在电视上的微调冲掉。
        // 本机刚在「家长控制」里写过清单的，也不清：那正是家长自己刚勾好的结果。
        val oldAppsSig = Store.playlistAppsSignature
        val newAppsSig = appsSignature(fresh.apps)
        val follow = fresh.autoRefresh.followAppList
        val justWrittenHere = System.currentTimeMillis() - Store.lastLocalPlaylistWrite < 60_000L
        // OPT-07：电视上有一次没保存成功的修改时，NAS 上的设置仍是旧内容。
        // 这时候不能静默把旧值下发到电视，否则家长就再也看不出「上次没改成功」了。
        val conflict = Store.hasUnsyncedEdit && !justWrittenHere
        if (follow && !justWrittenHere && oldAppsSig.isNotBlank() && oldAppsSig != newAppsSig) {
            Extras.clearSelectedApps()
            Log.i(TAG, "清单 apps 段变化，已清除电视本地应用勾选")
        }

        // 复用已读到的 tv.json 正文与解析结果（避免再次从 SMB 重读一遍 74KB 清单）；词库仅在有变更或无 meta 兜底时同步
        val needLearningOnTvChange = prefetchedMeta?.learning?.let {
            MetaMath.needsFileSync(localLearningSha256(), it) && it.sha256 != ackedStaleLearningHash
        } ?: true
        val res = Repo.applyFetchedPlaylist(
            cfg, share, text, fresh,
            syncLearning = needLearningOnTvChange,
            allowAutoCacheHit = !fallbackDue
        )
        val applied = res.playlist
        applyToLocal(applied, skipSettings = conflict)
        Store.playlistAppsSignature = appsSignature(applied.apps)
        Store.autoRefreshLastApplied = System.currentTimeMillis()
        if (!conflict) {
            writeTvAckIfNeeded(cfg, share, applied, res.tvRawText ?: text, Store.cachedLearningJson)
        }
        Log.i(TAG, "清单已自动更新（$reason）：${applied.sections.size} 个分区 / " +
            "${applied.sections.sumOf { it.items.size }} 个条目" +
            if (conflict) "（电视有未同步修改，本次跳过设置下发）" else "")

        if (conflict) {
            val n = System.currentTimeMillis()
            // 清单没变时不会走到这里；变了也最多 1 分钟提醒一次，不刷屏
            if (n - lastConflictNoticeAt > 60_000L) {
                lastConflictNoticeAt = n
                main.post {
                    try {
                        onUnsyncedConflict?.invoke()
                    } catch (e: Exception) {
                        Log.w(TAG, "未同步冲突提示失败: ${e.message}")
                    }
                }
            }
        }

        notifyListeners(applied, reason)
    }

    private fun finishUnchanged(
        cfg: NasConfig,
        share: String,
        text: String,
        learningChanged: Boolean
    ) {
        if (text.isBlank()) return
        val needAutoRefresh = Repo.lastAutoExpandIncomplete ||
            (Repo.lastAutoExpandDay.isNotBlank() && Repo.lastAutoExpandDay != ClockGuard.day())
        if (learningChanged || needAutoRefresh) {
            val parsed = runCatching { PlaylistParser.parse(text) }.getOrNull() ?: return
            val expanded = Repo.expandAuto(parsed)
            if (!Store.hasUnsyncedEdit) {
                writeTvAckIfNeeded(cfg, share, expanded, text, Store.cachedLearningJson)
            }
            notifyListeners(expanded, if (learningChanged) "learning" else "auto_refresh")
        } else if (!ackWrittenThisSession && !Store.hasUnsyncedEdit) {
            val parsed = runCatching { PlaylistParser.parse(text) }.getOrNull() ?: return
            writeTvAckIfNeeded(cfg, share, parsed, text, Store.cachedLearningJson)
        }
    }

    private fun notifyListeners(pl: Playlist, reason: String) {
        main.post {
            listeners.forEach {
                try {
                    it.onPlaylistChanged(pl, reason)
                } catch (e: Exception) {
                    Log.w(TAG, "界面刷新回调失败: ${e.message}")
                }
            }
        }
    }

    fun writeTvAckAsync(pl: Playlist, tvText: String) {
        val cfg = Store.nas() ?: return
        val share = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        submit {
            writeTvAckIfNeeded(cfg, share, pl, tvText, Store.cachedLearningJson)
        }
    }

    private fun writeTvAckIfNeeded(
        cfg: NasConfig,
        share: String,
        pl: Playlist,
        tvText: String,
        learningText: String?
    ) {
        val tvHash = TvAck.textSha256(tvText)
        val learningHash = learningText?.takeIf { it.isNotBlank() }?.let { TvAck.textSha256(it) } ?: ""
        val key = "$tvHash|$learningHash"
        if (Store.lastTvAckKey == key && ackWrittenThisSession) return
        val json = TvAck.formatAckJson(
            tvHash = tvHash,
            learningHash = learningHash,
            appliedAt = synchronized(stamp) { stamp.format(Date()) },
            versionCode = BuildConfig.VERSION_CODE,
            versionName = BuildConfig.VERSION_NAME,
            sectionsCount = pl.sections.size,
            configVersion = pl.configVersion
        )
        try {
            Smb.writeIsolated(
                cfg, share, TvAck.ackPath(Store.playlistPath),
                json.toByteArray(Charsets.UTF_8), 12_000
            )
            Store.lastTvAckKey = key
            ackWrittenThisSession = true
        } catch (e: Exception) {
            Log.w(TAG, "写 tv.ack.json 失败（不影响使用）: ${e.message}")
        }
    }
}
