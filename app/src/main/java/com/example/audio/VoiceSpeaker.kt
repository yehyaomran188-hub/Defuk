package com.example.audio

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.example.data.model.VoiceGenderPreference
import com.example.data.model.VoiceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

data class SpeakerUiState(
    val isReady: Boolean = false,
    val speakingMessageId: String? = null,
    val isSpeaking: Boolean = false,
    val errorMessage: String? = null
)

class VoiceSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(SpeakerUiState())
    val state: StateFlow<SpeakerUiState> = _state.asStateFlow()

    private var tts: TextToSpeech? = null
    private var activeCompletionCallback: (() -> Unit)? = null
    private var activeUtteranceId: String? = null

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                configureDefaultLanguage()
                _state.value = _state.value.copy(isReady = true, errorMessage = null)
            } else {
                _state.value = _state.value.copy(
                    isReady = false,
                    errorMessage = "محرك النطق غير متاح على هذا الجهاز حالياً."
                )
            }
        }.apply {
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainScope.launch {
                        if (utteranceId == activeUtteranceId) {
                            _state.value = _state.value.copy(isSpeaking = true)
                        }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    mainScope.launch {
                        if (utteranceId == activeUtteranceId) {
                            val callback = activeCompletionCallback
                            activeCompletionCallback = null
                            activeUtteranceId = null
                            _state.value = _state.value.copy(
                                isSpeaking = false,
                                speakingMessageId = null
                            )
                            callback?.invoke()
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handleUtteranceError(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    handleUtteranceError(utteranceId)
                }
            })
        }
    }

    private fun handleUtteranceError(utteranceId: String?) {
        mainScope.launch {
            if (utteranceId == activeUtteranceId) {
                val callback = activeCompletionCallback
                activeCompletionCallback = null
                activeUtteranceId = null
                _state.value = _state.value.copy(
                    isSpeaking = false,
                    speakingMessageId = null
                )
                callback?.invoke()
            }
        }
    }

    private fun configureDefaultLanguage() {
        val engine = tts ?: return
        val arabicLocale = Locale("ar")
        val arResult = engine.setLanguage(arabicLocale)
        if (arResult == TextToSpeech.LANG_MISSING_DATA || arResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            val defaultLocale = Locale.getDefault()
            val defResult = engine.setLanguage(defaultLocale)
            if (defResult == TextToSpeech.LANG_MISSING_DATA || defResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.US)
            }
        }
    }

    private fun selectBestSystemVoice(
        engine: TextToSpeech,
        profile: VoiceProfile,
        preferArabic: Boolean
    ) {
        val voices = try {
            engine.voices?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        if (voices.isEmpty()) return

        val targetLangPrefix = if (preferArabic) "ar" else "en"
        val languageVoices = voices.filter {
            it.locale.language.equals(targetLangPrefix, ignoreCase = true) && !it.isNetworkConnectionRequired
        }.ifEmpty {
            voices.filter { it.locale.language.equals(targetLangPrefix, ignoreCase = true) }
        }
        val pool = languageVoices.ifEmpty { voices }

        val chosen: Voice? = when (profile.genderPreference) {
            VoiceGenderPreference.FEMALE -> pool.firstOrNull {
                val n = it.name.lowercase()
                "female" in n || "f00" in n || "ar-xa-x-arc" in n || "ard" in n || "sfb" in n
            } ?: pool.firstOrNull()

            VoiceGenderPreference.MALE -> pool.firstOrNull {
                val n = it.name.lowercase()
                "male" in n || "m00" in n || "ar-xa-x-arm" in n || "are" in n
            } ?: pool.lastOrNull()

            VoiceGenderPreference.NEUTRAL -> pool.getOrNull(pool.size / 2) ?: pool.firstOrNull()
        }

        if (chosen != null) {
            try {
                engine.voice = chosen
            } catch (_: Exception) {
            }
        }
    }

    fun speak(
        messageId: String,
        rawText: String,
        voiceProfile: VoiceProfile,
        speedMultiplier: Float,
        pitchMultiplier: Float,
        onComplete: () -> Unit = {}
    ) {
        val cleanText = sanitizeForSpeech(rawText)
        if (cleanText.isBlank()) {
            onComplete()
            return
        }

        val engine = tts
        if (engine == null || !_state.value.isReady) {
            onComplete()
            return
        }

        stop()

        val hasArabic = cleanText.any { it in '\u0600'..'\u06FF' }
        val desiredLocale = if (hasArabic) Locale("ar") else Locale.US
        val langSupport = engine.isLanguageAvailable(desiredLocale)
        if (langSupport >= TextToSpeech.LANG_AVAILABLE) {
            engine.language = desiredLocale
        } else {
            configureDefaultLanguage()
        }

        selectBestSystemVoice(engine, voiceProfile, preferArabic = hasArabic)

        val effectivePitch = (voiceProfile.defaultPitch * pitchMultiplier).coerceIn(0.55f, 1.85f)
        val effectiveSpeed = (voiceProfile.defaultSpeed * speedMultiplier).coerceIn(0.55f, 1.85f)
        engine.setPitch(effectivePitch)
        engine.setSpeechRate(effectiveSpeed)

        val utteranceId = UUID.randomUUID().toString()
        activeUtteranceId = utteranceId
        activeCompletionCallback = onComplete
        _state.value = _state.value.copy(
            speakingMessageId = messageId,
            isSpeaking = true
        )

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        val chunk = cleanText.take(3900)
        val result = engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (result == TextToSpeech.ERROR) {
            activeUtteranceId = null
            activeCompletionCallback = null
            _state.value = _state.value.copy(
                isSpeaking = false,
                speakingMessageId = null
            )
            onComplete()
        }
    }

    fun stop() {
        activeCompletionCallback = null
        activeUtteranceId = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        _state.value = _state.value.copy(
            isSpeaking = false,
            speakingMessageId = null
        )
    }

    fun release() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }

    private fun sanitizeForSpeech(text: String): String =
        text.replace(Regex("[*_`#>~]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
