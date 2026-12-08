package com.example.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.SpeakerUiState
import com.example.audio.VoiceSpeaker
import com.example.audio.WavAudioRecorder
import com.example.data.ai.DifekAiService
import com.example.data.model.ChatMessage
import com.example.data.model.ChatMode
import com.example.data.model.Conversation
import com.example.data.model.DifekVoices
import com.example.data.model.RatingState
import com.example.data.model.UserSettings
import com.example.data.model.findVoiceProfile
import com.example.data.repository.ChatRepository
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

private const val TAG = "DifekChatVM"
private const val STOP_TIMEOUT_MS = 5000L

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface VoiceNoteState {
    data object Idle : VoiceNoteState
    data class Recording(val elapsedSec: Long) : VoiceNoteState
    data object Sending : VoiceNoteState
}

sealed interface LiveVoiceState {
    data object Idle : LiveVoiceState
    data object Listening : LiveVoiceState
    data object Processing : LiveVoiceState
    data class Speaking(val userTranscript: String, val aiReply: String) : LiveVoiceState
    data class Error(val message: String) : LiveVoiceState
}

@OptIn(ExperimentalCoroutinesApi::class)
class DifekChatViewModel(
    private val repository: ChatRepository,
    private val aiService: DifekAiService,
    private val audioRecorder: WavAudioRecorder,
    private val voiceSpeaker: VoiceSpeaker,
    private val currentUserId: String,
    private val userDisplayName: String,
    private val userEmail: String
) : ViewModel() {

    private val _selectedConversationId = MutableStateFlow<String?>(null)
    val selectedConversationId: StateFlow<String?> = _selectedConversationId.asStateFlow()

    private val _streamingReply = MutableStateFlow<String?>(null)
    val streamingReply: StateFlow<String?> = _streamingReply.asStateFlow()

    private val _pendingUserPrompt = MutableStateFlow<String?>(null)
    val pendingUserPrompt: StateFlow<String?> = _pendingUserPrompt.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _chatError = MutableStateFlow<String?>(null)
    val chatError: StateFlow<String?> = _chatError.asStateFlow()

    private val _voiceNoteState = MutableStateFlow<VoiceNoteState>(VoiceNoteState.Idle)
    val voiceNoteState: StateFlow<VoiceNoteState> = _voiceNoteState.asStateFlow()

    private val _liveVoiceState = MutableStateFlow<LiveVoiceState>(LiveVoiceState.Idle)
    val liveVoiceState: StateFlow<LiveVoiceState> = _liveVoiceState.asStateFlow()

    private val _liveTurns = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val liveTurns: StateFlow<List<Pair<String, String>>> = _liveTurns.asStateFlow()

    val micAmplitude: StateFlow<Float> = audioRecorder.amplitude
    val speakerState: StateFlow<SpeakerUiState> = voiceSpeaker.state

    private var voiceNoteJob: Job? = null
    private var liveVoiceJob: Job? = null

    val userSettings: StateFlow<UserSettings> = repository.observeUserSettings(currentUserId)
        .map { settings ->
            settings ?: UserSettings(
                userId = currentUserId,
                displayName = userDisplayName,
                email = userEmail,
                selectedVoiceId = DifekVoices.first().id,
                voiceSpeed = 1.0,
                voicePitch = 1.0
            )
        }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            Log.w(TAG, "Error observing user settings", firestoreError ?: error)
            emit(
                UserSettings(
                    userId = currentUserId,
                    displayName = userDisplayName,
                    email = userEmail
                )
            )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = UserSettings(
                userId = currentUserId,
                displayName = userDisplayName,
                email = userEmail
            )
        )

    val conversationsState: StateFlow<UiState<List<Conversation>>> =
        repository.observeConversations(currentUserId)
            .map<List<Conversation>, UiState<List<Conversation>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val rootError = firestoreError ?: error
                Log.w(TAG, "Error observing conversations", rootError)
                emit(UiState.Error(rootError.localizedMessage ?: "تعذر تحميل سجل المحادثات."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                initialValue = UiState.Loading
            )

    val messagesState: StateFlow<UiState<List<ChatMessage>>> =
        _selectedConversationId.flatMapLatest { convId ->
            if (convId.isNullOrBlank()) {
                flowOf(UiState.Success(emptyList()))
            } else {
                repository.observeMessages(currentUserId, convId)
                    .map<List<ChatMessage>, UiState<List<ChatMessage>>> { UiState.Success(it) }
                    .catch { error ->
                        val firestoreError = generateSequence(error) { it.cause }
                            .filterIsInstance<FirebaseFirestoreException>()
                            .firstOrNull()
                        if (firestoreError == null && error is CancellationException) throw error
                        val rootError = firestoreError ?: error
                        Log.w(TAG, "Error observing messages", rootError)
                        emit(UiState.Error(rootError.localizedMessage ?: "تعذر تحميل الرسائل."))
                    }
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = UiState.Success(emptyList())
        )

    init {
        viewModelScope.launch {
            repository.ensureUserSettings(currentUserId, userDisplayName, userEmail)
        }
    }

    fun clearChatError() {
        _chatError.value = null
    }

    fun selectConversation(conversationId: String) {
        voiceSpeaker.stop()
        _selectedConversationId.value = conversationId
        _chatError.value = null
    }

    fun startNewConversation() {
        voiceSpeaker.stop()
        _selectedConversationId.value = null
        _chatError.value = null
        _liveTurns.value = emptyList()
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            if (_selectedConversationId.value == conversationId) {
                _selectedConversationId.value = null
            }
            repository.deleteConversation(currentUserId, conversationId)
                .onFailure { e ->
                    _chatError.value = e.localizedMessage ?: "تعذر حذف المحادثة."
                }
        }
    }

    private fun currentMessagesSnapshot(): List<ChatMessage> =
        (messagesState.value as? UiState.Success)?.data.orEmpty()

    fun sendTextMessage(rawText: String) {
        val text = rawText.trim()
        if (text.isBlank() || _isGenerating.value) return

        voiceSpeaker.stop()
        _chatError.value = null
        _isGenerating.value = true
        _pendingUserPrompt.value = text
        _streamingReply.value = ""

        viewModelScope.launch {
            try {
                val history = currentMessagesSnapshot()
                var fullReply = ""
                aiService.streamTextChat(history, text).collect { accumulated ->
                    fullReply = accumulated
                    _streamingReply.value = accumulated
                }

                if (fullReply.isBlank()) {
                    _chatError.value = "لم يصل رد من الذكاء الاصطناعي. حاول مجدداً."
                    return@launch
                }

                val saveResult = repository.saveUserAndModelTurn(
                    userId = currentUserId,
                    existingConversationId = _selectedConversationId.value,
                    userText = text,
                    modelText = fullReply,
                    mode = ChatMode.TEXT,
                    audioDurationSec = 0L,
                    currentMessageCount = history.size.toLong()
                )
                saveResult.onSuccess { convId ->
                    _selectedConversationId.value = convId
                }.onFailure { err ->
                    _chatError.value = err.localizedMessage ?: "تعذر حفظ المحادثة."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "sendTextMessage failed", e)
                _chatError.value = e.localizedMessage ?: "حدث خطأ أثناء الاتصال بـ ديفيك اي اي."
            } finally {
                _isGenerating.value = false
                _pendingUserPrompt.value = null
                _streamingReply.value = null
            }
        }
    }

    fun startVoiceNoteRecording() {
        if (_voiceNoteState.value != VoiceNoteState.Idle || _isGenerating.value) return
        voiceSpeaker.stop()
        _chatError.value = null

        voiceNoteJob = viewModelScope.launch {
            try {
                _voiceNoteState.value = VoiceNoteState.Recording(0L)
                val recording = audioRecorder.recordManualVoiceNote { sec ->
                    _voiceNoteState.value = VoiceNoteState.Recording(sec)
                }
                if (recording == null) {
                    _voiceNoteState.value = VoiceNoteState.Idle
                    return@launch
                }

                _voiceNoteState.value = VoiceNoteState.Sending
                _isGenerating.value = true
                _pendingUserPrompt.value = "رسالة صوتية (${recording.durationSec} ث)"

                val history = currentMessagesSnapshot()
                val result = aiService.processVoiceTurn(
                    history = history,
                    wavBytes = recording.wavBytes,
                    isLiveVoice = false
                )

                // Voice note replies are displayed silently without voice playback
                val saveResult = repository.saveUserAndModelTurn(
                    userId = currentUserId,
                    existingConversationId = _selectedConversationId.value,
                    userText = result.transcript,
                    modelText = result.reply,
                    mode = ChatMode.VOICE_NOTE,
                    audioDurationSec = recording.durationSec,
                    currentMessageCount = history.size.toLong()
                )
                saveResult.onSuccess { convId ->
                    _selectedConversationId.value = convId
                }.onFailure { err ->
                    _chatError.value = err.localizedMessage ?: "تعذر حفظ الرسالة الصوتية."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Voice note failed", e)
                _chatError.value = e.localizedMessage ?: "تعذر معالجة الرسالة الصوتية."
            } finally {
                _isGenerating.value = false
                _pendingUserPrompt.value = null
                _voiceNoteState.value = VoiceNoteState.Idle
            }
        }
    }

    fun stopAndSendVoiceNote() {
        audioRecorder.stopCurrentRecording()
    }

    fun cancelVoiceNoteRecording() {
        audioRecorder.cancelCurrentRecording()
        voiceNoteJob?.cancel()
        voiceNoteJob = null
        _voiceNoteState.value = VoiceNoteState.Idle
    }

    fun startLiveVoiceSession() {
        if (liveVoiceJob?.isActive == true) return
        voiceSpeaker.stop()
        _chatError.value = null

        liveVoiceJob = viewModelScope.launch {
            try {
                while (true) {
                    _liveVoiceState.value = LiveVoiceState.Listening
                    val recording = audioRecorder.recordLiveUtterance()
                    if (recording == null) {
                        // Brief pause before re-listening if nothing spoken
                        delay(200L)
                        continue
                    }

                    _liveVoiceState.value = LiveVoiceState.Processing
                    val history = currentMessagesSnapshot()
                    val result = aiService.processVoiceTurn(
                        history = history,
                        wavBytes = recording.wavBytes,
                        isLiveVoice = true
                    )

                    _liveTurns.value = (_liveTurns.value + (result.transcript to result.reply)).takeLast(20)

                    val saveResult = repository.saveUserAndModelTurn(
                        userId = currentUserId,
                        existingConversationId = _selectedConversationId.value,
                        userText = result.transcript,
                        modelText = result.reply,
                        mode = ChatMode.LIVE_VOICE,
                        audioDurationSec = recording.durationSec,
                        currentMessageCount = history.size.toLong()
                    )
                    saveResult.onSuccess { convId ->
                        _selectedConversationId.value = convId
                    }

                    _liveVoiceState.value = LiveVoiceState.Speaking(
                        userTranscript = result.transcript,
                        aiReply = result.reply
                    )

                    speakAndAwait(
                        messageId = "live_${System.currentTimeMillis()}",
                        text = result.reply
                    )

                    // Acoustic cooldown so microphone never picks up trailing speaker echo
                    delay(450L)
                }
            } catch (e: CancellationException) {
                _liveVoiceState.value = LiveVoiceState.Idle
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Live voice session error", e)
                _liveVoiceState.value = LiveVoiceState.Error(
                    e.localizedMessage ?: "حدث خطأ أثناء المحادثة الصوتية المباشرة."
                )
            }
        }
    }

    fun finishCurrentLiveUtterance() {
        audioRecorder.stopCurrentRecording()
    }

    fun interruptAiAndListen() {
        voiceSpeaker.stop()
        liveVoiceJob?.cancel()
        liveVoiceJob = null
        startLiveVoiceSession()
    }

    fun stopLiveVoiceSession() {
        audioRecorder.cancelCurrentRecording()
        voiceSpeaker.stop()
        liveVoiceJob?.cancel()
        liveVoiceJob = null
        _liveVoiceState.value = LiveVoiceState.Idle
    }

    private suspend fun speakAndAwait(messageId: String, text: String) {
        val settings = userSettings.value
        val profile = findVoiceProfile(settings.selectedVoiceId)
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                voiceSpeaker.stop()
            }
            voiceSpeaker.speak(
                messageId = messageId,
                rawText = text,
                voiceProfile = profile,
                speedMultiplier = settings.voiceSpeed.toFloat(),
                pitchMultiplier = settings.voicePitch.toFloat(),
                onComplete = {
                    if (cont.isActive) {
                        cont.resume(Unit)
                    }
                }
            )
        }
    }

    fun toggleSpeakMessage(message: ChatMessage) {
        val activeId = speakerState.value.speakingMessageId
        if (speakerState.value.isSpeaking && activeId == message.id) {
            voiceSpeaker.stop()
        } else {
            val settings = userSettings.value
            val profile = findVoiceProfile(settings.selectedVoiceId)
            voiceSpeaker.speak(
                messageId = message.id,
                rawText = message.content,
                voiceProfile = profile,
                speedMultiplier = settings.voiceSpeed.toFloat(),
                pitchMultiplier = settings.voicePitch.toFloat()
            )
        }
    }

    fun previewSelectedVoice(voiceId: String, speed: Float, pitch: Float) {
        val profile = findVoiceProfile(voiceId)
        voiceSpeaker.speak(
            messageId = "preview_$voiceId",
            rawText = "مرحباً، أنا ديفيك اي اي. هذا هو الصوت المختار لمحادثاتك.",
            voiceProfile = profile,
            speedMultiplier = speed,
            pitchMultiplier = pitch
        )
    }

    fun stopSpeaking() {
        voiceSpeaker.stop()
    }

    fun rateMessage(message: ChatMessage, targetRating: RatingState) {
        val convId = message.conversationId.ifBlank { _selectedConversationId.value.orEmpty() }
        if (convId.isBlank() || message.id.isBlank()) return
        val currentRating = RatingState.fromRaw(message.rating)
        val nextRating = if (currentRating == targetRating) RatingState.NONE else targetRating
        viewModelScope.launch {
            repository.updateMessageRating(
                userId = currentUserId,
                conversationId = convId,
                messageId = message.id,
                rating = nextRating
            ).onFailure { err ->
                _chatError.value = err.localizedMessage ?: "تعذر حفظ التقييم."
            }
        }
    }

    fun updateVoiceSettings(voiceId: String, speed: Double, pitch: Double) {
        viewModelScope.launch {
            repository.updateVoiceSettings(
                userId = currentUserId,
                voiceId = voiceId,
                speed = speed,
                pitch = pitch
            ).onFailure { err ->
                _chatError.value = err.localizedMessage ?: "تعذر حفظ إعدادات الصوت."
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        audioRecorder.cancelCurrentRecording()
        voiceSpeaker.release()
    }
}
