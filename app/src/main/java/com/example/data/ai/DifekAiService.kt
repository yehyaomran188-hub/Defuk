package com.example.data.ai

import android.util.Log
import com.example.data.model.ChatMessage
import com.example.data.model.MessageRole
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "DifekAiService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

data class VoiceTurnResult(
    val transcript: String,
    val reply: String
)

class DifekAiService {

    private val systemPrompt = content {
        text(
            """
            أنت المساعد الذكي "ديفيك اي اي" (Difek AI).
            القواعد الأساسية للرد:
            1. أجب عن كل سؤال جديد مباشرة وبشكل محدد ودقيق ومفيد حسب محتوى الرسالة الأخيرة فقط، مع مراعاة سياق المحادثة السابقة عند الحاجة.
            2. يُمنع منعاً باتاً تكرار نفس الرد السابق عند طرح سؤال مختلف أو جديد. قدّم إجابة جديدة مخصصة لكل سؤال.
            3. إذا كان المستخدم يتحدث بالعربية فأجب بعربية طبيعية واضحة ومباشرة، وإذا تحدث بلغة أخرى فأجب بنفس لغته.
            4. في الردود الصوتية والمباشرة، اجعل الجمل سلسة وواضحة بدون رموز تنسيق معقدة مثل ** أو ###.
            """.trimIndent()
        )
    }

    private val voiceTurnSchema = Schema.obj(
        properties = mapOf(
            "transcript" to Schema.string(
                description = "Exact verbatim transcription of what the user said in this audio clip in its original language."
            ),
            "reply" to Schema.string(
                description = "Fresh, direct, accurate answer specifically addressing what the user asked in this audio clip."
            )
        )
    )

    private fun createChatModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = systemPrompt
        )

    private fun createAudioModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = voiceTurnSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = systemPrompt
        )

    private val primaryChatModel by lazy {
        createChatModel("gemini-4-hydrogen", ThinkingLevel.LOW)
    }

    private val fallbackChatModel by lazy {
        createChatModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL)
    }

    private val primaryAudioModel by lazy {
        createAudioModel("gemini-4-hydrogen", ThinkingLevel.LOW)
    }

    private val fallbackAudioModel by lazy {
        createAudioModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    private fun buildHistoryContents(history: List<ChatMessage>): List<Content> {
        // Keep recent turns cleanly paired and strictly non-empty
        val filtered = history.takeLast(16).filter { it.content.isNotBlank() }
        val contents = mutableListOf<Content>()
        for (msg in filtered) {
            val role = if (MessageRole.fromRaw(msg.role) == MessageRole.USER) "user" else "model"
            contents.add(content(role) { text(msg.content) })
        }
        return contents
    }

    fun streamTextChat(
        history: List<ChatMessage>,
        userText: String
    ): Flow<String> = flow {
        val historyContents = buildHistoryContents(history)
        val fullText = runWithFallback(primaryChatModel, fallbackChatModel) { model ->
            val chat = model.startChat(history = historyContents)
            val accumulated = StringBuilder()
            chat.sendMessageStream(userText).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    emit(accumulated.toString())
                }
            }
            accumulated.toString()
        }
        if (fullText.isBlank()) {
            throw IllegalStateException("لم يُرجع الذكاء الاصطناعي أي نص.")
        }
    }

    suspend fun processVoiceTurn(
        history: List<ChatMessage>,
        wavBytes: ByteArray,
        isLiveVoice: Boolean
    ): VoiceTurnResult {
        require(wavBytes.size > 44) { "التسجيل الصوتي فارغ." }
        val historyContents = buildHistoryContents(history)

        val instructionText = if (isLiveVoice) {
            "استمع إلى هذه الرسالة الصوتية الجديدة فقط، استخرج نص ما قاله المستخدم بدقة في transcript، ثم أجب عليه إجابة صوتية طبيعية ومختصرة وواضحة ومخصصة لهذا السؤال الجديد فقط في reply دون أي تكرار لإجابات سابقة."
        } else {
            "استمع إلى هذه الرسالة الصوتية المسجلة، استخرج نص كلام المستخدم بدقة في transcript، ثم اكتب له الرد النصي الكامل والمفيد لهذا السؤال في reply."
        }

        val audioPrompt = content("user") {
            inlineData(bytes = wavBytes, mimeType = "audio/wav")
            text(instructionText)
        }

        val jsonString = runWithFallback(primaryAudioModel, fallbackAudioModel) { model ->
            val chat = model.startChat(history = historyContents)
            val buffer = StringBuilder()
            chat.sendMessageStream(audioPrompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        if (jsonString.isBlank()) {
            throw IllegalStateException("لم يتمكن النموذج من معالجة الصوت.")
        }

        val json = JSONObject(jsonString)
        val transcript = json.optString("transcript").trim()
            .ifBlank { "رسالة صوتية" }
        val reply = json.optString("reply").trim()
        if (reply.isBlank()) {
            throw IllegalStateException("لم يُرجع النموذج رداً على الرسالة الصوتية.")
        }
        return VoiceTurnResult(transcript = transcript, reply = reply)
    }
}
