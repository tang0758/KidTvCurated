package com.family.curated.data

import java.util.Locale

/**
 * Pure JVM logic for multi-audio-track classification, labeling, preference tokens, and selection.
 * Zero android.* / org.json.* dependencies and zero CJK literals so it passes check_strings.py
 * and can be tested directly on JVM.
 */
object AudioTrackMath {

    enum class LangKind(val code: String) {
        MANDARIN("zh-cmn"),
        CANTONESE("zh-yue"),
        CHINESE("zh"),
        ENGLISH("en"),
        JAPANESE("ja"),
        KOREAN("ko"),
        FRENCH("fr"),
        SPANISH("es"),
        GERMAN("de"),
        OTHER("other"),
        UNKNOWN("und")
    }

    data class TrackMeta(
        val index: Int,
        val language: String?,
        val rawLabel: String?,
        val selected: Boolean = false
    )

    private val GENERIC_LABEL_REGEX = Regex(
        "^(und|unknown|audio|track|sound|stereo|mono|surround|aac|ac3|eac3|mp3|pcm|dts|dolby|default|main)(\\s*[-_#:]?\\s*\\d+)?$",
        RegexOption.IGNORE_CASE
    )

    /** Derive a stable series/folder key from a NAS video path so audio preference persists across episodes. */
    fun seriesKey(filePath: String): String {
        val norm = filePath.replace('\\', '/').trim().trimStart('/')
        if (norm.isEmpty()) return ""
        val slash = norm.lastIndexOf('/')
        return if (slash > 0) norm.substring(0, slash) else norm
    }

    /** Normalize BCP-47 / ISO-639 language codes and English label hints into a canonical [LangKind]. */
    fun classifyLanguage(language: String?, rawLabel: String?): LangKind {
        val lang = (language ?: "").trim().lowercase(Locale.US).replace('_', '-')
        val label = (rawLabel ?: "").trim().lowercase(Locale.US)

        // Explicit Cantonese check first
        if (lang == "yue" || lang.startsWith("yue-") || lang == "zh-hk" || lang == "zh-yue" ||
            label.contains("cantonese") || label.contains("yue")
        ) {
            return LangKind.CANTONESE
        }
        // Explicit Mandarin check
        if (lang == "cmn" || lang.startsWith("cmn-") || lang == "zh-cn" || lang == "zh-hans" ||
            label.contains("mandarin") || label.contains("putonghua")
        ) {
            return LangKind.MANDARIN
        }
        // General Chinese
        if (lang == "zh" || lang.startsWith("zh-") || lang == "zho" || lang == "chi" ||
            label.contains("chinese") || label.contains("chs") || label.contains("cht")
        ) {
            return LangKind.CHINESE
        }
        if (lang == "en" || lang.startsWith("en-") || lang == "eng" || label.contains("english")) {
            return LangKind.ENGLISH
        }
        if (lang == "ja" || lang.startsWith("ja-") || lang == "jpn" || label.contains("japanese")) {
            return LangKind.JAPANESE
        }
        if (lang == "ko" || lang.startsWith("ko-") || lang == "kor" || label.contains("korean")) {
            return LangKind.KOREAN
        }
        if (lang == "fr" || lang.startsWith("fr-") || lang == "fra" || lang == "fre" || label.contains("french")) {
            return LangKind.FRENCH
        }
        if (lang == "es" || lang.startsWith("es-") || lang == "spa" || label.contains("spanish")) {
            return LangKind.SPANISH
        }
        if (lang == "de" || lang.startsWith("de-") || lang == "deu" || lang == "ger" || label.contains("german")) {
            return LangKind.GERMAN
        }
        if (lang.isNotEmpty() && lang != "und" && lang != "unknown" && lang != "zxx") {
            return LangKind.OTHER
        }
        return LangKind.UNKNOWN
    }

    /**
     * Decide whether the container's embedded track title ([rawLabel]) is concise and meaningful
     * (e.g., "国语", "英语", "粤语", "English") rather than generic metadata like "Audio 1" / "Stereo".
     */
    fun usableRawLabel(rawLabel: String?): String? {
        val cleaned = (rawLabel ?: "").trim()
        if (cleaned.isEmpty() || cleaned.length > 14) return null
        if (GENERIC_LABEL_REGEX.matches(cleaned)) return null
        return cleaned
    }

    /**
     * Build display labels for all audio tracks using caller-supplied localized names for [LangKind]
     * and fallback prefix (e.g., "Track"). Deduplicates identical labels by appending " 1", " 2", ...
     */
    fun buildDisplayLabels(
        tracks: List<TrackMeta>,
        langNameOf: (LangKind, String?) -> String?,
        fallbackPrefix: String
    ): List<String> {
        val baseLabels = tracks.mapIndexed { idx, t ->
            val raw = usableRawLabel(t.rawLabel)
            if (raw != null) {
                raw
            } else {
                val kind = classifyLanguage(t.language, t.rawLabel)
                langNameOf(kind, t.language?.trim()?.takeIf { it.isNotEmpty() && it != "und" })
                    ?: "$fallbackPrefix ${idx + 1}"
            }
        }
        val counts = HashMap<String, Int>()
        baseLabels.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        val seen = HashMap<String, Int>()
        return baseLabels.map { lbl ->
            if ((counts[lbl] ?: 0) > 1) {
                val n = (seen[lbl] ?: 0) + 1
                seen[lbl] = n
                "$lbl $n"
            } else {
                lbl
            }
        }
    }

    /** Encode a track choice into a compact preference token saved per series. */
    fun preferenceToken(track: TrackMeta): String {
        val kind = classifyLanguage(track.language, track.rawLabel)
        if (kind != LangKind.UNKNOWN && kind != LangKind.OTHER) {
            return "lang:${kind.code}"
        }
        val raw = usableRawLabel(track.rawLabel)
        if (raw != null) {
            return "lbl:${raw.lowercase(Locale.US)}"
        }
        return "idx:${track.index}"
    }

    /**
     * Find the best matching track index in [tracks] for a saved [prefToken].
     * Returns -1 if no match is found.
     */
    fun findPreferredIndex(tracks: List<TrackMeta>, prefToken: String?): Int {
        val token = (prefToken ?: "").trim()
        if (token.isEmpty() || tracks.isEmpty()) return -1
        return when {
            token.startsWith("lang:") -> {
                val targetCode = token.removePrefix("lang:")
                val exact = tracks.indexOfFirst {
                    classifyLanguage(it.language, it.rawLabel).code == targetCode
                }
                if (exact >= 0) return exact
                // Allow MANDARIN <-> CHINESE soft match when one episode tags "zh" and another "zh-cn"
                if (targetCode == LangKind.MANDARIN.code || targetCode == LangKind.CHINESE.code) {
                    tracks.indexOfFirst {
                        val k = classifyLanguage(it.language, it.rawLabel)
                        k == LangKind.MANDARIN || k == LangKind.CHINESE
                    }
                } else {
                    -1
                }
            }
            token.startsWith("lbl:") -> {
                val targetLbl = token.removePrefix("lbl:")
                tracks.indexOfFirst {
                    usableRawLabel(it.rawLabel)?.lowercase(Locale.US) == targetLbl
                }
            }
            token.startsWith("idx:") -> {
                val idx = token.removePrefix("idx:").toIntOrNull() ?: return -1
                if (idx in tracks.indices) idx else -1
            }
            else -> -1
        }
    }

    fun nextTrackIndex(currentIndex: Int, totalCount: Int): Int {
        if (totalCount <= 0) return 0
        if (currentIndex !in 0 until totalCount) return 0
        return (currentIndex + 1) % totalCount
    }
}
