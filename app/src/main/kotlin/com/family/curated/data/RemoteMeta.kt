package com.family.curated.data

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 方案 B + C 轻量指纹预检客户端：
 *  1. 优先请求 8765 HTTP 内存接口 `/api/meta`（纯内存返回 ~200B，0 磁盘 / 0 SMB I/O）；
 *  2. HTTP 不可达时在冷却窗口内直接降级 SMB `curated/meta.json`；
 *  3. 同一节拍内（`PlaylistSync` + `RemoteControl`）共享 4 秒短缓存，避免重复请求。
 */
object RemoteMeta {

    private const val TAG = "RemoteMeta"
    private const val HTTP_TIMEOUT_MS = 1_200
    private const val SMB_TIMEOUT_MS = 8_000L
    private const val HTTP_FAIL_COOLDOWN_MS = 120_000L
    private const val SHARED_CACHE_MS = 4_000L

    private val lock = Any()
    @Volatile private var cachedManifest: MetaMath.Manifest? = null
    @Volatile private var cachedAtMs: Long = 0L
    @Volatile private var httpDownUntilMs: Long = 0L

    fun invalidate() {
        synchronized(lock) {
            cachedManifest = null
            cachedAtMs = 0L
        }
    }

    fun fetch(cfg: NasConfig, share: String, allowCache: Boolean = true): MetaMath.Manifest? {
        val now = System.currentTimeMillis()
        if (allowCache) {
            val snap = cachedManifest
            if (snap != null && now - cachedAtMs in 0 until SHARED_CACHE_MS) {
                return snap
            }
        }

        // 1. 方案 C：优先走 8765 内存接口（0 NAS 磁盘 / SMB 唤醒）
        if (now >= httpDownUntilMs && cfg.host.isNotBlank() && cfg.gatewayPort > 0) {
            val fromHttp = fetchHttp(cfg)
            if (fromHttp != null) {
                synchronized(lock) {
                    cachedManifest = fromHttp
                    cachedAtMs = System.currentTimeMillis()
                }
                return fromHttp
            }
            httpDownUntilMs = System.currentTimeMillis() + HTTP_FAIL_COOLDOWN_MS
        }

        // 2. 方案 B：降级读 SMB ~250 字节 meta.json
        val fromSmb = fetchSmb(cfg, share)
        if (fromSmb != null) {
            synchronized(lock) {
                cachedManifest = fromSmb
                cachedAtMs = System.currentTimeMillis()
            }
        }
        return fromSmb
    }

    private fun fetchHttp(cfg: NasConfig): MetaMath.Manifest? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://${cfg.host}:${cfg.gatewayPort}/api/meta")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                requestMethod = "GET"
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parse(body)
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun fetchSmb(cfg: NasConfig, share: String): MetaMath.Manifest? {
        return try {
            val path = MetaMath.metaPath(Store.playlistPath)
            val bytes = Smb.readAllIsolated(cfg, share, path, SMB_TIMEOUT_MS)
            parse(bytes.toString(Charsets.UTF_8).trimStart('\uFEFF'))
        } catch (_: Exception) {
            null
        }
    }

    internal fun parse(raw: String): MetaMath.Manifest? {
        if (raw.isBlank()) return null
        return try {
            val o = JSONObject(raw)
            if (o.has("ok") && !o.optBoolean("ok", true)) return null
            val schema = o.optInt("schema", 1)
            if (schema != 1) return null
            MetaMath.Manifest(
                schema = schema,
                updatedAtMs = o.optLong("updatedAt", 0L),
                tv = parseEntry(o.optJSONObject("tv")),
                learning = parseEntry(o.optJSONObject("learning")),
                control = parseEntry(o.optJSONObject("control")),
                autoDirs = parseAutoDirs(o.optJSONObject("autoDirs"))
            )
        } catch (e: Exception) {
            Log.w(TAG, "meta.json 解析失败（将降级全量读取）: ${e.message}")
            null
        }
    }

    private fun parseAutoDirs(o: JSONObject?): Map<String, MetaMath.AutoDirEntry> {
        if (o == null || o.length() == 0) return emptyMap()
        val out = LinkedHashMap<String, MetaMath.AutoDirEntry>()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val item = o.optJSONObject(k) ?: continue
            val sha = item.optString("sha256", "").trim()
            val cnt = item.optInt("count", 0)
            if (sha.isNotBlank()) {
                out[k] = MetaMath.AutoDirEntry(count = cnt, sha256 = sha)
            }
        }
        return out
    }

    private fun parseEntry(o: JSONObject?): MetaMath.Entry? {
        if (o == null) return null
        return MetaMath.Entry(
            ver = o.optString("ver", "").trim(),
            sha256 = o.optString("sha256", "").trim(),
            bytes = o.optLong("bytes", 0L),
            updatedAt = o.optString("updatedAt", "").trim()
        )
    }

    /** 电视设置页直接回写 tv.json 后，顺手更新 SMB meta.json 的 tv 节点 */
    fun updateTvMetaBestEffort(
        cfg: NasConfig,
        share: String,
        playlistPath: String,
        tvText: String
    ) {
        try {
            val mpath = MetaMath.metaPath(playlistPath)
            val root = try {
                val old = Smb.readAllIsolated(cfg, share, mpath, 6_000L)
                    .toString(Charsets.UTF_8).trimStart('\uFEFF')
                JSONObject(old)
            } catch (_: Exception) {
                JSONObject()
            }
            val clean = tvText.trimStart('\uFEFF')
            val ver = runCatching { JSONObject(clean).optString("configVersion", "").trim() }
                .getOrDefault("")
            val tvObj = JSONObject()
                .put("ver", ver)
                .put("sha256", TvAck.textSha256(clean))
                .put("bytes", clean.toByteArray(Charsets.UTF_8).size)
            root.put("schema", 1)
            root.put("updatedAt", System.currentTimeMillis())
            root.put("tv", tvObj)
            Smb.writeIsolated(cfg, share, mpath, (root.toString() + "\n").toByteArray(Charsets.UTF_8), 10_000L)
            invalidate()
        } catch (_: Exception) {
        }
    }
}
