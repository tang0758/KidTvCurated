package com.family.curated

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.family.curated.data.CardMastery
import com.family.curated.data.CardType
import com.family.curated.data.ClockGuard
import com.family.curated.data.DailyLogStore
import com.family.curated.data.Extras
import com.family.curated.data.KioskKeys
import com.family.curated.data.LearningCard
import com.family.curated.data.LearningLibrary
import com.family.curated.data.LearningMath
import com.family.curated.data.MediaGateway
import com.family.curated.data.RemoteCommand
import com.family.curated.data.Smb
import com.family.curated.data.StateBackup
import com.family.curated.data.Store
import com.family.curated.data.WordCheckInMath
import com.family.curated.databinding.ActivityPoemCheckinBinding
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 每日古诗打卡专版页（RQ-012）：
 *  - 每天 1 首古诗，沿用改良艾宾浩斯节奏（2-4-7 天返场，满 4 次不再显示）；
 *  - 左侧大字分行诗句 + 朝代作者 + 赏析，右侧常显意境配图；
 *  - 底部提供「🔊 朗读 / 📖 听故事 / 💗 会背了 / 💔 还要练」，右上角「🉐 不再显示」；
 *  - 严守规则：本页绝不启动 WatchClock，不计入看片时长账本。
 */
class PoemCheckInActivity : AppCompatActivity() {

    private lateinit var b: ActivityPoemCheckinBinding
    private val ioPool = Executors.newSingleThreadExecutor()

    private var currentPoem: LearningCard? = null
    private var isExtraPractice = false

    private var mediaPlayer: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Extras.init(this)
        DailyLogStore.init(this)
        b = ActivityPoemCheckinBinding.inflate(layoutInflater)
        setContentView(b.root)

        initTts()

        b.btnPoemRead.setOnClickListener { currentPoem?.let { playAudioOrTts(it.audio, buildSpeakText(it)) } }
        b.btnPoemStory.setOnClickListener { playStory() }
        b.btnPoemKnow.setOnClickListener { answerCurrent(WordCheckInMath.Action.KNOW) }
        b.btnPoemUnknown.setOnClickListener { answerCurrent(WordCheckInMath.Action.UNKNOWN) }
        b.btnPoemGraduate.setOnClickListener { confirmGraduate() }
        b.btnPoemSummaryDone.setOnClickListener { finish() }
        b.btnPoemSummaryMore.setOnClickListener { loadNextExtraPoem() }

