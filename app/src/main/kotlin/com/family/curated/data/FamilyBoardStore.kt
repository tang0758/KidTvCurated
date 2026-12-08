package com.family.curated.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 家庭公告板与待办（RQ-009）独立 HTTP 客户端与本地离线缓存。
 *
 * - 完全走独立单线程 HTTP + ETag 增量拉取（304 = 0 字节响应体），不触碰 NAS SMB；
 * - 本地原子落盘 `filesDir/family_board.json`，断网/公网不可达时展示上次缓存，绝不影响看片与 WatchClock；
 * - 支持电视端「家庭看板」遥控器一键勾选待办完成/撤销（POST /api/todos/<id>/toggle）。
 */
object FamilyBoardStore {

    private const val TAG = "FamilyBoardStore"
    private const val LOCAL_FILE = "family_board.json"
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 6_000

    fun interface Listener {
        fun onBoardUpdated(snapshot: FamilyBoardMath.BoardSnapshot)
    }

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "family-board-io").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile private var localFile: File? = null
    @Volatile private var loaded = false
    @Volatile private var snapshot = FamilyBoardMath.BoardSnapshot()
    @Volatile private var lastEtag: String = ""
    @Volatile private var lastUrl: String = ""
    @Volatile private var busy = false
    @Volatile private var forcePending = false
    @Volatile private var lastFetchAt = 0L
    @Volatile private var lastTryAt = 0L
    @Volatile private var failStreak = 0

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val f = File(ctx.applicationContext.filesDir, LOCAL_FILE)
            localFile = f
            snapshot = loadLocalLocked(f)
            loaded = true
        }
    }

    fun current(): FamilyBoardMath.BoardSnapshot = snapshot

    fun register(l: Listener) {
        listeners.addIfAbsent(l)
    }

    fun unregister(l: Listener) {
        listeners.remove(l)
    }

    fun nudge() {
        forcePending = true
    }

    fun resetCache() {
        synchronized(lock) {
            lastEtag = ""
            failStreak = 0
            lastTryAt = 0L
            lastFetchAt = 0L
        }
        forcePending = true
    }

    /** 由 KidApp 1 秒心跳（亮屏时）调用：未开启或播放中跳过，过轮询间隔/强制刷新才请求 */
    fun tick() {
        if (!Extras.feature("familyBoard")) return
        val cfg = Extras.familyBoard()
        if (!cfg.isConfigured) return
        if (busy) return
        if (SmbPlaybackContext.playing && !forcePending) return

        val now = System.currentTimeMillis()
        if (cfg.url != lastUrl) {
            lastUrl = cfg.url
            lastEtag = ""
            failStreak = 0
            forcePending = true
        }
        if (!forcePending) {
            val backoff = BackoffMath.retryDelayMs(failStreak)
            if (backoff > 0L && now - lastTryAt < backoff) return
            val gapMs = FamilyBoardMath.clampPollSeconds(cfg.pollSeconds) * 1000L
            if (lastFetchAt > 0L && now - lastFetchAt < gapMs) return
        }

        forcePending = false
        busy = true
        lastTryAt = now
        worker.execute {
            try {
                fetchNow(cfg)
            } catch (e: Exception) {
                failStreak += 1
                Log.w(TAG, "家庭看板同步失败（第 $failStreak 次）: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    /** 主动刷新（例如在 FamilyBoardActivity 点刷新按钮） */
    fun refreshNowAsync(onDone: ((Boolean) -> Unit)? = null) {
        val cfg = Extras.familyBoard()
        if (!cfg.isConfigured) {
            onDone?.let { main.post { it(false) } }
            return
        }
        worker.execute {
            var ok = false
            try {
                fetchNow(cfg, ignoreEtag = true)
                ok = true
            } catch (e: Exception) {
                Log.w(TAG, "主动刷新家庭看板失败: ${e.message}")
            }
            onDone?.let { cb -> main.post { cb(ok) } }
        }
    }

    /** 电视端遥控器勾选/撤销待办：调远端 /api/todos/<id>/toggle，成功即更新本地缓存并广播 */
    fun toggleTodoAsync(todoId: String, onDone: (Boolean, Boolean) -> Unit) {
        val cfg = Extras.familyBoard()
        if (!cfg.isConfigured || todoId.isBlank()) {
            main.post { onDone(false, false) }
            return
        }
        worker.execute {
            var ok = false
            var newDone = false
            var conn: HttpURLConnection? = null
            try {
                val base = FamilyBoardMath.normalizeUrl(cfg.url)
                conn = (URL("$base/api/todos/$todoId/toggle").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer ${cfg.token}")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val obj = JSONObject(body)
                    val todoObj = obj.optJSONObject("todo")
                    if (todoObj != null) {
                        newDone = todoObj.optBoolean("done", false)
                        val updatedMs = todoObj.optLong("updatedAtMs", System.currentTimeMillis())
                        synchronized(lock) {
                            val nextTodos = snapshot.todos.map { t ->
                                if (t.id == todoId) t.copy(done = newDone, updatedAtMs = updatedMs) else t
                            }
                            snapshot = snapshot.copy(todos = nextTodos, syncedAtMs = System.currentTimeMillis())
                            lastEtag = ""
                            saveLocalLocked(snapshot)
                        }
                        notifyListeners(snapshot)
                        ok = true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "切换待办状态失败: ${e.message}")
            } finally {
                conn?.disconnect()
            }
            main.post { onDone(ok, newDone) }
        }
    }

    /** 电视端用 6 位配对码换取长期设备 Token（POST /api/auth/claim） */
    fun claimPairingCodeAsync(
        rawUrl: String,
        code: String,
        onDone: (token: String?, err: String?) -> Unit
    ) {
        val base = FamilyBoardMath.normalizeUrl(rawUrl)
        val cleanCode = code.trim()
        if (base.isBlank() || cleanCode.isBlank()) {
            main.post { onDone(null, "invalid_input") }
            return
        }
        worker.execute {
            var token: String? = null
            var err: String? = null
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$base/api/auth/claim").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val reqBody = JSONObject().put("code", cleanCode).toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(reqBody) }
                val http = conn.responseCode
                val stream = if (http in 200..299) conn.inputStream else conn.errorStream
                val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val obj = runCatching { JSONObject(raw) }.getOrNull()
                if (http in 200..299) {
                    val tok = obj?.optString("token", "").orEmpty().trim()
                    if (tok.isNotBlank()) token = tok else err = "empty_token"
                } else {
                    err = obj?.optString("error", "").orEmpty().ifBlank { "HTTP $http" }
                }
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            } finally {
                conn?.disconnect()
            }
            main.post { onDone(token, err) }
        }
    }

    private fun fetchNow(cfg: FamilyBoardMath.Config, ignoreEtag: Boolean = false) {
        val base = FamilyBoardMath.normalizeUrl(cfg.url)
        if (base.isBlank()) return
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$base/api/board").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer ${cfg.token}")
                val et = lastEtag
                if (!ignoreEtag && et.isNotBlank()) {
                    setRequestProperty("If-None-Match", et)
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                failStreak = 0
                lastFetchAt = System.currentTimeMillis()
                return
            }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val next = decode(raw, System.currentTimeMillis())
            val etag = conn.getHeaderField("ETag")?.trim().orEmpty()
            synchronized(lock) {
                snapshot = next
                lastEtag = etag
                failStreak = 0
                lastFetchAt = System.currentTimeMillis()
                saveLocalLocked(next)
            }
            notifyListeners(next)
        } finally {
            conn?.disconnect()
        }
    }

    private fun notifyListeners(snap: FamilyBoardMath.BoardSnapshot) {
        main.post {
            listeners.forEach { l ->
                try {
                    l.onBoardUpdated(snap)
                } catch (_: Exception) {}
            }
        }
    }

    private fun loadLocalLocked(f: File): FamilyBoardMath.BoardSnapshot {
        if (!f.exists() || f.length() <= 0L) return FamilyBoardMath.BoardSnapshot()
        return try {
            decode(f.readText(Charsets.UTF_8), f.lastModified())
        } catch (e: Exception) {
            Log.w(TAG, "读取本地 family_board.json 失败: ${e.message}")
            FamilyBoardMath.BoardSnapshot()
        }
    }

    private fun saveLocalLocked(snap: FamilyBoardMath.BoardSnapshot) {
        val f = localFile ?: return
        try {
            val tmp = File(f.parentFile, "$LOCAL_FILE.tmp")
            val text = encode(snap)
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "写入本地 family_board.json 失败: ${e.message}")
        }
    }

    private fun encode(snap: FamilyBoardMath.BoardSnapshot): String {
        val root = JSONObject()
        root.put("version", snap.version)
        root.put("syncedAtMs", snap.syncedAtMs)
        val nArr = JSONArray()
        for (n in snap.notices) {
            nArr.put(
                JSONObject()
                    .put("id", n.id)
                    .put("content", n.content)
                    .put("author", n.author)
                    .put("pinned", n.pinned)
                    .put("expireAtMs", n.expireAtMs)
                    .put("createdAtMs", n.createdAtMs)
                    .put("updatedAtMs", n.updatedAtMs)
            )
        }
        root.put("notices", nArr)
        val tArr = JSONArray()
        for (t in snap.todos) {
            tArr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("author", t.author)
                    .put("done", t.done)
                    .put("createdAtMs", t.createdAtMs)
                    .put("updatedAtMs", t.updatedAtMs)
            )
        }
        root.put("todos", tArr)
        return root.toString()
    }

    private fun decode(raw: String, fallbackSyncMs: Long): FamilyBoardMath.BoardSnapshot {
        if (raw.isBlank()) return FamilyBoardMath.BoardSnapshot()
        val root = JSONObject(raw)
        val nArr = root.optJSONArray("notices")
        val notices = ArrayList<FamilyBoardMath.Notice>(nArr?.length() ?: 0)
        if (nArr != null) {
            for (i in 0 until nArr.length()) {
                val o = nArr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                val content = o.optString("content", "").trim()
                if (id.isNotEmpty() && content.isNotEmpty()) {
                    notices.add(
                        FamilyBoardMath.Notice(
                            id = id,
                            content = content,
                            author = o.optString("author", "").trim(),
                            pinned = o.optBoolean("pinned", false),
                            expireAtMs = o.optLong("expireAtMs", 0L),
                            createdAtMs = o.optLong("createdAtMs", 0L),
                            updatedAtMs = o.optLong("updatedAtMs", 0L)
                        )
                    )
                }
            }
        }
        val tArr = root.optJSONArray("todos")
        val todos = ArrayList<FamilyBoardMath.Todo>(tArr?.length() ?: 0)
        if (tArr != null) {
            for (i in 0 until tArr.length()) {
                val o = tArr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                val title = o.optString("title", "").trim()
                if (id.isNotEmpty() && title.isNotEmpty()) {
                    todos.add(
                        FamilyBoardMath.Todo(
                            id = id,
                            title = title,
                            author = o.optString("author", "").trim(),
                            done = o.optBoolean("done", false),
                            createdAtMs = o.optLong("createdAtMs", 0L),
                            updatedAtMs = o.optLong("updatedAtMs", 0L)
                        )
                    )
                }
            }
        }
        return FamilyBoardMath.BoardSnapshot(
            version = root.optInt("version", 0),
            notices = notices,
            todos = todos,
            syncedAtMs = root.optLong("syncedAtMs", fallbackSyncMs)
        )
    }
}
