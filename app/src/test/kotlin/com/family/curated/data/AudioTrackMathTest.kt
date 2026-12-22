package com.family.curated.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioTrackMathTest {

    @Test
    fun `seriesKey groups episodes in same folder and handles root files`() {
        assertEquals("kids/peppa", AudioTrackMath.seriesKey("kids/peppa/ep01.mkv"))
        assertEquals("kids/peppa", AudioTrackMath.seriesKey("/kids/peppa/ep02.mp4"))
        assertEquals("kids/peppa", AudioTrackMath.seriesKey("kids\\peppa\\ep03.mkv"))
        assertEquals("movie.mkv", AudioTrackMath.seriesKey("movie.mkv"))
        assertEquals("", AudioTrackMath.seriesKey("   "))
    }

    @Test
    fun `classifyLanguage recognizes Chinese, Cantonese, English, Japanese and fallback`() {
        assertEquals(AudioTrackMath.LangKind.MANDARIN, AudioTrackMath.classifyLanguage("zh-CN", null))
        assertEquals(AudioTrackMath.LangKind.CANTONESE, AudioTrackMath.classifyLanguage("yue", null))
        assertEquals(AudioTrackMath.LangKind.CANTONESE, AudioTrackMath.classifyLanguage("zh-HK", null))
        assertEquals(AudioTrackMath.LangKind.CHINESE, AudioTrackMath.classifyLanguage("chi", null))
        assertEquals(AudioTrackMath.LangKind.ENGLISH, AudioTrackMath.classifyLanguage("eng", null))
        assertEquals(AudioTrackMath.LangKind.ENGLISH, AudioTrackMath.classifyLanguage("und", "English 5.1"))
        assertEquals(AudioTrackMath.LangKind.JAPANESE, AudioTrackMath.classifyLanguage("jpn", null))
        assertEquals(AudioTrackMath.LangKind.UNKNOWN, AudioTrackMath.classifyLanguage("und", "Audio 1"))
    }

    @Test
    fun `usableRawLabel keeps meaningful short titles and rejects generic metadata`() {
        assertEquals("国语", AudioTrackMath.usableRawLabel("国语"))
        assertEquals("英语配音", AudioTrackMath.usableRawLabel(" 英语配音 "))
        assertNull(AudioTrackMath.usableRawLabel("Audio 1"))
        assertNull(AudioTrackMath.usableRawLabel("Track 2"))
        assertNull(AudioTrackMath.usableRawLabel("Stereo"))
        assertNull(AudioTrackMath.usableRawLabel("und"))
        assertNull(AudioTrackMath.usableRawLabel("Very Long Technical Codec Description 5.1 AAC"))
    }

    @Test
    fun `buildDisplayLabels formats bilingual tracks and disambiguates duplicates`() {
        val langMap: (AudioTrackMath.LangKind, String?) -> String? = { k, code ->
            when (k) {
                AudioTrackMath.LangKind.MANDARIN -> "国语"
                AudioTrackMath.LangKind.CHINESE -> "中文"
                AudioTrackMath.LangKind.ENGLISH -> "英语"
                AudioTrackMath.LangKind.OTHER -> code?.uppercase()
                else -> null
            }
        }
        val bilingual = listOf(
            AudioTrackMath.TrackMeta(0, "zh-CN", null, selected = true),
            AudioTrackMath.TrackMeta(1, "en", null, selected = false)
        )
        assertEquals(
            listOf("国语", "英语"),
            AudioTrackMath.buildDisplayLabels(bilingual, langMap, "音轨")
        )

        val duplicateChinese = listOf(
            AudioTrackMath.TrackMeta(0, "chi", "Audio 1", selected = true),
            AudioTrackMath.TrackMeta(1, "zh", "Stereo", selected = false)
        )
        assertEquals(
            listOf("中文 1", "中文 2"),
            AudioTrackMath.buildDisplayLabels(duplicateChinese, langMap, "音轨")
        )

        val untagged = listOf(
            AudioTrackMath.TrackMeta(0, "und", null),
            AudioTrackMath.TrackMeta(1, null, "Track 2")
        )
        assertEquals(
            listOf("音轨 1", "音轨 2"),
            AudioTrackMath.buildDisplayLabels(untagged, langMap, "音轨")
        )
    }

    @Test
    fun `preferenceToken and findPreferredIndex match across episodes with soft Chinese matching`() {
        val ep1Tracks = listOf(
            AudioTrackMath.TrackMeta(0, "zh-CN", null),
            AudioTrackMath.TrackMeta(1, "eng", null)
        )
        val enPref = AudioTrackMath.preferenceToken(ep1Tracks[1])
        assertEquals("lang:en", enPref)

        val zhPref = AudioTrackMath.preferenceToken(ep1Tracks[0])
        assertEquals("lang:zh-cmn", zhPref)

        // Episode 2 uses "en-US" and "chi" instead of "eng" and "zh-CN"
        val ep2Tracks = listOf(
            AudioTrackMath.TrackMeta(0, "en-US", null),
            AudioTrackMath.TrackMeta(1, "chi", null)
        )
        assertEquals(0, AudioTrackMath.findPreferredIndex(ep2Tracks, enPref))
        assertEquals(1, AudioTrackMath.findPreferredIndex(ep2Tracks, zhPref))

        // Untagged fallback by index
        val untagged = listOf(
            AudioTrackMath.TrackMeta(0, "und", null),
            AudioTrackMath.TrackMeta(1, "und", null)
        )
        val idxPref = AudioTrackMath.preferenceToken(untagged[1])
        assertEquals("idx:1", idxPref)
        assertEquals(1, AudioTrackMath.findPreferredIndex(untagged, idxPref))
        assertEquals(-1, AudioTrackMath.findPreferredIndex(untagged.take(1), idxPref))
    }

    @Test
    fun `nextTrackIndex wraps around safely`() {
        assertEquals(1, AudioTrackMath.nextTrackIndex(0, 2))
        assertEquals(0, AudioTrackMath.nextTrackIndex(1, 2))
        assertEquals(0, AudioTrackMath.nextTrackIndex(-1, 3))
        assertEquals(0, AudioTrackMath.nextTrackIndex(0, 0))
    }
}
