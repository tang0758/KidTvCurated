package com.family.curated

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.family.curated.data.CardMastery
import com.family.curated.data.CardMediaCache
import com.family.curated.data.CardType
import com.family.curated.data.CheckInListenGateMath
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
import com.family.curated.databinding.ActivityWordCheckinBinding
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 每日打卡页（支持英语单词 / 汉字两种模式，通过 [EXTRA_MODE] 切换）。
 * 严守规则：本页不启动 WatchClock，不计入看片时长账本。
 */
class WordCheckInActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MODE = "checkin_mode"
        const val MODE_WORD = "word"
        const val MODE_HANZI = "hanzi"
        const val MODE_PINYIN = "pinyin"
        const val MODE_REVIEW = "review"
        const val EXTRA_REVIEW_MODE = "review_mode"
        const val EXTRA_REVIEW_TITLE = "review_title"
        const val EXTRA_REVIEW_SOURCE_DAY = "review_source_day"
        const val EXTRA_REVIEW_CARD_IDS = "review_card_ids"
        const val EXTRA_REVIEW_FALLBACK_TITLES = "review_fallback_titles"
        const val EXTRA_REVIEW_FALLBACK_TYPE = "review_fallback_type"

        fun launchReview(
            context: Context,
            cardIds: List<String>,
            title: String,
            sourceDay: String? = null,
            fallbackTitles: Map<String, String> = emptyMap(),
            fallbackType: CardType = CardType.WORD
        ) {
            val intent = Intent(context, WordCheckInActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_REVIEW)
                putExtra(EXTRA_REVIEW_MODE, true)
                putExtra(EXTRA_REVIEW_TITLE, title)
                if (!sourceDay.isNullOrBlank()) putExtra(EXTRA_REVIEW_SOURCE_DAY, sourceDay)
                putStringArrayListExtra(EXTRA_REVIEW_CARD_IDS, ArrayList(cardIds))
                val fbTitles = ArrayList<String>(cardIds.size)
                for (id in cardIds) fbTitles.add(fallbackTitles[id].orEmpty())
                putStringArrayListExtra(EXTRA_REVIEW_FALLBACK_TITLES, fbTitles)
                putExtra(EXTRA_REVIEW_FALLBACK_TYPE, fallbackType.key)
            }
            context.startActivity(intent)
        }

        /** 学情总览页共用的「一键巩固薄弱词」入口：单题型直进，多题型弹框按类/全部按组巩固 */
        fun launchWeakReview(
            context: Context,
            items: List<com.family.curated.data.StudyReportMath.WeakItem>
        ) {
            if (items.isEmpty()) return
            val order = listOf(CardType.WORD, CardType.TEXT, CardType.PINYIN, CardType.POEM, CardType.ART)
            val presentTypes = order.filter { t -> items.any { it.card.type == t } }

            fun titleFor(type: CardType?): String = when (type) {
                CardType.WORD -> context.getString(R.string.review_title_word)
                CardType.TEXT -> context.getString(R.string.review_title_hanzi)
                CardType.PINYIN -> context.getString(R.string.review_title_pinyin)
                CardType.POEM -> context.getString(R.string.review_title_poem)
                else -> context.getString(R.string.review_title_default)
            }

            fun startCards(cards: List<LearningCard>, title: String) {
                if (cards.isEmpty()) return
                val ids = cards.map { LearningMath.cardId(it) }
                val fallbacks = cards.associate { LearningMath.cardId(it) to it.title }
                launchReview(
                    context = context,
                    cardIds = ids,
                    title = title,
                    sourceDay = null,
                    fallbackTitles = fallbacks,
                    fallbackType = cards.first().type
                )
            }

            if (presentTypes.size <= 1) {
                val single = presentTypes.firstOrNull()
                startCards(
                    com.family.curated.data.StudyReportMath.groupWeakCardsForReview(items, single),
                    titleFor(single)
                )
                return
            }

            val labels = ArrayList<String>(presentTypes.size + 1)
            val filters = ArrayList<CardType?>(presentTypes.size + 1)
            val titles = ArrayList<String>(presentTypes.size + 1)
            labels.add(context.getString(R.string.study_review_opt_all, items.size))
            filters.add(null)
            titles.add(context.getString(R.string.review_title_default))
            for (t in presentTypes) {
                val cnt = items.count { it.card.type == t }
                labels.add(context.getString(R.string.study_review_opt_type, t.label, cnt))
                filters.add(t)
                titles.add(titleFor(t))
            }

            AlertDialog.Builder(context, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(context.getString(R.string.study_review_dialog_title))
                .setItems(labels.toTypedArray()) { _, which ->
                    val cards = com.family.curated.data.StudyReportMath.groupWeakCardsForReview(items, filters[which])
                    startCards(cards, titles[which])
                }
                .setNegativeButton(context.getString(R.string.study_review_dialog_cancel), null)
                .show()
        }
    }

    private lateinit var b: ActivityWordCheckinBinding
    private val ioPool = Executors.newSingleThreadExecutor()

    private var isHanziMode = false
    private var isPinyinMode = false
    private var isReviewMode = false
    private var reviewTitle = ""
    private var reviewSourceDay: String? = null
    private var reviewCardsById: Map<String, LearningCard> = emptyMap()
    private var reviewState = WordCheckInMath.ReviewQueueState(emptyList())

    private var queue: List<LearningCard> = emptyList()
    private var idx = 0
    private var imageRevealed = false

    /** 本次会话中每题作答前的记忆快照 & 本题选择结果，用于「上一词」回退改判和结算统计 */
    private val preAnswerSnapshots = HashMap<String, WordCheckInMath.MemoryState>()
    private val sessionChoices = HashMap<String, WordCheckInMath.Action>()

    /** 先听后答门禁：记录本会话已完整听完的卡片（回退上一题时免重听；巩固「再练一遍」会清除要求重听） */
    private val heardReadCardIds = HashSet<String>()
    private val heardStoryCardIds = HashSet<String>()
    private var listenGate = CheckInListenGateMath.initialState(isPoem = false, hasStoryAudio = false)

    private var exoPlayer: ExoPlayer? = null
    private var audioReqSeq = 0
    private var activePlaySeq = 0
    private var activePlayCardId: String = ""
    private var activePlaySlot: CheckInListenGateMath.AudioSlot = CheckInListenGateMath.AudioSlot.READ
    private var activeSpeakFallbackText: String = ""
    private var activeSpeakFallbackLocale: Locale = Locale.US
    private var activeTtsUtteranceId: String? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsInitFailed = false
    private var currentTtsLocale: Locale? = null
    private var pendingSpeakText: String? = null
    private var pendingSpeakLocale: Locale? = null
    private var pendingSpeakSeq = 0
    private var pendingSpeakCardId: String = ""
    private var pendingSpeakSlot: CheckInListenGateMath.AudioSlot = CheckInListenGateMath.AudioSlot.READ

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Extras.init(this)
        DailyLogStore.init(this)
        isReviewMode = intent.getBooleanExtra(EXTRA_REVIEW_MODE, false) ||
            intent.getStringExtra(EXTRA_MODE) == MODE_REVIEW
        isHanziMode = !isReviewMode && intent.getStringExtra(EXTRA_MODE) == MODE_HANZI
        isPinyinMode = !isReviewMode && intent.getStringExtra(EXTRA_MODE) == MODE_PINYIN
        b = ActivityWordCheckinBinding.inflate(layoutInflater)
        setContentView(b.root)

        if (isReviewMode) {
            reviewTitle = intent.getStringExtra(EXTRA_REVIEW_TITLE)?.trim().orEmpty()
                .ifBlank { getString(R.string.review_title_default) }
            reviewSourceDay = intent.getStringExtra(EXTRA_REVIEW_SOURCE_DAY)?.trim()?.takeIf { it.isNotEmpty() }
            b.tvCheckInTitle.text = if (reviewSourceDay != null) {
                getString(R.string.review_title_with_day, reviewTitle, reviewSourceDay)
            } else {
                reviewTitle
            }
            b.btnWordPrev.visibility = View.GONE
            b.btnWordGraduate.visibility = View.GONE
            b.btnWordKnow.text = getString(R.string.review_btn_know)
            b.btnWordUnknown.text = getString(R.string.review_btn_again)
            b.tvHintKeys.text = getString(R.string.review_hint_keys)
        } else if (isPinyinMode) {
            b.tvCheckInTitle.text = getString(R.string.pinyin_entry_title)
            b.btnWordPrev.text = getString(R.string.pinyin_btn_prev)
            b.tvSummaryTitle.text = getString(R.string.pinyin_summary_title)
            b.tvHintKeys.text = getString(R.string.pinyin_hint_keys)
        } else if (isHanziMode) {
            b.tvCheckInTitle.text = getString(R.string.hanzi_entry_title)
            b.btnWordPrev.text = getString(R.string.hanzi_btn_prev)
            b.tvSummaryTitle.text = getString(R.string.hanzi_summary_title)
            b.tvNoImage.text = getString(R.string.hanzi_no_image)
        }

        initTts()
        if (isReviewMode) {
            loadReviewQueue()
        } else {
            loadTodayQueue()
        }

        b.btnWordPrev.setOnClickListener { goPrev() }
        b.btnWordAudio.setOnClickListener { currentCard()?.let { playWordAudio(it) } }
        b.btnWordStory.setOnClickListener { currentCard()?.let { playStoryAudio(it) } }
        b.btnWordImage.setOnClickListener { toggleImage() }
        b.btnWordKnow.setOnClickListener {
            if (!ensureCanAnswer()) return@setOnClickListener
            if (isReviewMode) answerReview(recognized = true)
            else answerCurrent(WordCheckInMath.Action.KNOW)
        }
        b.btnWordUnknown.setOnClickListener {
            if (!ensureCanAnswer()) return@setOnClickListener
            if (isReviewMode) answerReview(recognized = false)
            else answerCurrent(WordCheckInMath.Action.UNKNOWN)
        }
        b.btnWordGraduate.setOnClickListener {
            if (!ensureCanAnswer()) return@setOnClickListener
            confirmGraduate()
        }
        b.btnSummaryDone.setOnClickListener { finish() }

        listOf(
            b.btnWordPrev, b.btnWordAudio, b.btnWordStory, b.btnWordImage,
            b.btnWordKnow, b.btnWordUnknown, b.btnWordGraduate, b.btnSummaryDone
        ).forEach { btn ->
            btn.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.035f else 1f).scaleY(if (has) 1.035f else 1f)
                    .setDuration(100).start()
            }
        }

        val isEmpty = if (isReviewMode) reviewState.isFinished else queue.isEmpty()
        if (isEmpty) {
            if (isReviewMode) {
                Toast.makeText(this, getString(R.string.review_empty_toast), Toast.LENGTH_SHORT).show()
            } else if (isPinyinMode) {
                Extras.markPinyinCheckIn(ClockGuard.now())
                Toast.makeText(this, getString(R.string.pinyin_empty_toast), Toast.LENGTH_SHORT).show()
            } else if (isHanziMode) {
                Extras.markHanziCheckIn(ClockGuard.now())
                Toast.makeText(this, getString(R.string.hanzi_empty_toast), Toast.LENGTH_SHORT).show()
            } else {
                Extras.markWordCheckIn(ClockGuard.now())
                Toast.makeText(this, getString(R.string.word_empty_toast), Toast.LENGTH_SHORT).show()
            }
            finish()
            return
        }
        showCard()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val lang = if (isHanziMode || isPinyinMode) Locale.CHINA else Locale.US
                val res = tts?.setLanguage(lang) ?: TextToSpeech.LANG_MISSING_DATA
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                if (ttsReady) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            runOnUiThread { onTtsFinished(utteranceId) }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            runOnUiThread { onTtsFinished(utteranceId) }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            runOnUiThread { onTtsFinished(utteranceId) }
                        }
                    })
                    currentTtsLocale = lang
                    val pendingText = pendingSpeakText
                    val pendingLocale = pendingSpeakLocale
                    val pSeq = pendingSpeakSeq
                    val pCardId = pendingSpeakCardId
                    val pSlot = pendingSpeakSlot
                    clearPendingSpeak()
                    if (!pendingText.isNullOrBlank() && pendingLocale != null && !isFinishing && !isDestroyed) {
                        runOnUiThread {
                            if (pSeq == audioReqSeq) {
                                speakTts(pendingText, pendingLocale, pSeq, pCardId, pSlot)
                            }
                        }
                    }
                    return@TextToSpeech
                }
            }
            ttsInitFailed = true
            val pSeq = pendingSpeakSeq
            val pCardId = pendingSpeakCardId
            val pSlot = pendingSpeakSlot
            clearPendingSpeak()
            if (pSeq > 0 && pCardId.isNotBlank() && !isFinishing && !isDestroyed) {
                runOnUiThread { onAudioSlotFinished(pCardId, pSlot, pSeq) }
            }
        }
    }

    private fun clearPendingSpeak() {
        pendingSpeakText = null
        pendingSpeakLocale = null
        pendingSpeakSeq = 0
        pendingSpeakCardId = ""
    }

    private fun loadReviewQueue() {
        val ids = intent.getStringArrayListExtra(EXTRA_REVIEW_CARD_IDS).orEmpty()
        val fbTitles = intent.getStringArrayListExtra(EXTRA_REVIEW_FALLBACK_TITLES).orEmpty()
        val fbType = CardType.of(intent.getStringExtra(EXTRA_REVIEW_FALLBACK_TYPE))
        val pool = LearningLibrary.buildCardLookup(Extras.learning(), Store.cachedLearningJson)
        val map = LinkedHashMap<String, LearningCard>(ids.size)
        val orderedIds = ArrayList<String>(ids.size)
        ids.forEachIndexed { i, rawId ->
            val id = rawId.trim()
            if (id.isEmpty() || id in map) return@forEachIndexed
            val card = pool[id] ?: fbTitles.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }?.let { title ->
                LearningCard(type = fbType, title = title, id = id)
            }
            if (card != null) {
                map[id] = card
                orderedIds.add(id)
            }
        }
        reviewCardsById = map
        reviewState = WordCheckInMath.initReviewQueue(orderedIds)
    }

    private fun loadTodayQueue() {
        val dayKey = ClockGuard.day()
        if (isPinyinMode) {
            val allPinyin = LearningLibrary.loadPinyinCards(Extras.learning())
            val ids = Extras.ensureTodayPinyinQueue(allPinyin, WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT, dayKey)
            val byId = allPinyin.associateBy { LearningMath.cardId(it) }
            val resolved = ids.mapNotNull { byId[it] }
            val answered = Extras.pinyinAnswered(dayKey)
            val firstUnanswered = resolved.indexOfFirst { LearningMath.cardId(it) !in answered }
            if (firstUnanswered >= 0) {
                queue = resolved
                idx = firstUnanswered
            } else {
                val fresh = WordCheckInMath.pickDailyWords(
                    allPinyin, Extras.allWordMemories(), dayKey,
                    WordCheckInMath.DEFAULT_DAILY_PINYIN_COUNT,
                    seed = System.currentTimeMillis(),
                    targetType = CardType.PINYIN
                )
                queue = if (fresh.isNotEmpty()) fresh else resolved
                idx = 0
            }
        } else if (isHanziMode) {
            val allHanzi = LearningLibrary.loadHanziCards(Extras.learning())
            val ids = Extras.ensureTodayHanziQueue(allHanzi, WordCheckInMath.DEFAULT_DAILY_COUNT, dayKey)
            val byId = allHanzi.associateBy { LearningMath.cardId(it) }
            val resolved = ids.mapNotNull { byId[it] }
            val answered = Extras.hanziAnswered(dayKey)
            val firstUnanswered = resolved.indexOfFirst { LearningMath.cardId(it) !in answered }
            if (firstUnanswered >= 0) {
                queue = resolved
                idx = firstUnanswered
            } else {
                // 今日打卡已完成，再次进入自动按最新记忆状态抽取新一轮（不覆盖今日已完成门禁）
                val fresh = WordCheckInMath.pickDailyWords(
                    allHanzi, Extras.allWordMemories(), dayKey,
                    WordCheckInMath.DEFAULT_DAILY_COUNT,
                    seed = System.currentTimeMillis(),
                    targetType = CardType.TEXT
                )
                queue = if (fresh.isNotEmpty()) fresh else resolved
                idx = 0
            }
        } else {
            val (allWords, dailyCount) = LearningLibrary.loadOnlineWords(Store.cachedLearningJson)
            val ids = Extras.ensureTodayWordQueue(allWords, dailyCount, dayKey)
            val byId = allWords.associateBy { LearningMath.cardId(it) }
            val resolved = ids.mapNotNull { byId[it] }
            val answered = Extras.wordAnswered(dayKey)
            val firstUnanswered = resolved.indexOfFirst { LearningMath.cardId(it) !in answered }
            if (firstUnanswered >= 0) {
                queue = resolved
                idx = firstUnanswered
            } else {
                // 今日打卡已完成，再次进入自动按最新记忆状态抽取新一轮（不覆盖今日已完成门禁）
                val fresh = WordCheckInMath.pickDailyWords(
                    allWords, Extras.allWordMemories(), dayKey,
                    dailyCount,
                    seed = System.currentTimeMillis(),
                    targetType = CardType.WORD
                )
                queue = if (fresh.isNotEmpty()) fresh else resolved
                idx = 0
            }
        }
    }

    private fun currentCard(): LearningCard? =
        if (isReviewMode) reviewState.currentId?.let { reviewCardsById[it] }
        else queue.getOrNull(idx)

    private fun showCard() {
        val card = currentCard() ?: return
        clearPendingSpeak()
        // 巩固模式与拼音打卡（有配图时）默认展开配图；英语/汉字日常打卡默认收起
        val hasImage = !card.image.isNullOrBlank()
        val hasStory = !card.storyAudio.isNullOrBlank()
        val isPoem = card.type == CardType.POEM
        val canShowImage = card.type != CardType.PINYIN || hasImage
        val defaultShowImage = canShowImage && (isReviewMode || card.type == CardType.PINYIN)
        setImageVisible(card, defaultShowImage)
        // 古诗巩固页左图已常显，底部排「🔊 朗读 · 📖 听故事 · 💗 这次认识了 · 🔁 再练一遍」四颗按钮更齐整
        val showStoryBtn = isPoem || hasStory
        b.btnWordStory.visibility = if (showStoryBtn) View.VISIBLE else View.GONE
        b.btnWordImage.visibility = if (canShowImage && !isPoem) View.VISIBLE else View.GONE

        val cid = LearningMath.cardId(card)
        listenGate = CheckInListenGateMath.initialState(
            isPoem = isPoem,
            hasStoryAudio = hasStory,
            alreadyRead = cid in heardReadCardIds,
            alreadyStory = cid in heardStoryCardIds
        )
        refreshListenGateUi(card)
        val mem = preAnswerSnapshots[cid] ?: Extras.wordMemory(cid)
        if (isReviewMode) {
            b.btnWordPrev.visibility = View.GONE
            b.btnWordGraduate.visibility = View.GONE
            b.tvWordProgress.text = getString(
                R.string.review_progress,
                reviewState.passedCount,
                reviewState.totalCount
            )
            val retry = reviewState.currentRetryCount
            b.tvWordStage.text = when {
                retry > 0 -> getString(R.string.review_stage_retry, retry + 1)
                mem.mastery == CardMastery.LEARNING -> getString(R.string.review_stage_learning)
                mem.stage > 0 -> getString(R.string.review_stage_due, mem.stage)
                else -> getString(R.string.review_stage_default)
            }
        } else {
            b.btnWordPrev.visibility = if (idx > 0) View.VISIBLE else View.GONE
            b.tvWordProgress.text = getString(
                when {
                    isPinyinMode -> R.string.pinyin_checkin_progress
                    isHanziMode -> R.string.hanzi_checkin_progress
                    else -> R.string.word_checkin_progress
                },
                idx + 1, queue.size
            )
            // 如果之前答过这一题又回退重看，展示作答前的原始阶段更直观
            b.tvWordStage.text = when {
                mem.isGraduated -> getString(R.string.word_stage_graduated)
                mem.mastery == CardMastery.LEARNING -> getString(R.string.word_stage_learning)
                mem.stage > 0 -> getString(R.string.word_stage_review, mem.stage)
                else -> getString(R.string.word_stage_new)
            }
        }

        if (card.type == CardType.PINYIN) {
            b.pinyinGridView.visibility = View.VISIBLE
            b.pinyinGridView.setPinyin(card.title)
            b.tvWordTitle.visibility = View.GONE
        } else {
            b.pinyinGridView.visibility = View.GONE
            b.tvWordTitle.visibility = View.VISIBLE
            val titleSizeSp = if (card.title.length > 8) 38f else 54f
            b.tvWordTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSizeSp)
            b.tvWordTitle.text = card.title
        }
        b.tvWordSub.text = card.sub
        b.tvWordSub.visibility = if (card.sub.isBlank()) View.GONE else View.VISIBLE

        when (card.type) {
            CardType.PINYIN -> {
                val rhyme = card.lines.getOrNull(0).orEmpty()
                val examples = card.lines.drop(1).joinToString("\n")
                b.tvWordNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                b.tvWordNote.text = rhyme
                b.tvWordNote.visibility = if (rhyme.isBlank()) View.GONE else View.VISIBLE
                b.tvWordLines.text = examples
                b.tvWordLines.visibility = if (examples.isBlank()) View.GONE else View.VISIBLE
                b.tvWordLineZh.text = card.note
                b.tvWordLineZh.visibility = if (card.note.isBlank()) View.GONE else View.VISIBLE
            }
            CardType.WORD -> {
                val (wordZh, sentZh) = WordCheckInMath.splitZhNote(card.note)
                b.tvWordNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                b.tvWordNote.text = wordZh
                b.tvWordNote.visibility = if (wordZh.isBlank()) View.GONE else View.VISIBLE
                b.tvWordLines.text = card.lines.joinToString("\n")
                b.tvWordLines.visibility = if (card.lines.isEmpty()) View.GONE else View.VISIBLE
                b.tvWordLineZh.text = sentZh
                b.tvWordLineZh.visibility = if (sentZh.isBlank()) View.GONE else View.VISIBLE
            }
            CardType.TEXT -> {
                // 汉字模式：组词用「 · 」排成一行，释义直接展示在 note 区
                b.tvWordNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                b.tvWordNote.text = card.note
                b.tvWordNote.visibility = if (card.note.isBlank()) View.GONE else View.VISIBLE
                val lineText = card.lines.joinToString(" · ")
                b.tvWordLines.text = lineText
                b.tvWordLines.visibility = if (lineText.isBlank()) View.GONE else View.VISIBLE
                b.tvWordLineZh.visibility = View.GONE
            }
            CardType.POEM -> {
                // 古诗巩固：诗句分行放主展示区（按行数自适应字号），诗意放在下方辅助说明区
                val splitLines = LearningMath.splitPoemLines(card.lines)
                val lineSp = when {
                    splitLines.size <= 4 -> 24f
                    splitLines.size <= 6 -> 20f
                    else -> 17f
                }
                b.tvWordNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, lineSp)
                b.tvWordNote.text = splitLines.joinToString("\n")
                b.tvWordNote.visibility = if (splitLines.isEmpty()) View.GONE else View.VISIBLE
                b.tvWordLines.visibility = View.GONE
                b.tvWordLineZh.text = card.note
                b.tvWordLineZh.visibility = if (card.note.isBlank()) View.GONE else View.VISIBLE
            }
            CardType.ART -> {
                b.tvWordNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                b.tvWordNote.text = card.note
                b.tvWordNote.visibility = if (card.note.isBlank()) View.GONE else View.VISIBLE
                val lineText = card.lines.joinToString("\n")
                b.tvWordLines.text = lineText
                b.tvWordLines.visibility = if (lineText.isBlank()) View.GONE else View.VISIBLE
                b.tvWordLineZh.visibility = View.GONE
            }
        }

        // 所有打卡与巩固均默认不自动播放音频，先停掉上一张残留音频，焦点落在「🔊 读音 / 🔊 朗读」
        ++audioReqSeq
        activePlaySeq = 0
        activePlayCardId = ""
        activeTtsUtteranceId = null
        stopPlayback()
        b.btnWordAudio.post { b.btnWordAudio.requestFocus() }
    }

    private fun formatGateBtnLabel(resId: Int, done: Boolean): String {
        val base = getString(resId)
        return if (done) getString(R.string.checkin_btn_done_suffix, base) else base
    }

    private fun refreshListenGateUi(card: LearningCard) {
        val isPoem = card.type == CardType.POEM
        val hasStory = !card.storyAudio.isNullOrBlank()
        b.btnWordAudio.text = formatGateBtnLabel(
            if (isPoem) R.string.poem_btn_read else R.string.word_btn_audio,
            listenGate.readDone
        )
        b.btnWordStory.text = formatGateBtnLabel(R.string.poem_btn_story, listenGate.storyDone)
        b.btnWordStory.alpha = if (hasStory) 1f else 0.45f
        val answerAlpha = if (listenGate.canAnswer) 1f else 0.38f
        b.btnWordKnow.alpha = answerAlpha
        b.btnWordUnknown.alpha = answerAlpha
        b.btnWordGraduate.alpha = answerAlpha
    }

    private fun ensureCanAnswer(): Boolean {
        if (listenGate.canAnswer) return true
        val msgRes = when (listenGate.blockReason()) {
            CheckInListenGateMath.BlockReason.NEED_POEM_BOTH -> R.string.checkin_need_listen_poem_both
            CheckInListenGateMath.BlockReason.NEED_POEM_READ -> R.string.checkin_need_listen_poem_read
            CheckInListenGateMath.BlockReason.NEED_POEM_STORY -> R.string.checkin_need_listen_poem_story
            else -> R.string.checkin_need_listen_word
        }
        Toast.makeText(this, getString(msgRes), Toast.LENGTH_SHORT).show()
        when (listenGate.nextRequiredSlot()) {
            CheckInListenGateMath.AudioSlot.STORY -> b.btnWordStory.requestFocus()
            else -> b.btnWordAudio.requestFocus()
        }
        return false
    }

    private fun onTtsFinished(utteranceId: String?) {
        if (utteranceId == null || utteranceId != activeTtsUtteranceId) return
        activeTtsUtteranceId = null
        onAudioSlotFinished(activePlayCardId, activePlaySlot, activePlaySeq)
    }

    private fun onAudioSlotFinished(
        cardId: String,
        slot: CheckInListenGateMath.AudioSlot,
        seq: Int
    ) {
        if (isFinishing || isDestroyed) return
        if (seq == 0 || seq != audioReqSeq) return
        val card = currentCard() ?: return
        if (LearningMath.cardId(card) != cardId) return

        val wasCanAnswer = listenGate.canAnswer
        when (slot) {
            CheckInListenGateMath.AudioSlot.READ -> heardReadCardIds.add(cardId)
            CheckInListenGateMath.AudioSlot.STORY -> heardStoryCardIds.add(cardId)
        }
        listenGate = listenGate.markDone(slot)
        refreshListenGateUi(card)

        if (!wasCanAnswer && listenGate.canAnswer) {
            b.btnWordKnow.post { b.btnWordKnow.requestFocus() }
        } else if (!listenGate.canAnswer) {
            when (listenGate.nextRequiredSlot()) {
                CheckInListenGateMath.AudioSlot.STORY -> b.btnWordStory.post { b.btnWordStory.requestFocus() }
                CheckInListenGateMath.AudioSlot.READ -> b.btnWordAudio.post { b.btnWordAudio.requestFocus() }
                null -> Unit
            }
        }
    }

    private fun goPrev() {
        if (idx <= 0) return
        idx--
        showCard()
    }

    private fun confirmGraduate() {
        val card = currentCard() ?: return
        val dlg = AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle(
                getString(
                    when {
                        isPinyinMode -> R.string.pinyin_graduate_confirm_title
                        isHanziMode -> R.string.hanzi_graduate_confirm_title
                        else -> R.string.word_graduate_confirm_title
                    },
                    card.title
                )
            )
            .setMessage(
                getString(
                    when {
                        isPinyinMode -> R.string.pinyin_graduate_confirm_msg
                        isHanziMode -> R.string.hanzi_graduate_confirm_msg
                        else -> R.string.word_graduate_confirm_msg
                    }
                )
            )
            .setPositiveButton(getString(R.string.word_graduate_confirm_ok)) { _, _ ->
                answerCurrent(WordCheckInMath.Action.GRADUATE)
            }
            .setNegativeButton(getString(R.string.word_graduate_confirm_cancel), null)
            .create()
        dlg.show()
        // 默认焦点放到「再留着」，防止孩子连按误封存
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun toggleImage() {
        val card = currentCard() ?: return
        setImageVisible(card, !imageRevealed)
    }

    private fun setImageVisible(card: LearningCard, visible: Boolean) {
        imageRevealed = visible
        if (!visible) {
            b.imageBox.visibility = View.GONE
            b.ivWordImage.setImageDrawable(null)
            b.tvNoImage.visibility = View.GONE
            b.btnWordImage.text = getString(R.string.word_btn_image)
            return
        }
        b.imageBox.visibility = View.VISIBLE
        b.btnWordImage.text = getString(R.string.word_btn_image_hide)
        val noImgRes = when (card.type) {
            CardType.TEXT -> R.string.hanzi_no_image
            CardType.WORD -> R.string.word_no_image
            else -> R.string.review_no_image
        }
        b.tvNoImage.text = getString(noImgRes)
        val imgPath = card.image?.trim().orEmpty()
        if (imgPath.isBlank()) {
            b.ivWordImage.setImageDrawable(null)
            b.tvNoImage.visibility = View.VISIBLE
            return
        }
        b.ivWordImage.setImageDrawable(null)
        b.tvNoImage.visibility = View.GONE
        val expectedId = LearningMath.cardId(card)
        ioPool.execute {
            val bmp = loadBitmap(imgPath)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (currentCard()?.let { LearningMath.cardId(it) } != expectedId) return@runOnUiThread
                if (!imageRevealed) return@runOnUiThread
                if (bmp != null) {
                    b.ivWordImage.setImageBitmap(bmp)
                    b.tvNoImage.visibility = View.GONE
                } else {
                    b.ivWordImage.setImageDrawable(null)
                    b.tvNoImage.visibility = View.VISIBLE
                }
            }
        }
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

    private fun loadBitmap(path: String): android.graphics.Bitmap? {
        return try {
            if (path.startsWith("asset:")) {
                val rel = path.removePrefix("asset:")
                assets.open(rel).use { return BitmapFactory.decodeStream(it) }
            }
            val bytes = CardMediaCache.fetchImageBytes(this, path) ?: return null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureExoPlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        return ExoPlayer.Builder(this)
            .setAudioAttributes(
                Media3AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .build()
            .also { p ->
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            onAudioSlotFinished(activePlayCardId, activePlaySlot, activePlaySeq)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (isFinishing || isDestroyed) return
                        if (activeSpeakFallbackText.isNotBlank()) {
                            speakTts(
                                activeSpeakFallbackText,
                                activeSpeakFallbackLocale,
                                activePlaySeq,
                                activePlayCardId,
                                activePlaySlot
                            )
                        } else {
                            onAudioSlotFinished(activePlayCardId, activePlaySlot, activePlaySeq)
                        }
                    }
                })
                exoPlayer = p
            }
    }

    private fun playWordAudio(card: LearningCard) {
        val speakLocale = if (card.type == CardType.WORD) Locale.US else Locale.CHINA
        val speakText = card.ttsText.ifBlank {
            if (card.type == CardType.POEM) {
                buildString {
                    append(card.title)
                    if (card.sub.isNotBlank()) append("，").append(card.sub)
                    if (card.lines.isNotEmpty()) append("。").append(card.lines.joinToString("，"))
                }
            } else {
                card.title
            }
        }
        playAudioSource(card, card.audio, speakText, speakLocale, CheckInListenGateMath.AudioSlot.READ)
    }

    private fun playStoryAudio(card: LearningCard) {
        val storyPath = card.storyAudio?.trim().orEmpty()
        if (storyPath.isBlank()) {
            Toast.makeText(this, getString(R.string.poem_no_story), Toast.LENGTH_SHORT).show()
            return
        }
        val fallback = card.note.ifBlank { card.title }
        playAudioSource(card, storyPath, fallback, Locale.CHINA, CheckInListenGateMath.AudioSlot.STORY)
    }

    private fun playAudioSource(
        card: LearningCard,
        rawAudio: String?,
        speakText: String,
        speakLocale: Locale,
        slot: CheckInListenGateMath.AudioSlot
    ) {
        val seq = ++audioReqSeq
        val expectedId = LearningMath.cardId(card)
        activePlaySeq = seq
        activePlayCardId = expectedId
        activePlaySlot = slot
        activeTtsUtteranceId = null
        clearPendingSpeak()
        stopPlayback()
        val audioPath = rawAudio?.trim().orEmpty()
        activeSpeakFallbackText = speakText
        activeSpeakFallbackLocale = speakLocale
        if (audioPath.isBlank()) {
            speakTts(speakText, speakLocale, seq, expectedId, slot)
            return
        }
        ioPool.execute {
            val localSource = fetchAudioToCache(audioPath)
            val dataSource = localSource ?: buildGatewayAudioUrl(audioPath)
            if (dataSource == null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && seq == audioReqSeq) {
                        speakTts(speakText, speakLocale, seq, expectedId, slot)
                    }
                }
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || seq != audioReqSeq) return@runOnUiThread
                if (currentCard()?.let { LearningMath.cardId(it) } != expectedId) return@runOnUiThread
                try {
                    val uri = if (dataSource.startsWith("http://") || dataSource.startsWith("https://")) {
                        Uri.parse(dataSource)
                    } else {
                        Uri.fromFile(File(dataSource))
                    }
                    val p = ensureExoPlayer()
                    p.stop()
                    p.setMediaItem(MediaItem.fromUri(uri))
                    p.prepare()
                    p.playWhenReady = true
                } catch (_: Exception) {
                    speakTts(speakText, speakLocale, seq, expectedId, slot)
                }
            }
        }
    }

    private fun fetchAudioToCache(audioPath: String): String? =
        CardMediaCache.fetchAudioPath(this, audioPath)

    private fun buildGatewayAudioUrl(rawPath: String): String? {
        val cfg = Store.nas() ?: return null
        if (!MediaGateway.isHttpAvailable(cfg)) return null
        val (share, relPath) = splitShareAndPath(rawPath)
        val encShare = Uri.encode(share)
        val encPath = relPath.trimStart('/').split('/').joinToString("/") { Uri.encode(it) }
        return "http://${cfg.host}:${cfg.gatewayPort}/stream/$encShare/$encPath"
    }

    private fun speakTts(
        text: String,
        locale: Locale = if (isHanziMode || isPinyinMode) Locale.CHINA else Locale.US,
        seq: Int = activePlaySeq,
        cardId: String = activePlayCardId,
        slot: CheckInListenGateMath.AudioSlot = activePlaySlot
    ) {
        if (text.isBlank() || ttsInitFailed) {
            onAudioSlotFinished(cardId, slot, seq)
            return
        }
        if (!ttsReady) {
            pendingSpeakText = text
            pendingSpeakLocale = locale
            pendingSpeakSeq = seq
            pendingSpeakCardId = cardId
            pendingSpeakSlot = slot
            return
        }
        if (currentTtsLocale != locale) {
            tts?.setLanguage(locale)
            currentTtsLocale = locale
        }
        val uttId = "word_speak_$seq"
        activeTtsUtteranceId = uttId
        val res = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId) ?: TextToSpeech.ERROR
        if (res == TextToSpeech.ERROR) {
            activeTtsUtteranceId = null
            onAudioSlotFinished(cardId, slot, seq)
        }
    }

    /**
     * 巩固模式单题处理：
     *  - 「这次认识了」：温和更新记忆（次日抽检，绝不直接毕业）+ 标记「✓ 已巩固」（不篡改当天原始「不认识」）；
     *  - 「再练一遍」：排回本轮队尾继续抽考；
     *  - 严守不触发今日打卡完成/门禁解锁/奖励加时。
     */
    private fun answerReview(recognized: Boolean) {
        val card = currentCard() ?: return
        val cid = LearningMath.cardId(card)
        val todayKey = ClockGuard.day()

        if (recognized) {
            val prevSnapshot = preAnswerSnapshots.getOrPut(cid) { Extras.wordMemory(cid) }
            Extras.restoreWordMemory(cid, prevSnapshot)
            Extras.recordWordReviewMemory(cid, todayKey)
            val srcDay = reviewSourceDay
            if (!srcDay.isNullOrBlank()) {
                DailyLogStore.markCardReviewed(srcDay, cid)
            } else {
                DailyLogStore.markWeakCardReviewed(cid)
            }
            StateBackup.nudge("word_review")
            reviewState = WordCheckInMath.stepReviewQueue(reviewState, recognized = true)
            if (reviewState.isFinished) {
                showReviewSummary()
            } else {
                showCard()
            }
        } else {
            val stayingSingle = reviewState.remainingIds.size <= 1
            // 点「再练一遍」后要求重新听完音频再作答
            heardReadCardIds.remove(cid)
            heardStoryCardIds.remove(cid)
            reviewState = WordCheckInMath.stepReviewQueue(reviewState, recognized = false)
            Toast.makeText(
                this,
                if (stayingSingle) getString(R.string.review_single_retry_toast)
                else getString(R.string.review_requeued_toast, card.title),
                Toast.LENGTH_SHORT
            ).show()
            showCard()
        }
    }

    private fun showReviewSummary() {
        releasePlayer()
        clearPendingSpeak()
        b.tvSummaryTitle.text = getString(R.string.review_summary_title)
        b.tvSummaryStats.text = getString(
            R.string.review_summary_stats,
            reviewState.totalCount,
            reviewState.retryCounts.size
        )
        b.tvSummaryStreak.text = getString(R.string.review_summary_next_hint)
        b.btnSummaryDone.text = getString(R.string.review_summary_back)
        b.studyContainer.visibility = View.GONE
        b.summaryCard.visibility = View.VISIBLE
        b.btnSummaryDone.post { b.btnSummaryDone.requestFocus() }
    }

    private fun answerCurrent(action: WordCheckInMath.Action) {
        val card = currentCard() ?: return
        val cid = LearningMath.cardId(card)
        val dayKey = ClockGuard.day()

        // 首次在本轮作答时记录原始快照；若回退改判，先恢复快照再按新选项重算
        val prevSnapshot = preAnswerSnapshots.getOrPut(cid) { Extras.wordMemory(cid) }
        Extras.restoreWordMemory(cid, prevSnapshot)
        Extras.recordWordMemory(cid, action, dayKey)
        sessionChoices[cid] = action
        if (isPinyinMode) {
            Extras.markPinyinAnswered(cid, dayKey)
            DailyLogStore.recordPinyinAnswer(dayKey, cid, card.title, action)
            StateBackup.nudge("pinyin_checkin")
        } else if (isHanziMode) {
            Extras.markHanziAnswered(cid, dayKey)
            DailyLogStore.recordHanziAnswer(dayKey, cid, card.title, action)
            StateBackup.nudge("hanzi_checkin")
        } else {
            Extras.markWordAnswered(cid, dayKey)
            DailyLogStore.recordWordAnswer(dayKey, cid, card.title, action)
            StateBackup.nudge("word_checkin")
        }

        if (idx + 1 < queue.size) {
            idx++
            showCard()
        } else {
            showSummary()
        }
    }

    private fun showSummary() {
        releasePlayer()
        val now = ClockGuard.now()
        val dayKey = ClockGuard.day(now)
        if (isPinyinMode) {
            Extras.markPinyinCheckIn(now)
            DailyLogStore.recordPinyinDone(dayKey)
            StateBackup.exportAsync("pinyin_checkin_done") {}
        } else if (isHanziMode) {
            Extras.markHanziCheckIn(now)
            DailyLogStore.recordHanziDone(dayKey)
            StateBackup.exportAsync("hanzi_checkin_done") {}
        } else {
            Extras.markWordCheckIn(now)
            DailyLogStore.recordWordDone(dayKey)
            StateBackup.exportAsync("word_checkin_done") {}
        }
        val knowCnt = sessionChoices.values.count {
            it == WordCheckInMath.Action.KNOW || it == WordCheckInMath.Action.GRADUATE
        }
        val unknownCnt = sessionChoices.values.count { it == WordCheckInMath.Action.UNKNOWN }
        b.tvSummaryStats.text = getString(
            when {
                isPinyinMode -> R.string.pinyin_summary_stats
                isHanziMode -> R.string.hanzi_summary_stats
                else -> R.string.word_summary_stats
            },
            queue.size, knowCnt, unknownCnt
        )
        b.tvSummaryStreak.text = getString(
            when {
                isPinyinMode -> R.string.pinyin_summary_streak
                isHanziMode -> R.string.hanzi_summary_streak
                else -> R.string.word_summary_streak
            },
            when {
                isPinyinMode -> Extras.pinyinStreak(now)
                isHanziMode -> Extras.hanziStreak(now)
                else -> Extras.wordStreak(now)
            }
        )
        b.studyContainer.visibility = View.GONE
        b.summaryCard.visibility = View.VISIBLE
        b.btnSummaryDone.post { b.btnSummaryDone.requestFocus() }
    }

    private fun stopPlayback() {
        try {
            exoPlayer?.stop()
        } catch (_: Exception) {}
        try {
            tts?.stop()
        } catch (_: Exception) {}
    }

    private fun releasePlayer() {
        audioReqSeq++
        try {
            exoPlayer?.release()
        } catch (_: Exception) {}
        exoPlayer = null
    }

    override fun onPause() {
        stopPlayback()
        try {
            tts?.stop()
        } catch (_: Exception) {}
        super.onPause()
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
