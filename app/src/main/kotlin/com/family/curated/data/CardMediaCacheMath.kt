package com.family.curated.data

/**
 * Pure JVM logic for card audio/image disk cache metadata & JSON-version-driven revalidation.
 * Zero android.* / org.json.* dependencies so it can be unit tested directly on JVM.
 */
object CardMediaCacheMath {

    data class Meta(
        val size: Long,
        val mtimeMs: Long,
        val epoch: Long
    )

    fun parseMeta(raw: String?): Meta? {
        if (raw.isNullOrBlank()) return null
        var size = -1L
        var mtime = -1L
        var epoch = -1L
        for (line in raw.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val k = line.substring(0, eq).trim()
            val v = line.substring(eq + 1).trim().toLongOrNull() ?: continue
            when (k) {
                "size" -> size = v
                "mtime" -> mtime = v
                "epoch" -> epoch = v
            }
        }
        if (size <= 0L || mtime <= 0L || epoch <= 0L) return null
        return Meta(size = size, mtimeMs = mtime, epoch = epoch)
    }

    fun formatMeta(meta: Meta): String =
        "size=${meta.size}\nmtime=${meta.mtimeMs}\nepoch=${meta.epoch}\n"

    /**
     * Whether a cached file should be checked against NAS right now.
     * - Missing/corrupt meta (e.g., legacy cache before this version) -> revalidate once.
     * - Cached under an older JSON epoch ([meta.epoch] < [currentEpoch]) -> revalidate once.
     * - Same epoch -> 0ms local hit without touching NAS (persists across TV reboots).
     */
    fun needsRevalidate(meta: Meta?, currentEpoch: Long): Boolean {
        if (meta == null) return true
        if (meta.size <= 0L || meta.mtimeMs <= 0L || meta.epoch <= 0L) return true
        return meta.epoch < currentEpoch
    }

    /**
     * Whether the remote NAS file differs from the locally cached version.
     */
    fun isRemoteChanged(cached: Meta?, remoteSize: Long, remoteMtimeMs: Long): Boolean {
        if (remoteSize <= 0L) return false
        if (cached == null) return true
        return cached.size != remoteSize || cached.mtimeMs != remoteMtimeMs
    }

    /**
     * Resolve candidate SMB shares and relative path for a card media path.
     * Supports:
     *  - "smb:data:curated/audio/a.mp3" -> ([data], "curated/audio/a.mp3")
     *  - "data:data-sync/learning/audio/p.mp3" -> ([data], "data-sync/learning/audio/p.mp3")
     *  - "curated/learning/audio/w.mp3" -> ([dataShare, primaryShare, fallbackShare], "curated/learning/audio/w.mp3")
     *  - "art/foo.jpg" -> ([primaryShare, dataShare, fallbackShare], "art/foo.jpg")
     */
    fun resolveSharesAndPath(
        rawPath: String,
        primaryShare: String,
        dataShare: String,
        fallbackShare: String = ""
    ): Pair<List<String>, String> {
        val cleaned = rawPath.removePrefix("smb:").trim()
        val colon = cleaned.indexOf(':')
        if (colon > 0) {
            val explicit = cleaned.substring(0, colon).trim()
            val rel = cleaned.substring(colon + 1).trimStart('/')
            val sh = explicit.ifBlank { dataShare.ifBlank { primaryShare } }
            return listOf(sh).filter { it.isNotBlank() } to rel
        }
        val rel = cleaned.trimStart('/')
        val candidates = if (rel.startsWith("curated/") || rel.startsWith("data-sync/")) {
            listOf(dataShare, primaryShare, fallbackShare)
        } else {
            listOf(primaryShare, dataShare, fallbackShare)
        }
        return candidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct() to rel
    }
}