        listOf(
            b.btnPoemRead, b.btnPoemStory, b.btnPoemKnow, b.btnPoemUnknown,
            b.btnPoemGraduate, b.btnPoemSummaryDone, b.btnPoemSummaryMore
        ).forEach { btn ->
            btn.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.035f else 1f).scaleY(if (has) 1.035f else 1f)
                    .setDuration(100).start()
            }
        }

        loadTodayPoem()
        if (currentPoem == null) {
            Extras.markPoemCheckIn(ClockGuard.now())
            DailyLogStore.recordPoemDone(ClockGuard.day())
            Toast.makeText(this, getString(R.string.poem_empty_toast), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        showCurrentPoem()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.CHINA) ?: TextToSpeech.LANG_MISSING_DATA
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    private fun loadTodayPoem() {
        val dayKey = ClockGuard.day()
        val allPoems = LearningLibrary.loadPoemCards(Extras.learning())
        val ids = Extras.ensureTodayPoemQueue(allPoems, WordCheckInMath.DEFAULT_DAILY_POEM_COUNT, dayKey)
        val byId = allPoems.associateBy { LearningMath.cardId(it) }
        val resolved = ids.mapNotNull { byId[it] }
        val answered = Extras.poemAnswered(dayKey)
        val unanswered = resolved.firstOrNull { LearningMath.cardId(it) !in answered }
        if (unanswered != null) {
            isExtraPractice = false
            currentPoem = unanswered
        } else {
            isExtraPractice = true
            val fresh = WordCheckInMath.pickDailyWords(
                allPoems, Extras.allWordMemories(), dayKey,
                WordCheckInMath.DEFAULT_DAILY_POEM_COUNT,
                seed = System.currentTimeMillis(),
                targetType = CardType.POEM
            )
            currentPoem = fresh.firstOrNull() ?: resolved.firstOrNull()
        }
    }

    private fun loadNextExtraPoem() {
        val dayKey = ClockGuard.day()
        val allPoems = LearningLibrary.loadPoemCards(Extras.learning())
        val prevId = currentPoem?.let { LearningMath.cardId(it) }
        val fresh = WordCheckInMath.pickDailyWords(
            allPoems, Extras.allWordMemories(), dayKey,
            count = 2,
            seed = System.currentTimeMillis(),
            targetType = CardType.POEM
        )
        val next = fresh.firstOrNull { LearningMath.cardId(it) != prevId } ?: fresh.firstOrNull()
        if (next == null) {
            finish()
            return
        }
        isExtraPractice = true
        currentPoem = next
        b.summaryCard.visibility = View.GONE
        b.studyContainer.visibility = View.VISIBLE
        showCurrentPoem()
    }

    private fun showCurrentPoem() {
        val card = currentPoem ?: return
        val cid = LearningMath.cardId(card)
        val mem = Extras.wordMemory(cid)

        b.tvPoemModeBadge.text = getString(
            if (isExtraPractice) R.string.poem_mode_extra else R.string.poem_mode_today
        )
        b.tvPoemStage.text = when {
            mem.isGraduated -> getString(R.string.word_stage_graduated)
            mem.mastery == CardMastery.LEARNING -> getString(R.string.poem_stage_learning)
            mem.stage > 0 -> getString(R.string.poem_stage_review, mem.stage)
            else -> getString(R.string.poem_stage_new)
        }

        b.tvPoemTitle.text = card.title
        b.tvPoemAuthor.text = card.sub
        b.tvPoemAuthor.visibility = if (card.sub.isBlank()) View.GONE else View.VISIBLE

        val splitLines = LearningMath.splitPoemLines(card.lines)
        b.tvPoemLines.text = splitLines.joinToString("\n")
        val (lineSp, spacingDp) = when {
            splitLines.size <= 4 -> 26f to 5f
            splitLines.size <= 6 -> 22f to 4f
            else -> 18f to 2f
        }
        b.tvPoemLines.setTextSize(TypedValue.COMPLEX_UNIT_SP, lineSp)
        b.tvPoemLines.setLineSpacing(
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, spacingDp, resources.displayMetrics),
            1f
        )

        b.tvPoemNote.maxLines = if (splitLines.size >= 7) 1 else 2
        b.tvPoemNote.text = card.note
        b.tvPoemNote.visibility = if (card.note.isBlank()) View.GONE else View.VISIBLE

        val hasStory = !card.storyAudio.isNullOrBlank()
        b.btnPoemStory.alpha = if (hasStory) 1f else 0.5f

        // 常显意境配图
        b.ivPoemImage.setImageDrawable(null)
        val imgPath = card.image?.trim().orEmpty()
        if (imgPath.isBlank()) {
            b.tvPoemNoImage.visibility = View.VISIBLE
        } else {
            b.tvPoemNoImage.visibility = View.GONE
            ioPool.execute {
                val bmp = loadBitmap(imgPath)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (currentPoem?.let { LearningMath.cardId(it) } != cid) return@runOnUiThread
                    if (bmp != null) {
                        b.ivPoemImage.setImageBitmap(bmp)
                        b.tvPoemNoImage.visibility = View.GONE
                    } else {
                        b.ivPoemImage.setImageDrawable(null)
                        b.tvPoemNoImage.visibility = View.VISIBLE
                    }
                }
            }
        }

        // 默认焦点在「🔊 朗读」，防止误触跳题；并自动朗读一遍
        b.btnPoemRead.post { b.btnPoemRead.requestFocus() }
        playAudioOrTts(card.audio, buildSpeakText(card))
    }

    private fun buildSpeakText(card: LearningCard): String =
        buildString {
            append(card.title)
            if (card.sub.isNotBlank()) append("，").append(card.sub)
            if (card.lines.isNotEmpty()) append("。").append(card.lines.joinToString("，"))
        }

    private fun playStory() {
        val card = currentPoem ?: return
        val story = card.storyAudio?.trim().orEmpty()
        if (story.isBlank()) {
            Toast.makeText(this, getString(R.string.poem_no_story), Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, getString(R.string.lock_playing_story), Toast.LENGTH_SHORT).show()
        playAudioOrTts(story, "")
    }

    private fun confirmGraduate() {
        val card = currentPoem ?: return
        val dlg = AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle(getString(R.string.poem_graduate_confirm_title, card.title))
            .setMessage(getString(R.string.poem_graduate_confirm_msg))
            .setPositiveButton(getString(R.string.word_graduate_confirm_ok)) { _, _ ->
                answerCurrent(WordCheckInMath.Action.GRADUATE)
            }
            .setNegativeButton(getString(R.string.word_graduate_confirm_cancel), null)
            .create()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun answerCurrent(action: WordCheckInMath.Action) {
        val card = currentPoem ?: return
        val cid = LearningMath.cardId(card)
        val now = ClockGuard.now()
        val dayKey = ClockGuard.day(now)

        Extras.recordWordMemory(cid, action, dayKey)
        Extras.markPoemAnswered(cid, dayKey)
        Extras.markPoemCheckIn(now)
        DailyLogStore.recordPoemAnswer(dayKey, cid, card.title, action)
        DailyLogStore.recordPoemDone(dayKey)
        StateBackup.exportAsync("poem_checkin_done") {}

        showSummary(card, action, now)
    }

    private fun showSummary(card: LearningCard, action: WordCheckInMath.Action, now: Long) {
        releasePlayer()
        b.tvPoemSummaryStats.text = when (action) {
            WordCheckInMath.Action.GRADUATE -> getString(R.string.poem_summary_graduated, card.title)
            WordCheckInMath.Action.KNOW -> getString(R.string.poem_summary_know, card.title)
            WordCheckInMath.Action.UNKNOWN -> getString(R.string.poem_summary_unknown, card.title)
        }
        b.tvPoemSummaryStreak.text = getString(R.string.poem_summary_streak, Extras.poemStreak(now))
        b.studyContainer.visibility = View.GONE
        b.summaryCard.visibility = View.VISIBLE
        b.btnPoemSummaryDone.post { b.btnPoemSummaryDone.requestFocus() }
    }

    private fun splitShareAndPath(rawPath: String): Pair<String, String> {
        val cleaned = rawPath.removePrefix("smb:").trim()
        val colon = cleaned.indexOf(':')
        val defaultShare = Store.playlistShare ?: Store.DEFAULT_PLAYLIST_SHARE
        return if (colon > 0) {
            cleaned.substring(0, colon).trim().ifBlank { defaultShare } to
                cleaned.substring(colon + 1).trimStart('/')
        } else {
            defaultShare to cleaned.trimStart('/')
        }
    }

    private fun loadBitmap(path: String): Bitmap? {
        return try {
            if (path.startsWith("asset:")) {
                val rel = path.removePrefix("asset:")
                assets.open(rel).use { return BitmapFactory.decodeStream(it) }
            }
            val diskDir = File(cacheDir, "card_images")
            val hash = RemoteCommand.sha256Hex(path.toByteArray(Charsets.UTF_8)).take(24)
            val diskFile = File(diskDir, "$hash.img")
            if (diskFile.exists() && diskFile.length() > 0L) {
                val cachedBytes = diskFile.readBytes()
                val bmp = BitmapFactory.decodeByteArray(cachedBytes, 0, cachedBytes.size)
                if (bmp != null) return bmp
            }
            val cfg = Store.nas() ?: return null
            val (share, relPath) = splitShareAndPath(path)
            val bytes = Smb.readAllIsolated(cfg, share, relPath, 12_000)
            if (bytes.isNotEmpty() && bytes.size <= 8 * 1024 * 1024) {
                try {
                    diskDir.mkdirs()
                    diskFile.writeBytes(bytes)
                } catch (_: Exception) {}
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    private fun playAudioOrTts(rawAudio: String?, fallbackText: String) {
        releasePlayer()
        val audioPath = rawAudio?.trim().orEmpty()
        if (audioPath.isBlank()) {
            speakTts(fallbackText)
            return
        }
        val expectedId = currentPoem?.let { LearningMath.cardId(it) } ?: return
        ioPool.execute {
            val localSource = fetchAudioToCache(audioPath)
            val dataSource = localSource ?: buildGatewayAudioUrl(audioPath)
            if (dataSource == null) {
                runOnUiThread { speakTts(fallbackText) }
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (currentPoem?.let { LearningMath.cardId(it) } != expectedId) return@runOnUiThread
                try {
                    val mp = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        setDataSource(dataSource)
                        setOnPreparedListener { it.start() }
                        setOnErrorListener { _, _, _ ->
                            speakTts(fallbackText)
                            true
                        }
                        prepareAsync()
                    }
                    mediaPlayer = mp
                } catch (_: Exception) {
                    speakTts(fallbackText)
                }
            }
        }
    }

    private fun fetchAudioToCache(audioPath: String): String? {
        if (audioPath.startsWith("http://") || audioPath.startsWith("https://")) return audioPath
        val cfg = Store.nas() ?: return null
        val cacheDirAudio = File(cacheDir, "card_audio")
        val ext = audioPath.substringAfterLast('.', "mp3").lowercase().takeIf { it.length in 2..5 } ?: "mp3"
        val hash = RemoteCommand.sha256Hex(audioPath.toByteArray(Charsets.UTF_8)).take(24)
        val cachedF = File(cacheDirAudio, "$hash.$ext")
        if (cachedF.exists() && cachedF.length() > 0L) return cachedF.absolutePath
        return try {
            val (share, relPath) = splitShareAndPath(audioPath)
            val bytes = Smb.readAllIsolated(cfg, share, relPath, 15_000)
            if (bytes.isNotEmpty()) {
                cacheDirAudio.mkdirs()
                cachedF.writeBytes(bytes)
                cachedF.absolutePath
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun buildGatewayAudioUrl(rawPath: String): String? {
        val cfg = Store.nas() ?: return null
        if (!MediaGateway.isHttpAvailable(cfg)) return null
        val (share, relPath) = splitShareAndPath(rawPath)
        val encShare = Uri.encode(share)
        val encPath = relPath.trimStart('/').split('/').joinToString("/") { Uri.encode(it) }
        return "http://${cfg.host}:${cfg.gatewayPort}/stream/$encShare/$encPath"
    }

    private fun speakTts(text: String) {
        if (!ttsReady || text.isBlank()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "poem_speak")
    }

    private fun releasePlayer() {
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (KioskKeys.systemBlocked(keyCode)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        releasePlayer()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
        ioPool.shutdownNow()
        super.onDestroy()
    }
}
