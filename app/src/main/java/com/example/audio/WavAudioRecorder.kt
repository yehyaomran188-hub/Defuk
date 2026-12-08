package com.example.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

data class WavRecording(
    val wavBytes: ByteArray,
    val durationSec: Long
)

class WavAudioRecorder {

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val SPEECH_RMS_THRESHOLD = 420.0
        private const val SILENCE_TIMEOUT_MS = 1350L
        private const val MAX_LIVE_UTTERANCE_MS = 25_000L
        private const val MIN_SPEECH_MS = 350L
    }

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    @Volatile
    private var stopManualSignal = false

    @Volatile
    private var cancelSignal = false

    fun stopCurrentRecording() {
        stopManualSignal = true
    }

    fun cancelCurrentRecording() {
        cancelSignal = true
        stopManualSignal = true
    }

    @SuppressLint("MissingPermission")
    suspend fun recordManualVoiceNote(
        onElapsedSec: (Long) -> Unit
    ): WavRecording? = withContext(Dispatchers.IO) {
        stopManualSignal = false
        cancelSignal = false

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
            .coerceAtLeast(3200)
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT,
            minBuf * 2
        )

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            throw IllegalStateException("تعذر تهيئة الميكروفون للتسجيل.")
        }

        val pcmStream = ByteArrayOutputStream()
        val readBuffer = ShortArray(minBuf / 2)
        val startMs = System.currentTimeMillis()
        var lastReportedSec = -1L

        try {
            audioRecord.startRecording()
            while (currentCoroutineContext().isActive && !stopManualSignal) {
                val readCount = audioRecord.read(readBuffer, 0, readBuffer.size)
                if (readCount > 0) {
                    writeShortsLittleEndian(pcmStream, readBuffer, readCount)
                    val rms = computeRms(readBuffer, readCount)
                    _amplitude.value = (rms / 3500.0).toFloat().coerceIn(0f, 1f)
                }
                val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
                if (elapsedSec != lastReportedSec) {
                    lastReportedSec = elapsedSec
                    onElapsedSec(elapsedSec)
                }
                if (elapsedSec >= 120L) break
            }
        } finally {
            _amplitude.value = 0f
            try {
                audioRecord.stop()
            } catch (_: Exception) {
            }
            audioRecord.release()
        }

        if (cancelSignal) return@withContext null
        val pcmBytes = pcmStream.toByteArray()
        if (pcmBytes.size < SAMPLE_RATE) return@withContext null
        val durationSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        WavRecording(wavBytes = wrapPcmAsWav(pcmBytes), durationSec = durationSec)
    }

    @SuppressLint("MissingPermission")
    suspend fun recordLiveUtterance(): WavRecording? = withContext(Dispatchers.IO) {
        stopManualSignal = false
        cancelSignal = false

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
            .coerceAtLeast(3200)
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT,
            minBuf * 2
        )

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            throw IllegalStateException("تعذر فتح الميكروفون للمحادثة المباشرة.")
        }

        val pcmStream = ByteArrayOutputStream()
        val readBuffer = ShortArray(minBuf / 2)
        val startMs = System.currentTimeMillis()
        var speechDetected = false
        var speechStartMs = 0L
        var lastSpeechMs = 0L
        var peakRms = 0.0

        try {
            audioRecord.startRecording()
            while (currentCoroutineContext().isActive && !stopManualSignal) {
                val readCount = audioRecord.read(readBuffer, 0, readBuffer.size)
                val now = System.currentTimeMillis()
                if (readCount > 0) {
                    writeShortsLittleEndian(pcmStream, readBuffer, readCount)
                    val rms = computeRms(readBuffer, readCount)
                    if (rms > peakRms) peakRms = rms
                    _amplitude.value = (rms / 3200.0).toFloat().coerceIn(0f, 1f)

                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        if (!speechDetected) {
                            speechDetected = true
                            speechStartMs = now
                        }
                        lastSpeechMs = now
                    } else if (speechDetected) {
                        val spokeDuration = lastSpeechMs - speechStartMs
                        val silenceDuration = now - lastSpeechMs
                        if (spokeDuration >= MIN_SPEECH_MS && silenceDuration >= SILENCE_TIMEOUT_MS) {
                            break
                        }
                    }
                }
                if (now - startMs >= MAX_LIVE_UTTERANCE_MS) {
                    break
                }
            }
        } finally {
            _amplitude.value = 0f
            try {
                audioRecord.stop()
            } catch (_: Exception) {
            }
            audioRecord.release()
        }

        if (cancelSignal) return@withContext null
        val pcmBytes = pcmStream.toByteArray()
        if (!speechDetected && peakRms < SPEECH_RMS_THRESHOLD && !stopManualSignal) {
            return@withContext null
        }
        if (pcmBytes.size < (SAMPLE_RATE / 2)) return@withContext null
        val durationSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        WavRecording(wavBytes = wrapPcmAsWav(pcmBytes), durationSec = durationSec)
    }

    private fun computeRms(buffer: ShortArray, count: Int): Double {
        var sum = 0.0
        for (i in 0 until count) {
            val sample = buffer[i].toDouble()
            sum += sample * sample
        }
        return if (count > 0) sqrt(sum / count) else 0.0
    }

    private fun writeShortsLittleEndian(out: ByteArrayOutputStream, buffer: ShortArray, count: Int) {
        val byteBuf = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            byteBuf.putShort(buffer[i])
        }
        out.write(byteBuf.array())
    }

    private fun wrapPcmAsWav(pcmData: ByteArray): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = SAMPLE_RATE * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM chunk size
        header.putShort(1) // AudioFormat = PCM
        header.putShort(1) // Channels = Mono
        header.putInt(SAMPLE_RATE)
        header.putInt(byteRate)
        header.putShort(2) // BlockAlign
        header.putShort(16) // BitsPerSample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmData.size)

        val wav = ByteArray(44 + pcmData.size)
        System.arraycopy(header.array(), 0, wav, 0, 44)
        System.arraycopy(pcmData, 0, wav, 44, pcmData.size)
        return wav
    }
}
