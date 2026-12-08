package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class ChatMode {
    TEXT,
    VOICE_NOTE,
    LIVE_VOICE;

    companion object {
        fun fromRaw(raw: String?): ChatMode =
            entries.firstOrNull { it.name == raw } ?: TEXT
    }
}

enum class MessageRole {
    USER,
    MODEL;

    companion object {
        fun fromRaw(raw: String?): MessageRole =
            entries.firstOrNull { it.name == raw } ?: MODEL
    }
}

enum class RatingState {
    NONE,
    UP,
    DOWN;

    companion object {
        fun fromRaw(raw: String?): RatingState =
            entries.firstOrNull { it.name == raw } ?: NONE
    }
}

enum class VoiceGenderPreference {
    FEMALE,
    MALE,
    NEUTRAL
}

data class VoiceProfile(
    val id: String,
    val displayName: String,
    val description: String,
    val genderPreference: VoiceGenderPreference,
    val defaultPitch: Float,
    val defaultSpeed: Float
)

val DifekVoices: List<VoiceProfile> = listOf(
    VoiceProfile(
        id = "nour_ar",
        displayName = "نور — صوت واضح ودافئ",
        description = "نبرة متوازنة وواضحة للحوار اليومي والأسئلة العامة",
        genderPreference = VoiceGenderPreference.FEMALE,
        defaultPitch = 1.06f,
        defaultSpeed = 1.0f
    ),
    VoiceProfile(
        id = "rami_ar",
        displayName = "رامي — صوت عميق وهادئ",
        description = "نبرة رخيمة وهادئة للشرح المفصل والحوار المباشر",
        genderPreference = VoiceGenderPreference.MALE,
        defaultPitch = 0.82f,
        defaultSpeed = 0.95f
    ),
    VoiceProfile(
        id = "salma_ar",
        displayName = "سلمى — صوت حيوي وسريع",
        description = "إلقاء نشيط ومشرق للإجابات السريعة",
        genderPreference = VoiceGenderPreference.FEMALE,
        defaultPitch = 1.18f,
        defaultSpeed = 1.10f
    ),
    VoiceProfile(
        id = "karim_ar",
        displayName = "كريم — صوت رصين ورسمي",
        description = "نطق منظم ومثالي للمعلومات التقنية والأخبار",
        genderPreference = VoiceGenderPreference.MALE,
        defaultPitch = 0.90f,
        defaultSpeed = 0.92f
    ),
    VoiceProfile(
        id = "layla_ar",
        displayName = "ليلى — صوت لطيف ومريح",
        description = "نبرة ناعمة ومريحة للاستماع الطويل",
        genderPreference = VoiceGenderPreference.FEMALE,
        defaultPitch = 1.12f,
        defaultSpeed = 0.96f
    ),
    VoiceProfile(
        id = "difek_pro",
        displayName = "ديفيك برو — صوت متزن",
        description = "الصوت الافتراضي المخصص للمساعد الذكي ديفيك",
        genderPreference = VoiceGenderPreference.NEUTRAL,
        defaultPitch = 0.98f,
        defaultSpeed = 1.03f
    )
)

fun findVoiceProfile(voiceId: String?): VoiceProfile =
    DifekVoices.firstOrNull { it.id == voiceId } ?: DifekVoices.first()

@Keep
@IgnoreExtraProperties
data class UserSettings(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val email: String = "",
    val selectedVoiceId: String = DifekVoices.first().id,
    val voiceSpeed: Double = 1.0,
    val voicePitch: Double = 1.0,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class Conversation(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val lastMessagePreview: String = "",
    val mode: String = ChatMode.TEXT.name,
    val messageCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class ChatMessage(
    @DocumentId val id: String = "",
    val userId: String = "",
    val conversationId: String = "",
    val role: String = MessageRole.MODEL.name,
    val content: String = "",
    val inputType: String = ChatMode.TEXT.name,
    val audioDurationSec: Long = 0L,
    val rating: String = RatingState.NONE.name,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)
