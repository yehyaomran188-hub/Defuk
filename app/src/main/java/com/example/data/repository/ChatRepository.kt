package com.example.data.repository

import com.example.data.model.ChatMessage
import com.example.data.model.ChatMode
import com.example.data.model.Conversation
import com.example.data.model.DifekVoices
import com.example.data.model.MessageRole
import com.example.data.model.RatingState
import com.example.data.model.UserSettings
import com.example.data.remote.OperationType
import com.example.data.remote.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class ChatRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    private fun requireUserId(expectedUserId: String? = null): String {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("يجب تسجيل الدخول بحساب جوجل أولاً.")
        if (expectedUserId != null) {
            check(uid == expectedUserId) { "تغير الحساب النشط؛ تم إلغاء العملية." }
        }
        return uid
    }

    fun observeUserSettings(userId: String): Flow<UserSettings?> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid"
        emitAll(
            db.collection("users").document(uid)
                .snapshots()
                .map { snapshot ->
                    if (snapshot.exists()) {
                        snapshot.toObject(
                            UserSettings::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                        )
                    } else {
                        null
                    }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.GET, path)
                    }
                    throw error
                }
        )
    }

    suspend fun ensureUserSettings(
        userId: String,
        displayName: String,
        email: String
    ): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            val docRef = db.collection("users").document(uid)
            val existing = docRef.get().await()
            val safeName = displayName.trim().take(100)
            val safeEmail = email.trim().take(150)
            if (!existing.exists()) {
                val payload = mapOf(
                    "userId" to uid,
                    "displayName" to safeName,
                    "email" to safeEmail,
                    "selectedVoiceId" to DifekVoices.first().id,
                    "voiceSpeed" to 1.0,
                    "voicePitch" to 1.0,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(payload).await()
            } else {
                docRef.update(
                    mapOf(
                        "displayName" to safeName,
                        "email" to safeEmail,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun updateVoiceSettings(
        userId: String,
        voiceId: String,
        speed: Double,
        pitch: Double
    ): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            val clampedVoice = voiceId.trim().take(50).ifBlank { DifekVoices.first().id }
            val clampedSpeed = speed.coerceIn(0.5, 2.0)
            val clampedPitch = pitch.coerceIn(0.5, 2.0)
            val docRef = db.collection("users").document(uid)
            val existing = docRef.get().await()
            if (!existing.exists()) {
                val user = auth.currentUser
                docRef.set(
                    mapOf(
                        "userId" to uid,
                        "displayName" to (user?.displayName ?: "").take(100),
                        "email" to (user?.email ?: "").take(150),
                        "selectedVoiceId" to clampedVoice,
                        "voiceSpeed" to clampedSpeed,
                        "voicePitch" to clampedPitch,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                docRef.update(
                    mapOf(
                        "selectedVoiceId" to clampedVoice,
                        "voiceSpeed" to clampedSpeed,
                        "voicePitch" to clampedPitch,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    fun observeConversations(userId: String): Flow<List<Conversation>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/conversations"
        emitAll(
            db.collection("users").document(uid).collection("conversations")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        Conversation::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeMessages(userId: String, conversationId: String): Flow<List<ChatMessage>> = flow {
        val uid = requireUserId(userId)
        require(conversationId.isNotBlank()) { "conversationId must not be blank" }
        val path = "users/$uid/conversations/$conversationId/messages"
        emitAll(
            db.collection("users").document(uid)
                .collection("conversations").document(conversationId)
                .collection("messages")
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ChatMessage::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun saveUserAndModelTurn(
        userId: String,
        existingConversationId: String?,
        userText: String,
        modelText: String,
        mode: ChatMode,
        audioDurationSec: Long = 0L,
        currentMessageCount: Long = 0L
    ): Result<String> {
        val safeUserText = userText.trim().take(32000).ifBlank { "رسالة" }
        val safeModelText = modelText.trim().take(32000).ifBlank { "تم الاستلام." }
        val safeTitle = safeUserText.lineSequence().firstOrNull().orEmpty().trim().take(120)
            .ifBlank { "محادثة جديدة" }
        val safePreview = safeModelText.replace('\n', ' ').trim().take(300)
        val safeDuration = audioDurationSec.coerceIn(0L, 600L)

        val uid = try {
            requireUserId(userId)
        } catch (e: Exception) {
            return Result.failure(e)
        }

        val conversationsCol = db.collection("users").document(uid).collection("conversations")
        val convRef = if (existingConversationId.isNullOrBlank()) {
            conversationsCol.document()
        } else {
            conversationsCol.document(existingConversationId)
        }
        val convId = convRef.id
        val userMsgRef = convRef.collection("messages").document()
        val modelMsgRef = convRef.collection("messages").document()

        return try {
            val batch = db.batch()
            if (existingConversationId.isNullOrBlank()) {
                batch.set(
                    convRef,
                    mapOf(
                        "userId" to uid,
                        "title" to safeTitle,
                        "lastMessagePreview" to safePreview,
                        "mode" to mode.name,
                        "messageCount" to 2L,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            } else {
                batch.update(
                    convRef,
                    mapOf(
                        "lastMessagePreview" to safePreview,
                        "mode" to mode.name,
                        "messageCount" to (currentMessageCount + 2L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            }

            batch.set(
                userMsgRef,
                mapOf(
                    "userId" to uid,
                    "conversationId" to convId,
                    "role" to MessageRole.USER.name,
                    "content" to safeUserText,
                    "inputType" to mode.name,
                    "audioDurationSec" to safeDuration,
                    "rating" to RatingState.NONE.name,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            batch.set(
                modelMsgRef,
                mapOf(
                    "userId" to uid,
                    "conversationId" to convId,
                    "role" to MessageRole.MODEL.name,
                    "content" to safeModelText,
                    "inputType" to mode.name,
                    "audioDurationSec" to 0L,
                    "rating" to RatingState.NONE.name,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )

            batch.commit().await()
            Result.success(convId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, convRef.path)
            Result.failure(e)
        }
    }

    suspend fun updateMessageRating(
        userId: String,
        conversationId: String,
        messageId: String,
        rating: RatingState
    ): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId/messages/$messageId"
        return try {
            val uid = requireUserId(userId)
            require(conversationId.isNotBlank() && messageId.isNotBlank())
            db.collection("users").document(uid)
                .collection("conversations").document(conversationId)
                .collection("messages").document(messageId)
                .update(
                    mapOf(
                        "rating" to rating.name,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteConversation(userId: String, conversationId: String): Result<Unit> {
        val path = "users/$userId/conversations/$conversationId"
        return try {
            val uid = requireUserId(userId)
            require(conversationId.isNotBlank())
            val convRef = db.collection("users").document(uid)
                .collection("conversations").document(conversationId)
            val messages = convRef.collection("messages").get().await()
            val batch = db.batch()
            for (doc in messages.documents) {
                batch.delete(doc.reference)
            }
            batch.delete(convRef)
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }
}
