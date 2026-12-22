package com.family.curated.data

/**
 * 每日打卡与巩固练习的「先听完音频再作答」门禁纯逻辑（零 Android 依赖）。
 *
 * 规则：
 *  - 英语 / 汉字 / 拼音（及普通卡片）：必须听完「🔊 读音」后才可点击 认识 / 不认识 / 不再显示；
 *  - 古诗（含每日古诗打卡与古诗巩固）：有故事音频时必须听完「🔊 朗读」+「📖 听故事」两项后才可作答；
 *    若该古诗未配置故事音频，则仅要求听完「🔊 朗读」，避免无音频卡死。
 */
object CheckInListenGateMath {

    enum class AudioSlot {
        READ,
        STORY
    }

    enum class BlockReason {
        NONE,
        NEED_WORD_AUDIO,
        NEED_POEM_BOTH,
        NEED_POEM_READ,
        NEED_POEM_STORY
    }

    data class GateState(
        val isPoem: Boolean,
        val requireRead: Boolean,
        val requireStory: Boolean,
        val readDone: Boolean = false,
        val storyDone: Boolean = false
    ) {
        val needsRead: Boolean get() = requireRead && !readDone
        val needsStory: Boolean get() = requireStory && !storyDone
        val canAnswer: Boolean get() = !needsRead && !needsStory

        fun markDone(slot: AudioSlot): GateState = when (slot) {
            AudioSlot.READ -> copy(readDone = true)
            AudioSlot.STORY -> copy(storyDone = true)
        }

        fun blockReason(): BlockReason {
            if (canAnswer) return BlockReason.NONE
            if (!isPoem) return BlockReason.NEED_WORD_AUDIO
            return when {
                needsRead && needsStory -> BlockReason.NEED_POEM_BOTH
                needsRead -> BlockReason.NEED_POEM_READ
                needsStory -> BlockReason.NEED_POEM_STORY
                else -> BlockReason.NONE
            }
        }

        /** 当前应引导焦点落到的音频槽位；若已可作答则返回 null。 */
        fun nextRequiredSlot(): AudioSlot? = when {
            needsRead -> AudioSlot.READ
            needsStory -> AudioSlot.STORY
            else -> null
        }
    }

    fun initialState(
        isPoem: Boolean,
        hasStoryAudio: Boolean,
        alreadyRead: Boolean = false,
        alreadyStory: Boolean = false
    ): GateState = GateState(
        isPoem = isPoem,
        requireRead = true,
        requireStory = isPoem && hasStoryAudio,
        readDone = alreadyRead,
        storyDone = alreadyStory
    )
}
